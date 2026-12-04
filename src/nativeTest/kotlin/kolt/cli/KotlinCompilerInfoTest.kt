package kolt.cli

import kolt.config.KoltPaths
import kolt.config.KotlinSection
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KotlinCompilerInfoTest {
  @Test
  fun infoReportsTheEligibleInstalledSubprocessCompiler() {
    val paths = KoltPaths("fixture")
    val config = testConfig().copy(kotlin = KotlinSection("2.4.0", compiler = "2.5.0"))
    for ((host, image) in listOf("linuxX64" to true, "macosArm64" to false)) {
      val info =
        kotlinInfoFor(config, paths, paths.home, verbose = true, host = host, exists = { true })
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
    val paths = KoltPaths("fixture")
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
    val paths = KoltPaths("fixture")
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
}
