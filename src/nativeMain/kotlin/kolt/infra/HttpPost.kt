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
import libcurl.CURLOPT_MIMEPOST
import libcurl.CURLOPT_POST
import libcurl.CURLOPT_POSTFIELDSIZE
import libcurl.CURLOPT_TIMEOUT
import libcurl.CURLOPT_URL
import libcurl.CURLOPT_WRITEDATA
import libcurl.CURLOPT_WRITEFUNCTION
import libcurl.curl_easy_cleanup
import libcurl.curl_easy_getinfo
import libcurl.curl_easy_init
import libcurl.curl_easy_perform
import libcurl.curl_easy_setopt
import libcurl.curl_easy_strerror
import libcurl.curl_mime_addpart
import libcurl.curl_mime_filedata
import libcurl.curl_mime_free
import libcurl.curl_mime_init
import libcurl.curl_mime_name
import libcurl.curl_slist
import libcurl.curl_slist_append
import libcurl.curl_slist_free_all
import platform.posix.stat

data class HttpResponse(val status: Int, val body: String)

sealed class HttpPostError {
  data class Network(val url: String, val message: String) : HttpPostError()

  data class ReadFailed(val path: String) : HttpPostError()
}

// Generic HTTP POST over libcurl (ADR 0006). Two shapes are needed by the
// Central Portal client: a multipart/form-data upload of a single file part
// (the bundle) and a bodyless POST (status polling). Both capture the full
// response body into memory and return it alongside the HTTP status for ANY
// completed exchange — including non-2xx, which the caller classifies. Only
// transport-level failures (connect/DNS/timeout/mid-stream interruption) map to
// Network.
//
// The response-capture pattern (PostResponseBuffer + write callback + StableRef) is
// re-implemented here rather than shared with Uploader.kt: Uploader's helpers
// are private and the #21 PUT path is held byte-for-byte unchanged.

@OptIn(ExperimentalForeignApi::class)
fun postMultipartFile(
  url: String,
  fieldName: String,
  filePath: String,
  headers: Map<String, String>? = null,
): Result<HttpResponse, HttpPostError> {
  // Pre-check readability so an unreadable bundle surfaces as a domain error
  // rather than an opaque curl perform failure.
  if (!fileReadable(filePath)) return Err(HttpPostError.ReadFailed(filePath))

  val curl =
    curl_easy_init()
      ?: return Err(HttpPostError.Network(redactUrlUserinfo(url), "failed to initialize libcurl"))
  try {
    val mime =
      curl_mime_init(curl)
        ?: return Err(
          HttpPostError.Network(redactUrlUserinfo(url), "failed to initialize libcurl mime")
        )
    try {
      val part =
        curl_mime_addpart(mime)
          ?: return Err(
            HttpPostError.Network(redactUrlUserinfo(url), "failed to add libcurl mime part")
          )
      curl_mime_name(part, fieldName)
      curl_mime_filedata(part, filePath)

      return performPost(curl, url, headers) { handle ->
        curl_easy_setopt(handle, CURLOPT_MIMEPOST, mime)
      }
    } finally {
      curl_mime_free(mime)
    }
  } finally {
    curl_easy_cleanup(curl)
  }
}

@OptIn(ExperimentalForeignApi::class)
fun postForBody(
  url: String,
  headers: Map<String, String>? = null,
): Result<HttpResponse, HttpPostError> {
  val curl =
    curl_easy_init()
      ?: return Err(HttpPostError.Network(redactUrlUserinfo(url), "failed to initialize libcurl"))
  try {
    return performPost(curl, url, headers) { handle ->
      curl_easy_setopt(handle, CURLOPT_POST, 1L)
      curl_easy_setopt(handle, CURLOPT_POSTFIELDSIZE, 0L)
    }
  } finally {
    curl_easy_cleanup(curl)
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun fileReadable(path: String): Boolean = memScoped {
  val st = alloc<stat>()
  stat(path, st.ptr) == 0
}

// Drives the perform on an already-initialised easy handle: builds the header
// slist (with an empty `Expect:` to suppress the 100-continue stall, mirroring
// Uploader.kt), wires the response-capture write callback, applies the
// POST-shape-specific options via `configure`, and returns HttpResponse for any
// completed exchange. Handle lifecycle (init/cleanup) and any mime stay with
// the caller so the mime can be freed after perform.
@OptIn(ExperimentalForeignApi::class)
private fun performPost(
  curl: COpaquePointer,
  url: String,
  headers: Map<String, String>?,
  configure: (handle: COpaquePointer) -> Unit,
): Result<HttpResponse, HttpPostError> {
  val responseSink = PostResponseBuffer()
  val writeState = StableRef.create(responseSink)

  var headerList: CPointer<curl_slist>? = curl_slist_append(null, "Expect:")
  if (headerList == null) {
    writeState.dispose()
    return Err(
      HttpPostError.Network(redactUrlUserinfo(url), "failed to allocate libcurl header list")
    )
  }
  if (headers != null) {
    for ((name, value) in headers) {
      val appended = curl_slist_append(headerList, "$name: $value")
      if (appended == null) {
        curl_slist_free_all(headerList)
        writeState.dispose()
        return Err(
          HttpPostError.Network(redactUrlUserinfo(url), "failed to allocate libcurl header list")
        )
      }
      headerList = appended
    }
  }

  try {
    curl_easy_setopt(curl, CURLOPT_URL, url)
    curl_easy_setopt(curl, CURLOPT_WRITEFUNCTION, staticCFunction(::curlPostWriteCallback))
    curl_easy_setopt(curl, CURLOPT_WRITEDATA, writeState.asCPointer())
    curl_easy_setopt(curl, CURLOPT_CONNECTTIMEOUT, 30L)
    curl_easy_setopt(curl, CURLOPT_TIMEOUT, 300L)
    curl_easy_setopt(curl, CURLOPT_HTTPHEADER, headerList)
    configure(curl)
    // Do not enable CURLOPT_FOLLOWLOCATION (research §G2): a redirected POST
    // would need the body re-sent, which these shapes are not set up to do.

    val res = curl_easy_perform(curl)
    if (res != CURLE_OK) {
      val msg = curl_easy_strerror(res)?.toKString() ?: "unknown error"
      return Err(HttpPostError.Network(redactUrlUserinfo(url), msg))
    }

    val code = memScoped {
      val httpCode = alloc<LongVar>()
      curl_easy_getinfo(curl, CURLINFO_RESPONSE_CODE, httpCode.ptr)
      httpCode.value.toInt()
    }
    return Ok(HttpResponse(code, responseSink.bytes().decodeToString()))
  } finally {
    // ANCHORED GOTCHA: free the slist BEFORE curl_easy_cleanup. kolt's
    // convention is slist-first across all libcurl option lists (mirrors
    // Uploader.kt / Downloader.kt); both orderings are documented-safe.
    curl_slist_free_all(headerList)
    writeState.dispose()
  }
}

private class PostResponseBuffer {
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
private fun curlPostWriteCallback(
  ptr: CPointer<ByteVar>?,
  size: ULong,
  nmemb: ULong,
  stream: COpaquePointer?,
): ULong {
  if (ptr == null || stream == null) return 0u
  val total = size * nmemb
  if (total == 0uL) return 0u
  val sink = stream.asStableRef<PostResponseBuffer>().get()
  val bytes = ByteArray(total.toInt())
  for (i in 0 until total.toInt()) {
    bytes[i] = ptr[i]
  }
  sink.append(bytes)
  return total
}
