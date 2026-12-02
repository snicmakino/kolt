package kolt.infra

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.TimeSource

class WatchedProcessTest {

  @Test
  fun spawnReturnsNonNullAndProcessIsAliveThenTerminates() {
    val process = spawnWatchedProcess(listOf("/bin/sh", "-c", "sleep 10"))
    assertNotNull(process, "spawnWatchedProcess returned null for a valid command")

    // A freshly spawned long-running process must not report as exited.
    assertFalse(
      hasWatchedProcessExited(process),
      "long-running process reported as exited immediately after spawn",
    )

    // terminate blocks on the final waitpid, so a clean return means the
    // group was killed and reaped without racing on exit detection.
    terminateWatchedProcess(process)
  }

  @Test
  fun quickExitIsDetectedByPolling() {
    val process = spawnWatchedProcess(listOf("/bin/sh", "-c", "exit 0"))
    assertNotNull(process, "spawnWatchedProcess returned null for a valid command")

    val deadline = TimeSource.Monotonic.markNow().plus(Duration.parse("2s"))
    var exited = false
    while (!deadline.hasPassedNow()) {
      if (hasWatchedProcessExited(process)) {
        exited = true
        break
      }
      platform.posix.usleep(20_000u)
    }
    assertTrue(exited, "quick-exit process was never detected as exited")
  }
}
