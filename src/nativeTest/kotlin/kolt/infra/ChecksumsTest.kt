package kolt.infra

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.testfixture.testTempRoot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.remove

@OptIn(ExperimentalForeignApi::class)
class ChecksumsTest {

  @Test
  fun md5HexOfKnownVector() {
    // MD5("abc") = 900150983cd24fb0d6963f7d28e17f72
    val hex = md5Hex("abc".encodeToByteArray())
    assertEquals("900150983cd24fb0d6963f7d28e17f72", hex)
    assertEquals(32, hex.length)
    assertEquals(hex, hex.lowercase())
    assertTrue(hex.none { it.isWhitespace() })
  }

  @Test
  fun md5HexOfEmptyVector() {
    // MD5("") = d41d8cd98f00b204e9800998ecf8427e
    assertEquals("d41d8cd98f00b204e9800998ecf8427e", md5Hex(ByteArray(0)))
  }

  @Test
  fun sha1HexOfKnownVector() {
    // SHA-1("abc") = a9993e364706816aba3e25717850c26c9cd0d89d
    val hex = sha1Hex("abc".encodeToByteArray())
    assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", hex)
    assertEquals(40, hex.length)
    assertEquals(hex, hex.lowercase())
    assertTrue(hex.none { it.isWhitespace() })
  }

  @Test
  fun sha1HexOfEmptyVector() {
    // SHA-1("") = da39a3ee5e6b4b0d3255bfef95601890afd80709
    assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", sha1Hex(ByteArray(0)))
  }

  @Test
  fun computeMd5MatchesInMemoryHex() {
    val path = "$testTempRoot/kolt_test_md5.txt"
    writeTestFile(path, "abc")
    try {
      assertEquals("900150983cd24fb0d6963f7d28e17f72", assertNotNull(computeMd5(path).get()))
    } finally {
      remove(path)
    }
  }

  @Test
  fun computeSha1MatchesInMemoryHex() {
    val path = "$testTempRoot/kolt_test_sha1.txt"
    writeTestFile(path, "abc")
    try {
      assertEquals(
        "a9993e364706816aba3e25717850c26c9cd0d89d",
        assertNotNull(computeSha1(path).get()),
      )
    } finally {
      remove(path)
    }
  }

  @Test
  fun computeMd5OfEmptyFile() {
    val path = "$testTempRoot/kolt_test_md5_empty.txt"
    writeTestFile(path, "")
    try {
      assertEquals("d41d8cd98f00b204e9800998ecf8427e", assertNotNull(computeMd5(path).get()))
    } finally {
      remove(path)
    }
  }

  @Test
  fun computeMd5OfNonExistentFileReturnsErr() {
    val result = computeMd5("$testTempRoot/kolt_nonexistent_md5.txt")
    assertIs<ChecksumError>(result.getError())
  }

  @Test
  fun computeSha1OfNonExistentFileReturnsErr() {
    val result = computeSha1("$testTempRoot/kolt_nonexistent_sha1.txt")
    assertIs<ChecksumError>(result.getError())
  }

  private fun writeTestFile(path: String, content: String) {
    val fp = platform.posix.fopen(path, "w") ?: error("could not create test file: $path")
    if (content.isNotEmpty()) {
      platform.posix.fputs(content, fp)
    }
    platform.posix.fclose(fp)
  }
}
