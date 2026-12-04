package kolt.tool

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltPaths
import kolt.config.KotlinSection
import kolt.infra.eprintln

internal fun ensureJvmCompilerBin(
  kotlin: KotlinSection,
  paths: KoltPaths,
  requireJvmLibraries: Boolean,
  host: String? = detectHostTarget(),
  provisionImage: (String, KoltPaths) -> Result<String, ToolchainError> = { version, p ->
    ensureKotlincImageBin(version, p)
  },
  provisionJvm: (String, KoltPaths) -> Result<String, ToolchainError> = ::ensureKotlincBin,
  warningSink: (String) -> Unit = ::eprintln,
): Result<String, ToolchainError> {
  val version = kotlin.effectiveCompiler
  val reason = nativeImageFallbackReason(host, version, kotlin.plugins.filterValues { it }.keys)
  if (reason != null) {
    warningSink("warning: subprocess compiler uses JVM launcher: $reason")
    return provisionJvm(version, paths)
  }
  val image =
    provisionImage(version, paths).getOrElse {
      val message = it.message.replace('\n', ' ').replace('\r', ' ')
      warningSink("warning: subprocess compiler uses JVM launcher: $message")
      return provisionJvm(version, paths)
    }
  if (requireJvmLibraries) {
    provisionJvm(version, paths).getError()?.let {
      val message = it.message.replace('\n', ' ').replace('\r', ' ')
      warningSink("warning: could not provision daemon compiler libraries: $message")
    }
  }
  return Ok(image)
}
