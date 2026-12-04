package kolt.infra.testfixture

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.ECONNABORTED
import platform.posix.EINTR
import platform.posix.INADDR_LOOPBACK
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.errno
import platform.posix.fputs
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.pthread_create
import platform.posix.pthread_join
import platform.posix.pthread_t
import platform.posix.usleep
import platform.posix.pthread_tVar
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.stderr
import platform.posix.strerror

// Loopback HTTP/1.1 stub server for downloader-layer tests. Mirrors
// UnixEchoServer's pthread + StableRef + AtomicInt shutdown pattern but
// binds AF_INET on 127.0.0.1:0 (kernel-assigned port) and speaks just
// enough HTTP to drive a single libcurl GET: read request bytes until
// the CRLFCRLF terminator, write a canned response, then exit.
//
// `start()` is single-shot: the instance accepts exactly one connection
// and then stops; tests that need a redirect chain spin up two instances
// and chain them via Response.Redirect.
//
// `startRouted()` dispatches each connection by request path to a per-path
// Response (so publish tests can simulate 200/401/403/409/500 per file) and
// reads any request body via Content-Length so the body can be asserted
// afterward.
//
// `startScripted()` generalizes routed mode: each path maps to an ordered
// list of Responses served one-per-request, with the last entry repeating
// once the list is exhausted. This lets a single path return a state
// sequence (e.g. Central status polling: VALIDATING then VALIDATED). Route
// matching strips the query string so a query-bearing request matches a
// bare-path key.
@OptIn(ExperimentalForeignApi::class)
class LoopbackHttpServer
private constructor(
  val port: Int,
  private val listenFd: Int,
  private val workerThread: pthread_t,
  private val workerRef: StableRef<WorkerState>,
  private val state: WorkerState,
) : AutoCloseable {
  private var closed = false

  override fun close() {
    if (closed) return
    closed = true
    state.shutdown.value = 1
    // Force any thread parked in accept() to return so the worker can
    // observe `shutdown` and exit; close() alone does not reliably
    // unblock accept() on Linux. A connect() to our own port wakes it.
    selfConnectToWakeAccept(port)
    pthread_join(workerThread, null)
    workerRef.dispose()
    platform.posix.close(listenFd)
  }

  // Returns the captured headers from the single served request, blocking
  // until the worker thread has finished writing the access log. The
  // pthread_join in close() guarantees memory visibility for tests that
  // only inspect after `use {}` exits, but tests typically read the log
  // while still inside use {} — busy-wait on the completion flag here.
  fun awaitAccessLog(timeoutMillis: Long = 5_000): AccessLog {
    val deadline = currentMonoMillis() + timeoutMillis
    while (state.completed.value == 0) {
      if (currentMonoMillis() > deadline) {
        return AccessLog(rawHeaderBlock = "<timeout waiting for request>", headers = emptyMap())
      }
      sleepMillis(5)
    }
    return state.accessLog.value
      ?: AccessLog(rawHeaderBlock = "<no request received>", headers = emptyMap())
  }

  // Routed-mode accessor: blocks until a request for `path` has been served,
  // returning that request's access log. Lets publish tests assert per-file
  // method/body/Authorization independently of serving order. `path` is the
  // route key (no query string); the recorded request path may carry a query,
  // so match on the part before '?' so callers key by the base path.
  fun awaitAccessLog(path: String, timeoutMillis: Long = 5_000): AccessLog? {
    val deadline = currentMonoMillis() + timeoutMillis
    while (true) {
      val match = state.accessLogs.value.firstOrNull { stripQuery(it.path) == path }
      if (match != null) return match
      if (state.completed.value != 0) {
        return state.accessLogs.value.firstOrNull { stripQuery(it.path) == path }
      }
      if (currentMonoMillis() > deadline) return null
      sleepMillis(5)
    }
  }

  // All requests served for `path` (query stripped), in serving order. Status
  // polling hits the same path repeatedly, so callers assert the ordered
  // sequence of captured requests rather than a single one.
  fun accessLogsFor(path: String): List<AccessLog> =
    state.accessLogs.value.filter { stripQuery(it.path) == path }

  // What the server should write back to the client. The test pins the
  // exact shape (200 with a small body or 302 with a Location to another
  // host:port). Each Response renders to a single ByteArray that the
  // worker writes verbatim — keeps the wire format inspectable.
  sealed class Response {
    abstract fun render(): ByteArray

    data class Ok(val body: String) : Response() {
      override fun render(): ByteArray {
        val bodyBytes = body.encodeToByteArray()
        val head =
          "HTTP/1.1 200 OK\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        return head.encodeToByteArray() + bodyBytes
      }
    }

    data class Redirect(val location: String) : Response() {
      override fun render(): ByteArray {
        val head =
          "HTTP/1.1 302 Found\r\n" +
            "Location: $location\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        return head.encodeToByteArray()
      }
    }

    // Arbitrary-status response, used by RepositoryAuthFailureTest to drive
    // 401 / 403 / 404 paths through `downloadFromRepositories`. The `reason`
    // is the HTTP/1.1 reason phrase ("Unauthorized" / "Forbidden" / etc.);
    // it's wire-only — libcurl doesn't surface it back to callers, but it
    // keeps the response line spec-conformant.
    data class WithStatus(val code: Int, val reason: String, val body: String) : Response() {
      override fun render(): ByteArray {
        val bodyBytes = body.encodeToByteArray()
        val head =
          "HTTP/1.1 $code $reason\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        return head.encodeToByteArray() + bodyBytes
      }
    }

    // Promises `declaredLength` bytes but sends only `body`; served with
    // startStalled, the connection then stays open so the client sees a
    // transfer that has stopped moving.
    data class Stalled(val body: String, val declaredLength: Int) : Response() {
      override fun render(): ByteArray {
        val head =
          "HTTP/1.1 200 OK\r\n" +
            "Content-Length: $declaredLength\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        return head.encodeToByteArray() + body.encodeToByteArray()
      }
    }

    companion object {
      fun ok(body: String): Response = Ok(body)

      fun redirect(location: String): Response = Redirect(location)

      fun withStatus(code: Int, reason: String, body: String): Response =
        WithStatus(code, reason, body)
    }
  }

  // Captured request preview. `rawHeaderBlock` is the verbatim request
  // line plus headers as the wire delivered them, which lets tests
  // assert on header presence/absence with simple `contains` checks.
  // `headers` is a name -> value map (case-insensitive lookup helpers
  // below) for tests that want the exact value of a single header.
  data class AccessLog(
    val rawHeaderBlock: String,
    val headers: Map<String, String>,
    val method: String = "",
    val path: String = "",
    val body: ByteArray? = null,
  ) {
    fun authorization(): String? =
      headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.value
  }

  data class StartError(val step: String, val errno: Int, val message: String)

  companion object {
    private const val BACKLOG = 1

    fun start(response: Response): Result<LoopbackHttpServer, StartError> =
      spawn(response = response.render(), routes = emptyMap())

    // Serves one response and keeps the connection open for up to
    // `holdOpenMillis` afterwards (or until close()), for stall tests.
    fun startStalled(
      response: Response.Stalled,
      holdOpenMillis: Long,
    ): Result<LoopbackHttpServer, StartError> =
      spawn(response = response.render(), routes = emptyMap(), holdOpenMillis = holdOpenMillis)

    // Routed multi-connection mode for publish PUT tests: each entry maps a
    // request path to the response the server returns for that path,
    // letting one server simulate per-file outcomes (200/401/403/409/500).
    // One connection is served per route. Path matching strips the query
    // string, so a query-bearing request matches a bare-path route key.
    fun startRouted(routes: Map<String, Response>): Result<LoopbackHttpServer, StartError> =
      startScripted(routes.mapValues { listOf(it.value) })

    // Scripted multi-connection mode for Central status polling: each entry
    // maps a request path to an ordered list of responses, served one per
    // request to that path. When the sequence is exhausted the last entry
    // repeats, so a poller can keep hitting the same path past the terminal
    // response. The server accepts a connection for each scripted response
    // across all paths. As with startRouted, route matching strips the query
    // string (PortalClient appends `?publishingType=` / `?id=`).
    fun startScripted(routes: Map<String, List<Response>>): Result<LoopbackHttpServer, StartError> =
      spawn(response = null, routes = routes.mapValues { entry -> entry.value.map { it.render() } })

    private fun spawn(
      response: ByteArray?,
      routes: Map<String, List<ByteArray>>,
      holdOpenMillis: Long = 0,
    ): Result<LoopbackHttpServer, StartError> {
      val fd = socket(AF_INET, SOCK_STREAM, 0)
      if (fd < 0) {
        val e = errno
        return Err(StartError("socket", e, strerrorMessage(e)))
      }

      // SO_REUSEADDR lets the kernel rebind ports left in TIME_WAIT from
      // previous test runs without a 30-60s delay; the port itself is
      // ephemeral so collisions are unlikely, but the option is cheap.
      memScoped {
        val one = alloc<IntVar>().apply { value = 1 }
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, one.ptr, sizeOf<IntVar>().convert())
      }

      val boundPort = bindEphemeralAndListen(fd)
      if (boundPort is BindResult.Failed) {
        platform.posix.close(fd)
        return Err(boundPort.error)
      }
      val port = (boundPort as BindResult.Bound).port

      val workerState =
        WorkerState(
          listenFd = fd,
          response = response,
          routes = routes,
          shutdown = AtomicInt(0),
          completed = AtomicInt(0),
          accessLog = AtomicReference<AccessLog?>(null),
          accessLogs = AtomicReference<List<AccessLog>>(emptyList()),
          served = AtomicReference<Map<String, Int>>(emptyMap()),
          holdOpenMillis = holdOpenMillis,
        )
      val ref = StableRef.create(workerState)

      // pthread_t is `unsigned long` on glibc but an opaque pointer on
      // Darwin; carry the handle as the posix typealias so this compiles on
      // every native target. The handle value survives memScoped teardown
      // (threadVar is only the out-param storage), so it is read out here.
      var createdThread: pthread_t? = null
      var createRc = 0
      memScoped {
        val threadVar = alloc<pthread_tVar>()
        createRc =
          pthread_create(
            threadVar.ptr,
            null,
            staticCFunction(::loopbackWorkerMain),
            ref.asCPointer(),
          )
        if (createRc == 0) {
          createdThread = threadVar.value
        }
      }
      val thread = createdThread
      if (createRc != 0 || thread == null) {
        ref.dispose()
        platform.posix.close(fd)
        return Err(
          StartError(
            step = "pthread_create",
            errno = createRc,
            message = "pthread_create failed with rc=$createRc",
          )
        )
      }

      return Ok(
        LoopbackHttpServer(
          port = port,
          listenFd = fd,
          workerThread = thread,
          workerRef = ref,
          state = workerState,
        )
      )
    }

    private sealed class BindResult {
      data class Bound(val port: Int) : BindResult()

      data class Failed(val error: StartError) : BindResult()
    }

    private fun bindEphemeralAndListen(fd: Int): BindResult = memScoped {
      val addr = alloc<sockaddr_in>()
      memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
      addr.sin_family = AF_INET.convert()
      addr.sin_port = byteSwap16(0u)
      addr.sin_addr.s_addr = byteSwap32(INADDR_LOOPBACK)

      if (bind(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) != 0) {
        val e = errno
        return@memScoped BindResult.Failed(StartError("bind", e, strerrorMessage(e)))
      }
      if (listen(fd, BACKLOG) != 0) {
        val e = errno
        return@memScoped BindResult.Failed(StartError("listen", e, strerrorMessage(e)))
      }

      val boundAddr = alloc<sockaddr_in>()
      val boundLen = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
      if (getsockname(fd, boundAddr.ptr.reinterpret<sockaddr>(), boundLen.ptr) != 0) {
        val e = errno
        return@memScoped BindResult.Failed(StartError("getsockname", e, strerrorMessage(e)))
      }
      val port = byteSwap16(boundAddr.sin_port).toInt() and 0xFFFF
      BindResult.Bound(port)
    }

    private fun selfConnectToWakeAccept(port: Int) {
      val fd = socket(AF_INET, SOCK_STREAM, 0)
      if (fd < 0) return
      memScoped {
        val addr = alloc<sockaddr_in>()
        memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
        addr.sin_family = AF_INET.convert()
        addr.sin_port = byteSwap16(port.toUShort())
        addr.sin_addr.s_addr = byteSwap32(INADDR_LOOPBACK)
        platform.posix.connect(
          fd,
          addr.ptr.reinterpret<sockaddr>(),
          sizeOf<sockaddr_in>().convert(),
        )
      }
      platform.posix.close(fd)
    }

    private fun strerrorMessage(e: Int): String = strerror(e)?.toKString() ?: "errno=$e"
  }
}

internal class WorkerState(
  val listenFd: Int,
  // Single-shot mode: `response` is non-null and served for the one
  // connection. Scripted mode: `response` is null and `routes` maps a request
  // path (query stripped) to an ordered list of rendered responses; the worker
  // serves one connection per scripted response across all paths, returning the
  // next response in a path's list each time that path is hit (last entry
  // repeats once the list is exhausted).
  val response: ByteArray?,
  val routes: Map<String, List<ByteArray>>,
  val shutdown: AtomicInt,
  val completed: AtomicInt,
  val accessLog: AtomicReference<LoopbackHttpServer.AccessLog?>,
  val accessLogs: AtomicReference<List<LoopbackHttpServer.AccessLog>>,
  // Per-path count of responses already served, advancing the scripted
  // sequence. Mutated only by the single worker thread, so no CAS needed.
  val served: AtomicReference<Map<String, Int>>,
  val holdOpenMillis: Long = 0,
)

@OptIn(ExperimentalForeignApi::class)
private fun loopbackWorkerMain(arg: COpaquePointer?): COpaquePointer? {
  if (arg == null) return null
  val state = arg.asStableRef<WorkerState>().get()
  try {
    runAcceptOnce(state)
  } finally {
    state.completed.value = 1
  }
  return null
}

@OptIn(ExperimentalForeignApi::class)
private fun runAcceptOnce(state: WorkerState) {
  // Single-shot mode serves one connection; scripted mode serves one
  // connection per scripted response across all paths.
  val maxConnections = if (state.response != null) 1 else state.routes.values.sumOf { it.size }
  var served = 0
  while (served < maxConnections) {
    if (state.shutdown.value != 0) return
    val clientFd = accept(state.listenFd, null, null)
    if (clientFd < 0) {
      val e = errno
      if (e == EINTR || e == ECONNABORTED) continue
      if (state.shutdown.value != 0) return
      logStderr("LoopbackHttpServer: accept failed, errno=$e")
      return
    }
    if (state.shutdown.value != 0) {
      platform.posix.close(clientFd)
      return
    }
    serveOne(clientFd, state)
    platform.posix.close(clientFd)
    served += 1
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun serveOne(clientFd: Int, state: WorkerState) {
  val request = readRequest(clientFd) ?: return
  val headers = parseHeaders(request.headBlock)
  val log =
    LoopbackHttpServer.AccessLog(
      rawHeaderBlock = request.headBlock,
      headers = headers,
      method = request.method,
      path = request.path,
      body = request.body,
    )
  state.accessLog.value = log
  state.accessLogs.value = state.accessLogs.value + log

  // Single-shot mode replies with its one canned response. Scripted mode
  // selects by path (query stripped) and advances the per-path sequence,
  // repeating the last entry once exhausted; an unrouted path gets a 404 so
  // the test fails loudly rather than hanging on a never-served path.
  val responseBytes = state.response ?: selectScriptedResponse(state, stripQuery(request.path))
  writeAll(clientFd, responseBytes)
  var held = 0L
  while (held < state.holdOpenMillis && state.shutdown.value == 0) {
    usleep(50_000u)
    held += 50
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun selectScriptedResponse(state: WorkerState, path: String): ByteArray {
  val sequence = state.routes[path] ?: return notFoundResponseBytes(path)
  if (sequence.isEmpty()) return notFoundResponseBytes(path)
  val alreadyServed = state.served.value[path] ?: 0
  val index = minOf(alreadyServed, sequence.size - 1)
  state.served.value = state.served.value + (path to alreadyServed + 1)
  return sequence[index]
}

@OptIn(ExperimentalForeignApi::class)
private fun notFoundResponseBytes(path: String): ByteArray =
  LoopbackHttpServer.Response.withStatus(404, "Not Found", "no route for $path").render()

// Parsed request: the head block (request line + headers), the method and
// path extracted from the request line, and the body bytes (read via
// Content-Length, null when there is no body).
private class ParsedRequest(
  val headBlock: String,
  val method: String,
  val path: String,
  val body: ByteArray?,
)

// Reads the HTTP request head (up to the CRLFCRLF terminator) and, when the
// head declares a Content-Length, the body that follows. Returns null if
// the client closed early / a recv error occurred. Any bytes that arrived in
// the same recv() as the head terminator are retained as the start of the
// body so a small PUT often completes in a single read.
@OptIn(ExperimentalForeignApi::class)
private fun readRequest(fd: Int): ParsedRequest? {
  val collected = mutableListOf<ByteArray>()
  val buf = ByteArray(4096)
  var totalLen = 0
  var terminator = -1
  var assembled = ByteArray(0)
  while (totalLen < MAX_REQUEST_HEAD_BYTES) {
    val n = buf.usePinned { pinned -> recv(fd, pinned.addressOf(0), buf.size.convert(), 0) }
    if (n == 0L) break
    if (n < 0L) {
      val e = errno
      if (e == EINTR) continue
      logStderr("LoopbackHttpServer: recv failed, errno=$e")
      return null
    }
    val chunk = buf.copyOf(n.toInt())
    collected.add(chunk)
    totalLen += chunk.size
    // CRLFCRLF can straddle chunk boundaries, so concatenate before scanning.
    assembled = concatAll(collected)
    terminator = indexOfCRLFCRLF(assembled)
    if (terminator >= 0) break
  }
  if (terminator < 0) return null

  val headBlock = assembled.decodeToString(0, terminator)
  val (method, path) = parseRequestLine(headBlock)
  val headers = parseHeaders(headBlock)
  val contentLength =
    headers.entries
      .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
      ?.value
      ?.trim()
      ?.toIntOrNull() ?: 0

  if (contentLength <= 0) {
    return ParsedRequest(headBlock = headBlock, method = method, path = path, body = null)
  }

  val bodyStart = terminator + CRLFCRLF_LEN
  val body =
    readBody(fd, assembled.copyOfRange(bodyStart, assembled.size), contentLength) ?: return null
  return ParsedRequest(headBlock = headBlock, method = method, path = path, body = body)
}

// Drains the request body to exactly `contentLength` bytes, seeding with the
// `prefix` already received alongside the head.
@OptIn(ExperimentalForeignApi::class)
private fun readBody(fd: Int, prefix: ByteArray, contentLength: Int): ByteArray? {
  val out = ByteArray(contentLength)
  var have = minOf(prefix.size, contentLength)
  prefix.copyInto(out, 0, 0, have)
  val buf = ByteArray(4096)
  while (have < contentLength) {
    val want = minOf(buf.size, contentLength - have)
    val n = buf.usePinned { pinned -> recv(fd, pinned.addressOf(0), want.convert(), 0) }
    if (n == 0L) break
    if (n < 0L) {
      val e = errno
      if (e == EINTR) continue
      logStderr("LoopbackHttpServer: recv body failed, errno=$e")
      return null
    }
    buf.copyInto(out, have, 0, n.toInt())
    have += n.toInt()
  }
  return if (have == contentLength) out else out.copyOf(have)
}

private const val CRLFCRLF_LEN = 4

private fun parseRequestLine(headBlock: String): Pair<String, String> {
  val requestLine = headBlock.substringBefore("\r\n")
  val parts = requestLine.split(" ")
  val method = parts.getOrNull(0) ?: ""
  val path = parts.getOrNull(1) ?: ""
  return method to path
}

// Route keys are bare paths; the wire path may carry a query string
// (PortalClient sends `?publishingType=` / `?id=`). Match on the part before
// the first '?'.
private fun stripQuery(path: String): String = path.substringBefore("?")

private const val MAX_REQUEST_HEAD_BYTES = 64 * 1024

private fun concatAll(parts: List<ByteArray>): ByteArray {
  val total = parts.sumOf { it.size }
  val out = ByteArray(total)
  var pos = 0
  for (p in parts) {
    p.copyInto(out, pos)
    pos += p.size
  }
  return out
}

private fun indexOfCRLFCRLF(data: ByteArray): Int {
  val needle = byteArrayOf(0x0D, 0x0A, 0x0D, 0x0A)
  outer@ for (i in 0..data.size - needle.size) {
    for (j in needle.indices) {
      if (data[i + j] != needle[j]) continue@outer
    }
    return i
  }
  return -1
}

private fun parseHeaders(headBlock: String): Map<String, String> {
  val out = mutableMapOf<String, String>()
  val lines = headBlock.split("\r\n")
  // Skip request line (index 0); remaining are "Name: Value" pairs.
  for (i in 1 until lines.size) {
    val line = lines[i]
    if (line.isEmpty()) continue
    val colon = line.indexOf(':')
    if (colon < 0) continue
    val name = line.substring(0, colon).trim()
    val value = line.substring(colon + 1).trim()
    out[name] = value
  }
  return out
}

@OptIn(ExperimentalForeignApi::class)
private fun writeAll(fd: Int, data: ByteArray) {
  var offset = 0
  data.usePinned { pinned ->
    while (offset < data.size) {
      val n = send(fd, pinned.addressOf(offset), (data.size - offset).convert(), 0)
      if (n < 0L) {
        val e = errno
        if (e == EINTR) continue
        logStderr("LoopbackHttpServer: send failed at $offset/${data.size}, errno=$e")
        return
      }
      if (n == 0L) {
        logStderr("LoopbackHttpServer: send returned 0 at $offset/${data.size}")
        return
      }
      offset += n.toInt()
    }
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun logStderr(message: String) {
  fputs("$message\n", stderr)
}

@OptIn(ExperimentalForeignApi::class)
private fun currentMonoMillis(): Long {
  memScoped {
    val ts = alloc<platform.posix.timespec>()
    platform.posix.clock_gettime(platform.posix.CLOCK_MONOTONIC.convert(), ts.ptr)
    return ts.tv_sec * 1000L + ts.tv_nsec / 1_000_000L
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun sleepMillis(ms: Long) {
  memScoped {
    val ts = alloc<platform.posix.timespec>()
    ts.tv_sec = ms / 1000L
    ts.tv_nsec = (ms % 1000L) * 1_000_000L
    platform.posix.nanosleep(ts.ptr, null)
  }
}
