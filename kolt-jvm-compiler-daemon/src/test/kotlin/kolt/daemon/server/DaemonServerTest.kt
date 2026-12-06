package kolt.daemon.server

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getOrElse
import java.io.File
import java.net.StandardProtocolFamily
import java.net.URLClassLoader
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicInteger
import kolt.daemon.ic.BtaIncrementalCompiler
import kolt.daemon.ic.CompileScope
import kolt.daemon.ic.IcError
import kolt.daemon.ic.IcRequest
import kolt.daemon.ic.IcResponse
import kolt.daemon.ic.IcStateLayout
import kolt.daemon.ic.IncrementalCompiler
import kolt.daemon.ic.ShrunkClasspathSnapshotCache
import kolt.daemon.protocol.CompileScope as WireCompileScope
import kolt.daemon.protocol.FrameCodec
import kolt.daemon.protocol.Message
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue

class DaemonServerTest {

  private lateinit var socketDir: Path
  private lateinit var socketPath: Path
  private lateinit var icRoot: Path
  private lateinit var server: DaemonServer
  private lateinit var serverThread: Thread

  @BeforeTest
  fun setUp() {
    socketDir = Files.createTempDirectory("kolt-daemon-server-")
    socketPath = socketDir.resolve("jvm-compiler-daemon.sock")
    icRoot = Files.createTempDirectory("kolt-daemon-server-ic-")
  }

  @AfterTest
  fun tearDown() {
    runCatching { server.stop() }
    runCatching { serverThread.join(2_000) }
    runCatching { Files.deleteIfExists(socketPath) }
    runCatching { Files.deleteIfExists(socketDir) }
    runCatching { icRoot.toFile().deleteRecursively() }
  }

  private fun startServer(compiler: IncrementalCompiler, trace: ((String) -> Unit)? = null) {
    server =
      DaemonServer(
        socketPath = socketPath,
        compiler = compiler,
        icRoot = icRoot,
        kotlinVersion = "2.3.20",
        trace = trace,
      )
    serverThread =
      Thread({ server.serve() }, "daemon-server-test").apply {
        isDaemon = true
        start()
      }
    val deadline = System.currentTimeMillis() + 2_000
    while (!Files.exists(socketPath) && System.currentTimeMillis() < deadline) {
      Thread.sleep(10)
    }
  }

  private fun connect(): SocketChannel =
    SocketChannel.open(StandardProtocolFamily.UNIX).also {
      it.connect(UnixDomainSocketAddress.of(socketPath))
    }

  @Test
  fun `main signature change rebuilds unchanged test callers through the daemon`() {
    assertMainChangesRebuildCallers(checkSnapshotFailures = false)
  }

  @Test
  fun `snapshot failures force recompilation of unchanged test callers through the daemon`() {
    assumeTrue(Files.getFileStore(icRoot).supportsFileAttributeView("posix"))
    assertMainChangesRebuildCallers(checkSnapshotFailures = true)
  }

  private fun assertMainChangesRebuildCallers(checkSnapshotFailures: Boolean) {
    fun classpath(property: String): List<Path> =
      System.getProperty(property).split(File.pathSeparator).map { Path.of(it) }

    val fixtureClasspath = classpath("kolt.ic.fixtureClasspath")
    val compiler =
      BtaIncrementalCompiler.create(
          classpath("kolt.ic.btaImplClasspath"),
          classpathSnapshotsDir = icRoot.resolve("snapshots"),
          shrunkSnapshotsDir = icRoot.resolve("shrunk"),
        )
        .getOrElse { fail("toolchain creation failed: $it") }
    startServer(compiler)
    val project = Files.createDirectories(icRoot.resolve("project"))
    val mainSource = project.resolve("Main.kt")
    val testSource = project.resolve("Caller.kt")
    Files.writeString(mainSource, "package fixture; object Main { fun value(): Int = 42 }")
    Files.writeString(testSource, "package fixture; fun call(): Long = Main.value().toLong()")
    Files.setLastModifiedTime(mainSource, FileTime.fromMillis(1_700_000_000_000))
    val mainOutput = project.resolve("classes")
    val testOutput = project.resolve("test-classes")

    fun compile(scope: WireCompileScope, source: Path, output: Path, deps: List<Path>) {
      connect().use { ch ->
        FrameCodec.writeFrame(
          Channels.newOutputStream(ch),
          Message.Compile(
            workingDir = project.toString(),
            sources = listOf(source.toString()),
            classpath = deps.map { it.toString() },
            outputPath = output.toString(),
            moduleName = "directory-snapshot",
            compileScope = scope,
          ),
        )
        val response =
          FrameCodec.readFrame(Channels.newInputStream(ch)).getOrElse { fail("read failed: $it") }
            as Message.CompileResult
        assertEquals(0, response.exitCode, response.stderr)
      }
    }

    fun call(): Any? =
      URLClassLoader(
          (listOf(testOutput, mainOutput) + fixtureClasspath)
            .map { it.toUri().toURL() }
            .toTypedArray(),
          null,
        )
        .use { it.loadClass("fixture.CallerKt").getMethod("call").invoke(null) }

    compile(WireCompileScope.Main, mainSource, mainOutput, fixtureClasspath)
    val before = Files.readAttributes(mainOutput, BasicFileAttributes::class.java)
    val shrunkCache = ShrunkClasspathSnapshotCache(icRoot.resolve("shrunk"))
    val firstClasspathKey = shrunkCache.classpathKey(fixtureClasspath + listOf(mainOutput))
    compile(WireCompileScope.Test, testSource, testOutput, fixtureClasspath + listOf(mainOutput))
    assertEquals(42L, call())
    val callerBefore = Files.readAllBytes(testOutput.resolve("fixture/CallerKt.class"))

    Files.writeString(mainSource, "package fixture; object Main { fun value(): Long = 42L }")
    Files.setLastModifiedTime(mainSource, FileTime.fromMillis(1_700_000_002_000))
    compile(WireCompileScope.Main, mainSource, mainOutput, fixtureClasspath)
    Files.setLastModifiedTime(mainOutput, before.lastModifiedTime())
    assertEquals(before.size(), Files.size(mainOutput))
    compile(WireCompileScope.Test, testSource, testOutput, fixtureClasspath + listOf(mainOutput))

    assertTrue(
      !callerBefore.contentEquals(Files.readAllBytes(testOutput.resolve("fixture/CallerKt.class"))),
      "unchanged test source must be rebuilt against the new main signature",
    )
    assertEquals(42L, call())

    Files.writeString(mainSource, "package fixture; object Main { fun value(): Int = 42 }")
    Files.setLastModifiedTime(mainSource, FileTime.fromMillis(1_700_000_004_000))
    compile(WireCompileScope.Main, mainSource, mainOutput, fixtureClasspath)
    Files.setLastModifiedTime(
      mainOutput,
      FileTime.fromMillis(before.lastModifiedTime().toMillis() + 4000),
    )
    assertEquals(
      firstClasspathKey,
      shrunkCache.classpathKey(fixtureClasspath + listOf(mainOutput)),
      "reverted main classes must reuse the historical shared snapshot key",
    )
    compile(WireCompileScope.Test, testSource, testOutput, fixtureClasspath + listOf(mainOutput))
    assertEquals(42L, call())

    if (checkSnapshotFailures) {
      val unreadable = Files.createDirectories(mainOutput.resolve("unreadable-resources"))
      val permissions = Files.getPosixFilePermissions(unreadable)
      for ((value, timestamp) in
        listOf("Long = 42L" to 1_700_000_006_000, "Int = 42" to 1_700_000_008_000)) {
        Files.writeString(mainSource, "package fixture; object Main { fun value(): $value }")
        Files.setLastModifiedTime(mainSource, FileTime.fromMillis(timestamp))
        compile(WireCompileScope.Main, mainSource, mainOutput, fixtureClasspath)
        try {
          Files.setPosixFilePermissions(unreadable, emptySet())
          assumeFalse(Files.isReadable(unreadable), "requires an unprivileged user")
          compile(
            WireCompileScope.Test,
            testSource,
            testOutput,
            fixtureClasspath + listOf(mainOutput),
          )
          assertEquals(42L, call())
        } finally {
          Files.setPosixFilePermissions(unreadable, permissions)
        }
      }
      compile(WireCompileScope.Test, testSource, testOutput, fixtureClasspath + listOf(mainOutput))
      assertEquals(42L, call())
    }
  }

  @Test
  fun `responds to Ping with Pong`() {
    startServer(FakeCompiler())
    connect().use { ch ->
      val input = Channels.newInputStream(ch)
      val output = Channels.newOutputStream(ch)
      FrameCodec.writeFrame(output, Message.Ping)
      val response = FrameCodec.readFrame(input).get()
      assertEquals(Message.Pong, response)
    }
  }

  @Test
  fun `traces each compile and its EOF on the same connection before accepting the next`() {
    val events = mutableListOf<String>()
    startServer(FakeCompiler()) { events += it }
    for (scope in WireCompileScope.entries) {
      connect().use { ch ->
        FrameCodec.writeFrame(
          Channels.newOutputStream(ch),
          Message.Compile(
            workingDir = "/w",
            classpath = emptyList(),
            sources = listOf("Main.kt"),
            outputPath = "build/classes",
            moduleName = "m",
            compileScope = scope,
          ),
        )
        assertEquals(
          0,
          (FrameCodec.readFrame(Channels.newInputStream(ch)).get() as Message.CompileResult)
            .exitCode,
        )
      }
    }
    connect().use { ch -> FrameCodec.writeFrame(Channels.newOutputStream(ch), Message.Shutdown) }
    serverThread.join(2_000)
    assertEquals(false, serverThread.isAlive)
    val expected =
      WireCompileScope.entries.flatMapIndexed { index, scope ->
        val connection = "connection=${index + 1}"
        listOf(
          "$connection accept",
          "$connection read header start",
          "$connection read header end bytes=4",
          "$connection compile scope=$scope",
          "$connection send reply start",
          "$connection send reply end status=ok",
          "$connection read header start",
          "$connection read header end bytes=0",
          "$connection eof",
        )
      }
    assertEquals(
      expected,
      events.filter { it.startsWith("connection=1 ") || it.startsWith("connection=2 ") },
    )
  }

  @Test
  fun `delegates Compile to the incremental compiler and returns CompileResult`() {
    val calls = AtomicInteger(0)
    val observedRequests = mutableListOf<IcRequest>()
    val compiler =
      FakeCompiler(
        onCompile = { req ->
          calls.incrementAndGet()
          observedRequests += req
          Ok(IcResponse(wallMillis = 7, compiledFileCount = 1))
        }
      )
    startServer(compiler)

    connect().use { ch ->
      val input = Channels.newInputStream(ch)
      val output = Channels.newOutputStream(ch)
      FrameCodec.writeFrame(
        output,
        Message.Compile(
          workingDir = "/w",
          classpath = emptyList(),
          sources = listOf("A.kt"),
          outputPath = "build/classes",
          moduleName = "mod-a",
          extraArgs = emptyList(),
          commonSources = listOf("A.kt"),
          multiPlatform = true,
        ),
      )
      val response = FrameCodec.readFrame(input).get()
      assertNotNull(response)
      val result = response as Message.CompileResult
      assertEquals(0, result.exitCode)
      assertEquals(1, calls.get())
      val observed = observedRequests.single()
      assertEquals(Path.of("/w"), observed.projectRoot)
      assertEquals(listOf(Path.of("A.kt")), observed.sources)
      assertEquals(listOf(Path.of("A.kt")), observed.commonSources)
      assertEquals(true, observed.multiPlatform)
      assertEquals(Path.of("build/classes"), observed.outputDir)
      // ADR 0019 §5 / B-2a carryover #5 + #6: workingDir must be
      // daemon-owned IC state under `icRoot / kotlinVersion /
      // projectIdFor(projectRoot)`, not a projectRoot placeholder.
      // projectId must be produced by `IcStateLayout` so the two
      // call sites cannot drift apart.
      assertEquals(IcStateLayout.projectIdFor(Path.of("/w")), observed.projectId)
      assertEquals(
        IcStateLayout.workingDirFor(icRoot, "2.3.20", Path.of("/w"), CompileScope.Main),
        observed.workingDir,
      )
    }
  }

  // #376 regression guard: a wire `Message.Compile(compileScope = Test, friendPaths = [...])`
  // must route to a `Test`-scoped workingDir and forward `friendPaths` verbatim. A regression
  // that drops the scope discriminator on the wire->IC mapping would silently re-introduce
  // the `build/classes/` wipe bug because the test compile would land in the main scope's
  // BTA workingDirectory.
  @Test
  fun `Compile with compileScope Test routes to test scope and forwards friendPaths`() {
    val observedRequests = mutableListOf<IcRequest>()
    val compiler =
      FakeCompiler(
        onCompile = { req ->
          observedRequests += req
          Ok(IcResponse(wallMillis = 3, compiledFileCount = 1))
        }
      )
    startServer(compiler)

    connect().use { ch ->
      val input = Channels.newInputStream(ch)
      val output = Channels.newOutputStream(ch)
      FrameCodec.writeFrame(
        output,
        Message.Compile(
          workingDir = "/w",
          classpath = emptyList(),
          sources = listOf("TestA.kt"),
          outputPath = "build/test-classes",
          moduleName = "mod-a",
          extraArgs = emptyList(),
          compileScope = kolt.daemon.protocol.CompileScope.Test,
          friendPaths = listOf("/w/build/classes", "/w/build/extra-classes"),
        ),
      )
      val response = FrameCodec.readFrame(input).get()
      assertNotNull(response)
      val result = response as Message.CompileResult
      assertEquals(0, result.exitCode)
      val observed = observedRequests.single()
      assertEquals(emptyList(), observed.commonSources)
      assertEquals(false, observed.multiPlatform)
      assertEquals(
        IcStateLayout.workingDirFor(icRoot, "2.3.20", Path.of("/w"), CompileScope.Test),
        observed.workingDir,
      )
      assertEquals(
        listOf(Path.of("/w/build/classes"), Path.of("/w/build/extra-classes")),
        observed.friendPaths,
      )
    }
  }

  @Test
  fun `warnings from a successful compile travel in CompileResult stderr`() {
    val warning = "src/W.kt:4:13: warning: unnecessary non-null assertion\n    s!!\n     ^^"
    startServer(
      FakeCompiler(
        onCompile = { _ ->
          Ok(IcResponse(wallMillis = 1, compiledFileCount = null, messages = listOf(warning)))
        }
      )
    )

    connect().use { ch ->
      val input = Channels.newInputStream(ch)
      val output = Channels.newOutputStream(ch)
      FrameCodec.writeFrame(
        output,
        Message.Compile(
          workingDir = "/w",
          classpath = emptyList(),
          sources = listOf("src/W.kt"),
          outputPath = "build/classes",
          moduleName = "m",
        ),
      )
      val result = FrameCodec.readFrame(input).get() as Message.CompileResult
      assertEquals(0, result.exitCode)
      assertEquals(warning, result.stderr)
    }
  }

  @Test
  fun `CompilationFailed from the adapter becomes a non-zero CompileResult`() {
    val compiler =
      FakeCompiler(
        onCompile = { _ ->
          com.github.michaelbull.result.Err(
            IcError.CompilationFailed(listOf("Main.kt: error: unresolved reference"))
          )
        }
      )
    startServer(compiler)

    connect().use { ch ->
      val input = Channels.newInputStream(ch)
      val output = Channels.newOutputStream(ch)
      FrameCodec.writeFrame(
        output,
        Message.Compile(
          workingDir = "/w",
          classpath = emptyList(),
          sources = listOf("Main.kt"),
          outputPath = "build/classes",
          moduleName = "m",
        ),
      )
      val result = FrameCodec.readFrame(input).get() as Message.CompileResult
      assertEquals(1, result.exitCode)
      kotlin.test.assertTrue(result.stderr.contains("unresolved reference"))
    }
  }

  @Test
  fun `handles multiple frames on the same connection`() {
    startServer(FakeCompiler())
    connect().use { ch ->
      val input = Channels.newInputStream(ch)
      val output = Channels.newOutputStream(ch)
      repeat(3) {
        FrameCodec.writeFrame(output, Message.Ping)
        assertEquals(Message.Pong, FrameCodec.readFrame(input).get())
      }
    }
  }

  @Test
  fun `Shutdown message stops the server and cleans up the socket file`() {
    startServer(FakeCompiler())
    connect().use { ch -> FrameCodec.writeFrame(Channels.newOutputStream(ch), Message.Shutdown) }
    serverThread.join(2_000)
    assertEquals(false, serverThread.isAlive, "server thread should have exited")
    assertEquals(false, Files.exists(socketPath), "socket file should have been removed on exit")
  }

  @Test
  fun `rejects server-only messages with a protocol error reply`() {
    startServer(FakeCompiler())
    connect().use { ch ->
      val input = Channels.newInputStream(ch)
      val output = Channels.newOutputStream(ch)
      FrameCodec.writeFrame(output, Message.Pong)
      val response = FrameCodec.readFrame(input).get() as Message.CompileResult
      assertEquals(2, response.exitCode)
      kotlin.test.assertTrue(
        response.stderr.contains("protocol error"),
        "expected protocol error in stderr, got: ${response.stderr}",
      )
    }
  }

  private class FakeCompiler(
    private val onCompile: (IcRequest) -> Result<IcResponse, IcError> = { _ ->
      Ok(IcResponse(wallMillis = 0, compiledFileCount = 0))
    }
  ) : IncrementalCompiler {
    override fun compile(request: IcRequest): Result<IcResponse, IcError> = onCompile(request)
  }
}
