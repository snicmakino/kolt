package kolt.cli

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.ProcessError
import kolt.infra.currentWorkingDirectory
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.eprintln
import kolt.infra.executeCommand
import kolt.infra.fileExists
import kolt.infra.readFileAsString
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kolt.tool.detectHostTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

class DaemonMultiplatformIT {
  @Test
  fun splitMainSourcesCompileThroughTheDaemonLikeTheSubprocess() {
    if (!daemonAvailable()) return
    withFixture { fixture, kolt ->
      write(fixture, "common/Name.kt", "expect fun platformName(): String\n")
      write(fixture, "common/Number.kt", "expect fun platformNumber(): Int\n")
      write(
        fixture,
        "jvm/Platform.kt",
        "actual fun platformName(): String = \"JVM\"\nactual fun platformNumber(): Int = 42\n",
      )
      run(fixture, kolt, "build", "--no-daemon")
      assertTrue(fileExists("$fixture/build/classes/PlatformKt.class"))
      removeDirectoryRecursive("$fixture/build").getOrElse { error("remove build: $it") }
      run(fixture, kolt, "build")
      assertDaemonUsed(fixture, "Main")
      assertTrue(fileExists("$fixture/build/classes/PlatformKt.class"))
    }
  }

  @Test
  fun splitMainApiAndFriendAccessWorkFromOrdinaryTests() {
    if (!daemonAvailable()) return
    withFixture { fixture, kolt ->
      write(fixture, "common/Common.kt", "expect fun platformValue(): Int\n")
      write(
        fixture,
        "jvm/Platform.kt",
        "actual fun platformValue(): Int = 42\ninternal fun secret(): Int = platformValue()\n",
      )
      write(
        fixture,
        "jvmTest/PlatformTest.kt",
        """
          import kotlin.test.Test
          import kotlin.test.assertEquals
          class PlatformTest {
            @Test fun checksPlatform() { assertEquals(42, secret()); assertEquals(42, platformValue()) }
          }
        """
          .trimIndent(),
      )
      run(fixture, kolt, "test")
      assertDaemonUsed(fixture, "Main")
      assertDaemonUsed(fixture, "Test")
      assertTrue("1 tests successful" in read(fixture, "stdout"), read(fixture, "stdout"))
    }
  }

  @Test
  fun testExpectActualIsRejectedOnBothCompilerPaths() {
    if (!daemonAvailable()) return
    withFixture { fixture, kolt ->
      write(fixture, "common/Common.kt", "fun commonValue(): Int = 42\n")
      write(fixture, "jvm/Platform.kt", "internal fun platformValue(): Int = commonValue()\n")
      write(
        fixture,
        "commonTest/CommonTest.kt",
        """
          import kotlin.test.Test
          import kotlin.test.assertEquals
          expect fun testPlatformValue(): Int
          class CommonTest {
            @Test fun checksPlatform() { assertEquals(42, testPlatformValue()) }
          }
        """
          .trimIndent(),
      )
      write(
        fixture,
        "jvmTest/PlatformTest.kt",
        "actual fun testPlatformValue(): Int = platformValue()\n",
      )
      run(fixture, kolt, "test", "--no-daemon", expectedExit = 1)
      assertTrue("only in multiplatform projects" in read(fixture, "stderr"))
      removeDirectoryRecursive("$fixture/build").getOrElse { error("remove build: $it") }
      run(fixture, kolt, "test", expectedExit = 1)
      assertDaemonUsed(fixture, "Main")
      assertDaemonUsed(fixture, "Test")
      assertTrue("only in multiplatform projects" in read(fixture, "stderr"))
    }
  }

  @Test
  fun emptyCommonSplitReportsMissingExpectLikeTheSubprocess() {
    if (!daemonAvailable()) return
    withFixture { fixture, kolt ->
      write(fixture, "common/.keep", "")
      write(fixture, "jvm/Platform.kt", "actual fun platformName(): String = \"JVM\"\n")
      run(fixture, kolt, "build", "--no-daemon", expectedExit = 1)
      val missingExpect = "has no corresponding 'expect' declaration"
      assertTrue(missingExpect in read(fixture, "stderr"), read(fixture, "stderr"))
      run(fixture, kolt, "build", expectedExit = 1)
      assertDaemonUsed(fixture, "Main")
      assertTrue(missingExpect in read(fixture, "stderr"), read(fixture, "stderr"))
    }
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun daemonAvailable(): Boolean {
    val jar = getenv("KOLT_DAEMON_JAR")?.toKString()
    if (jar.isNullOrEmpty()) {
      eprintln("DaemonMultiplatformIT: skipped (set KOLT_DAEMON_JAR to a daemon thin jar)")
      return false
    }
    assertTrue(fileExists(jar), "KOLT_DAEMON_JAR must exist")
    return true
  }

  private fun withFixture(test: (String, String) -> Unit) {
    val kolt = "${currentWorkingDirectory()}/build/debug/${detectHostTarget()}/kolt.kexe"
    assertTrue(fileExists(kolt), "run kolt build before the daemon integration test")
    val fixture = createTestTempDir("kolt-multiplatform-")
    try {
      write(
        fixture,
        "kolt.toml",
        """
          name = "multiplatform"
          version = "0.0.1"
          kind = "lib"
          [kotlin]
          version = "2.5.0"
          [build]
          target = "jvm"
          sources = ["common"]
          test_sources = ["commonTest"]
          [build.targets.jvm]
          sources = ["jvm"]
          test_sources = ["jvmTest"]
        """
          .trimIndent(),
      )
      test(fixture, kolt)
    } finally {
      executeCommand(
        listOf("bash", "-c", "cd \"\$1\" && \"\$2\" daemon stop", "bash", fixture, kolt)
      )
      removeDirectoryRecursive(fixture)
    }
  }

  private fun write(fixture: String, path: String, content: String) {
    ensureDirectoryRecursive("$fixture/$path".substringBeforeLast('/')).getOrElse {
      error("mkdir: $it")
    }
    writeFileAsString("$fixture/$path", content).getOrElse { error("write $path: $it") }
  }

  private fun run(fixture: String, kolt: String, vararg args: String, expectedExit: Int = 0) {
    val outcome =
      executeCommand(
        listOf(
          "bash",
          "-c",
          "cd \"\$1\" && shift && \"\$@\" > stdout 2> stderr",
          "bash",
          fixture,
          kolt,
        ) + args,
        extraEnv = mapOf("KOLT_JVM_DAEMON_TRACE" to "1"),
      )
    if (expectedExit == 0) {
      outcome.getOrElse {
        error("kolt ${args.joinToString(" ")} failed: $it\n${read(fixture, "stderr")}")
      }
    } else {
      assertEquals(
        ProcessError.NonZeroExit(expectedExit),
        outcome.getError(),
        read(fixture, "stderr"),
      )
    }
  }

  private fun read(fixture: String, path: String): String =
    readFileAsString("$fixture/$path").getOrElse { error("read $path: $it") }

  private fun assertDaemonUsed(fixture: String, scope: String) {
    val stderr = read(fixture, "stderr")
    assertTrue("scope=$scope receive end status=ok" in stderr, "no daemon response: $stderr")
    assertFalse("falling back" in stderr, "daemon fell back: $stderr")
  }
}
