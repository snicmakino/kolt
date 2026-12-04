package kolt.build.daemon

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.build.CompileError
import kolt.build.CompileOutcome
import kolt.build.CompileRequest
import kolt.build.CompilerBackend
import kolt.daemon.wire.FrameCodec
import kolt.daemon.wire.FrameError
import kolt.daemon.wire.Message
import kolt.infra.ProcessError
import kolt.infra.eprintln
import kolt.infra.net.UnixSocket
import kolt.infra.net.UnixSocketError
import kolt.infra.net.isRetryableUnixSocketError
import kolt.infra.output.ColorPolicy
import kolt.infra.output.Stream
import kolt.infra.pathListSeparator
import kolt.infra.spawnDetached
import kotlin.time.Clock
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.CLOCK_MONOTONIC
import platform.posix.clock_gettime
import platform.posix.getenv
import platform.posix.timespec
import platform.posix.usleep

// ADR 0016, #14. Not load-bearing for correctness — all failures are fallback-eligible
// except CompilationFailed. Retry policy: exponential backoff (10..200ms) within 10s budget.
// Budget covers cold-spawn only (warm reconnect short-circuits before the retry loop), so
// dev-loop responsiveness on warm caches is unaffected; cold-cache CI needs the headroom.
class DaemonCompilerBackend
internal constructor(
  private val javaBin: String,
  private val daemonLaunchArgs: List<String>,
  private val compilerJars: List<String>,
  private val btaImplJars: List<String>,
  private val socketPath: String,
  private val logPath: String? = null,
  private val pluginJars: Map<String, List<String>> = emptyMap(),
  private val kotlinLanguageVersion: String? = null,
  private val kotlinCompilerVersion: String? = null,
  private val jvmTarget: String? = null,
  private val connector: DaemonConnector = defaultDaemonConnector,
  private val spawner: DaemonSpawner = defaultDaemonSpawner,
  private val clockMs: () -> Long = ::monotonicMs,
  private val sleeper: (Int) -> Unit = defaultSleeper,
  private val onSpawn: () -> Unit = {},
  private val warnSink: (String) -> Unit = ::eprintln,
  // Seam: tests drive both color branches without mutating the global
  // ColorPolicy. Production callers leave the default and the CLI's
  // startup `ColorPolicy.install` governs behavior.
  private val colorPolicy: () -> ColorPolicy = ColorPolicy::current,
  private val trace: ((String) -> Unit)? = null,
) : CompilerBackend {

  constructor(
    javaBin: String,
    daemonLaunchArgs: List<String>,
    compilerJars: List<String>,
    btaImplJars: List<String>,
    socketPath: String,
    logPath: String? = null,
    pluginJars: Map<String, List<String>> = emptyMap(),
    kotlinLanguageVersion: String? = null,
    kotlinCompilerVersion: String? = null,
    jvmTarget: String? = null,
    onSpawn: () -> Unit = {},
  ) : this(
    javaBin = javaBin,
    daemonLaunchArgs = daemonLaunchArgs,
    compilerJars = compilerJars,
    btaImplJars = btaImplJars,
    socketPath = socketPath,
    logPath = logPath,
    pluginJars = pluginJars,
    kotlinLanguageVersion = kotlinLanguageVersion,
    kotlinCompilerVersion = kotlinCompilerVersion,
    jvmTarget = jvmTarget,
    connector = defaultDaemonConnector,
    spawner = defaultDaemonSpawner,
    onSpawn = onSpawn,
    trace =
      if (jvmDaemonTraceEnabled()) {
        { event -> eprintln("jvm-daemon ipc client ${Clock.System.now()} $event") }
      } else null,
  )

  override fun compile(request: CompileRequest): Result<CompileOutcome, CompileError> {
    val scope = request.compileScope
    trace?.invoke("scope=$scope connect start")
    val connection =
      connectOrSpawn().getOrElse {
        trace?.invoke("scope=$scope connect end status=error")
        return Err(it)
      }
    trace?.invoke("scope=$scope connect end status=ok")
    try {
      val wire = request.toWireMessage()
      trace?.invoke("scope=$scope send start")
      val sendErr = connection.sendRequest(wire).getError()
      trace?.invoke("scope=$scope send end status=${if (sendErr == null) "ok" else "error"}")
      if (sendErr != null) return Err(mapFrameErrorToSendError(sendErr))
      trace?.invoke("scope=$scope receive start")
      val reply = connection.receiveReply()
      val replyErr = reply.getError()
      trace?.invoke("scope=$scope receive end status=${if (replyErr == null) "ok" else "error"}")
      val mapped: Result<CompileOutcome, CompileError> =
        if (replyErr != null) Err(mapFrameErrorToReceiveError(replyErr))
        else mapReplyToOutcome(reply.get()!!)

      // Wire-mismatch auto-recycle (ADR 0016 §5): nudge the stale daemon to release
      // its socket so the next invocation lands on a fresh one. Best-effort — a send
      // failure is logged but does not change the returned error.
      val errored = mapped.getError()
      if (errored is CompileError.BackendUnavailable.WireMismatch) {
        connection.sendRequest(Message.Shutdown).getError()?.let { shutdownErr ->
          warnSink("warning: failed to send Shutdown to stale daemon: $shutdownErr")
        }
      }
      return mapped
    } finally {
      trace?.invoke("scope=$scope close start")
      connection.close()
      trace?.invoke("scope=$scope close end")
    }
  }

  private fun connectOrSpawn(): Result<DaemonConnection, CompileError> {
    val first = connector(socketPath)
    first.getError()?.let { err ->
      if (!isRetryableConnectError(err)) {
        return Err(mapFatalConnectError(err))
      }
    } ?: return Ok(first.get()!!)

    onSpawn()
    val spawnEnv = buildMap {
      // Propagate to the JVM daemon and the kotlinc subprocesses it spawns
      // (Java's ProcessBuilder default inherits env). With color enabled we
      // inject nothing so the daemon inherits parent env verbatim.
      if (!colorPolicy().shouldColor(Stream.Stderr)) put("NO_COLOR", "1")
    }
    val spawnErr = spawner(spawnArgv(), logPath, spawnEnv).getError()
    if (spawnErr != null) {
      return Err(CompileError.BackendUnavailable.Other("daemon spawn failed: $spawnErr"))
    }

    return retryConnect()
  }

  private fun retryConnect(): Result<DaemonConnection, CompileError> {
    val start = clockMs()
    var delayMs = INITIAL_BACKOFF_MS
    var lastErr: UnixSocketError? = null
    do {
      sleeper(delayMs)
      val attempt = connector(socketPath)
      attempt.getError()?.let { err ->
        lastErr = err
        if (!isRetryableConnectError(err)) {
          return Err(mapFatalConnectError(err))
        }
      } ?: return Ok(attempt.get()!!)
      delayMs = (delayMs * 2).coerceAtMost(MAX_BACKOFF_MS)
    } while (clockMs() - start < CONNECT_TOTAL_BUDGET_MS)
    return Err(
      CompileError.BackendUnavailable.Other(
        "daemon did not accept a connection on $socketPath within " +
          "${CONNECT_TOTAL_BUDGET_MS}ms (last: ${describe(lastErr)})"
      )
    )
  }

  private fun spawnArgv(): List<String> = buildList {
    add(javaBin)
    addAll(daemonLaunchArgs)
    add("--socket")
    add(socketPath)
    add("--compiler-jars")
    add(compilerJars.joinToString(pathListSeparator))
    add("--bta-impl-jars")
    add(btaImplJars.joinToString(pathListSeparator))
    for ((alias, paths) in pluginJars) {
      for (path in paths) {
        add("--plugin-jar")
        add("$alias=$path")
      }
    }
    if (jvmTarget != null) {
      add("--jvm-target")
      add(jvmTarget)
    }
    if (kotlinLanguageVersion != null) {
      add("--kotlin-language-version")
      add(kotlinLanguageVersion)
    }
    if (kotlinCompilerVersion != null) {
      add("--kotlin-compiler-version")
      add(kotlinCompilerVersion)
    }
  }

  companion object {
    internal const val INITIAL_BACKOFF_MS = 10
    internal const val MAX_BACKOFF_MS = 200
    internal const val CONNECT_TOTAL_BUDGET_MS: Long = 10_000L
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun jvmDaemonTraceEnabled(): Boolean = getenv("KOLT_JVM_DAEMON_TRACE")?.toKString() == "1"

internal interface DaemonConnection : AutoCloseable {
  fun sendRequest(message: Message): Result<Unit, FrameError>

  fun receiveReply(): Result<Message, FrameError>
}

internal class SocketDaemonConnection(private val socket: UnixSocket) : DaemonConnection {
  override fun sendRequest(message: Message): Result<Unit, FrameError> =
    FrameCodec.writeFrame(socket, message)

  override fun receiveReply(): Result<Message, FrameError> = FrameCodec.readFrame(socket)

  override fun close() {
    socket.close()
  }
}

internal typealias DaemonConnector = (String) -> Result<DaemonConnection, UnixSocketError>

internal typealias DaemonSpawner =
  (List<String>, String?, Map<String, String>) -> Result<Unit, ProcessError>

internal val defaultDaemonConnector: DaemonConnector = { path ->
  val socketResult = UnixSocket.connect(path)
  val err = socketResult.getError()
  if (err != null) Err(err) else Ok(SocketDaemonConnection(socketResult.get()!!))
}

internal val defaultDaemonSpawner: DaemonSpawner = { argv, logPath, extraEnv ->
  spawnDetached(argv, logPath, extraEnv)
}

internal val defaultSleeper: (Int) -> Unit = { ms -> usleep((ms * 1000).toUInt()) }

@OptIn(ExperimentalForeignApi::class)
internal fun monotonicMs(): Long = memScoped {
  val ts = alloc<timespec>()
  // clock_gettime's clockid_t is Int on Linux but UInt on macOS; .convert()
  // adapts the CLOCK_MONOTONIC constant to whichever the target expects.
  clock_gettime(CLOCK_MONOTONIC.convert(), ts.ptr)
  ts.tv_sec * 1000L + ts.tv_nsec / 1_000_000L
}

internal fun isRetryableConnectError(err: UnixSocketError): Boolean {
  if (err !is UnixSocketError.ConnectFailed) return false
  return isRetryableUnixSocketError(err.errno)
}

internal fun mapFatalConnectError(err: UnixSocketError): CompileError =
  when (err) {
    is UnixSocketError.InvalidArgument -> CompileError.InternalMisuse(err.detail)
    is UnixSocketError.ConnectFailed ->
      CompileError.BackendUnavailable.Other(
        "connect(${err.path}) failed: errno=${err.errno} ${err.message}"
      )
    is UnixSocketError.SendFailed,
    is UnixSocketError.RecvFailed,
    is UnixSocketError.UnexpectedEof,
    is UnixSocketError.ShutdownFailed ->
      CompileError.BackendUnavailable.Other("unexpected connect error: $err")
  }

internal fun mapFrameErrorToSendError(err: FrameError): CompileError =
  when (err) {
    is FrameError.Malformed ->
      CompileError.InternalMisuse("failed to serialise Compile: ${err.reason}")
    is FrameError.Transport ->
      CompileError.BackendUnavailable.Other("send failed: ${describe(err.cause)}")
    is FrameError.Eof ->
      CompileError.BackendUnavailable.Other("daemon closed connection before request was sent")
    is FrameError.Truncated ->
      CompileError.BackendUnavailable.Other(
        "truncated send: wanted=${err.wantedBytes} got=${err.gotBytes}"
      )
  }

internal fun mapFrameErrorToReceiveError(err: FrameError): CompileError =
  when (err) {
    is FrameError.Eof ->
      CompileError.BackendUnavailable.WireMismatch("daemon closed connection before replying")
    is FrameError.Truncated ->
      CompileError.BackendUnavailable.WireMismatch(
        "truncated reply: wanted=${err.wantedBytes} got=${err.gotBytes}"
      )
    is FrameError.Malformed ->
      CompileError.BackendUnavailable.WireMismatch("malformed reply: ${err.reason}")
    is FrameError.Transport ->
      CompileError.BackendUnavailable.WireMismatch("receive failed: ${describe(err.cause)}")
  }

internal fun mapReplyToOutcome(reply: Message): Result<CompileOutcome, CompileError> =
  when (reply) {
    is Message.CompileResult ->
      when {
        reply.exitCode == 0 -> Ok(CompileOutcome(stdout = reply.stdout, stderr = reply.stderr))
        isDaemonProtocolError(reply) ->
          Err(CompileError.BackendUnavailable.Other("daemon protocol error: ${reply.stderr}"))
        else ->
          Err(
            CompileError.CompilationFailed(
              exitCode = reply.exitCode,
              stdout = reply.stdout,
              stderr = reply.stderr,
            )
          )
      }
    is Message.Compile,
    is Message.Ping,
    is Message.Pong,
    is Message.Shutdown ->
      Err(
        CompileError.BackendUnavailable.WireMismatch(
          "unexpected reply type: ${reply::class.simpleName}"
        )
      )
  }

private const val DAEMON_PROTOCOL_ERROR_PREFIX = "protocol error: "

private fun isDaemonProtocolError(reply: Message.CompileResult): Boolean =
  reply.exitCode == 2 &&
    reply.diagnostics.isEmpty() &&
    reply.stdout.isEmpty() &&
    reply.stderr.startsWith(DAEMON_PROTOCOL_ERROR_PREFIX)

internal fun CompileRequest.toWireMessage(): Message.Compile =
  Message.Compile(
    workingDir = workingDir,
    classpath = classpath,
    sources = sources,
    outputPath = outputPath,
    moduleName = moduleName,
    extraArgs = extraArgs,
    compileScope = compileScope,
    friendPaths = friendPaths,
    commonSources = commonSources,
    multiPlatform = multiPlatform,
  )

private fun describe(err: UnixSocketError?): String =
  when (err) {
    null -> "(none)"
    is UnixSocketError.ConnectFailed -> "ConnectFailed(errno=${err.errno}, ${err.message})"
    is UnixSocketError.SendFailed -> "SendFailed(errno=${err.errno}, ${err.message})"
    is UnixSocketError.RecvFailed -> "RecvFailed(errno=${err.errno}, ${err.message})"
    is UnixSocketError.UnexpectedEof ->
      "UnexpectedEof(received=${err.received}, expected=${err.expected})"
    is UnixSocketError.ShutdownFailed -> "ShutdownFailed(errno=${err.errno}, ${err.message})"
    is UnixSocketError.InvalidArgument -> "InvalidArgument(${err.detail})"
  }
