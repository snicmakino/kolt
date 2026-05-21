package kolt.infra

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.testfixture.LoopbackHttpServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.remove

// Real libcurl (`::uploadFile`) + LoopbackHttpServer (a pthread worker). That
// state leaks forward and deadlocks a later fork()ing test in the single shared
// test kexe (#444 / #443, a measured ~2h hang). It is therefore env-gated
// (KOLT_PUBLISH_WIRE_IT=1) so the default `kolt test` skips it, and CI runs it
// by selecting ONLY this class via --ktest_filter so it executes in its own
// process with no forking test present. Do not add a forking test to this class
// or to that filter selection.
@OptIn(ExperimentalForeignApi::class)
class UploaderWireIT {

  private var skipNoticePrinted = false

  private fun enabled(): Boolean {
    val on = getenv("KOLT_PUBLISH_WIRE_IT")?.toKString() == "1"
    if (!on && !skipNoticePrinted) {
      skipNoticePrinted = true
      eprintln(
        "UploaderWireIT: skipped (set KOLT_PUBLISH_WIRE_IT=1 to enable; " +
          "run it isolated via --ktest_filter, never alongside a forking test)"
      )
    }
    return on
  }

  private fun srcPath(): String = "/tmp/kolt_uploader_wire_it_${getpid()}.bin"

  private fun writeSource(content: String): String {
    val path = srcPath()
    remove(path)
    writeFileAsString(path, content).getOrElse { fail("failed to write upload source: $it") }
    return path
  }

  // 2xx success: the file body must arrive at the server verbatim and the
  // exact Authorization header kolt was handed must reach the wire. A fake
  // can verify the return value; only a real PUT proves the body and header
  // travel the socket.
  @Test
  fun realLibcurlPutSucceedsAndSendsBodyAndAuthHeader() {
    if (!enabled()) return
    val body = "the quick brown fox\n"
    val path = writeSource(body)
    try {
      LoopbackHttpServer.startRouted(
          mapOf("/repo/artifact.jar" to LoopbackHttpServer.Response.ok(""))
        )
        .getOrElse { fail("LoopbackHttpServer.startRouted failed: $it") }
        .use { server ->
          val result =
            uploadFile(
              url = "http://127.0.0.1:${server.port}/repo/artifact.jar",
              filePath = path,
              headers = mapOf("Authorization" to "Bearer secret-token-xyz"),
            )
          if (result.isErr) fail("expected Ok on a 2xx PUT, got ${result.getError()}")

          val log = server.awaitAccessLog("/repo/artifact.jar")
          assertNotNull(log, "server must have served the PUT")
          assertEquals("PUT", log.method, "uploadFile must use HTTP PUT")
          assertEquals(
            "Bearer secret-token-xyz",
            log.authorization(),
            "the exact Authorization header must reach the wire",
          )
          assertEquals(
            body,
            log.body?.decodeToString(),
            "the file contents must arrive at the server verbatim",
          )
        }
    } finally {
      remove(path)
    }
  }

  // Non-2xx: a 409 must surface as HttpStatus carrying the status code AND the
  // server-provided response body captured into memory (Req 6.5). Without the
  // memory write-callback the body would be lost.
  @Test
  fun realLibcurlPutNon2xxReturnsHttpStatusWithBody() {
    if (!enabled()) return
    val path = writeSource("payload")
    try {
      val serverBody = "version already exists"
      LoopbackHttpServer.startRouted(
          mapOf(
            "/repo/conflict.jar" to
              LoopbackHttpServer.Response.withStatus(409, "Conflict", serverBody)
          )
        )
        .getOrElse { fail("LoopbackHttpServer.startRouted failed: $it") }
        .use { server ->
          val url = "http://127.0.0.1:${server.port}/repo/conflict.jar"
          val error =
            uploadFile(url = url, filePath = path, headers = null).getError()
              ?: fail("expected Err on a 409 PUT")
          val httpStatus =
            error as? UploadError.HttpStatus ?: fail("expected UploadError.HttpStatus, got $error")
          assertEquals(409, httpStatus.statusCode, "the HTTP status code must be reported")
          assertEquals(
            serverBody,
            httpStatus.responseBody,
            "the server response body must be captured into memory",
          )
        }
    } finally {
      remove(path)
    }
  }

  // Network failure: PUT to a port nobody is listening on must surface as
  // Network, not HttpStatus (Req 6.7 connection refusal).
  @Test
  fun realLibcurlPutToClosedPortReturnsNetwork() {
    if (!enabled()) return
    val path = writeSource("payload")
    try {
      // Port 1 is privileged and unbound in CI/dev; connect is refused fast.
      val url = "http://127.0.0.1:1/repo/artifact.jar"
      val error =
        uploadFile(url = url, filePath = path, headers = null).getError()
          ?: fail("expected Err on a PUT to a closed port")
      assertTrue(
        error is UploadError.Network,
        "a refused connection must surface as UploadError.Network, got $error",
      )
    } finally {
      remove(path)
    }
  }
}
