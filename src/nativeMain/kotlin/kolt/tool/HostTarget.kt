package kolt.tool

// Returns a NATIVE_TARGETS member when host (os, arch) maps cleanly, or null
// for unknown combinations.
fun detectHostTarget(): String? = mapHostTargetPure(konancHostOs(), konancHostArch())

// Pure helper exposed for unit tests; bypasses uname IO. Whitelist (os, arch)
// -> NATIVE_TARGETS member; unsupported combinations return null so the
// host-default switch can fall back to the configured target without raising
// an error.
internal fun mapHostTargetPure(os: String, arch: String): String? =
  when (os to arch) {
    "linux" to "x86_64" -> "linuxX64"
    "linux" to "aarch64" -> "linuxArm64"
    "macos" to "x86_64" -> "macosX64"
    "macos" to "aarch64" -> "macosArm64"
    "windows" to "x86_64" -> "mingwX64"
    else -> null
  }
