package kolt.infra

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.ESRCH
import platform.posix.errno
import platform.posix.kill

// ESRCH means no process bears this pid → safe to reclaim. A 0 return (alive)
// or EPERM (exists but signalling is denied) both mean "do not touch"; any
// other errno is treated conservatively as still-present.
@OptIn(ExperimentalForeignApi::class)
internal actual fun isProcessDead(pid: Int): Boolean {
  if (kill(pid, 0) == 0) return false
  return errno == ESRCH
}
