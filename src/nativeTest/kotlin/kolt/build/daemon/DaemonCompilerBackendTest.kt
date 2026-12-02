package kolt.build.daemon

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.build.CompileError
import kolt.build.CompileRequest
import kolt.daemon.wire.Diagnostic
import kolt.daemon.wire.FrameError
import kolt.daemon.wire.Message
import kolt.daemon.wire.Severity
import kolt.infra.ProcessError
import kolt.infra.net.UnixSocketError
import kolt.infra.output.ColorPolicy
import kolt.infra.testfixture.missingSocketError
import kolt.infra.testfixture.refusedSocketError
import kolt.infra.testfixture.testTempRoot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class FakeConnection(
  val reply: Result<Message, FrameError> =
    Ok(Message.CompileResult(exitCode = 0, diagnostics = emptyList(), stdout = "", stderr = "")),
  val sendResult: Result<Unit, FrameError> = Ok(Unit),
  // Per-call override: index 0 = first sendRequest, index 1 = second, etc.
  // null entries fall through to sendResult.
  private val sendResults: List<Result<Unit, FrameError>?> = emptyList(),
) : DaemonConnection {
  val sent: MutableList<Message> = mutableListOf()
  val lastSent: Message?
    get() = sent.lastOrNull()

  var closed = false

  override fun sendRequest(message: Message): Result<Unit, FrameError> {
    val index = sent.size
    sent += message
    val override = sendResults.getOrNull(index)
    return override ?: sendResult
  }

  override fun receiveReply(): Result<Message, FrameError> = reply

  override fun close() {
    closed = true
  }
}

private class FakeClock(var nowMs: Long = 0) {
  val clock: () -> Long = { nowMs }
  val sleeper: (Int) -> Unit = { ms -> nowMs += ms.toLong() }
}

private fun sampleRequest() =
  CompileRequest(
    workingDir = "/proj",
    classpath = listOf("/dep/a.jar"),
    sources = listOf("src"),
    outputPath = "build/classes",
    moduleName = "my-app",
    extraArgs = listOf("-jvm-target", "17"),
  )

private fun newBackend(
  connector: DaemonConnector,
  spawner: DaemonSpawner = { _, _, _ -> Ok(Unit) },
  clock: FakeClock = FakeClock(),
  pluginJars: Map<String, List<String>> = emptyMap(),
  kotlinLanguageVersion: String? = null,
  kotlinCompilerVersion: String? = null,
  warnSink: (String) -> Unit = {},
  colorPolicy: () -> ColorPolicy = { ColorPolicy.Never },
): DaemonCompilerBackend =
  DaemonCompilerBackend(
    javaBin = "/opt/jdk/bin/java",
    daemonLaunchArgs = listOf("-cp", "/opt/kolt/libexec/jvm-daemon.jar", "kolt.daemon.MainKt"),
    compilerJars = listOf("/kt/lib/a.jar", "/kt/lib/b.jar"),
    btaImplJars = listOf("/opt/kolt/libexec/kolt-bta-impl/kotlin-build-tools-impl.jar"),
    socketPath = "$testTempRoot/kolt-daemon-test.sock",
    logPath = "$testTempRoot/kolt-daemon-test.log",
    pluginJars = pluginJars,
    kotlinLanguageVersion = kotlinLanguageVersion,
    kotlinCompilerVersion = kotlinCompilerVersion,
    connector = connector,
    spawner = spawner,
    clockMs = clock.clock,
    sleeper = clock.sleeper,
    warnSink = warnSink,
    colorPolicy = colorPolicy,
  )

class DaemonCompilerBackendHappyPathTest {

  @Test
  fun successfulCompileMapsCompileResultToOutcome() {
    val fake =
      FakeConnection(
        reply =
          Ok(
            Message.CompileResult(
              exitCode = 0,
              diagnostics = emptyList(),
              stdout = "compiled 1 file",
              stderr = "",
            )
          )
      )
    val backend = newBackend(connector = { Ok(fake) })

    val result = backend.compile(sampleRequest())
    val outcome = assertNotNull(result.get())
    assertEquals("compiled 1 file", outcome.stdout)
    assertEquals("", outcome.stderr)
    assertTrue(fake.closed, "connection should be closed after compile")
  }

  @Test
  fun compileRequestFieldsAreForwardedVerbatimToWireMessage() {
    val fake = FakeConnection()
    val backend = newBackend(connector = { Ok(fake) })

    val request = sampleRequest()
    backend.compile(request)

    val sent = assertIs<Message.Compile>(fake.lastSent)
    assertEquals(request.workingDir, sent.workingDir)
    assertEquals(request.classpath, sent.classpath)
    assertEquals(request.sources, sent.sources)
    assertEquals(request.outputPath, sent.outputPath)
    assertEquals(request.moduleName, sent.moduleName)
    assertEquals(request.extraArgs, sent.extraArgs)
  }

  @Test
  fun nonZeroExitCodeMapsToCompilationFailed() {
    val fake =
      FakeConnection(
        reply =
          Ok(
            Message.CompileResult(
              exitCode = 1,
              diagnostics = emptyList(),
              stdout = "",
              stderr = "Main.kt:3:5 error: expected ';'",
            )
          )
      )
    val backend = newBackend(connector = { Ok(fake) })

    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val failed = assertIs<CompileError.CompilationFailed>(err)
    assertEquals(1, failed.exitCode)
    assertEquals("Main.kt:3:5 error: expected ';'", failed.stderr)
  }

  @Test
  fun diagnosticsFieldIsThreadedThroughToCompilationFailed() {
    val fake =
      FakeConnection(
        reply =
          Ok(
            Message.CompileResult(
              exitCode = 1,
              diagnostics =
                listOf(
                  Diagnostic(
                    severity = Severity.Error,
                    file = "/tmp/Main.kt",
                    line = 3,
                    column = 5,
                    message = "expected ';'",
                  ),
                  Diagnostic(
                    severity = Severity.Warning,
                    file = "/tmp/Main.kt",
                    line = 1,
                    column = 1,
                    message = "unused import",
                  ),
                ),
              stdout = "",
              stderr = "",
            )
          )
      )
    val backend = newBackend(connector = { Ok(fake) })

    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val failed = assertIs<CompileError.CompilationFailed>(err)
    assertEquals(2, failed.diagnostics.size)
    assertEquals("expected ';'", failed.diagnostics[0].message)
    assertEquals(Severity.Warning, failed.diagnostics[1].severity)
  }

  @Test
  fun daemonProtocolErrorMapsToBackendUnavailable() {
    // exitCode=2 + "protocol error: " prefix is the daemon's writeProtocolError
    // wire shape; route to BackendUnavailable so the fallback fires.
    val fake =
      FakeConnection(
        reply =
          Ok(
            Message.CompileResult(
              exitCode = 2,
              diagnostics = emptyList(),
              stdout = "",
              stderr = "protocol error: malformed frame body",
            )
          )
      )
    val backend = newBackend(connector = { Ok(fake) })

    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val unavailable = assertIs<CompileError.BackendUnavailable.Other>(err)
    assertTrue(
      unavailable.detail.contains("protocol error: malformed frame body"),
      "detail should carry the daemon's stderr: ${unavailable.detail}",
    )
  }

  @Test
  fun kotlincInternalErrorExitCode2DoesNotFalsePositive() {
    // Real kotlinc internal error also exits 2 but without the
    // "protocol error:" prefix — must stay CompilationFailed.
    val fake =
      FakeConnection(
        reply =
          Ok(
            Message.CompileResult(
              exitCode = 2,
              diagnostics = emptyList(),
              stdout = "",
              stderr = "error: compiler backend internal error: NPE in JVMBackend",
            )
          )
      )
    val backend = newBackend(connector = { Ok(fake) })

    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val failed = assertIs<CompileError.CompilationFailed>(err)
    assertEquals(2, failed.exitCode)
  }
}

class DaemonCompilerBackendConnectAndSpawnTest {

  @Test
  fun noSpawnWhenFirstConnectSucceeds() {
    var spawnCalls = 0
    val backend =
      newBackend(
        connector = { Ok(FakeConnection()) },
        spawner = { _, _, _ ->
          spawnCalls++
          Ok(Unit)
        },
      )
    backend.compile(sampleRequest())
    assertEquals(0, spawnCalls, "daemon should not be spawned when already listening")
  }

  // #112: spawnArgv must include --bta-impl-jars; without it the daemon
  // silently falls back to subprocess compile (green CI, quiet regression).
  @Test
  fun spawnArgvIncludesBtaImplJarsFlag() {
    var captured: List<String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { argv, _, _ ->
          captured = argv
          Ok(Unit)
        },
      )

    backend.compile(sampleRequest())

    val argv = assertNotNull(captured, "spawner must have been invoked after ENOENT")
    val flagIdx = argv.indexOf("--bta-impl-jars")
    assertTrue(flagIdx >= 0, "spawnArgv must include --bta-impl-jars, got: $argv")
    assertTrue(flagIdx + 1 < argv.size, "--bta-impl-jars must be followed by a classpath value")
    assertTrue(
      argv[flagIdx + 1].contains("kotlin-build-tools-impl"),
      "--bta-impl-jars value must contain kotlin-build-tools-impl jar, got: ${argv[flagIdx + 1]}",
    )
  }

  @Test
  fun spawnArgvOmitsPluginJarsFlagWhenEmpty() {
    var captured: List<String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { argv, _, _ ->
          captured = argv
          Ok(Unit)
        },
        pluginJars = emptyMap(),
      )

    backend.compile(sampleRequest())

    val argv = assertNotNull(captured)
    assertFalse(
      argv.contains("--plugin-jar"),
      "spawnArgv must omit --plugin-jar when no plugins are enabled, got: $argv",
    )
  }

  @Test
  fun spawnArgvSendsEachPluginJarAsASeparateArgument() {
    var captured: List<String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { argv, _, _ ->
          captured = argv
          Ok(Unit)
        },
        pluginJars = mapOf("serialization" to listOf("C:/kt/lib/ser 1.jar", "D:/kt/lib/ser2.jar")),
      )

    backend.compile(sampleRequest())

    val argv = assertNotNull(captured)
    assertEquals(
      listOf("serialization=C:/kt/lib/ser 1.jar", "serialization=D:/kt/lib/ser2.jar"),
      argv.windowed(2).filter { it[0] == "--plugin-jar" }.map { it[1] },
    )
  }

  @Test
  fun spawnArgvPreservesEachPluginAlias() {
    var captured: List<String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { argv, _, _ ->
          captured = argv
          Ok(Unit)
        },
        pluginJars =
          linkedMapOf("serialization" to listOf("/p/ser.jar"), "allopen" to listOf("/p/open.jar")),
      )

    backend.compile(sampleRequest())

    val argv = assertNotNull(captured)
    assertEquals(
      listOf("serialization=/p/ser.jar", "allopen=/p/open.jar"),
      argv.windowed(2).filter { it[0] == "--plugin-jar" }.map { it[1] },
    )
  }

  @Test
  fun spawnArgvOmitsKotlinVersionFlagsWhenBothNull() {
    var captured: List<String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { argv, _, _ ->
          captured = argv
          Ok(Unit)
        },
      )

    backend.compile(sampleRequest())

    val argv = assertNotNull(captured)
    assertFalse(
      argv.contains("--kotlin-language-version") || argv.contains("--kotlin-compiler-version"),
      "spawnArgv must omit kotlin version flags when both are null, got: $argv",
    )
  }

  @Test
  fun spawnArgvEmitsKotlinVersionFlagsWhenSet() {
    var captured: List<String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { argv, _, _ ->
          captured = argv
          Ok(Unit)
        },
        kotlinLanguageVersion = "2.1.0",
        kotlinCompilerVersion = "2.3.20",
      )

    backend.compile(sampleRequest())

    val argv = assertNotNull(captured)
    val langIdx = argv.indexOf("--kotlin-language-version")
    val ccIdx = argv.indexOf("--kotlin-compiler-version")
    assertTrue(langIdx >= 0, "spawnArgv must include --kotlin-language-version, got: $argv")
    assertTrue(ccIdx >= 0, "spawnArgv must include --kotlin-compiler-version, got: $argv")
    assertEquals("2.1.0", argv[langIdx + 1])
    assertEquals("2.3.20", argv[ccIdx + 1])
  }

  @Test
  fun enoentTriggersSpawnAndThenRetrySucceeds() {
    var attempts = 0
    var spawnCalls = 0
    val fake = FakeConnection()
    val connector: DaemonConnector = {
      attempts++
      if (attempts == 1) {
        Err(UnixSocketError.ConnectFailed(it, missingSocketError, "No such file"))
      } else {
        Ok(fake)
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { _, _, _ ->
          spawnCalls++
          Ok(Unit)
        },
      )

    val result = backend.compile(sampleRequest())
    assertNotNull(result.get())
    assertEquals(1, spawnCalls)
    assertEquals(2, attempts)
  }

  @Test
  fun econnrefusedIsAlsoRetryable() {
    var attempts = 0
    val connector: DaemonConnector = {
      attempts++
      if (attempts == 1) {
        Err(UnixSocketError.ConnectFailed(it, refusedSocketError, "Connection refused"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend = newBackend(connector = connector)
    val result = backend.compile(sampleRequest())
    assertNotNull(result.get())
  }

  @Test
  fun eaccesIsFatalAndDoesNotTriggerSpawn() {
    var spawnCalls = 0
    val connector: DaemonConnector = {
      Err(UnixSocketError.ConnectFailed(it, platform.posix.EACCES, "Permission denied"))
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { _, _, _ ->
          spawnCalls++
          Ok(Unit)
        },
      )
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    assertIs<CompileError.BackendUnavailable.Other>(err)
    assertEquals(0, spawnCalls, "fatal errno must not trigger spawn")
  }

  @Test
  fun invalidArgumentIsMappedToInternalMisuse() {
    val connector: DaemonConnector = {
      Err(UnixSocketError.InvalidArgument("path exceeds sun_path capacity"))
    }
    val backend = newBackend(connector = connector)
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val misuse = assertIs<CompileError.InternalMisuse>(err)
    assertTrue(misuse.detail.contains("sun_path"))
  }

  @Test
  fun spawnFailureIsMappedToBackendUnavailable() {
    val connector: DaemonConnector = {
      Err(UnixSocketError.ConnectFailed(it, missingSocketError, "No such file"))
    }
    val backend =
      newBackend(connector = connector, spawner = { _, _, _ -> Err(ProcessError.ForkFailed) })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val unavailable = assertIs<CompileError.BackendUnavailable.Other>(err)
    assertTrue(unavailable.detail.contains("spawn"))
  }

  @Test
  fun retryExhaustedAfterBudgetReturnsBackendUnavailable() {
    val clock = FakeClock()
    var attempts = 0
    val connector: DaemonConnector = {
      attempts++
      Err(UnixSocketError.ConnectFailed(it, missingSocketError, "No such file"))
    }
    val backend =
      newBackend(connector = connector, spawner = { _, _, _ -> Ok(Unit) }, clock = clock)
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val unavailable = assertIs<CompileError.BackendUnavailable.Other>(err)
    assertTrue(unavailable.detail.contains("within 10000ms"))
    assertTrue(attempts > 1, "expected at least one retry attempt after spawn")
    assertTrue(clock.nowMs >= 10000L, "fake clock should have advanced past the budget")
  }
}

class DaemonCompilerBackendReplyMappingTest {

  @Test
  fun sendSerializationFailureIsInternalMisuse() {
    val fake = FakeConnection(sendResult = Err(FrameError.Malformed("not serialisable")))
    val backend = newBackend(connector = { Ok(fake) })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val misuse = assertIs<CompileError.InternalMisuse>(err)
    assertTrue(misuse.detail.contains("serialise"))
  }
}

class DaemonCompilerBackendWireMismatchTest {

  @Test
  fun eofOnReadMapsToWireMismatchAndSendsShutdown() {
    val fake = FakeConnection(reply = Err(FrameError.Eof))
    val backend = newBackend(connector = { Ok(fake) })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val mismatch = assertIs<CompileError.BackendUnavailable.WireMismatch>(err)
    assertTrue(
      mismatch.detail.contains("daemon closed connection before replying"),
      "detail mismatch: ${mismatch.detail}",
    )
    assertEquals(2, fake.sent.size, "expected Compile then Shutdown, got ${fake.sent}")
    assertIs<Message.Compile>(fake.sent[0])
    assertEquals(Message.Shutdown, fake.sent[1])
  }

  @Test
  fun truncatedOnReadMapsToWireMismatchAndSendsShutdown() {
    val fake = FakeConnection(reply = Err(FrameError.Truncated(wantedBytes = 16, gotBytes = 7)))
    val backend = newBackend(connector = { Ok(fake) })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val mismatch = assertIs<CompileError.BackendUnavailable.WireMismatch>(err)
    assertTrue(mismatch.detail.contains("truncated reply"), "detail mismatch: ${mismatch.detail}")
    assertEquals(2, fake.sent.size)
    assertEquals(Message.Shutdown, fake.sent[1])
  }

  @Test
  fun malformedOnReadMapsToWireMismatchAndSendsShutdown() {
    val fake = FakeConnection(reply = Err(FrameError.Malformed("unknown discriminator")))
    val backend = newBackend(connector = { Ok(fake) })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val mismatch = assertIs<CompileError.BackendUnavailable.WireMismatch>(err)
    assertTrue(mismatch.detail.contains("malformed reply"), "detail mismatch: ${mismatch.detail}")
    assertEquals(2, fake.sent.size)
    assertEquals(Message.Shutdown, fake.sent[1])
  }

  @Test
  fun transportErrorOnReadMapsToWireMismatchAndSendsShutdown() {
    val fake =
      FakeConnection(
        reply =
          Err(FrameError.Transport(UnixSocketError.RecvFailed(104, "Connection reset by peer")))
      )
    val backend = newBackend(connector = { Ok(fake) })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val mismatch = assertIs<CompileError.BackendUnavailable.WireMismatch>(err)
    assertTrue(mismatch.detail.contains("Connection reset"), "detail mismatch: ${mismatch.detail}")
    assertEquals(2, fake.sent.size)
    assertEquals(Message.Shutdown, fake.sent[1])
  }

  @Test
  fun unexpectedReplyVariantMapsToWireMismatchAndSendsShutdown() {
    val fake = FakeConnection(reply = Ok(Message.Pong))
    val backend = newBackend(connector = { Ok(fake) })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    val mismatch = assertIs<CompileError.BackendUnavailable.WireMismatch>(err)
    assertTrue(
      mismatch.detail.contains("unexpected reply type"),
      "detail mismatch: ${mismatch.detail}",
    )
    assertTrue(mismatch.detail.contains("Pong"), "detail mismatch: ${mismatch.detail}")
    assertEquals(2, fake.sent.size, "expected Compile then Shutdown, got ${fake.sent}")
    assertEquals(Message.Shutdown, fake.sent[1])
  }

  @Test
  fun shutdownSendFailureLogsWarningAndStillReturnsWireMismatch() {
    val warnings = mutableListOf<String>()
    val fake =
      FakeConnection(
        reply = Err(FrameError.Eof),
        // First sendRequest (Compile) succeeds; second (Shutdown) fails.
        sendResults =
          listOf(Ok(Unit), Err(FrameError.Transport(UnixSocketError.SendFailed(32, "Broken pipe")))),
      )
    val backend = newBackend(connector = { Ok(fake) }, warnSink = { warnings += it })
    val err = assertNotNull(backend.compile(sampleRequest()).getError())
    assertIs<CompileError.BackendUnavailable.WireMismatch>(err)
    assertEquals(2, fake.sent.size, "Shutdown send must still be attempted")
    assertEquals(Message.Shutdown, fake.sent[1])
    assertTrue(
      warnings.any { it.contains("failed to send Shutdown") },
      "expected warn-line about failed Shutdown send, got: $warnings",
    )
  }

  @Test
  fun happyPathDoesNotSendShutdown() {
    val fake = FakeConnection()
    val backend = newBackend(connector = { Ok(fake) })
    backend.compile(sampleRequest())
    assertEquals(1, fake.sent.size, "happy path must send only Compile, got ${fake.sent}")
    assertIs<Message.Compile>(fake.sent[0])
  }

  @Test
  fun compilationFailedDoesNotSendShutdown() {
    val fake =
      FakeConnection(
        reply =
          Ok(
            Message.CompileResult(
              exitCode = 1,
              diagnostics = emptyList(),
              stdout = "",
              stderr = "compile error",
            )
          )
      )
    val backend = newBackend(connector = { Ok(fake) })
    backend.compile(sampleRequest())
    assertEquals(1, fake.sent.size, "compilation failure must not trigger Shutdown")
  }
}

class IsRetryableConnectErrorTest {
  @Test
  fun enoentIsRetryable() {
    assertTrue(
      isRetryableConnectError(UnixSocketError.ConnectFailed("/p", missingSocketError, "x"))
    )
  }

  @Test
  fun econnrefusedIsRetryable() {
    assertTrue(
      isRetryableConnectError(UnixSocketError.ConnectFailed("/p", refusedSocketError, "x"))
    )
  }

  @Test
  fun eaccesIsNotRetryable() {
    assertFalse(
      isRetryableConnectError(UnixSocketError.ConnectFailed("/p", platform.posix.EACCES, "x"))
    )
  }

  @Test
  fun invalidArgumentIsNotRetryable() {
    assertFalse(isRetryableConnectError(UnixSocketError.InvalidArgument("too long")))
  }
}

class DaemonCompilerBackendNoColorEnvTest {

  // When ColorPolicy disables stderr color, the daemon spawn must carry
  // NO_COLOR=1 so the JVM daemon (and the kotlinc subprocess it spawns) emits
  // plain diagnostics.
  @Test
  fun spawnEnvIncludesNoColorWhenColorPolicyDisablesStderr() {
    var capturedEnv: Map<String, String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { _, _, env ->
          capturedEnv = env
          Ok(Unit)
        },
        colorPolicy = { ColorPolicy.Never },
      )
    backend.compile(sampleRequest())
    val env = assertNotNull(capturedEnv, "spawner must have been invoked after ENOENT")
    assertEquals("1", env["NO_COLOR"], "expected NO_COLOR=1 in spawn env, got: $env")
  }

  // When color is enabled, kolt must not inject NO_COLOR — the daemon (and
  // its kotlinc subprocess) inherits parent env verbatim.
  @Test
  fun spawnEnvOmitsNoColorWhenColorPolicyAllowsStderr() {
    var capturedEnv: Map<String, String>? = null
    var attempt = 0
    val connector: DaemonConnector = { path ->
      attempt++
      if (attempt == 1) {
        Err(UnixSocketError.ConnectFailed(path, missingSocketError, "No such file"))
      } else {
        Ok(FakeConnection())
      }
    }
    val backend =
      newBackend(
        connector = connector,
        spawner = { _, _, env ->
          capturedEnv = env
          Ok(Unit)
        },
        colorPolicy = { ColorPolicy.Always },
      )
    backend.compile(sampleRequest())
    val env = assertNotNull(capturedEnv, "spawner must have been invoked after ENOENT")
    assertFalse(
      env.containsKey("NO_COLOR"),
      "expected spawn env to omit NO_COLOR when color enabled, got: $env",
    )
  }
}
