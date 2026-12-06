package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import kolt.config.KoltPaths
import kolt.config.KotlinSection
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kolt.testConfig
import kolt.tool.ToolchainError
import kolt.tool.ensureJvmCompilerBin
import kolt.tool.testfixture.x86V3CpuInfo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BuildCommandsCompilerTest {
  private val root = createTestTempDir("kolt_compiler_test_")

  @AfterTest
  fun cleanup() {
    removeDirectoryRecursive(root)
  }

  @Test
  fun mainAndTestCompilationShareOneProvisioningAttemptAndWarning() {
    for (mainNeedsCompile in listOf(true, false)) {
      val paths = KoltPaths(root)
      val config = testConfig().copy(kotlin = KotlinSection("2.5.0"))
      var imageRequests = 0
      val warnings = mutableListOf<String>()
      val provision = { kotlin: KotlinSection, p: KoltPaths, daemon: Boolean ->
        ensureJvmCompilerBin(
          kotlin,
          p,
          daemon,
          host = "linuxX64",
          readCpuInfo = { Ok(x86V3CpuInfo()) },
          readGlibcVersion = { "2.34" },
          provisionImage = { _, _, _ ->
            imageRequests++
            Err(ToolchainError("offline"))
          },
          provisionJvm = { _, _ -> Ok("jvm") },
          warningSink = warnings::add,
        )
      }
      val mainCompiler =
        if (mainNeedsCompile) provision(config.kotlin, paths, false).get() else null
      val built = BuildResult(config, classpath = null, jvmCompilerBin = mainCompiler)
      assertEquals("jvm", ensureTestCompilerBin(built, paths, false, provision).get())
      assertEquals(1, imageRequests, "mainNeedsCompile=$mainNeedsCompile")
      assertEquals(1, warnings.size, "mainNeedsCompile=$mainNeedsCompile")
    }
  }
}
