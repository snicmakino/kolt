package kolt.tool

import kolt.resolve.compareVersions

internal fun nativeImageFallbackReason(
  host: String?,
  version: String,
  plugins: Set<String>,
): String? =
  when {
    host != "linuxX64" -> "native image is unavailable on ${host ?: "this host"}"
    compareVersions(version, "2.5.0") < 0 -> "native image requires Kotlin 2.5.0 or later"
    plugins.any { it !in setOf("serialization", "allopen", "noarg") } ->
      "enabled compiler plugins have not all been verified with the native image"
    else -> null
  }
