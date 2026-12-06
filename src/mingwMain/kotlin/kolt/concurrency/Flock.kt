package kolt.concurrency

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toCPointer
import platform.posix.EIO
import platform.posix.EWOULDBLOCK
import platform.posix._get_osfhandle
import platform.posix._set_errno
import platform.windows.ERROR_LOCK_VIOLATION
import platform.windows.GetLastError
import platform.windows.HANDLE
import platform.windows.LOCKFILE_EXCLUSIVE_LOCK
import platform.windows.LOCKFILE_FAIL_IMMEDIATELY
import platform.windows.LockFileEx
import platform.windows.OVERLAPPED
import platform.windows.UnlockFileEx

// flock(2) over Win32 byte-range locks. Lock the whole file (MAXDWORD:MAXDWORD)
// to match flock's whole-file semantics. The kolt protocol constants LOCK_EX/
// LOCK_NB/LOCK_UN are reinterpreted here as LockFileEx/UnlockFileEx operations.
// Compile-correctness first; runtime semantics verified by #531's Windows CI.
@OptIn(ExperimentalForeignApi::class)
internal actual fun flock(fd: Int, operation: Int): Int {
  val handle: HANDLE = _get_osfhandle(fd).toLong().toCPointer() ?: run {
    _set_errno(EIO)
    return -1
  }
  // Whole-file range: low + high words both maximal.
  val bytesLow: UInt = 0xFFFFFFFFu
  val bytesHigh: UInt = 0xFFFFFFFFu
  memScoped {
    // Zeroed OVERLAPPED: Offset = 0, OffsetHigh = 0, hEvent = null → lock from byte 0.
    val ov = alloc<OVERLAPPED>()
    if (operation and LOCK_UN != 0) {
      if (UnlockFileEx(handle, 0u, bytesLow, bytesHigh, ov.ptr) != 0) return 0
      _set_errno(EIO)
      return -1
    }
    // Lock path: ProjectLock always passes LOCK_EX or LOCK_NB → exclusive,
    // fail-immediately (non-blocking).
    val dwFlags = (LOCKFILE_EXCLUSIVE_LOCK or LOCKFILE_FAIL_IMMEDIATELY).convert<UInt>()
    if (LockFileEx(handle, dwFlags, 0u, bytesLow, bytesHigh, ov.ptr) != 0) return 0
    // Preserve ProjectLock's isWouldBlock(errno) non-blocking detection: a lock
    // conflict must surface as EWOULDBLOCK, exactly like flock(2) with LOCK_NB.
    if (GetLastError() == ERROR_LOCK_VIOLATION.convert<UInt>()) {
      _set_errno(EWOULDBLOCK)
    } else {
      _set_errno(EIO)
    }
    return -1
  }
}

internal actual val NO_INHERIT_OPEN_FLAG: Int = platform.posix.O_NOINHERIT
