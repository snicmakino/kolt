package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.build.NativeCompileError
import kolt.build.NativeCompileOutcome
import kolt.build.NativeCompilerBackend
import kolt.build.cinteropCommand
import kolt.build.cinteropOutputKlibPath
import kolt.build.nativeLibraryCommand
import kolt.build.nativeLinkCommand
import kolt.config.BuildTargetConfig
import kolt.config.CinteropConfig
import kolt.config.KoltPaths
import kolt.infra.fileExists
import kolt.infra.output.ColorPolicy
import kolt.infra.readFileAsString
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.testfixture.testTempRoot
import kolt.infra.writeFileAsString
import kolt.testConfig
import kolt.tool.JdkBins
import kolt.tool.ToolchainError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class EnsureJdkBinsFromConfigTest {

  @Test
  fun jdkNullInConfigFallsBackToBootstrapVersion() {
    val config = testConfig(jdk = null)
    val paths = KoltPaths("$testTempRoot/kolt_ensure_jdk_bins_null")
    val seen = mutableListOf<String>()

    val result =
      assertNotNull(
        ensureJdkBinsFromConfig(
            config,
            paths,
            ensureJdkBins = { version, _ ->
              seen.add(version)
              Ok(
                JdkBins(
                  home = paths.jdkPath(version),
                  java = paths.javaBin(version),
                  jar = paths.jarBin(version),
                )
              )
            },
          )
          .get()
      )

    assertEquals(listOf(kolt.build.daemon.BOOTSTRAP_JDK_VERSION), seen)
    assertEquals(paths.javaBin(kolt.build.daemon.BOOTSTRAP_JDK_VERSION), result.java)
    assertEquals(paths.jarBin(kolt.build.daemon.BOOTSTRAP_JDK_VERSION), result.jar)
  }

  @Test
  fun jdkSpecifiedInConfigUsesPinnedVersion() {
    val config = testConfig(jdk = "21")
    val paths = KoltPaths("$testTempRoot/kolt_ensure_jdk_bins_pinned")
    val seen = mutableListOf<String>()

    val result =
      assertNotNull(
        ensureJdkBinsFromConfig(
            config,
            paths,
            ensureJdkBins = { version, _ ->
              seen.add(version)
              Ok(
                JdkBins(
                  home = paths.jdkPath(version),
                  java = paths.javaBin(version),
                  jar = paths.jarBin(version),
                )
              )
            },
          )
          .get()
      )

    assertEquals(listOf("21"), seen)
    assertEquals(paths.javaBin("21"), result.java)
    assertEquals(paths.jarBin("21"), result.jar)
  }

  @Test
  fun installFailureSurfacesAsBuildError() {
    val config = testConfig(jdk = null)
    val paths = KoltPaths("$testTempRoot/kolt_ensure_jdk_bins_failure")

    val result =
      ensureJdkBinsFromConfig(
        config,
        paths,
        ensureJdkBins = { _, _ -> Err(ToolchainError("download failed")) },
      )

    assertEquals(EXIT_BUILD_ERROR, result.getError())
  }
}

class FilterExistingDirsTest {

  @Test
  fun returnsAllPathsWhenAllExist() {
    val warnings = mutableListOf<String>()
    val result =
      filterExistingDirs(
        paths = listOf("a", "b"),
        kind = "test source",
        exists = { true },
        warn = { warnings.add(it) },
      )

    assertEquals(listOf("a", "b"), result)
    assertTrue(warnings.isEmpty())
  }

  @Test
  fun dropsMissingPathsAndWarnsForEach() {
    val warnings = mutableListOf<String>()
    val existing = setOf("a", "c")
    val result =
      filterExistingDirs(
        paths = listOf("a", "b", "c", "d"),
        kind = "test source",
        exists = { it in existing },
        warn = { warnings.add(it) },
      )

    assertEquals(listOf("a", "c"), result)
    assertEquals(
      listOf(
        "warning: test source directory \"b\" does not exist, skipping",
        "warning: test source directory \"d\" does not exist, skipping",
      ),
      warnings,
    )
  }

  @Test
  fun returnsEmptyAndWarnsForEachWhenAllMissing() {
    val warnings = mutableListOf<String>()
    val result =
      filterExistingDirs(
        paths = listOf("a", "b"),
        kind = "resource",
        exists = { false },
        warn = { warnings.add(it) },
      )

    assertTrue(result.isEmpty())
    assertEquals(
      listOf(
        "warning: resource directory \"a\" does not exist, skipping",
        "warning: resource directory \"b\" does not exist, skipping",
      ),
      warnings,
    )
  }

  @Test
  fun preservesOriginalOrder() {
    val warnings = mutableListOf<String>()
    val existing = setOf("b", "d")
    val result =
      filterExistingDirs(
        paths = listOf("a", "b", "c", "d"),
        kind = "test resource",
        exists = { it in existing },
        warn = { warnings.add(it) },
      )

    assertEquals(listOf("b", "d"), result)
  }
}

class CinteropNativeBuildIntegrationTest {

  @Test
  fun nativeConfigWithCinteropPassesKlibToLibraryAndLinkCommands() {
    val libcurlEntry =
      CinteropConfig(
        name = "libcurl",
        def = "src/nativeInterop/cinterop/libcurl.def",
        packageName = "libcurl",
      )
    val config = testConfig(name = "myapp", target = "linuxX64", cinterop = listOf(libcurlEntry))
    val paths = KoltPaths("/home/testuser")

    val cinteropCmd =
      cinteropCommand(
        entry = libcurlEntry,
        target = config.build.target,
        cinteropPath = paths.cinteropBin(config.kotlin.effectiveCompiler),
        konanDataDir = "/managed/konan data",
      )
    val klibPath = cinteropOutputKlibPath(libcurlEntry, target = config.build.target)

    assertEquals(paths.cinteropBin(config.kotlin.effectiveCompiler), cinteropCmd.args.first())
    assertEquals("build/linuxX64/libcurl.klib", klibPath)

    val libraryCmd =
      nativeLibraryCommand(config, klibs = listOf(klibPath), konanDataDir = "/managed/konan data")
    val libLIdx = libraryCmd.args.indexOf("-l")
    assertEquals("build/linuxX64/libcurl.klib", libraryCmd.args[libLIdx + 1])

    val linkCmd =
      nativeLinkCommand(
        config,
        main = "com.example.main",
        klibs = listOf(klibPath),
        konanDataDir = "/managed/konan data",
      )
    val linkLIdx = linkCmd.args.indexOf("-l")
    assertEquals("build/linuxX64/libcurl.klib", linkCmd.args[linkLIdx + 1])
    assertEquals("build/debug/linuxX64/myapp.kexe", linkCmd.outputPath)
  }

  @Test
  fun cinteropOutputKlibPathIsConsistentWithCinteropCommandOutputBase() {
    // cinterop tool appends .klib to -o automatically; cinteropCommand.outputPath omits it.
    val entry = CinteropConfig(name = "libcurl", def = "libcurl.def")

    val cmd = cinteropCommand(entry, target = "linuxX64", konanDataDir = "/managed/konan data")
    val klibPath = cinteropOutputKlibPath(entry, target = "linuxX64")

    assertEquals("${cmd.outputPath}.klib", klibPath)
  }

  @Test
  fun nativeConfigWithMultipleCinteropEntriesProducesAllKlibsInBuildCommands() {
    val libcurlEntry = CinteropConfig(name = "libcurl", def = "libcurl.def")
    val libsslEntry = CinteropConfig(name = "libssl", def = "libssl.def")
    val config = testConfig(target = "linuxX64", cinterop = listOf(libcurlEntry, libsslEntry))

    val klibPaths = config.cinterop.map { cinteropOutputKlibPath(it, target = config.build.target) }
    assertEquals(listOf("build/linuxX64/libcurl.klib", "build/linuxX64/libssl.klib"), klibPaths)

    val libraryCmd =
      nativeLibraryCommand(config, klibs = klibPaths, konanDataDir = "/managed/konan data")
    val lIndices = libraryCmd.args.indices.filter { libraryCmd.args[it] == "-l" }
    assertEquals(2, lIndices.size)
    assertEquals("build/linuxX64/libcurl.klib", libraryCmd.args[lIndices[0] + 1])
    assertEquals("build/linuxX64/libssl.klib", libraryCmd.args[lIndices[1] + 1])
  }
}

class RunNativeLinkWithIcFallbackTest {

  private class StubBackend(
    private val replies: List<Result<NativeCompileOutcome, NativeCompileError>>,
    private val loggedOutput: List<String> = emptyList(),
  ) : NativeCompilerBackend {
    val argsSeen = mutableListOf<List<String>>()
    val calls: Int
      get() = argsSeen.size

    override fun compile(
      args: List<String>,
      outputLog: String?,
    ): Result<NativeCompileOutcome, NativeCompileError> {
      if (outputLog != null) writeFileAsString(outputLog, loggedOutput.getOrElse(calls) { "" })
      val reply = replies[calls.coerceAtMost(replies.size - 1)]
      argsSeen += args
      return reply
    }
  }

  private val icArgs = listOf("-target", "linux_x64", "-Xenable-incremental-compilation")
  private val plainArgs = listOf("-target", "linux_x64")

  private fun freshMarker(): String = "${createTestTempDir("kolt-ic-off-")}/.ic-off"

  private fun logBeside(marker: String): String = "${marker.substringBeforeLast('/')}/ic-link.log"

  private val autoCacheArgs = listOf("-target", "linux_x64", "-Xauto-cache-from=/c")

  private fun autoCacheBeside(marker: String): NativeLinkAttempt =
    NativeLinkAttempt(
      autoCacheArgs,
      log = "${marker.substringBeforeLast('/')}/auto-cache-link.log",
      cacheDir = "${marker.substringBeforeLast('/')}/native-cache/2.5.0",
    )

  private fun linkWithAutoCache(
    backend: StubBackend,
    marker: String,
    events: MutableList<String> = mutableListOf(),
  ): Result<NativeCompileOutcome, NativeCompileError> =
    runNativeLinkWithIcFallback(
      backend = backend,
      icArgs = icArgs,
      autoCache = autoCacheBeside(marker),
      plainArgs = plainArgs,
      icOffMarker = marker,
      icLinkLog = logBeside(marker),
      stderrSink = { events += it },
      wipeCache = { events += "wipe" },
    )

  @Test
  fun compileAttemptForwardsSuccessfulStderrWithoutChangingOutcome() {
    val stderr = "warning: deprecated\n  source detail\n\nwarning: another warning"
    val outcome = NativeCompileOutcome(stderr)
    val backend = StubBackend(listOf(Ok(outcome)))
    val output = mutableListOf<String>()

    val result = runNativeCompileAttempt(backend, emptyList(), stderrSink = { output += it })

    assertEquals(listOf(stderr), output)
    assertEquals(outcome, result.get())
    assertEquals(1, backend.calls)
  }

  @Test
  fun failedAttemptAndFinalSummaryPrintDiagnosticsOnlyOnce() {
    val stderr = "warning: detail\nerror: unresolved symbol\n\n"
    val error = NativeCompileError.CompilationFailed(exitCode = 7, stderr = stderr)
    val backend = StubBackend(listOf(Err(error)))
    val output = mutableListOf<String>()

    val result = runNativeCompileAttempt(backend, emptyList(), stderrSink = { output += it })
    reportNativeCompileError(
      assertNotNull(result.getError()),
      "linking",
      sink = { output += it + "\n" },
    )

    assertEquals(listOf(stderr, "error: linking failed with exit code 7\n"), output)
    assertEquals(error, result.getError())
  }

  // The IC attempt's output is held back until kolt knows whether it retries;
  // a successful IC link must still show konanc's warnings.
  @Test
  fun successOnFirstCallShowsLoggedOutputAndSkipsWipeAndRetry() {
    val backend =
      StubBackend(
        listOf(Ok(NativeCompileOutcome(stderr = ""))),
        loggedOutput = listOf("warning: w\n"),
      )
    val marker = freshMarker()
    var wipeCalls = 0
    val output = mutableListOf<String>()

    val result =
      runNativeLinkWithIcFallback(
        backend = backend,
        icArgs = icArgs,
        plainArgs = plainArgs,
        icOffMarker = marker,
        icLinkLog = logBeside(marker),
        stderrSink = { output += it },
        wipeCache = { wipeCalls++ },
      )

    assertTrue(result.isOk)
    assertEquals(listOf(icArgs), backend.argsSeen)
    assertEquals(0, wipeCalls)
    assertEquals(listOf("warning: w\n"), output)
    assertFalse(fileExists(marker))
    assertFalse(fileExists(logBeside(marker)))
  }

  // #682: konanc can fail (or crash) building the per-library IC cache for a
  // dependency klib. Retrying with the same IC flags fails the same way.
  // #684: its output (hundreds of lines of IR dump) goes to a log, not the terminal.
  @Test
  fun icLinkFailureLogsOutputAndRetriesOnceWithoutIcFlags() {
    val backend =
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
          Ok(NativeCompileOutcome(stderr = "warning: retry\n")),
        ),
        loggedOutput = listOf("cache build failed\n"),
      )
    val marker = freshMarker()
    val log = logBeside(marker)
    val events = mutableListOf<String>()

    val result =
      runNativeLinkWithIcFallback(
        backend = backend,
        icArgs = icArgs,
        plainArgs = plainArgs,
        icOffMarker = marker,
        icLinkLog = log,
        stderrSink = { events += it },
        policy = ColorPolicy.Always,
        wipeCache = { events += "wipe" },
      )

    assertTrue(result.isOk)
    assertEquals(listOf(icArgs, plainArgs), backend.argsSeen)
    assertEquals(
      listOf(
        "wipe",
        "\u001B[36mnote:\u001B[0m incremental link failed (konanc exit code 1, output in $log); " +
          "retrying without the native IC cache\n",
        "warning: retry\n",
      ),
      events,
    )
    assertEquals("cache build failed\n", readFileAsString(log).get())
    assertEquals("warning: retry\n", result.get()?.stderr)
  }

  // Without the marker every build would pay for (and possibly crash in) the
  // doomed IC attempt before the plain link.
  @Test
  fun successfulPlainRetryKeepsIcOffForTheSameLinkArgs() {
    val marker = freshMarker()
    runNativeLinkWithIcFallback(
      backend =
        StubBackend(
          listOf(
            Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
            Ok(NativeCompileOutcome(stderr = "")),
          )
        ),
      icArgs = icArgs,
      plainArgs = plainArgs,
      icOffMarker = marker,
      icLinkLog = logBeside(marker),
      stderrSink = {},
      wipeCache = {},
    )
    val next = StubBackend(listOf(Ok(NativeCompileOutcome(stderr = ""))))
    val output = mutableListOf<String>()

    val result =
      runNativeLinkWithIcFallback(
        backend = next,
        icArgs = icArgs,
        plainArgs = plainArgs,
        icOffMarker = marker,
        icLinkLog = logBeside(marker),
        stderrSink = { output += it },
        wipeCache = { fail("IC-off link must not wipe the cache") },
      )

    assertTrue(result.isOk)
    assertEquals(listOf(plainArgs), next.argsSeen)
    assertEquals(emptyList(), output)
  }

  // A dependency or Kotlin upgrade changes the link args and may fix the
  // konanc cache bug, so IC gets another chance.
  @Test
  fun changedLinkArgsTryIcAgain() {
    val marker = freshMarker()
    linkWithAutoCache(
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
          Ok(NativeCompileOutcome(stderr = "")),
        )
      ),
      marker,
    )
    val upgradedIcArgs = icArgs + listOf("-l", "kotlinx-coroutines-core-1.12.0.klib")
    val backend = StubBackend(listOf(Ok(NativeCompileOutcome(stderr = ""))))

    runNativeLinkWithIcFallback(
      backend = backend,
      icArgs = upgradedIcArgs,
      autoCache = autoCacheBeside(marker),
      plainArgs = plainArgs,
      icOffMarker = marker,
      icLinkLog = logBeside(marker),
      stderrSink = {},
      wipeCache = {},
    )

    assertEquals(listOf(upgradedIcArgs), backend.argsSeen)
  }

  // #692: static library caches link ci-lap in ~11 s where an uncached link
  // takes ~33 s, so they come before the uncached link.
  @Test
  fun icLinkFailureRetriesWithAutoCacheBeforeLinkingUncached() {
    val backend =
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
          Ok(NativeCompileOutcome(stderr = "")),
        ),
        loggedOutput = listOf("cache build failed\n", "warning: from auto-cache\n"),
      )
    val marker = freshMarker()
    val events = mutableListOf<String>()

    val result = linkWithAutoCache(backend, marker, events)

    assertTrue(result.isOk)
    assertEquals(listOf(icArgs, autoCacheArgs), backend.argsSeen)
    assertEquals(
      listOf(
        "wipe",
        "note: incremental link failed (konanc exit code 1, output in ${logBeside(marker)}); " +
          "retrying with static library caches\n",
        "warning: from auto-cache\n",
      ),
      events,
    )
  }

  // konanc rejects a missing -Xauto-cache-dir outright, so a fresh machine
  // would never get static caches.
  @Test
  fun autoCacheAttemptCreatesTheCacheDirFirst() {
    val marker = freshMarker()
    val cacheDir = autoCacheBeside(marker).cacheDir!!
    val dirExistedAtCall = mutableListOf<Boolean>()
    val backend =
      object : NativeCompilerBackend {
        override fun compile(
          args: List<String>,
          outputLog: String?,
        ): Result<NativeCompileOutcome, NativeCompileError> {
          dirExistedAtCall += fileExists(cacheDir)
          return if (args == icArgs) Err(NativeCompileError.CompilationFailed(1, ""))
          else Ok(NativeCompileOutcome(stderr = ""))
        }
      }

    runNativeLinkWithIcFallback(
      backend = backend,
      icArgs = icArgs,
      autoCache = autoCacheBeside(marker),
      plainArgs = plainArgs,
      icOffMarker = marker,
      icLinkLog = logBeside(marker),
      stderrSink = {},
      wipeCache = {},
    )

    assertEquals(listOf(false, true), dirExistedAtCall)
  }

  // Otherwise a home dir without room for the cache repeats the failing IC
  // attempt on every build.
  @Test
  fun uncreatableCacheDirLinksUncachedAndRecordsIt() {
    val marker = freshMarker()
    val blocker = "${marker.substringBeforeLast('/')}/not-a-dir"
    writeFileAsString(blocker, "")
    val attempt =
      NativeLinkAttempt(autoCacheArgs, log = "$blocker.log", cacheDir = "$blocker/2.5.0")
    val backend =
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
          Ok(NativeCompileOutcome(stderr = "")),
        )
      )

    runNativeLinkWithIcFallback(
      backend = backend,
      icArgs = icArgs,
      autoCache = attempt,
      plainArgs = plainArgs,
      icOffMarker = marker,
      icLinkLog = logBeside(marker),
      stderrSink = {},
      wipeCache = {},
    )
    val next = StubBackend(listOf(Ok(NativeCompileOutcome(stderr = ""))))
    runNativeLinkWithIcFallback(
      backend = next,
      icArgs = icArgs,
      autoCache = attempt,
      plainArgs = plainArgs,
      icOffMarker = marker,
      icLinkLog = logBeside(marker),
      stderrSink = {},
      wipeCache = {},
    )

    assertEquals(listOf(icArgs, plainArgs), backend.argsSeen)
    assertEquals(listOf(plainArgs), next.argsSeen)
  }

  @Test
  fun successfulAutoCacheRetryStartsLaterBuildsFromAutoCache() {
    val marker = freshMarker()
    linkWithAutoCache(
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
          Ok(NativeCompileOutcome(stderr = "")),
        )
      ),
      marker,
    )
    val next = StubBackend(listOf(Ok(NativeCompileOutcome(stderr = ""))))
    val events = mutableListOf<String>()

    val result = linkWithAutoCache(next, marker, events)

    assertTrue(result.isOk)
    assertEquals(listOf(autoCacheArgs), next.argsSeen)
    assertEquals(emptyList(), events)
  }

  @Test
  fun autoCacheFailureFallsBackToUncachedLinkAndLaterBuildsStartThere() {
    val backend =
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
          Err(NativeCompileError.CompilationFailed(exitCode = 2, stderr = "")),
          Ok(NativeCompileOutcome(stderr = "")),
        ),
        loggedOutput = listOf("ic failed\n", "auto-cache failed\n"),
      )
    val marker = freshMarker()
    val autoCacheLog = autoCacheBeside(marker).log
    val events = mutableListOf<String>()

    val result = linkWithAutoCache(backend, marker, events)

    assertTrue(result.isOk)
    assertEquals(listOf(icArgs, autoCacheArgs, plainArgs), backend.argsSeen)
    assertEquals(
      "note: link with static library caches failed (konanc exit code 2, output in " +
        "$autoCacheLog); retrying without caches\n",
      events.last(),
    )
    assertEquals("auto-cache failed\n", readFileAsString(autoCacheLog).get())

    val next = StubBackend(listOf(Ok(NativeCompileOutcome(stderr = ""))))
    linkWithAutoCache(next, marker)
    assertEquals(listOf(plainArgs), next.argsSeen)
  }

  // A genuine link error (e.g. a missing `main`) fails without IC too; that
  // must not switch IC off.
  @Test
  fun plainRetryFailureSurfacesRetryErrorAndKeepsIcOn() {
    val backend =
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "")),
          Err(NativeCompileError.CompilationFailed(exitCode = 2, stderr = "warning: repeated\n")),
        ),
        loggedOutput = listOf("warning: repeated\n"),
      )
    val marker = freshMarker()
    val log = logBeside(marker)
    val output = mutableListOf<String>()

    val result =
      runNativeLinkWithIcFallback(
        backend = backend,
        icArgs = icArgs,
        plainArgs = plainArgs,
        icOffMarker = marker,
        icLinkLog = log,
        stderrSink = { output += it },
        wipeCache = {},
      )

    val err = assertIs<NativeCompileError.CompilationFailed>(result.getError())
    reportNativeCompileError(err, "linking", sink = { output += it + "\n" })
    assertEquals(
      listOf(
        "note: incremental link failed (konanc exit code 1, output in $log); " +
          "retrying without the native IC cache\n",
        "warning: repeated\n",
        "error: linking failed with exit code 2\n",
      ),
      output,
    )
    assertFalse(fileExists(marker))
  }

  // BackendUnavailable / InternalMisuse / NoCommand are handled upstream by
  // FallbackNativeCompilerBackend or are unrecoverable; only CompilationFailed
  // can come from IC cache generation. Nothing follows them, so the logged
  // output is all the user gets.
  @Test
  fun nonCompilationFailedErrorsShowLoggedOutputAndSkipWipeAndRetry() {
    val errors: List<NativeCompileError> =
      listOf(
        NativeCompileError.BackendUnavailable.SignalKilled,
        NativeCompileError.BackendUnavailable.Other("subprocess popen failed"),
        NativeCompileError.NoCommand,
        NativeCompileError.InternalMisuse("socket path too long"),
      )
    for (err in errors) {
      val backend = StubBackend(listOf(Err(err)), loggedOutput = listOf("konanc said\n"))
      val marker = freshMarker()
      var wipeCalls = 0
      val output = mutableListOf<String>()

      val result =
        runNativeLinkWithIcFallback(
          backend = backend,
          icArgs = icArgs,
          plainArgs = plainArgs,
          icOffMarker = marker,
          icLinkLog = logBeside(marker),
          stderrSink = { output += it },
          wipeCache = { wipeCalls++ },
        )

      assertEquals(err, result.getError(), "error=$err")
      assertEquals(1, backend.calls, "error=$err")
      assertEquals(0, wipeCalls, "error=$err")
      assertEquals(listOf("konanc said\n"), output, "error=$err")
    }
  }
}

class NativeIcCacheLocationTest {

  // `doClean` removes BUILD_DIR wholesale, so the IC cache is wiped
  // transitively. A refactor that moves .ic-cache outside BUILD_DIR
  // would silently break the "wiped by kolt clean" contract.
  @Test
  fun icCacheLivesUnderBuildDir() {
    val cacheDir =
      kolt.build.nativeIcCacheDir(
        kolt.testConfig(name = "ic-app", target = "linuxX64"),
        kolt.build.Profile.Debug,
      )
    assertTrue(
      cacheDir.startsWith("${kolt.build.BUILD_DIR}/"),
      "nativeIcCacheDir=$cacheDir must live under BUILD_DIR=${kolt.build.BUILD_DIR}",
    )
  }
}

// The JVM compile passes FILES as free source args (expandKotlinSources),
// unlike native which passes dirs. So the gated -Xcommon-sources must be
// file-granular and a subset of the free-arg files (ADR 0035 §4). Only the main
// CompileRequest uses this helper; JVM test compilation stays single-platform.
class JvmMultiPlatformArgsTest {

  private fun splitConfig() =
    testConfig(
      sources = listOf("src/commonMain"),
      target = "linuxX64",
      targets =
        mapOf(
          "linuxX64" to BuildTargetConfig(sources = listOf("src/linuxMain")),
          "macosArm64" to BuildTargetConfig(sources = listOf("src/darwinMain")),
        ),
    )

  @Test
  fun splitEmitsMultiPlatformAndFileGranularCommonSources() {
    val commonFiles = listOf("/p/src/commonMain/A.kt", "/p/src/commonMain/B.kt")

    val args = jvmMultiPlatformArgs(splitConfig(), commonFiles)

    assertEquals(
      listOf(
        "-Xmulti-platform",
        "-Xcommon-sources=/p/src/commonMain/A.kt",
        "-Xcommon-sources=/p/src/commonMain/B.kt",
      ),
      args,
    )
  }

  // The -Xcommon-sources entries must be a subset of the supplied (expanded)
  // common files — konanc/kotlinc reject a common-source path not present in
  // the free args.
  @Test
  fun commonSourcesAreSubsetOfSuppliedFiles() {
    val commonFiles = listOf("/p/src/commonMain/A.kt", "/p/src/commonMain/B.kt")

    val commonSourcePaths =
      jvmMultiPlatformArgs(splitConfig(), commonFiles)
        .filter { it.startsWith("-Xcommon-sources=") }
        .map { it.removePrefix("-Xcommon-sources=") }

    assertTrue(commonFiles.containsAll(commonSourcePaths))
  }

  @Test
  fun nonSplitEmitsNoFlags() {
    val args = jvmMultiPlatformArgs(testConfig(target = "jvm"), listOf("/p/src/A.kt"))

    assertEquals(emptyList(), args)
  }
}
