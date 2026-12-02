package kolt.infra

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import libcurl.CURLE_OK
import libcurl.CURLOPT_CAINFO
import libcurl.CURLOPT_SSL_OPTIONS
import libcurl.CURLSSLOPT_NATIVE_CA
import libcurl.curl_easy_cleanup
import libcurl.curl_easy_init
import libcurl.curl_easy_setopt

@OptIn(ExperimentalForeignApi::class)
internal fun createCurlHandle(): COpaquePointer? {
  val curl = curl_easy_init() ?: return null
  if (isWindowsHost) {
    // Portable MSYS2 libcurl may have a build-time CA bundle path that does not exist here.
    val nativeStore = curl_easy_setopt(curl, CURLOPT_SSL_OPTIONS, CURLSSLOPT_NATIVE_CA.toInt())
    val bundle = curl_easy_setopt(curl, CURLOPT_CAINFO, null as COpaquePointer?)
    if (nativeStore != CURLE_OK || bundle != CURLE_OK) {
      curl_easy_cleanup(curl)
      return null
    }
  }
  return curl
}
