package kolt.infra

// IEEE 802.3 CRC-32 (reflected polynomial 0xEDB88320), as used by ZIP.
private val crc32Table: UIntArray =
  UIntArray(256) { index ->
    var crc = index.toUInt()
    repeat(8) { crc = if (crc and 1u != 0u) (crc shr 1) xor 0xEDB88320u else crc shr 1 }
    crc
  }

fun crc32(bytes: ByteArray): UInt {
  var crc = 0xFFFFFFFFu
  for (byte in bytes) {
    val lookup = (crc xor byte.toUByte().toUInt()) and 0xFFu
    crc = (crc shr 8) xor crc32Table[lookup.toInt()]
  }
  return crc xor 0xFFFFFFFFu
}
