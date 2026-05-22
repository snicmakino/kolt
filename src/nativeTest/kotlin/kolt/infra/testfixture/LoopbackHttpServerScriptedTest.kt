package kolt.infra.testfixture

import com.github.michaelbull.result.getOrElse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.INADDR_LOOPBACK
import platform.posix.SOCK_STREAM
import platform.posix.connect
import platform.posix.errno
import platform.posix.htonl
import platform.posix.htons
import platform.posix.recv
import platform.posix.send
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.strerror

// Fixture self-test for the scripted (Central) capabilities of
// LoopbackHttpServer. Driven with a RAW POSIX socket client (NOT libcurl, NOT
// PortalClient) on purpose: a real libcurl + pthread worker in the default
// `kolt test` suite leaks state and deadlocks later fork()ing tests (#444).
// The real-libcurl Central path is exercised separately under a WireIT gate.
@OptIn(ExperimentalForeignApi::class)
class LoopbackHttpServerScriptedTest {

  // The upload path is keyed without a query string, but PortalClient sends
  // `?publishingType=...`. The fixture must route on the bare path, capture
  // the Authorization header and the (multipart) body, and return the canned
  // deploymentId as the response body.
  @Test
  fun uploadRoutesQueryBearingPathAndCapturesAuthorizationAndBody() {
    val deploymentId = "11111111-2222-3333-4444-555555555555"
    val bundleBody = "PK\u0003\u0004fake-bundle-zip-bytes"
    val server =
      LoopbackHttpServer.startScripted(
          mapOf("/api/v1/publisher/upload" to listOf(LoopbackHttpServer.Response.ok(deploymentId)))
        )
        .getOrElse { fail("startScripted failed: $it") }

    server.use { srv ->
      val response =
        rawSocketPost(
          port = srv.port,
          path = "/api/v1/publisher/upload?publishingType=USER_MANAGED",
          authorization = "Bearer dXNlcjpwYXNz",
          body = bundleBody,
        )
      assertEquals(200, response.status, "upload must return 200")
      assertEquals(
        deploymentId,
        response.body,
        "upload must return the canned deploymentId as the body",
      )

      val log = srv.awaitAccessLog("/api/v1/publisher/upload")
      assertNotNull(log, "fixture must record the query-bearing upload under its bare path")
      assertEquals("POST", log.method, "fixture must record the POST method")
      assertEquals(
        "Bearer dXNlcjpwYXNz",
        log.authorization(),
        "fixture must capture the Bearer Authorization header",
      )
      assertNotNull(log.body, "fixture must retain the multipart upload body")
      assertEquals(
        bundleBody,
        log.body?.decodeToString(),
        "fixture must retain the exact bundle body",
      )
    }
  }

  // Status polling hits the same path repeatedly and must observe the scripted
  // sequence in order (VALIDATING then VALIDATED), with the terminal entry
  // repeating on any further poll. This is the capability the Central poll
  // loop depends on.
  @Test
  fun statusReturnsScriptedSequenceInOrderThenRepeatsTerminal() {
    val validating = """{"deploymentState":"VALIDATING"}"""
    val validated = """{"deploymentState":"VALIDATED"}"""
    val server =
      LoopbackHttpServer.startScripted(
          mapOf(
            "/api/v1/publisher/status" to
              listOf(
                LoopbackHttpServer.Response.ok(validating),
                LoopbackHttpServer.Response.ok(validated),
              )
          )
        )
        .getOrElse { fail("startScripted failed: $it") }

    server.use { srv ->
      val first = rawSocketPost(srv.port, "/api/v1/publisher/status?id=abc", "Bearer t", "")
      val second = rawSocketPost(srv.port, "/api/v1/publisher/status?id=abc", "Bearer t", "")

      assertEquals(validating, first.body, "first poll must observe VALIDATING")
      assertEquals(validated, second.body, "second poll must observe VALIDATED")

      val logs = srv.accessLogsFor("/api/v1/publisher/status")
      assertEquals(2, logs.size, "fixture must record both polls under the bare status path")
      assertTrue(logs.all { it.method == "POST" }, "status polls must be recorded as POST")
    }
  }
}

private class RawResponse(val status: Int, val body: String)

// Minimal blocking HTTP/1.1 POST client over a raw AF_INET socket. Sends a
// fixed-Content-Length request and returns the parsed status code plus the
// response body. No libcurl, no pthread — safe for the default suite (#444).
@OptIn(ExperimentalForeignApi::class)
private fun rawSocketPost(
  port: Int,
  path: String,
  authorization: String,
  body: String,
): RawResponse {
  val bodyBytes = body.encodeToByteArray()
  val request =
    "POST $path HTTP/1.1\r\n" +
      "Host: 127.0.0.1:$port\r\n" +
      "Authorization: $authorization\r\n" +
      "Content-Length: ${bodyBytes.size}\r\n" +
      "Connection: close\r\n" +
      "\r\n"
  val requestBytes = request.encodeToByteArray() + bodyBytes

  val fd = socket(AF_INET, SOCK_STREAM, 0)
  if (fd < 0) fail("client socket() failed, errno=$errno (${strerror(errno)?.toKString()})")
  try {
    memScoped {
      val addr = alloc<sockaddr_in>()
      addr.sin_family = AF_INET.convert()
      addr.sin_port = htons(port.toUShort())
      addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK.convert())
      if (connect(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) != 0) {
        fail("client connect() failed, errno=$errno (${strerror(errno)?.toKString()})")
      }
    }

    var offset = 0
    requestBytes.usePinned { pinned ->
      while (offset < requestBytes.size) {
        val n = send(fd, pinned.addressOf(offset), (requestBytes.size - offset).convert(), 0)
        if (n < 0L) {
          if (errno == EINTR) continue
          fail("client send() failed, errno=$errno")
        }
        offset += n.toInt()
      }
    }

    val raw = StringBuilder()
    val buf = ByteArray(4096)
    while (true) {
      val n = buf.usePinned { pinned -> recv(fd, pinned.addressOf(0), buf.size.convert(), 0) }
      if (n == 0L) break
      if (n < 0L) {
        if (errno == EINTR) continue
        fail("client recv() failed, errno=$errno")
      }
      raw.append(buf.decodeToString(0, n.toInt()))
    }
    val text = raw.toString()
    val statusLine = text.substringBefore("\r\n")
    val status =
      statusLine.split(" ").getOrNull(1)?.toIntOrNull()
        ?: fail("could not parse status from response: '$text'")
    val body = text.substringAfter("\r\n\r\n", "")
    return RawResponse(status = status, body = body)
  } finally {
    platform.posix.close(fd)
  }
}
