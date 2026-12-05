package kolt.tool

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltPaths
import kolt.config.KotlinSection
import kolt.infra.OpenFailed
import kolt.infra.hostGlibcVersion
import kolt.infra.output.eprintWarning
import kolt.infra.readFileAsString

internal fun ensureJvmCompilerBin(
  kotlin: KotlinSection,
  paths: KoltPaths,
  requireJvmLibraries: Boolean,
  host: String? = detectHostTarget(),
  provisionImage: (String, KoltPaths, Boolean) -> Result<String, ToolchainError> =
    { version, p, retry ->
      ensureKotlincImageBin(version, p, retryFailed = retry)
    },
  provisionJvm: (String, KoltPaths) -> Result<String, ToolchainError> = ::ensureKotlincBin,
  warningSink: (String) -> Unit = { eprintWarning(it) },
  readCpuInfo: (String) -> Result<String, OpenFailed> = ::readFileAsString,
  readGlibcVersion: () -> String? = ::hostGlibcVersion,
  retryImage: Boolean = false,
): Result<String, ToolchainError> {
  val version = kotlin.effectiveCompiler
  val reason =
    nativeImageFallbackReason(
      host,
      version,
      kotlin.plugins.filterValues { it }.keys,
      readCpuInfo,
      readGlibcVersion,
    )
  if (reason != null) {
    return provisionJvm(version, paths)
  }
  val image =
    provisionImage(version, paths, retryImage).getOrElse {
      val message = it.message.replace('\n', ' ').replace('\r', ' ')
      warningSink("subprocess compiler uses JVM launcher: $message")
      return provisionJvm(version, paths)
    }
  if (requireJvmLibraries) {
    provisionJvm(version, paths).getError()?.let {
      val message = it.message.replace('\n', ' ').replace('\r', ' ')
      warningSink("could not provision daemon compiler libraries: $message")
    }
  }
  return Ok(image)
}
