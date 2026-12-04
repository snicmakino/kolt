package kolt.build.daemon

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.build.CompileError
import kolt.build.CompileOutcome
import kolt.build.CompileRequest
import kolt.build.CompilerBackend
import kolt.build.Profile
import kolt.build.nativeIcCacheDir
import kolt.config.KoltConfig
import kolt.config.KoltPaths
import kolt.infra.RemoveFailed
import kolt.infra.eprintln
import kolt.infra.fileExists
import kolt.infra.listSubdirectories
import kolt.infra.removeDirectoryRecursive
import kolt.infra.sha256Hex

// Mirrors the daemon-side `IcStateLayout.projectIdFor` (ADR 0019 §5).
// `projectHashOf` is intentionally not reused: it produces an 8-byte
// digest used only for the daemon socket directory, and the two ID
// shapes must stay independent.
internal fun daemonIcProjectIdOf(absProjectPath: String): String =
  sha256Hex(absProjectPath.encodeToByteArray()).take(32)

// Removes daemon-owned IC state directories for a project across all
// kotlinVersion segments under `<icRoot>/`. Called from `kolt clean` so
// the daemon does not skip recompilation against state pointing at a
// just-deleted `build/classes/` (issue #135).
internal fun cleanDaemonIcStateForProject(
  paths: KoltPaths,
  absProjectPath: String,
): Result<Unit, RemoveFailed> {
  val icRoot = paths.daemonIcDir
  if (!fileExists(icRoot)) return Ok(Unit)
  val projectId = daemonIcProjectIdOf(absProjectPath)
  // An unlistable root is an Err, not "nothing to clean": the subprocess path relies on
  // removal having happened. `kolt clean` turns the Err into a warning.
  val versions =
    listSubdirectories(icRoot).getOrElse {
      return Err(RemoveFailed(icRoot))
    }
  for (version in versions) {
    val projectIcDir = "$icRoot/$version/$projectId"
    if (!fileExists(projectIcDir)) continue
    removeDirectoryRecursive(projectIcDir).getOrElse { err ->
      return Err(err)
    }
  }
  return Ok(Unit)
}

// Wipes the project-local Native incremental-compile cache for the given
// profile only; the inactive profile's cache is preserved. Used by the
// link-stage retry path when konanc returns a non-zero exit code (which
// can be cache corruption indistinguishable from a real source error).
internal fun wipeNativeIcCache(config: KoltConfig, profile: Profile): Boolean {
  val cacheDir = nativeIcCacheDir(config, profile)
  if (!fileExists(cacheDir)) return true
  val result = removeDirectoryRecursive(cacheDir)
  if (result.isOk) return true
  val error = result.getError()!!
  eprintln("warning: could not remove ${error.path}")
  return false
}

// The subprocess path writes the JVM output dir without BTA seeing it, so BTA's
// configuration-input tracking (ADR 0019 §5) cannot notice that the classes on disk
// came from another configuration. Dropping the project's daemon IC state makes the
// next daemon compile start cold; if it cannot be dropped, the subprocess must not write.
internal class DaemonIcInvalidatingBackend(
  private val inner: CompilerBackend,
  private val paths: KoltPaths,
  private val absProjectPath: String,
) : CompilerBackend {
  override fun compile(request: CompileRequest): Result<CompileOutcome, CompileError> {
    cleanDaemonIcStateForProject(paths, absProjectPath).getOrElse { err ->
      return Err(
        CompileError.BackendUnavailable.Other(
          "could not remove daemon incremental state at ${err.path}; remove it and retry"
        )
      )
    }
    return inner.compile(request)
  }
}
