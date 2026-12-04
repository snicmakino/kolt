package kolt.infra

import kotlinx.cinterop.*
import platform.posix.*
import spawn.KOLT_SPAWN_NEW_PROCESS_GROUP

internal actual class WatchedProcess(val pid: Int)

@OptIn(ExperimentalForeignApi::class)
internal actual fun spawnWatchedProcess(args: List<String>): WatchedProcess? {
  val pid = forkExec(args, emptyMap(), KOLT_SPAWN_NEW_PROCESS_GROUP)
  if (pid < 0) return null
  setpgid(pid, pid)
  return WatchedProcess(pid)
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun terminateWatchedProcess(process: WatchedProcess) {
  val pid = process.pid
  kill(-pid, SIGTERM)
  for (i in 0 until 5) {
    usleep(100_000u)
    memScoped {
      val status = alloc<IntVar>()
      val ret = waitpid(pid, status.ptr, WNOHANG)
      if (ret > 0) return
      if (ret < 0) return // ECHILD — already reaped
    }
  }
  // Escalate to SIGKILL when the group ignored SIGTERM within the grace window.
  kill(-pid, SIGKILL)
  memScoped {
    val status = alloc<IntVar>()
    waitpid(pid, status.ptr, 0)
  }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun hasWatchedProcessExited(process: WatchedProcess): Boolean {
  memScoped {
    val status = alloc<IntVar>()
    val ret = waitpid(process.pid, status.ptr, WNOHANG)
    return ret != 0
  }
}
