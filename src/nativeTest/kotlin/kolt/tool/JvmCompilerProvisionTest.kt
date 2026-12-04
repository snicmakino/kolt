package kolt.tool

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import kolt.config.KoltPaths
import kolt.config.KotlinSection
import kolt.tool.testfixture.x86V3CpuInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JvmCompilerProvisionTest {
  private val paths = KoltPaths("fixture")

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
        provisionImage = { version, _ ->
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
          provisionImage = { _, _ -> Err(ToolchainError(reason)) },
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
          provisionImage = { _, _ -> Ok("image") },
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
        provisionImage = { _, _ ->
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
