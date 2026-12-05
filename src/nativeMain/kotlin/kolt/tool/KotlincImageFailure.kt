package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltPaths

private fun failureRecord(version: String): String = "1\n$version\n"

internal fun clearKotlincImageFailure(
  version: String,
  paths: KoltPaths,
  deps: KotlincImageInstallDeps,
): Result<Unit, ToolchainError> {
  val marker = paths.kotlincImageFailurePath(version)
  if (!deps.exists(marker)) return Ok(Unit)
  val failure = ToolchainError("could not clear native image $version failure record")
  val lock =
    deps.lock("${paths.toolchainsDir}/kotlinc-native-image").getOrElse {
      return Err(failure)
    }
  try {
    if (!completeKotlincImage(paths.kotlincImagePath(version), deps.exists)) return Err(failure)
    deps.delete(marker)
    return if (deps.exists(marker)) Err(failure) else Ok(Unit)
  } finally {
    lock.close()
  }
}

internal fun readKotlincImageFailure(
  version: String,
  paths: KoltPaths,
  deps: KotlincImageInstallDeps,
): Result<Boolean, ToolchainError> {
  val path = paths.kotlincImageFailurePath(version)
  if (!deps.exists(path)) return Ok(false)
  val content =
    deps.read(path).getOrElse {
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
  val failure =
    ToolchainError(
      "could not remember native image $version provisioning failure; subsequent builds may retry"
    )
  val parent = "${paths.toolchainsDir}/kotlinc-native-image"
  deps.mkdir(parent).getOrElse {
    return Err(failure)
  }
  val lock =
    deps.lock(parent).getOrElse {
      return Err(failure)
    }
  try {
    if (completeKotlincImage(paths.kotlincImagePath(version), deps.exists)) return Ok(false)
    val workspace =
      deps.createWorkspace("${paths.toolchainsDir}/.install").getOrElse {
        return Err(failure)
      }
    try {
      val temp = "$workspace/failure"
      val content = failureRecord(version)
      deps.write(temp, content).getOrElse {
        return Err(failure)
      }
      if (
        deps.read(temp).getOrElse {
          return Err(failure)
        } != content
      )
        return Err(failure)
      if (deps.move(temp, paths.kotlincImageFailurePath(version)) != 0) return Err(failure)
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
