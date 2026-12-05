package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import kolt.config.KoltPaths
import kolt.config.KotlinSection
import kolt.infra.OpenFailed
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.fileExists
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kolt.testConfig
import kolt.tool.ensureJvmCompilerBin
import kolt.tool.testfixture.x86V3CpuInfo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KotlinCompilerInfoTest {
  private val root = createTestTempDir("kolt_compiler_test_")

  @AfterTest
  fun cleanup() {
    removeDirectoryRecursive(root)
  }

  @Test
  fun infoReportsTheRememberedJvmFallbackWithoutProvisioning() {
    val paths = KoltPaths(root)
    val marker = paths.kotlincImageFailurePath("2.5.0")
    assertTrue(ensureDirectoryRecursive(marker.substringBeforeLast('/')).isOk)
    assertTrue(writeFileAsString(marker, "1\n2.5.0\n").isOk)
    assertTrue(ensureDirectoryRecursive(paths.kotlincBin("2.5.0").substringBeforeLast('/')).isOk)
    assertTrue(writeFileAsString(paths.kotlincBin("2.5.0"), "JVM launcher").isOk)
    val info =
      kotlinInfoFor(
        testConfig().copy(kotlin = KotlinSection("2.4.0", compiler = "2.5.0")),
        paths,
        root,
        verbose = true,
        host = "linuxX64",
        readCpuInfo = { Ok(x86V3CpuInfo()) },
        readGlibcVersion = { "2.34" },
      )
    assertEquals("daemon; subprocess: JVM launcher", info.mode)
    assertEquals(abbreviateHomePath(paths.kotlincBin("2.5.0"), root), info.path)
    assertTrue("kolt toolchain install" in info.subprocessFallbackReason.orEmpty())
    assertFalse(fileExists(paths.kotlincImagePath("2.5.0")))
    val snapshot = InfoSnapshot("test", null, null, null, info, null, "linuxX64", null)
    assertTrue("JVM launcher" in formatInfo(snapshot, verbose = true))
    assertTrue("JVM launcher" in formatInfoJson(snapshot))
  }

  @Test
  fun infoPrefersACompleteImageOverARememberedFailure() {
    val paths = KoltPaths(root)
    val marker = paths.kotlincImageFailurePath("2.5.0")
    assertTrue(ensureDirectoryRecursive(marker.substringBeforeLast('/')).isOk)
    assertTrue(writeFileAsString(marker, "1\n2.5.0\n").isOk)
    val imageFiles =
      listOf(
          "bin/kotlinc-native-image.sh",
          "bin/kotlinc-native-image",
          "lib/compiler.jar",
          "lib/kotlin-stdlib.jar",
        )
        .map { "${paths.kotlincImagePath("2.5.0")}/$it" }
        .toSet()
    val info =
      kotlinInfoFor(
        testConfig().copy(kotlin = KotlinSection("2.5.0")),
        paths,
        root,
        verbose = true,
        host = "linuxX64",
        exists = { it in imageFiles || fileExists(it) },
        readCpuInfo = { Ok(x86V3CpuInfo()) },
        readGlibcVersion = { "2.34" },
      )
    assertEquals("daemon; subprocess: native image", info.mode)
    assertEquals(abbreviateHomePath(paths.kotlincImageBin("2.5.0"), root), info.path)
    assertNull(info.subprocessFallbackReason)
    assertTrue(fileExists(marker))
  }

  @Test
  fun infoReportsTheEligibleInstalledSubprocessCompiler() {
    val paths = KoltPaths(root)
    val config = testConfig().copy(kotlin = KotlinSection("2.4.0", compiler = "2.5.0"))
    for ((host, image) in listOf("linuxX64" to true, "macosArm64" to false)) {
      val info =
        kotlinInfoFor(
          config,
          paths,
          paths.home,
          verbose = true,
          host = host,
          exists = { true },
          readCpuInfo = { Ok(x86V3CpuInfo()) },
          readGlibcVersion = { "2.34" },
        )
      val selected = if (image) "native image" else "JVM launcher"
      val expectedPath = if (image) paths.kotlincImageBin("2.5.0") else paths.kotlincBin("2.5.0")
      assertEquals("daemon; subprocess: $selected", info.mode)
      assertEquals(abbreviateHomePath(expectedPath, paths.home), info.path)
      assertEquals("2.5.0", info.version)
      assertEquals("2.4.0", info.requestedVersion)
    }
  }

  @Test
  fun incompleteInstallationsNeverExposeACompilerPathInTextOrJson() {
    val paths = KoltPaths(root)
    val config = testConfig().copy(kotlin = KotlinSection("2.5.0"))
    for ((host, existing) in
      listOf(
        "linuxX64" to emptySet<String>(),
        "linuxX64" to setOf(paths.kotlincImageBin("2.5.0")),
        "macosArm64" to emptySet<String>(),
      )) {
      val info =
        kotlinInfoFor(
          config,
          paths,
          paths.home,
          verbose = true,
          host = host,
          exists = existing::contains,
          readCpuInfo = { Ok(x86V3CpuInfo()) },
          readGlibcVersion = { "2.34" },
        )
      assertNull(info.path)
      val snapshot = InfoSnapshot("test", null, null, null, info, null, host, null)
      assertTrue("(not installed)" in formatInfo(snapshot))
      assertTrue("(not installed)" in formatInfo(snapshot, verbose = true))
      assertFalse("compilerPath" in formatInfoJson(snapshot))
    }
  }

  @Test
  fun nativeProjectsReportKonancWithoutRequiringTheJvmToolchain() {
    val paths = KoltPaths(root)
    val config =
      testConfig().let {
        it.copy(kotlin = KotlinSection("2.5.0"), build = it.build.copy(target = "linuxX64"))
      }
    val info =
      kotlinInfoFor(
        config,
        paths,
        paths.home,
        verbose = true,
        host = "linuxX64",
        exists = { it == paths.konancBin("2.5.0") },
      )
    assertEquals(abbreviateHomePath(paths.konancBin("2.5.0"), paths.home), info.path)
  }

  @Test
  fun nativeCompiler23KeepsItsOwnDaemonBaseline() {
    val paths = KoltPaths(root)
    val config =
      testConfig().let {
        it.copy(kotlin = KotlinSection("2.3.20"), build = it.build.copy(target = "linuxX64"))
      }
    val info =
      kotlinInfoFor(config, paths, paths.home, verbose = true, host = "linuxX64", exists = { true })
    assertEquals("daemon", info.mode)
    assertEquals("2.3.0", info.daemonBaseline)
    assertNull(info.subprocessFallbackReason)
  }

  @Test
  fun unsupportedCpuFeaturesSilentlySelectTheJvmForProvisioningAndInfo() {
    val paths = KoltPaths(root)
    val config = testConfig().copy(kotlin = KotlinSection("2.5.0"))
    val supported = x86V3CpuInfo()
    val flags = supported.substringAfter("flags : ").trim().split(' ')
    val missingFeatureCases =
      flags.map { flag ->
        Ok("processor : 0\nflags : ${flags.filter { it != flag }.joinToString(" ")}\n")
      }
    val cases =
      listOf(Ok(supported) to true) +
        (missingFeatureCases +
            listOf(
              Ok(""),
              Ok("processor : 0\n"),
              Ok(supported + "\nprocessor : 1\nflags : sse sse2\n"),
              Ok(supported + "\nprocessor : 1\n"),
              Err(OpenFailed("cpuinfo")),
            ))
          .map { it to false }
    for ((cpuInfo, eligible) in cases) {
      var imageRequests = 0
      val warnings = mutableListOf<String>()
      val readCpuInfo = { _: String -> cpuInfo }
      val compiler =
        ensureJvmCompilerBin(
          config.kotlin,
          paths,
          requireJvmLibraries = false,
          host = "linuxX64",
          readCpuInfo = readCpuInfo,
          readGlibcVersion = { "2.34" },
          provisionImage = { _, _, _ ->
            imageRequests++
            Ok("image")
          },
          provisionJvm = { _, _ -> Ok("jvm") },
          warningSink = warnings::add,
        )
      assertEquals(if (eligible) "image" else "jvm", compiler.get(), cpuInfo.toString())
      assertEquals(if (eligible) 1 else 0, imageRequests)
      assertTrue(warnings.isEmpty())
      val info =
        kotlinInfoFor(
          config,
          paths,
          paths.home,
          verbose = true,
          host = "linuxX64",
          exists = { true },
          readCpuInfo = readCpuInfo,
          readGlibcVersion = { "2.34" },
        )
      assertEquals(
        "daemon; subprocess: ${if (eligible) "native image" else "JVM launcher"}",
        info.mode,
      )
      val expected = if (eligible) paths.kotlincImageBin("2.5.0") else paths.kotlincBin("2.5.0")
      assertEquals(abbreviateHomePath(expected, paths.home), info.path)
    }
  }

  @Test
  fun incompatibleLibcSilentlySelectsTheJvmForProvisioningAndInfo() {
    val paths = KoltPaths(root)
    val config = testConfig().copy(kotlin = KotlinSection("2.5.0"))
    for ((version, eligible) in
      listOf(
        null to false,
        "" to false,
        "unknown" to false,
        "2.9" to false,
        "2.31" to false,
        "2.33" to false,
        "2.34" to true,
        "2.34.1" to true,
        "2.41" to true,
        "3.0" to true,
      )) {
      var imageRequests = 0
      val warnings = mutableListOf<String>()
      val compiler =
        ensureJvmCompilerBin(
          config.kotlin,
          paths,
          requireJvmLibraries = false,
          host = "linuxX64",
          readCpuInfo = { Ok(x86V3CpuInfo()) },
          readGlibcVersion = { version },
          provisionImage = { _, _, _ ->
            imageRequests++
            Ok("image")
          },
          provisionJvm = { _, _ -> Ok("jvm") },
          warningSink = warnings::add,
        )
      assertEquals(if (eligible) "image" else "jvm", compiler.get(), "glibc=$version")
      assertEquals(if (eligible) 1 else 0, imageRequests)
      assertTrue(warnings.isEmpty())
      val info =
        kotlinInfoFor(
          config,
          paths,
          paths.home,
          verbose = true,
          host = "linuxX64",
          exists = { true },
          readCpuInfo = { Ok(x86V3CpuInfo()) },
          readGlibcVersion = { version },
        )
      assertEquals(
        "daemon; subprocess: ${if (eligible) "native image" else "JVM launcher"}",
        info.mode,
      )
      val expected = if (eligible) paths.kotlincImageBin("2.5.0") else paths.kotlincBin("2.5.0")
      assertEquals(abbreviateHomePath(expected, paths.home), info.path)
    }
  }
}
