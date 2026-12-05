package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltPaths
import kolt.infra.fileExists
import kolt.infra.output.eprintWarning

internal fun ensureKotlincImageBin(
  version: String,
  paths: KoltPaths,
  deps: KotlincImageInstallDeps = KotlincImageInstallDeps(),
  progressSink: (String) -> Unit = ::println,
  warningSink: (String) -> Unit = { eprintWarning(it) },
  retryFailed: Boolean = false,
): Result<String, ToolchainError> {
  if (completeKotlincImage(paths.kotlincImagePath(version), deps.exists)) {
    if (retryFailed)
      clearKotlincImageFailure(version, paths, deps).getError()?.let { warningSink(it.message) }
    return Ok(paths.kotlincImageBin(version))
  }
  val remembered =
    !retryFailed &&
      readKotlincImageFailure(version, paths, deps).getOrElse {
        warningSink(it.message)
        false
      }
  if (remembered) {
    return Err(
      ToolchainError(
        "native image $version provisioning skipped because of an earlier failure; run kolt toolchain install to retry"
      )
    )
  }
  val binary =
    installKotlincImageBin(version, paths, deps, progressSink, warningSink).getOrElse { failure ->
      val recorded =
        recordKotlincImageFailure(version, paths, deps, warningSink).getOrElse {
          warningSink(it.message)
          return Err(failure)
        }
      if (recorded)
        return Err(ToolchainError("${failure.message}; run kolt toolchain install to retry"))
      paths.kotlincImageBin(version)
    }
  if (retryFailed)
    clearKotlincImageFailure(version, paths, deps).getError()?.let { warningSink(it.message) }
  return Ok(binary)
}

private fun installKotlincImageBin(
  version: String,
  paths: KoltPaths,
  deps: KotlincImageInstallDeps,
  progressSink: (String) -> Unit,
  warningSink: (String) -> Unit,
): Result<String, ToolchainError> {
  val binary = paths.kotlincImageBin(version)
  val destination = paths.kotlincImagePath(version)
  if (completeKotlincImage(destination, deps.exists)) return Ok(binary)
  deps.mkdir("${paths.toolchainsDir}/kotlinc-native-image").getOrElse {
    return Err(ToolchainError("could not create native image toolchain directory"))
  }
  val workspace =
    deps.createWorkspace("${paths.toolchainsDir}/.install").getOrElse {
      return Err(ToolchainError("could not create native image installation workspace"))
    }
  try {
    val url =
      "https://github.com/JetBrains/kotlin/releases/download/v$version/" +
        "kotlin-compiler-graalvm-native-image-linux-x86_64-$version.tar.gz"
    val archive = "$workspace/archive.tar.gz"
    progressSink("downloading native image $version...")
    deps.download(url, archive, null).getOrElse {
      return Err(ToolchainError(formatDownloadError("native image", version, archive, it)))
    }
    val checksumFile = "$workspace/checksum"
    deps.download("$url.sha256", checksumFile, null).getOrElse {
      return Err(
        ToolchainError(formatDownloadError("native image checksum", version, checksumFile, it))
      )
    }
    val expected =
      deps
        .read(checksumFile)
        .getOrElse {
          return Err(ToolchainError("could not read native image checksum"))
        }
        .trim()
        .split(Regex("\\s+"))
        .first()
        .lowercase()
    val actual =
      deps.hash(archive).getOrElse {
        return Err(ToolchainError("could not hash native image archive"))
      }
    if (actual != expected) {
      return Err(ToolchainError("native image SHA-256 mismatch (expected $expected, got $actual)"))
    }
    val extract = "$workspace/extract"
    deps.mkdir(extract).getOrElse {
      return Err(ToolchainError("could not create native image extraction directory"))
    }
    progressSink("extracting native image $version...")
    deps.extract(archive, extract).getOrElse {
      return Err(ToolchainError("could not extract native image: ${it.message}"))
    }
    val directories =
      deps.directories(extract).getOrElse {
        return Err(ToolchainError("could not inspect extracted native image"))
      }
    val top =
      directories.singleOrNull()
        ?: return Err(ToolchainError("expected one native image archive directory"))
    if (!completeKotlincImage("$extract/$top", deps.exists)) {
      return Err(
        ToolchainError("native image archive is missing its launcher, binary, or libraries")
      )
    }
    val lock =
      deps.lock("${paths.toolchainsDir}/kotlinc-native-image").getOrElse {
        return Err(ToolchainError("could not lock native image installation"))
      }
    try {
      if (completeKotlincImage(destination, deps.exists)) return Ok(binary)
      if (deps.exists(destination) && deps.move(destination, "$workspace/incomplete") != 0) {
        return Err(ToolchainError("could not quarantine incomplete native image installation"))
      }
      if (deps.move("$extract/$top", destination) != 0) {
        return Err(ToolchainError("could not publish native image installation"))
      }
    } finally {
      lock.close()
    }
    progressSink("installed native image $version at ${paths.kotlincImagePath(version)}")
    return Ok(binary)
  } finally {
    deps.remove(workspace).getError()?.let {
      warningSink("could not remove temp directory ${it.path}")
    }
  }
}

internal fun completeKotlincImage(
  directory: String,
  exists: (String) -> Boolean = ::fileExists,
): Boolean =
  listOf(
      "bin/kotlinc-native-image.sh",
      "bin/kotlinc-native-image",
      "lib/compiler.jar",
      "lib/kotlin-stdlib.jar",
    )
    .all { exists("$directory/$it") }
