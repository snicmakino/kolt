package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import libcurl.CURLE_OK
import libcurl.CURLINFO_RESPONSE_CODE
import libcurl.CURLOPT_CONNECTTIMEOUT
import libcurl.CURLOPT_HTTPHEADER
import libcurl.CURLOPT_INFILESIZE_LARGE
import libcurl.CURLOPT_READDATA
import libcurl.CURLOPT_READFUNCTION
import libcurl.CURLOPT_TIMEOUT
import libcurl.CURLOPT_UPLOAD
import libcurl.CURLOPT_URL
import libcurl.CURLOPT_WRITEDATA
import libcurl.CURLOPT_WRITEFUNCTION
import libcurl.curl_easy_cleanup
import libcurl.curl_easy_getinfo
import libcurl.curl_easy_init
import libcurl.curl_easy_perform
import libcurl.curl_easy_setopt
import libcurl.curl_easy_strerror
import libcurl.curl_slist
import libcurl.curl_slist_append
import libcurl.curl_slist_free_all
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.stat

sealed class UploadError {
  data class HttpStatus(val url: String, val statusCode: Int, val responseBody: String?) :
    UploadError()

  data class Network(val url: String, val message: String) : UploadError()

  data class ReadFailed(val path: String) : UploadError()
}

// Single-file authenticated HTTP PUT over libcurl (ADR 0006). This is the
// publish-side mirror of `downloadFile`: instead of streaming the response to
// a file, it streams the request body FROM a file (CURLOPT_UPLOAD + a fread
// read callback) and captures the response body into memory so a non-2xx
// server message can be surfaced. It knows nothing of publish semantics
// (409/conflict etc.) — the raw HTTP status is returned for Publisher to
// classify.
@OptIn(ExperimentalForeignApi::class)
fun uploadFile(
  url: String,
  filePath: String,
  headers: Map<String, String>? = null,
): Result<Unit, UploadError> {
  val fileSize = fileSizeOrNull(filePath) ?: return Err(UploadError.ReadFailed(filePath))

  val fp = fopen(filePath, "rb") ?: return Err(UploadError.ReadFailed(filePath))

  val curl = curl_easy_init()
  if (curl == null) {
    fclose(fp)
    return Err(UploadError.Network(redactUrlUserinfo(url), "failed to initialize libcurl"))
  }

  // The body source is consumed by the read callback via a StableRef so the
  // FILE* survives across the staticCFunction boundary. The response sink is a
  // growable in-memory buffer the write callback appends to.
  val responseSink = ResponseBuffer()
  val readState = StableRef.create(fp)
  val writeState = StableRef.create(responseSink)

  // Build the slist of "Name: Value" lines plus an empty `Expect:` to suppress
  // libcurl's 100-continue handshake (a fixed 1s stall on servers that never
  // send the 100). curl_slist_append takes the running head (null first) and
  // returns a new head; null means allocation failure.
  var headerList: CPointer<curl_slist>? = curl_slist_append(null, "Expect:")
  if (headerList == null) {
    readState.dispose()
    writeState.dispose()
    fclose(fp)
    curl_easy_cleanup(curl)
    return Err(
      UploadError.Network(redactUrlUserinfo(url), "failed to allocate libcurl header list")
    )
  }
  if (headers != null) {
    for ((name, value) in headers) {
      val appended = curl_slist_append(headerList, "$name: $value")
      if (appended == null) {
        curl_slist_free_all(headerList)
        readState.dispose()
        writeState.dispose()
        fclose(fp)
        curl_easy_cleanup(curl)
        return Err(
          UploadError.Network(redactUrlUserinfo(url), "failed to allocate libcurl header list")
        )
      }
      headerList = appended
    }
  }

  try {
    curl_easy_setopt(curl, CURLOPT_URL, url)
    curl_easy_setopt(curl, CURLOPT_UPLOAD, 1L)
    // INFILESIZE_LARGE sends a fixed Content-Length rather than chunked TE, so
    // generic Maven repos that reject chunked PUTs accept the upload. Do not
    // enable CURLOPT_FOLLOWLOCATION: a redirected PUT would need a seek
    // callback to re-send the body (research §G2).
    curl_easy_setopt(curl, CURLOPT_INFILESIZE_LARGE, fileSize)
    curl_easy_setopt(curl, CURLOPT_READFUNCTION, staticCFunction(::curlReadCallback))
    curl_easy_setopt(curl, CURLOPT_READDATA, readState.asCPointer())
    curl_easy_setopt(curl, CURLOPT_WRITEFUNCTION, staticCFunction(::curlUploadWriteCallback))
    curl_easy_setopt(curl, CURLOPT_WRITEDATA, writeState.asCPointer())
    curl_easy_setopt(curl, CURLOPT_CONNECTTIMEOUT, 30L)
    curl_easy_setopt(curl, CURLOPT_TIMEOUT, 300L)
    curl_easy_setopt(curl, CURLOPT_HTTPHEADER, headerList)

    val res = curl_easy_perform(curl)
    if (res != CURLE_OK) {
      val msg = curl_easy_strerror(res)?.toKString() ?: "unknown error"
      return Err(UploadError.Network(redactUrlUserinfo(url), msg))
    }

    val code = memScoped {
      val httpCode = alloc<LongVar>()
      curl_easy_getinfo(curl, CURLINFO_RESPONSE_CODE, httpCode.ptr)
      httpCode.value.toInt()
    }
    if (code !in 200..299) {
      val body = responseSink.bytes().decodeToString().ifEmpty { null }
      return Err(UploadError.HttpStatus(redactUrlUserinfo(url), code, body))
    }
    return Ok(Unit)
  } finally {
    // ANCHORED GOTCHA: free the slist BEFORE curl_easy_cleanup. kolt's
    // convention is slist-first across all libcurl option lists (mirrors
    // Downloader.kt); both orderings are documented-safe. Do not "fix" to
    // match upstream samples.
    curl_slist_free_all(headerList)
    curl_easy_cleanup(curl)
    fclose(fp)
    readState.dispose()
    writeState.dispose()
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun fileSizeOrNull(path: String): Long? = memScoped {
  val st = alloc<stat>()
  if (stat(path, st.ptr) != 0) null else st.st_size.toLong()
}

// Growable byte sink for the response body. libcurl may invoke the write
// callback multiple times; chunks are concatenated lazily on read.
private class ResponseBuffer {
  private val chunks = mutableListOf<ByteArray>()

  fun append(chunk: ByteArray) {
    chunks.add(chunk)
  }

  fun bytes(): ByteArray {
    val total = chunks.sumOf { it.size }
    val out = ByteArray(total)
    var pos = 0
    for (c in chunks) {
      c.copyInto(out, pos)
      pos += c.size
    }
    return out
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun curlReadCallback(
  ptr: CPointer<ByteVar>?,
  size: ULong,
  nmemb: ULong,
  stream: COpaquePointer?,
): ULong {
  if (ptr == null || stream == null) return 0u
  val fp: CPointer<FILE> = stream.asStableRef<CPointer<FILE>>().get()
  return fread(ptr, size, nmemb, fp)
}

@OptIn(ExperimentalForeignApi::class)
private fun curlUploadWriteCallback(
  ptr: CPointer<ByteVar>?,
  size: ULong,
  nmemb: ULong,
  stream: COpaquePointer?,
): ULong {
  if (ptr == null || stream == null) return 0u
  val total = size * nmemb
  if (total == 0uL) return 0u
  val sink = stream.asStableRef<ResponseBuffer>().get()
  val bytes = ByteArray(total.toInt())
  for (i in 0 until total.toInt()) {
    bytes[i] = ptr[i]
  }
  sink.append(bytes)
  return total
}
