package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.readBytes
import org.kotlincrypto.hash.md.MD5
import org.kotlincrypto.hash.sha1.SHA1
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread

data class ChecksumError(val path: String)

fun md5Hex(bytes: ByteArray): String {
  val digest = MD5()
  digest.update(bytes)
  return toHex(digest.digest())
}

fun sha1Hex(bytes: ByteArray): String {
  val digest = SHA1()
  digest.update(bytes)
  return toHex(digest.digest())
}

@OptIn(ExperimentalForeignApi::class)
fun computeMd5(filePath: String): Result<String, ChecksumError> {
  val fp = fopen(filePath, "rb") ?: return Err(ChecksumError(filePath))
  try {
    val digest = MD5()
    streamInto(fp) { digest.update(it) }
    return Ok(toHex(digest.digest()))
  } finally {
    fclose(fp)
  }
}

@OptIn(ExperimentalForeignApi::class)
fun computeSha1(filePath: String): Result<String, ChecksumError> {
  val fp = fopen(filePath, "rb") ?: return Err(ChecksumError(filePath))
  try {
    val digest = SHA1()
    streamInto(fp) { digest.update(it) }
    return Ok(toHex(digest.digest()))
  } finally {
    fclose(fp)
  }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun streamInto(fp: CPointer<platform.posix.FILE>, update: (ByteArray) -> Unit) {
  memScoped {
    val buffer = allocArray<ByteVar>(4096)
    while (true) {
      val bytesRead = fread(buffer, 1u, 4096u, fp)
      if (bytesRead == 0uL) break
      update(buffer.readBytes(bytesRead.toInt()))
    }
  }
}

private fun toHex(bytes: ByteArray): String =
  bytes.joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
