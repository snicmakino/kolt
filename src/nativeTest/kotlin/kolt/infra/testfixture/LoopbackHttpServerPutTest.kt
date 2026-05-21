package kolt.infra.testfixture

import com.github.michaelbull.result.getOrElse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

// Fixture self-test for the PUT capability of LoopbackHttpServer. Drives the
// server with a RAW POSIX socket client (NOT libcurl) on purpose: a real
// libcurl + pthread worker in the default `kolt test` suite leaks state and
// deadlocks later fork()ing tests (#444). The real-libcurl PUT path is
// exercised separately under a WireIT gate.
@OptIn(ExperimentalForeignApi::class)
class LoopbackHttpServerPutTest {

  // A PUT must: have its body read via Content-Length and retained, its
  // Authorization header captured, and respond with the status configured
  // for that exact path. Asserting all three in one round-trip locks the
  // fixture contract that the publish integration tests depend on.
  @Test
  fun putRecordsBodyAndAuthorizationAndReturnsConfiguredStatus() {
    val body = "jar-bytes-1234"
    val server =
      LoopbackHttpServer.startRouted(
          mapOf(
            "/repo/pkg/1.0/pkg-1.0.jar" to
              LoopbackHttpServer.Response.withStatus(409, "Conflict", "")
          )
        )
        .getOrElse { fail("LoopbackHttpServer.startRouted failed: $it") }

    server.use { srv ->
      val status =
        rawSocketPut(
          port = srv.port,
          path = "/repo/pkg/1.0/pkg-1.0.jar",
          authorization = "Bearer put-tok",
          body = body,
        )
      assertEquals(409, status, "server must return the status configured for the path")

      val log = srv.awaitAccessLog()
      assertEquals("PUT", log.method, "fixture must record the request method")
      assertEquals(
        "Bearer put-tok",
        log.authorization(),
        "fixture must capture Authorization on PUT",
      )
      assertNotNull(log.body, "fixture must retain the PUT body")
      assertEquals(body, log.body?.decodeToString(), "fixture must retain the exact uploaded bytes")
    }
  }
}

// Minimal blocking HTTP/1.1 PUT client over a raw AF_INET socket. Sends a
// fixed-Content-Length request and returns the numeric status code parsed
// from the response status line. No libcurl, no pthread — keeps this test
// safe for the default suite (#444).
@OptIn(ExperimentalForeignApi::class)
private fun rawSocketPut(port: Int, path: String, authorization: String, body: String): Int {
  val bodyBytes = body.encodeToByteArray()
  val request =
    "PUT $path HTTP/1.1\r\n" +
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

    val responseHead = StringBuilder()
    val buf = ByteArray(4096)
    while (true) {
      val n = buf.usePinned { pinned -> recv(fd, pinned.addressOf(0), buf.size.convert(), 0) }
      if (n == 0L) break
      if (n < 0L) {
        if (errno == EINTR) continue
        fail("client recv() failed, errno=$errno")
      }
      responseHead.append(buf.decodeToString(0, n.toInt()))
      if (responseHead.contains("\r\n")) break
    }
    val statusLine = responseHead.toString().substringBefore("\r\n")
    // "HTTP/1.1 409 Conflict" -> 409
    return statusLine.split(" ").getOrNull(1)?.toIntOrNull()
      ?: fail("could not parse status from response head: '$responseHead'")
  } finally {
    platform.posix.close(fd)
  }
}
