package kolt.infra

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import platform.windows.AssignProcessToJobObject
import platform.windows.CREATE_SUSPENDED
import platform.windows.CloseHandle
import platform.windows.CreateJobObjectW
import platform.windows.CreateProcessW
import platform.windows.HANDLE
import platform.windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION
import platform.windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
import platform.windows.JobObjectExtendedLimitInformation
import platform.windows.PROCESS_INFORMATION
import platform.windows.ResumeThread
import platform.windows.STARTUPINFOW
import platform.windows.SetInformationJobObject
import platform.windows.TerminateJobObject
import platform.windows.TerminateProcess
import platform.windows.WAIT_OBJECT_0
import platform.windows.WaitForSingleObject

@OptIn(ExperimentalForeignApi::class)
internal actual class WatchedProcess(val hProcess: HANDLE, val hJob: HANDLE)

@OptIn(ExperimentalForeignApi::class)
internal actual fun spawnWatchedProcess(args: List<String>): WatchedProcess? {
  val hJob = CreateJobObjectW(null, null) ?: return null

  return memScoped {
    // KILL_ON_JOB_CLOSE terminates the whole child tree when the job handle is
    // closed or terminated, which is how the group control contract is met.
    val limits = alloc<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>()
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE.convert()
    if (SetInformationJobObject(
        hJob,
        JobObjectExtendedLimitInformation,
        limits.ptr,
        sizeOf<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>().convert(),
      ) == 0
    ) {
      CloseHandle(hJob)
      return@memScoped null
    }

    // lpCommandLine may be mutated in place by CreateProcessW, so it must be a
    // writable UTF-16 buffer rather than a read-only String marshal.
    val commandLine = allocWideString(joinToWindowsCommandLine(args))
    val startupInfo = alloc<STARTUPINFOW>()
    startupInfo.cb = sizeOf<STARTUPINFOW>().convert()
    val processInfo = alloc<PROCESS_INFORMATION>()

    val launched =
      CreateProcessW(
        null,
        commandLine,
        null,
        null,
        0,
        CREATE_SUSPENDED.convert(),
        null,
        null,
        startupInfo.ptr,
        processInfo.ptr,
      ) != 0
    if (!launched) {
      CloseHandle(hJob)
      return@memScoped null
    }

    val hProcess =
      processInfo.hProcess
        ?: run {
          CloseHandle(hJob)
          return@memScoped null
        }
    val hThread =
      processInfo.hThread
        ?: run {
          CloseHandle(hProcess)
          CloseHandle(hJob)
          return@memScoped null
        }

    // Assign before the child runs: a suspended start closes the race where a
    // descendant spawns and escapes the job between create and assign.
    if (AssignProcessToJobObject(hJob, hProcess) == 0) {
      // The suspended child is outside the job, so closing the job cannot reap
      // it; terminate it directly and report spawn failure (null contract).
      TerminateProcess(hProcess, 1u)
      CloseHandle(hThread)
      CloseHandle(hProcess)
      CloseHandle(hJob)
      return@memScoped null
    }
    ResumeThread(hThread)
    CloseHandle(hThread)

    WatchedProcess(hProcess, hJob)
  }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun terminateWatchedProcess(process: WatchedProcess) {
  // Forceful-only: Windows has no SIGTERM analogue, so there is no graceful
  // pre-kill step to escalate from.
  TerminateJobObject(process.hJob, 1u)
  CloseHandle(process.hProcess)
  CloseHandle(process.hJob)
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun hasWatchedProcessExited(process: WatchedProcess): Boolean {
  val exited = WaitForSingleObject(process.hProcess, 0u) == WAIT_OBJECT_0
  // Release on the terminal state to match the reap-on-exit contract of the
  // POSIX actual: the WatchedProcess must not be reused after this returns true.
  if (exited) {
    CloseHandle(process.hProcess)
    CloseHandle(process.hJob)
  }
  return exited
}

@OptIn(ExperimentalForeignApi::class)
private fun MemScope.allocWideString(value: String): CPointer<UShortVar> {
  val buffer = allocArray<UShortVar>(value.length + 1)
  for (index in value.indices) {
    buffer[index] = value[index].code.toUShort()
  }
  buffer[value.length] = 0u
  return buffer
}
