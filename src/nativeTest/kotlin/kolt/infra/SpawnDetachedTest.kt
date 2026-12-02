package kolt.infra

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.testfixture.testTempRoot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpawnDetachedTest {

  private val scratch = "$testTempRoot/kolt_spawn_detached_test"

  @AfterTest
  fun cleanup() {
    deleteFile("$scratch.log")
    deleteFile("$scratch.marker")
  }

  @Test
  fun emptyArgsIsRejectedBeforeFork() {
    val err = spawnDetached(emptyList()).getError()
    assertEquals(ProcessError.EmptyArgs, err)
  }

  @Test
  fun spawnRunsGrandchildAndReturnsOkImmediately() {
    val marker = "$scratch.marker"
    val result =
      if (isWindowsHost)
        spawnDetached(listOf("cmd.exe", "/d", "/c", "echo", "ok"), logPath = marker)
      else spawnDetached(listOf("/bin/sh", "-c", "echo ok > \"$marker\""))
    assertNull(result.getError(), "spawn failed: ${result.getError()}")
    // Poll up to 2 seconds for the detached write. CI jitter on
    // busy runners can push fork+exec latency past a few hundred
    // milliseconds, so a tight budget flakes.
    val deadline = kotlin.time.TimeSource.Monotonic.markNow().plus(kotlin.time.Duration.parse("2s"))
    while (readFileAsString(marker).get()?.trim() != "ok") {
      if (deadline.hasPassedNow()) break
      platform.posix.usleep(20_000u)
    }
    assertEquals("ok", readFileAsString(marker).get()?.trim())
  }

  @Test
  fun logPathCapturesStdoutAndStderrOfGrandchild() {
    val logPath = "$scratch.log"
    deleteFile(logPath)
    val result =
      spawnDetached(
        if (isWindowsHost)
          listOf("cmd.exe", "/d", "/c", "echo", "stdout-mark&echo", "stderr-mark", "1>&2")
        else listOf("/bin/sh", "-c", "echo stdout-mark; echo stderr-mark 1>&2"),
        logPath = logPath,
      )
    assertNull(result.getError(), "spawn failed: ${result.getError()}")
    val deadline = kotlin.time.TimeSource.Monotonic.markNow().plus(kotlin.time.Duration.parse("2s"))
    while (true) {
      if (fileExists(logPath)) {
        val content = readFileAsString(logPath).get() ?: ""
        if (content.contains("stdout-mark") && content.contains("stderr-mark")) return
      }
      if (deadline.hasPassedNow()) break
      platform.posix.usleep(20_000u)
    }
    val content = readFileAsString(logPath).get() ?: "<missing>"
    error("log capture failed. content so far:\n$content")
  }

  // extraEnv lets callers inject NO_COLOR=1 (or similar) into a detached
  // grandchild without contaminating the parent env. Verify the grandchild
  // observes the entry by writing it through to a log file.
  @Test
  fun extraEnvIsVisibleInGrandchildEnvironment() {
    val logPath = "$scratch.log"
    deleteFile(logPath)
    val result =
      spawnDetached(
        if (isWindowsHost) listOf("cmd.exe", "/d", "/c", "echo", "NO_COLOR=%NO_COLOR%")
        else listOf("/bin/sh", "-c", "echo NO_COLOR=\$NO_COLOR"),
        logPath = logPath,
        extraEnv = mapOf("NO_COLOR" to "1"),
      )
    assertNull(result.getError(), "spawn failed: ${result.getError()}")
    val deadline = kotlin.time.TimeSource.Monotonic.markNow().plus(kotlin.time.Duration.parse("2s"))
    while (true) {
      if (fileExists(logPath)) {
        val content = readFileAsString(logPath).get() ?: ""
        if (content.contains("NO_COLOR=1")) return
      }
      if (deadline.hasPassedNow()) break
      platform.posix.usleep(20_000u)
    }
    val content = readFileAsString(logPath).get() ?: "<missing>"
    error("extraEnv not propagated. log so far:\n$content")
  }
}
