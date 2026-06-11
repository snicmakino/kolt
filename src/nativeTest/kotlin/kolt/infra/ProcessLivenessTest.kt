package kolt.infra

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.getpid

class ProcessLivenessTest {
  // Own live process must not be reported dead.
  @OptIn(ExperimentalForeignApi::class)
  @Test
  fun ownProcessIsNotDead() {
    assertFalse(isProcessDead(getpid()))
  }

  // A high-but-in-range pid yields ESRCH (no such process), which is the
  // reclaimable case. Int.MAX_VALUE / out-of-range pids would return EINVAL
  // and be treated conservatively as alive, so they are avoided here.
  @Test
  fun nonexistentProcessIsDead() {
    assertTrue(isProcessDead(999_999))
  }
}
