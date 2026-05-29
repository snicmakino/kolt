package kolt.infra.testfixture

// htonl/htons are absent from the macOS posix klib (it exposes only
// posix_htons, no htonl), so the loopback fixtures cannot import them and
// stay cross-target. Every native target kolt builds (linuxX64/Arm64,
// macosX64/Arm64) is little-endian, so converting between host and network
// byte order is an unconditional 16/32-bit byte swap — and the swap is its
// own inverse, so these serve as both hton* and ntoh*. Named for the
// operation rather than a direction to make the ntoh* call sites read
// honestly. Computed in pure Kotlin to keep the fixtures free of
// per-platform posix imports.
internal fun byteSwap16(value: UShort): UShort {
  val v = value.toUInt()
  return (((v and 0x00FFu) shl 8) or ((v and 0xFF00u) shr 8)).toUShort()
}

internal fun byteSwap32(value: UInt): UInt =
  ((value and 0x000000FFu) shl 24) or
    ((value and 0x0000FF00u) shl 8) or
    ((value and 0x00FF0000u) shr 8) or
    ((value and 0xFF000000u) shr 24)
