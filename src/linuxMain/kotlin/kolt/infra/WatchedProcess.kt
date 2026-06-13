package kolt.infra

import kotlinx.cinterop.*
import platform.posix.*

internal actual class WatchedProcess(val pid: Int)

@OptIn(ExperimentalForeignApi::class)
internal actual fun spawnWatchedProcess(args: List<String>): WatchedProcess? {
  val pid = fork()
  if (pid < 0) return null
  if (pid == 0) {
    setpgid(0, 0)
    memScoped {
      val argv = allocArray<CPointerVar<ByteVar>>(args.size + 1)
      for (i in args.indices) {
        argv[i] = args[i].cstr.ptr
      }
      argv[args.size] = null
      execvp(args[0], argv)
      _exit(127)
    }
  }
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
