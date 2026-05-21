package kolt.infra

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.mkdtemp

@OptIn(ExperimentalForeignApi::class)
class ZipWriterTest {

  @Test
  fun roundTripsEntriesThroughExtractArchive() {
    val tempDir = createTempDir("kolt_zipwriter_roundtrip_")
    try {
      val entries =
        listOf(
          ZipEntry("Top.kt", "package top\n".encodeToByteArray()),
          ZipEntry("com/foo/Bar.kt", "package com.foo\nclass Bar\n".encodeToByteArray()),
          ZipEntry("bin/blob", byteArrayOf(0, 1, 2, 127, -1, -128, 64)),
        )
      val zipPath = "$tempDir/out.zip"

      val writeResult = writeStoredZip(zipPath, entries)
      assertNull(writeResult.getError(), "writeStoredZip should succeed")

      val destDir = "$tempDir/extracted"
      val mk = ensureDirectoryRecursive(destDir)
      if (mk.getError() != null) error("ensureDirectoryRecursive failed: ${mk.getError()}")

      val extract = extractArchive(zipPath, destDir)
      if (extract.getError() != null) fail("extractArchive failed: ${extract.getError()}")

      for (entry in entries) {
        val path = "$destDir/${entry.name}"
        assertTrue(isRegularFile(path), "${entry.name} should be extracted as a regular file")
        val bytes = readFileBytes(path).get() ?: error("readFileBytes failed for ${entry.name}")
        assertEquals(
          entry.content.toList(),
          bytes.toList(),
          "content of ${entry.name} should round-trip exactly",
        )
      }
    } finally {
      removeDirectoryRecursive(tempDir)
    }
  }

  // The general purpose bit flag lives at offset 6 of the local file header
  // (little-endian u16). Bit 11 (0x0800) flags the name as UTF-8 so readers in
  // a UTF-8 locale decode non-ASCII names correctly. (libarchive cannot read
  // such names back under a non-UTF-8 locale, so this asserts the produced
  // bytes directly rather than via an extractArchive round-trip.)
  private fun localHeaderFlag(zipBytes: ByteArray): Int =
    (zipBytes[6].toInt() and 0xFF) or ((zipBytes[7].toInt() and 0xFF) shl 8)

  @Test
  fun setsUtf8FlagOnlyForNonAsciiEntryNames() {
    val tempDir = createTempDir("kolt_zipwriter_utf8flag_")
    try {
      val asciiPath = "$tempDir/ascii.zip"
      val utf8Path = "$tempDir/utf8.zip"
      assertNull(
        writeStoredZip(asciiPath, listOf(ZipEntry("com/foo/Bar.kt", "x".encodeToByteArray())))
          .getError()
      )
      assertNull(
        writeStoredZip(utf8Path, listOf(ZipEntry("com/foo/日本語.kt", "x".encodeToByteArray())))
          .getError()
      )

      val asciiBytes = readFileBytes(asciiPath).get() ?: error("readFileBytes failed for ascii.zip")
      val utf8Bytes = readFileBytes(utf8Path).get() ?: error("readFileBytes failed for utf8.zip")
      assertEquals(0x0000, localHeaderFlag(asciiBytes), "ASCII name must not set the UTF-8 flag")
      assertEquals(0x0800, localHeaderFlag(utf8Bytes), "non-ASCII name must set bit 11 (UTF-8)")
    } finally {
      removeDirectoryRecursive(tempDir)
    }
  }

  @Test
  fun producesByteIdenticalOutputForIdenticalEntries() {
    val tempDir = createTempDir("kolt_zipwriter_determinism_")
    try {
      val entries =
        listOf(
          ZipEntry("a/A.kt", "alpha".encodeToByteArray()),
          ZipEntry("b/B.kt", "beta".encodeToByteArray()),
        )
      val pathA = "$tempDir/a.zip"
      val pathB = "$tempDir/b.zip"

      assertNull(writeStoredZip(pathA, entries).getError())
      assertNull(writeStoredZip(pathB, entries).getError())

      val bytesA = readFileBytes(pathA).get() ?: error("readFileBytes failed for a.zip")
      val bytesB = readFileBytes(pathB).get() ?: error("readFileBytes failed for b.zip")
      assertEquals(
        bytesA.toList(),
        bytesB.toList(),
        "identical entries must produce byte-identical output",
      )
    } finally {
      removeDirectoryRecursive(tempDir)
    }
  }

  @Test
  fun writesValidEmptyArchive() {
    val tempDir = createTempDir("kolt_zipwriter_empty_")
    try {
      val zipPath = "$tempDir/empty.zip"
      assertNull(writeStoredZip(zipPath, emptyList()).getError())

      val destDir = "$tempDir/extracted"
      val mk = ensureDirectoryRecursive(destDir)
      if (mk.getError() != null) error("ensureDirectoryRecursive failed: ${mk.getError()}")

      val extract = extractArchive(zipPath, destDir)
      if (extract.getError() != null)
        fail("extractArchive failed on empty zip: ${extract.getError()}")
    } finally {
      removeDirectoryRecursive(tempDir)
    }
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val result = mkdtemp(pinned.addressOf(0)) ?: error("mkdtemp failed")
      return result.toKString()
    }
  }
}
