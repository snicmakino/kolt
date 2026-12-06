package kolt.cli

import com.github.michaelbull.result.getOrElse
import kolt.infra.currentWorkingDirectory
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.eprintln
import kolt.infra.executeCommand
import kolt.infra.fileExists
import kolt.infra.readFileAsString
import kolt.infra.readFileBytes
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

class DaemonJvmTargetIT {
  @Test
  fun changingJvmTargetRebuildsUnchangedSourcesThroughTheDaemon() {
    if (!daemonAvailable()) return
    withFixture { fixture, kolt ->
      writeConfig(fixture, "17")
      runBuild(fixture, kolt)
      assertDaemonUsed(fixture)
      assertEquals(61, classMajor(fixture))
      writeConfig(fixture, "25")
      runBuild(fixture, kolt)
      assertDaemonUsed(fixture)
      assertEquals(69, classMajor(fixture))
    }
  }

  @Test
  fun daemonAndSubprocessEmitTheSameDefaultAndExplicitJvmTargets() {
    if (!daemonAvailable()) return
    for ((target, major) in listOf(null to 69, "17" to 61)) {
      withFixture { fixture, kolt ->
        writeConfig(fixture, target)
        runBuild(fixture, kolt, "--no-daemon")
        val subprocessMajor = classMajor(fixture)
        assertEquals(major, subprocessMajor)
        removeDirectoryRecursive("$fixture/build").getOrElse { error("remove build: $it") }
        runBuild(fixture, kolt)
        assertDaemonUsed(fixture)
        assertEquals(subprocessMajor, classMajor(fixture), "jvm_target=$target")
      }
    }
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun daemonAvailable(): Boolean {
    val jar = getenv("KOLT_DAEMON_JAR")?.toKString()
    if (jar.isNullOrEmpty()) {
      eprintln("DaemonJvmTargetIT: skipped (set KOLT_DAEMON_JAR to a daemon thin jar)")
      return false
    }
    assertTrue(fileExists(jar), "KOLT_DAEMON_JAR must exist")
    return true
  }

  private fun withFixture(test: (String, String) -> Unit) {
    val kolt = "${currentWorkingDirectory()}/build/debug/${detectHostTarget()}/kolt.kexe"
    assertTrue(fileExists(kolt), "run kolt build before the daemon integration test")
    val fixture = createTestTempDir("kolt-jvm-target-")
    try {
      ensureDirectoryRecursive("$fixture/src").getOrElse { error("mkdir src: $it") }
      writeFileAsString("$fixture/src/Target.kt", "class Target\n").getOrElse {
        error("write source: $it")
      }
      test(fixture, kolt)
    } finally {
      executeCommand(
        listOf("bash", "-c", "cd \"\$1\" && \"\$2\" daemon stop", "bash", fixture, kolt)
      )
      removeDirectoryRecursive(fixture)
    }
  }

  private fun writeConfig(fixture: String, target: String?) {
    val targetLine = target?.let { "jvm_target = \"$it\"" } ?: ""
    writeFileAsString(
        "$fixture/kolt.toml",
        """
      name = "jvm-target"
      version = "0.0.1"
      kind = "lib"
      [kotlin]
      version = "2.5.0"
      [build]
      target = "jvm"
      $targetLine
      sources = ["src"]
      """
          .trimIndent(),
      )
      .getOrElse { error("write config: $it") }
  }

  private fun runBuild(fixture: String, kolt: String, vararg args: String) {
    val result =
      executeCommand(
        listOf(
          "bash",
          "-c",
          "cd \"\$1\" && shift && \"\$@\" > stdout 2> stderr",
          "bash",
          fixture,
          kolt,
          "build",
        ) + args,
        extraEnv = mapOf("KOLT_JVM_DAEMON_TRACE" to "1"),
      )
    result.getOrElse { error("build failed: $it\n${stderr(fixture)}") }
  }

  private fun stderr(fixture: String): String =
    readFileAsString("$fixture/stderr").getOrElse { error("read stderr: $it") }

  private fun assertDaemonUsed(fixture: String) {
    val stderr = stderr(fixture)
    assertTrue("scope=Main receive end status=ok" in stderr, "no daemon response: $stderr")
    assertFalse("falling back" in stderr, "daemon fell back: $stderr")
  }

  private fun classMajor(fixture: String): Int {
    val bytes =
      readFileBytes("$fixture/build/classes/Target.class").getOrElse { error("read class: $it") }
    return ((bytes[6].toInt() and 255) shl 8) or (bytes[7].toInt() and 255)
  }
}
