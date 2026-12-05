package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import kolt.config.KoltPaths
import kolt.config.KotlinSection
import kolt.infra.DownloadError
import kolt.infra.WriteFailed
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kolt.tool.testfixture.x86V3CpuInfo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class JvmCompilerProvisionTest {
  private val root = createTestTempDir("kolt_compiler_test_")

  @AfterTest
  fun cleanup() {
    removeDirectoryRecursive(root)
  }

  private val paths = KoltPaths(root)

  @Test
  fun aFailureRecordWriteErrorWarnsWithoutPreventingJvmFallback() {
    assertTrue(ensureDirectoryRecursive("${paths.kotlincPath("2.5.0")}/bin").isOk)
    assertTrue(writeFileAsString(paths.kotlincBin("2.5.0"), "installed").isOk)
    val warnings = mutableListOf<String>()
    var failedWritePath = ""
    val deps =
      KotlincImageInstallDeps(
        download = { url, _, _ -> Err(DownloadError.NetworkError(url, "offline")) },
        write = { path, _ ->
          failedWritePath = path
          Err(WriteFailed(path))
        },
      )
    val result =
      ensureJvmCompilerBin(
        KotlinSection("2.5.0"),
        paths,
        requireJvmLibraries = false,
        host = "linuxX64",
        readCpuInfo = { Ok(x86V3CpuInfo()) },
        readGlibcVersion = { "2.34" },
        provisionImage = { version, p, retry ->
          ensureKotlincImageBin(version, p, deps, warningSink = warnings::add, retryFailed = retry)
        },
        warningSink = warnings::add,
      )
    assertEquals(paths.kotlincBin("2.5.0"), result.get())
    assertEquals(2, warnings.size)
    assertTrue("could not remember" in warnings.first())
    assertTrue("could not write $failedWritePath" in warnings.first())
    assertTrue("offline" in warnings.last())
    assertTrue(!fileExists(paths.kotlincImageFailurePath("2.5.0")))
  }

  @Test
  fun failureRecordsFollowTheEffectiveCompilerRatherThanTheLanguageVersion() {
    val downloads = mutableListOf<String>()
    for (version in listOf("2.5.0", "2.5.10")) {
      assertTrue(ensureDirectoryRecursive("${paths.kotlincPath(version)}/bin").isOk)
      assertTrue(writeFileAsString(paths.kotlincBin(version), "installed").isOk)
    }
    for (settings in
      listOf(
        KotlinSection("2.5.0"),
        KotlinSection("2.4.0", compiler = "2.5.0"),
        KotlinSection("2.4.0", compiler = "2.5.10"),
        KotlinSection("2.5.0"),
      )) {
      val deps =
        KotlincImageInstallDeps(
          download = { url, _, _ ->
            downloads.add(settings.effectiveCompiler)
            Err(DownloadError.NetworkError(url, "offline"))
          }
        )
      assertEquals(
        paths.kotlincBin(settings.effectiveCompiler),
        ensureJvmCompilerBin(
            settings,
            paths,
            requireJvmLibraries = false,
            host = "linuxX64",
            readCpuInfo = { Ok(x86V3CpuInfo()) },
            readGlibcVersion = { "2.34" },
            provisionImage = { version, p, retry ->
              ensureKotlincImageBin(version, p, deps, retryFailed = retry)
            },
            warningSink = {},
          )
          .get(),
      )
    }
    assertEquals(listOf("2.5.0", "2.5.10"), downloads)
  }

  @Test
  fun anExplicitFailedRetryKeepsSuppressingLaterAutomaticAttempts() {
    val root = createTestTempDir("kolt_image_retry_")
    val store = KoltPaths(root)
    var downloads = 0
    try {
      assertTrue(ensureDirectoryRecursive("${store.kotlincPath("2.5.0")}/bin").isOk)
      assertTrue(writeFileAsString(store.kotlincBin("2.5.0"), "installed").isOk)
      for (retry in listOf(false, true, false)) {
        val deps =
          KotlincImageInstallDeps(
            download = { url, _, _ ->
              if (retry) assertTrue(fileExists(store.kotlincImageFailurePath("2.5.0")))
              downloads++
              Err(DownloadError.NetworkError(url, "offline"))
            }
          )
        assertEquals(
          store.kotlincBin("2.5.0"),
          ensureJvmCompilerBin(
              KotlinSection("2.5.0"),
              store,
              requireJvmLibraries = true,
              host = "linuxX64",
              readCpuInfo = { Ok(x86V3CpuInfo()) },
              readGlibcVersion = { "2.34" },
              retryImage = retry,
              provisionImage = { version, p, retryFailed ->
                ensureKotlincImageBin(version, p, deps, retryFailed = retryFailed)
              },
              warningSink = {},
            )
            .get(),
        )
        assertTrue(fileExists(store.kotlincImageFailurePath("2.5.0")))
      }
      assertEquals(2, downloads)
    } finally {
      removeDirectoryRecursive(root)
    }
  }

  @Test
  fun aRememberedImageFailureSkipsDownloadsWithFreshDependencies() {
    val root = createTestTempDir("kolt_image_failure_")
    val store = KoltPaths(root)
    val warnings = mutableListOf<String>()
    var downloads = 0
    try {
      assertTrue(ensureDirectoryRecursive("${store.kotlincPath("2.5.0")}/bin").isOk)
      assertTrue(writeFileAsString(store.kotlincBin("2.5.0"), "installed JVM launcher").isOk)
      repeat(2) { invocation ->
        val deps =
          KotlincImageInstallDeps(
            download = { url, _, _ ->
              if (invocation > 0) fail("remembered failure must skip every image download")
              downloads++
              Err(DownloadError.NetworkError(url, "offline"))
            }
          )
        warnings.clear()
        val result =
          ensureJvmCompilerBin(
            KotlinSection("2.5.0"),
            store,
            requireJvmLibraries = false,
            host = "linuxX64",
            readCpuInfo = { Ok(x86V3CpuInfo()) },
            readGlibcVersion = { "2.34" },
            provisionImage = { version, p, retry ->
              ensureKotlincImageBin(
                version,
                p,
                deps,
                warningSink = warnings::add,
                retryFailed = retry,
              )
            },
            warningSink = warnings::add,
          )
        assertEquals(store.kotlincBin("2.5.0"), result.get())
        assertEquals(1, warnings.size)
        if (invocation > 0) {
          assertTrue("skipped" in warnings.single())
          assertTrue("2.5.0" in warnings.single())
          assertTrue("kolt toolchain install" in warnings.single())
          assertTrue(warnings.single().startsWith("subprocess compiler uses JVM launcher:"))
        }
      }
      assertEquals(1, downloads)
      assertTrue(fileExists(store.kotlincImageFailurePath("2.5.0")))
    } finally {
      removeDirectoryRecursive(root)
    }
  }

  @Test
  fun anEligibleImageOnlyCompileDoesNotProvisionTheJvmToolchain() {
    var jvmRequests = 0
    val warnings = mutableListOf<String>()
    val settings = KotlinSection("2.4.0", compiler = "2.5.0", plugins = mapOf("custom" to false))
    val result =
      ensureJvmCompilerBin(
        settings,
        paths,
        requireJvmLibraries = false,
        host = "linuxX64",
        readCpuInfo = { Ok(x86V3CpuInfo()) },
        readGlibcVersion = { "2.34" },
        provisionImage = { version, _, _ ->
          assertEquals("2.5.0", version)
          Ok("image")
        },
        provisionJvm = { _, _ ->
          jvmRequests++
          Ok("jvm")
        },
        warningSink = warnings::add,
      )
    assertEquals("image", result.get())
    assertEquals(0, jvmRequests)
    assertTrue(warnings.isEmpty())
  }

  @Test
  fun imageProvisioningFailuresSelectTheJvmWithOneReasonLine() {
    for (reason in
      listOf("download failed", "checksum mismatch", "extraction failed\npartial archive")) {
      val warnings = mutableListOf<String>()
      val result =
        ensureJvmCompilerBin(
          KotlinSection("2.5.0"),
          paths,
          requireJvmLibraries = false,
          host = "linuxX64",
          readCpuInfo = { Ok(x86V3CpuInfo()) },
          readGlibcVersion = { "2.34" },
          provisionImage = { _, _, _ -> Err(ToolchainError(reason)) },
          provisionJvm = { _, _ -> Ok("jvm") },
          warningSink = warnings::add,
        )
      assertEquals("jvm", result.get())
      assertEquals(1, warnings.size)
      assertTrue(reason.lineSequence().first() in warnings.single())
      assertTrue('\n' !in warnings.single())
    }
  }

  @Test
  fun daemonLibraryProvisioningIsAttemptedWithoutMakingTheImageDependOnItsSuccess() {
    for (available in listOf(true, false)) {
      var jvmRequests = 0
      val warnings = mutableListOf<String>()
      val result =
        ensureJvmCompilerBin(
          KotlinSection("2.5.0"),
          paths,
          requireJvmLibraries = true,
          host = "linuxX64",
          readCpuInfo = { Ok(x86V3CpuInfo()) },
          readGlibcVersion = { "2.34" },
          provisionImage = { _, _, _ -> Ok("image") },
          provisionJvm = { _, _ ->
            jvmRequests++
            if (available) Ok("jvm") else Err(ToolchainError("daemon libraries unavailable"))
          },
          warningSink = warnings::add,
        )
      assertEquals(1, jvmRequests)
      assertEquals("image", result.get())
      assertEquals(if (available) 0 else 1, warnings.size)
    }
  }

  @Test
  fun anIneligibleHostUsesTheJvmWithoutImageProvisioningOrWarnings() {
    var imageRequests = 0
    val warnings = mutableListOf<String>()
    val result =
      ensureJvmCompilerBin(
        KotlinSection("2.5.0"),
        paths,
        requireJvmLibraries = false,
        host = "macosArm64",
        provisionImage = { _, _, _ ->
          imageRequests++
          Ok("image")
        },
        provisionJvm = { _, _ -> Ok("jvm") },
        warningSink = warnings::add,
      )
    assertEquals("jvm", result.get())
    assertEquals(0, imageRequests)
    assertTrue(warnings.isEmpty())
  }
}
