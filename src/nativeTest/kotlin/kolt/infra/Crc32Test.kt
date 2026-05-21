package kolt.infra

import kotlin.test.Test
import kotlin.test.assertEquals

class Crc32Test {

  @Test
  fun crc32OfEmptyInput() {
    assertEquals(0x00000000u, crc32(ByteArray(0)))
  }

  @Test
  fun crc32OfCheckString() {
    // Standard CRC-32 check vector: "123456789" = 0xCBF43926
    assertEquals(0xCBF43926u, crc32("123456789".encodeToByteArray()))
  }

  @Test
  fun crc32OfShortAscii() {
    // CRC-32("hello") = 0x3610A686
    assertEquals(0x3610A686u, crc32("hello".encodeToByteArray()))
  }
}
