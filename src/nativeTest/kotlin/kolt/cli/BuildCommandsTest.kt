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
import kolt.infra.testfixture.testTempRoot
import kolt.testConfig
import kolt.tool.JdkBins
import kolt.tool.ToolchainError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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
    private val replies: List<Result<NativeCompileOutcome, NativeCompileError>>
  ) : NativeCompilerBackend {
    var calls: Int = 0
      private set

    override fun compile(args: List<String>): Result<NativeCompileOutcome, NativeCompileError> {
      val reply = replies[calls.coerceAtMost(replies.size - 1)]
      calls++
      return reply
    }
  }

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

  @Test
  fun successOnFirstCallSkipsWipeAndRetry() {
    val backend = StubBackend(listOf(Ok(NativeCompileOutcome(stderr = ""))))
    var wipeCalls = 0
    val output = mutableListOf<String>()

    val result =
      runNativeLinkWithIcFallback(
        backend = backend,
        args = listOf("-target", "linux_x64"),
        stderrSink = { output += it },
        wipeCache = {
          wipeCalls++
          true
        },
      )

    assertTrue(result.isOk)
    assertEquals(1, backend.calls)
    assertEquals(0, wipeCalls)
    assertEquals(emptyList(), output)
  }

  @Test
  fun compilationFailedTriggersWipeAndSingleRetrySucceeds() {
    val backend =
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "stale cache")),
          Ok(NativeCompileOutcome(stderr = "warning: retry\n")),
        )
      )
    var wipeCalls = 0
    val events = mutableListOf<String>()

    val result =
      runNativeLinkWithIcFallback(
        backend = backend,
        args = listOf("-target", "linux_x64"),
        stderrSink = { events += it },
        wipeCache = {
          events += "wipe"
          wipeCalls++
          true
        },
      )

    assertTrue(result.isOk)
    assertEquals(2, backend.calls)
    assertEquals(1, wipeCalls)
    assertEquals(
      listOf(
        "stale cache",
        "wipe",
        "note: cleared native IC cache; retrying link\n",
        "warning: retry\n",
      ),
      events,
    )
    assertEquals("warning: retry\n", result.get()?.stderr)
  }

  @Test
  fun retryFailureSurfacesRetryErrorNotOriginal() {
    val backend =
      StubBackend(
        listOf(
          Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "warning: repeated\n")),
          Err(NativeCompileError.CompilationFailed(exitCode = 2, stderr = "warning: repeated\n")),
        )
      )

    val output = mutableListOf<String>()
    val result =
      runNativeLinkWithIcFallback(
        backend = backend,
        args = listOf("-target", "linux_x64"),
        stderrSink = { output += it },
        wipeCache = { true },
      )

    val err = assertIs<NativeCompileError.CompilationFailed>(result.getError())
    assertEquals(2, err.exitCode)
    assertEquals(2, backend.calls)
    reportNativeCompileError(err, "linking", sink = { output += it + "\n" })
    assertEquals(
      listOf(
        "warning: repeated\n",
        "note: cleared native IC cache; retrying link\n",
        "warning: repeated\n",
        "error: linking failed with exit code 2\n",
      ),
      output,
    )
  }

  // BackendUnavailable / InternalMisuse / NoCommand never reach here as
  // the retry target, because they are either fallback-eligible (and
  // handled by FallbackNativeCompilerBackend upstream) or genuinely
  // unrecoverable. Only CompilationFailed can be cache-stale.
  @Test
  fun nonCompilationFailedErrorsSkipWipeAndRetry() {
    val errors: List<NativeCompileError> =
      listOf(
        NativeCompileError.BackendUnavailable.ForkFailed,
        NativeCompileError.BackendUnavailable.Other("subprocess popen failed"),
        NativeCompileError.NoCommand,
        NativeCompileError.InternalMisuse("socket path too long"),
      )
    for (err in errors) {
      val backend = StubBackend(listOf(Err(err)))
      var wipeCalls = 0

      val result =
        runNativeLinkWithIcFallback(
          backend = backend,
          args = listOf("-target", "linux_x64"),
          wipeCache = {
            wipeCalls++
            true
          },
        )

      assertEquals(err, result.getError(), "error=$err")
      assertEquals(1, backend.calls, "error=$err")
      assertEquals(0, wipeCalls, "error=$err")
    }
  }

  @Test
  fun wipeFailureSkipsRetryAndReturnsOriginalError() {
    val backend =
      StubBackend(
        listOf(Err(NativeCompileError.CompilationFailed(exitCode = 1, stderr = "stale cache")))
      )

    val output = mutableListOf<String>()
    val result =
      runNativeLinkWithIcFallback(
        backend = backend,
        args = listOf("-target", "linux_x64"),
        stderrSink = { output += it },
        wipeCache = { false },
      )

    val err = assertIs<NativeCompileError.CompilationFailed>(result.getError())
    assertEquals(1, err.exitCode)
    assertEquals(1, backend.calls)
    reportNativeCompileError(err, "linking", sink = { output += it + "\n" })
    assertEquals(listOf("stale cache", "error: linking failed with exit code 1\n"), output)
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
// file-granular and a subset of the free-arg files (ADR 0035 §4). The build /
// test CompileRequest assembly in doBuild / doTest feeds the already-expanded
// common files to this pure helper, which is the single point asserted here
// because the inline assembly itself needs a live FS + JDK.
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
