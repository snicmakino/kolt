package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltPaths

internal fun ensureKotlincImageBin(
  version: String,
  paths: KoltPaths,
  deps: KotlincImageInstallDeps = KotlincImageInstallDeps(),
): Result<String, ToolchainError> {
  val binary = paths.kotlincImageBin(version)
  if (completeKotlincImage(paths.kotlincImagePath(version), deps)) return Ok(binary)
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
    if (!completeKotlincImage("$extract/$top", deps)) {
      return Err(
        ToolchainError("native image archive is missing its launcher, binary, or libraries")
      )
    }
    if (deps.move("$extract/$top", paths.kotlincImagePath(version)) != 0) {
      return Err(ToolchainError("could not publish native image installation"))
    }
    return Ok(binary)
  } finally {
    deps.remove(workspace)
  }
}

private fun completeKotlincImage(directory: String, deps: KotlincImageInstallDeps): Boolean =
  listOf(
      "bin/kotlinc-native-image.sh",
      "bin/kotlinc-native-image",
      "lib/compiler.jar",
      "lib/kotlin-stdlib.jar",
    )
    .all { deps.exists("$directory/$it") }
