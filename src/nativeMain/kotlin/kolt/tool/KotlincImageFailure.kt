package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltPaths
import kolt.infra.OpenFailed
import kolt.infra.fileExists
import kolt.infra.readFileAsString

internal fun rememberedKotlincImageFailureReason(version: String): String =
  "native image $version provisioning skipped because of an earlier failure; run kolt toolchain install to retry"

private fun failureRecord(version: String): String = "1\n$version\n"

internal fun clearKotlincImageFailure(
  version: String,
  paths: KoltPaths,
  deps: KotlincImageInstallDeps,
): Result<Unit, ToolchainError> {
  val marker = paths.kotlincImageFailurePath(version)
  if (!deps.exists(marker)) return Ok(Unit)
  fun failure(detail: String) =
    ToolchainError("could not clear native image $version failure record: $detail")
  val parent = "${paths.toolchainsDir}/kotlinc-native-image"
  val lock =
    deps.lock(parent).getOrElse {
      return Err(failure("could not lock $parent: $it"))
    }
  try {
    if (!completeKotlincImage(paths.kotlincImagePath(version), deps.exists))
      return Err(failure("image is incomplete at ${paths.kotlincImagePath(version)}"))
    deps.delete(marker)
    return if (deps.exists(marker)) Err(failure("could not delete $marker")) else Ok(Unit)
  } finally {
    lock.close()
  }
}

internal fun readKotlincImageFailure(
  version: String,
  paths: KoltPaths,
  exists: (String) -> Boolean = ::fileExists,
  read: (String) -> Result<String, OpenFailed> = ::readFileAsString,
): Result<Boolean, ToolchainError> {
  val path = paths.kotlincImageFailurePath(version)
  if (!exists(path)) return Ok(false)
  val content =
    read(path).getOrElse {
      return Err(ToolchainError("could not read native image $version failure record; ignoring it"))
    }
  if (content != failureRecord(version)) {
    return Err(ToolchainError("invalid native image $version failure record; ignoring it"))
  }
  return Ok(true)
}

internal fun recordKotlincImageFailure(
  version: String,
  paths: KoltPaths,
  deps: KotlincImageInstallDeps,
  warningSink: (String) -> Unit,
): Result<Boolean, ToolchainError> {
  fun failure(detail: String) =
    ToolchainError(
      "could not remember native image $version provisioning failure: $detail; subsequent builds may retry"
    )
  val parent = "${paths.toolchainsDir}/kotlinc-native-image"
  deps.mkdir(parent).getOrElse {
    return Err(failure("could not create directory ${it.path}"))
  }
  val lock =
    deps.lock(parent).getOrElse {
      return Err(failure("could not lock $parent: $it"))
    }
  try {
    if (completeKotlincImage(paths.kotlincImagePath(version), deps.exists)) return Ok(false)
    val marker = paths.kotlincImageFailurePath(version)
    val stateParent = marker.substringBeforeLast('/')
    deps.mkdir(stateParent).getOrElse {
      return Err(failure("could not create directory ${it.path}"))
    }
    val workspace =
      deps.createWorkspace(stateParent).getOrElse {
        return Err(failure("could not create workspace ${it.path}"))
      }
    try {
      val temp = "$workspace/failure"
      val content = failureRecord(version)
      deps.write(temp, content).getOrElse {
        return Err(failure("could not write ${it.path}"))
      }
      if (
        deps.read(temp).getOrElse {
          return Err(failure("could not read ${it.path}"))
        } != content
      )
        return Err(failure("record content mismatch at $temp"))
      if (deps.move(temp, marker) != 0) return Err(failure("could not move $temp to $marker"))
      return Ok(true)
    } finally {
      deps.remove(workspace).getError()?.let {
        warningSink("could not remove temp directory ${it.path}")
      }
    }
  } finally {
    lock.close()
  }
}
