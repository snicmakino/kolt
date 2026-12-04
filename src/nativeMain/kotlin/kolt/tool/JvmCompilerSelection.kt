package kolt.tool

import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.infra.OpenFailed
import kolt.infra.hostGlibcVersion
import kolt.infra.readFileAsString
import kolt.resolve.compareVersions

internal fun nativeImageFallbackReason(
  host: String?,
  version: String,
  plugins: Set<String>,
  readCpuInfo: (String) -> Result<String, OpenFailed> = ::readFileAsString,
  readGlibcVersion: () -> String? = ::hostGlibcVersion,
): String? =
  when {
    host != "linuxX64" -> "native image is unavailable on ${host ?: "this host"}"
    compareVersions(version, "2.5.0") < 0 -> "native image requires Kotlin 2.5.0 or later"
    plugins.any { it !in setOf("serialization", "allopen", "noarg") } ->
      "enabled compiler plugins have not all been verified with the native image"
    !supportsX86V3(readCpuInfo) -> "native image requires x86-64-v3 CPU/OS support"
    !supportsImageGlibc(readGlibcVersion()) -> "native image requires glibc 2.34 or later"
    else -> null
  }

private val X86_V3_LINUX_FLAGS =
  setOf(
    "fpu",
    "cx8",
    "cmov",
    "mmx",
    "fxsr",
    "sse",
    "sse2",
    "syscall",
    "cx16",
    "lahf_lm",
    "popcnt",
    "pni",
    "sse4_1",
    "sse4_2",
    "ssse3",
    "avx",
    "avx2",
    "bmi1",
    "bmi2",
    "f16c",
    "fma",
    "abm",
    "movbe",
    "xsave",
  )

private fun supportsX86V3(readCpuInfo: (String) -> Result<String, OpenFailed>): Boolean {
  val text =
    readCpuInfo("/proc/cpuinfo").getOrElse {
      return false
    }
  val processors = text.split(Regex("\\n\\s*\\n")).filter { it.isNotBlank() }
  return processors.isNotEmpty() &&
    processors.all { processor ->
      val flags =
        processor
          .lineSequence()
          .filter { it.substringBefore(':').trim() == "flags" }
          .singleOrNull()
          ?.substringAfter(':')
          ?.trim()
          ?.split(Regex("\\s+"))
          ?.toSet()
      flags != null && flags.containsAll(X86_V3_LINUX_FLAGS)
    }
}

private fun supportsImageGlibc(version: String?): Boolean =
  version != null &&
    Regex("[0-9]+\\.[0-9]+(?:\\.[0-9]+)*").matches(version) &&
    compareVersions(version, "2.34") >= 0
