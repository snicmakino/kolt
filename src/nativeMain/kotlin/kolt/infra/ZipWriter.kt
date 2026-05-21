package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite

data class ZipEntry(val name: String, val content: ByteArray)

data class ZipWriteError(val path: String)

private const val LOCAL_FILE_HEADER_SIG: UInt = 0x04034b50u
private const val CENTRAL_DIR_SIG: UInt = 0x02014b50u
private const val EOCD_SIG: UInt = 0x06054b50u

// STORED (no compression). Sizes are known up front, so no data descriptor.
private const val METHOD_STORED: Int = 0

// Fixed DOS date/time for every entry so identical input yields identical
// bytes regardless of when the archive is written. 1980-01-01 00:00:00 is the
// minimum representable DOS timestamp: date 0x0021 (year=0, month=1, day=1),
// time 0x0000.
private const val DOS_TIME: Int = 0x0000
private const val DOS_DATE: Int = 0x0021

private class ByteSink {
  private val buffer = mutableListOf<Byte>()

  val size: Int
    get() = buffer.size

  fun u16(value: Int) {
    buffer.add((value and 0xFF).toByte())
    buffer.add(((value shr 8) and 0xFF).toByte())
  }

  fun u32(value: UInt) {
    buffer.add((value and 0xFFu).toByte())
    buffer.add(((value shr 8) and 0xFFu).toByte())
    buffer.add(((value shr 16) and 0xFFu).toByte())
    buffer.add(((value shr 24) and 0xFFu).toByte())
  }

  fun bytes(value: ByteArray) {
    for (b in value) buffer.add(b)
  }

  fun toByteArray(): ByteArray = buffer.toByteArray()
}

private class StagedEntry(
  val nameBytes: ByteArray,
  val crc: UInt,
  val size: UInt,
  val localHeaderOffset: UInt,
)

@OptIn(ExperimentalForeignApi::class)
fun writeStoredZip(outputPath: String, entries: List<ZipEntry>): Result<Unit, ZipWriteError> {
  val sink = ByteSink()
  val staged = mutableListOf<StagedEntry>()

  for (entry in entries) {
    val nameBytes = entry.name.encodeToByteArray()
    val crc = crc32(entry.content)
    val size = entry.content.size.toUInt()
    val offset = sink.size.toUInt()

    sink.u32(LOCAL_FILE_HEADER_SIG)
    sink.u16(20) // version needed to extract (2.0)
    sink.u16(0) // general purpose bit flag
    sink.u16(METHOD_STORED)
    sink.u16(DOS_TIME)
    sink.u16(DOS_DATE)
    sink.u32(crc)
    sink.u32(size) // compressed size == uncompressed (STORED)
    sink.u32(size)
    sink.u16(nameBytes.size)
    sink.u16(0) // extra field length
    sink.bytes(nameBytes)
    sink.bytes(entry.content)

    staged.add(StagedEntry(nameBytes, crc, size, offset))
  }

  val centralDirOffset = sink.size.toUInt()
  for (e in staged) {
    sink.u32(CENTRAL_DIR_SIG)
    sink.u16(20) // version made by
    sink.u16(20) // version needed to extract
    sink.u16(0) // general purpose bit flag
    sink.u16(METHOD_STORED)
    sink.u16(DOS_TIME)
    sink.u16(DOS_DATE)
    sink.u32(e.crc)
    sink.u32(e.size)
    sink.u32(e.size)
    sink.u16(e.nameBytes.size)
    sink.u16(0) // extra field length
    sink.u16(0) // file comment length
    sink.u16(0) // disk number start
    sink.u16(0) // internal file attributes
    sink.u32(0u) // external file attributes
    sink.u32(e.localHeaderOffset)
    sink.bytes(e.nameBytes)
  }
  val centralDirSize = sink.size.toUInt() - centralDirOffset

  sink.u32(EOCD_SIG)
  sink.u16(0) // number of this disk
  sink.u16(0) // disk where central directory starts
  sink.u16(staged.size) // central directory records on this disk
  sink.u16(staged.size) // total central directory records
  sink.u32(centralDirSize)
  sink.u32(centralDirOffset)
  sink.u16(0) // comment length

  return writeAllBytes(outputPath, sink.toByteArray())
}

@OptIn(ExperimentalForeignApi::class)
private fun writeAllBytes(outputPath: String, data: ByteArray): Result<Unit, ZipWriteError> {
  val fp = fopen(outputPath, "wb") ?: return Err(ZipWriteError(outputPath))
  try {
    if (data.isEmpty()) return Ok(Unit)
    data.usePinned { pinned ->
      val written = fwrite(pinned.addressOf(0), 1u, data.size.convert(), fp)
      if (written.toInt() != data.size) return Err(ZipWriteError(outputPath))
    }
    return Ok(Unit)
  } finally {
    fclose(fp)
  }
}
