package kolt.infra

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.windows.CloseHandle
import platform.windows.ERROR_INVALID_PARAMETER
import platform.windows.GetLastError
import platform.windows.OpenProcess
import platform.windows.SYNCHRONIZE
import platform.windows.WAIT_OBJECT_0
import platform.windows.WaitForSingleObject

// OpenProcess + wait-probe. Compile-correctness first; runtime semantics
// (Windows .staging cleanup) verified by #531's Windows CI.
@OptIn(ExperimentalForeignApi::class)
internal actual fun isProcessDead(pid: Int): Boolean {
  val handle = OpenProcess(SYNCHRONIZE.convert(), 0, pid.convert())
  if (handle == null) {
    // ERROR_INVALID_PARAMETER → no such pid → dead; other errors (e.g.
    // ACCESS_DENIED) → conservatively not-dead.
    return GetLastError() == ERROR_INVALID_PARAMETER.convert()
  }
  val signaled = WaitForSingleObject(handle, 0u) == WAIT_OBJECT_0
  CloseHandle(handle)
  return signaled
}
