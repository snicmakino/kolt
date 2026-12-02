package kolt.infra

import com.github.michaelbull.result.getError
import kolt.infra.testfixture.testTempRoot
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import platform.posix.getpid
import platform.posix.remove

class HttpPostTest {

  // Exercises the libcurl path + error mapping without a live server: a POST to
  // a port nothing listens on must surface connection failure as Network. This
  // also guards against the suite hanging — the call must return promptly via a
  // short CONNECTTIMEOUT.
  @Test
  fun postForBodyToClosedPortReturnsNetwork() {
    val url = "http://127.0.0.1:1/api/v1/publisher/status"
    val error = postForBody(url).getError()
    val network = assertIs<HttpPostError.Network>(error)
    assertTrue(network.url.startsWith("http://127.0.0.1:1"))
  }

  @Test
  fun postMultipartFileToClosedPortReturnsNetwork() {
    val path = "$testTempRoot/kolt_httppost_test_${getpid()}.bin"
    writeFileAsString(path, "bundle-bytes")
    try {
      val url = "http://127.0.0.1:1/api/v1/publisher/upload"
      val error = postMultipartFile(url, "bundle", path).getError()
      assertIs<HttpPostError.Network>(error)
    } finally {
      remove(path)
    }
  }

  // Unreadable file for multipart must surface as a domain error, not a crash.
  @Test
  fun postMultipartFileWithMissingFileReturnsError() {
    val url = "http://127.0.0.1:1/api/v1/publisher/upload"
    val error =
      postMultipartFile(url, "bundle", "/nonexistent/kolt_httppost_missing.bin").getError()
    assertIs<HttpPostError>(error)
  }
}
