package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix._pclose
import platform.posix._popen
import platform.posix.fgets
import platform.windows.CREATE_NEW_PROCESS_GROUP
import platform.windows.CREATE_UNICODE_ENVIRONMENT
import platform.windows.CloseHandle
import platform.windows.CreateFileW
import platform.windows.CreateProcessW
import platform.windows.DETACHED_PROCESS
import platform.windows.FILE_APPEND_DATA
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GENERIC_READ
import platform.windows.GENERIC_WRITE
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetExitCodeProcess
import platform.windows.GetStdHandle
import platform.windows.INFINITE
import platform.windows.OPEN_ALWAYS
import platform.windows.PROCESS_INFORMATION
import platform.windows.SECURITY_ATTRIBUTES
import platform.windows.STARTF_USESTDHANDLES
import platform.windows.STARTUPINFOW
import platform.windows.STD_INPUT_HANDLE
import platform.windows.WAIT_OBJECT_0
import platform.windows.WaitForSingleObject

@OptIn(ExperimentalForeignApi::class)
actual fun executeCommand(
  args: List<String>,
  extraEnv: Map<String, String>,
): Result<Int, ProcessError> {
  if (args.isEmpty()) return Err(ProcessError.EmptyArgs)

  return memScoped {
    val startupInfo = alloc<STARTUPINFOW>()
    startupInfo.cb = sizeOfStartupInfo()
    val processInfo = alloc<PROCESS_INFORMATION>()

    if (!createChildProcess(args, extraEnv, 0u, startupInfo, processInfo)) {
      return@memScoped Err(ProcessError.ForkFailed)
    }
    waitAndReap(processInfo)
  }
}

@OptIn(ExperimentalForeignApi::class)
actual fun executeCommandQuiet(args: List<String>): Result<Int, ProcessError> {
  if (args.isEmpty()) return Err(ProcessError.EmptyArgs)

  return memScoped {
    val nul =
      openInheritableFile(
        "NUL",
        GENERIC_WRITE.convert(),
        OPEN_ALWAYS.convert(),
      ) ?: return@memScoped Err(ProcessError.ForkFailed)

    val startupInfo = alloc<STARTUPINFOW>()
    startupInfo.cb = sizeOfStartupInfo()
    startupInfo.dwFlags = STARTF_USESTDHANDLES.convert()
    // STARTF_USESTDHANDLES makes all three std handles significant; inherit the
    // parent's stdin to match the POSIX path, which leaves stdin untouched.
    startupInfo.hStdInput = GetStdHandle(STD_INPUT_HANDLE.convert())
    startupInfo.hStdOutput = nul
    startupInfo.hStdError = nul
    val processInfo = alloc<PROCESS_INFORMATION>()

    val launched = createChildProcess(args, extraEnv = emptyMap(), 0u, startupInfo, processInfo)
    CloseHandle(nul)
    if (!launched) {
      return@memScoped Err(ProcessError.ForkFailed)
    }
    waitAndReap(processInfo)
  }
}

@OptIn(ExperimentalForeignApi::class)
actual fun executeAndCapture(command: String): Result<String, ProcessError> {
  // popen/pclose are absent on the mingw CRT; only the underscore-prefixed
  // variants exist.
  val fp = _popen(command, "r") ?: return Err(ProcessError.PopenFailed)
  val output = StringBuilder()
  memScoped {
    val buffer = allocArray<ByteVar>(4096)
    while (true) {
      val line = fgets(buffer, 4096, fp) ?: break
      output.append(line.toKString())
    }
  }
  // On Windows _pclose returns the child's exit code directly, not a POSIX
  // status word, so no WIFEXITED/WEXITSTATUS-style decode is needed.
  val exitCode = _pclose(fp)
  return when {
    exitCode == 0 -> Ok(output.toString())
    // _pclose returns -1 when it cannot retrieve the child's status; that is a
    // wait failure, not a genuine non-zero exit.
    exitCode == -1 -> Err(ProcessError.WaitFailed)
    else -> Err(ProcessError.NonZeroExit(exitCode))
  }
}

@OptIn(ExperimentalForeignApi::class)
actual fun spawnDetached(
  args: List<String>,
  logPath: String?,
  extraEnv: Map<String, String>,
): Result<Unit, ProcessError> {
  if (args.isEmpty()) return Err(ProcessError.EmptyArgs)

  return memScoped {
    // Match the POSIX detach: stdin from NUL, stdout/stderr to the log file (or
    // NUL when no log path). A detached daemon must not touch the parent console.
    val stdinHandle =
      openInheritableFile(
        "NUL",
        GENERIC_READ.convert(),
        OPEN_ALWAYS.convert(),
      ) ?: return@memScoped Err(ProcessError.ForkFailed)
    val outHandle =
      if (logPath != null) {
        openInheritableFile(logPath, FILE_APPEND_DATA.convert(), OPEN_ALWAYS.convert())
      } else {
        openInheritableFile("NUL", GENERIC_WRITE.convert(), OPEN_ALWAYS.convert())
      }
    if (outHandle == null) {
      CloseHandle(stdinHandle)
      return@memScoped Err(ProcessError.ForkFailed)
    }

    val startupInfo = alloc<STARTUPINFOW>()
    startupInfo.cb = sizeOfStartupInfo()
    startupInfo.dwFlags = STARTF_USESTDHANDLES.convert()
    startupInfo.hStdInput = stdinHandle
    startupInfo.hStdOutput = outHandle
    startupInfo.hStdError = outHandle
    val processInfo = alloc<PROCESS_INFORMATION>()

    val flags = (DETACHED_PROCESS or CREATE_NEW_PROCESS_GROUP).toUInt()
    val launched = createChildProcess(args, extraEnv, flags, startupInfo, processInfo)
    CloseHandle(stdinHandle)
    CloseHandle(outHandle)
    if (!launched) {
      return@memScoped Err(ProcessError.ForkFailed)
    }
    // The parent does not wait: Ok(Unit) means the launch was issued, not
    // that the daemon is up (callers confirm via socket polling).
    CloseHandle(processInfo.hProcess)
    CloseHandle(processInfo.hThread)
    Ok(Unit)
  }
}

// CreateProcessW's cb field is the byte size of STARTUPINFOW.
@OptIn(ExperimentalForeignApi::class)
private fun MemScope.sizeOfStartupInfo(): UInt = sizeOf<STARTUPINFOW>().convert()

@OptIn(ExperimentalForeignApi::class)
private fun MemScope.createChildProcess(
  args: List<String>,
  extraEnv: Map<String, String>,
  extraFlags: UInt,
  startupInfo: STARTUPINFOW,
  processInfo: PROCESS_INFORMATION,
): Boolean {
  // lpCommandLine may be mutated in place by CreateProcessW, so it must be a
  // writable UTF-16 buffer rather than a read-only String marshal.
  val commandLine = allocWideString(joinToWindowsCommandLine(args))
  val environment = allocEnvironmentBlock(extraEnv)

  val flags = (extraFlags or CREATE_UNICODE_ENVIRONMENT.toUInt())
  return CreateProcessW(
    null,
    commandLine,
    null,
    null,
    1,
    flags,
    environment,
    null,
    startupInfo.ptr,
    processInfo.ptr,
  ) != 0
}

@OptIn(ExperimentalForeignApi::class)
private fun waitAndReap(processInfo: PROCESS_INFORMATION): Result<Int, ProcessError> {
  if (WaitForSingleObject(processInfo.hProcess, INFINITE) != WAIT_OBJECT_0) {
    CloseHandle(processInfo.hProcess)
    CloseHandle(processInfo.hThread)
    return Err(ProcessError.WaitFailed)
  }
  return memScoped {
    val exitCode = alloc<UIntVar>()
    val queried = GetExitCodeProcess(processInfo.hProcess, exitCode.ptr) != 0
    CloseHandle(processInfo.hProcess)
    CloseHandle(processInfo.hThread)
    if (!queried) {
      Err(ProcessError.WaitFailed)
    } else {
      val code = exitCode.value.toInt()
      if (code == 0) Ok(0) else Err(ProcessError.NonZeroExit(code))
    }
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun MemScope.openInheritableFile(
  name: String,
  desiredAccess: UInt,
  creationDisposition: UInt,
): CPointer<*>? {
  val security = alloc<SECURITY_ATTRIBUTES>()
  security.nLength = sizeOf<SECURITY_ATTRIBUTES>().convert()
  security.lpSecurityDescriptor = null
  security.bInheritHandle = 1
  val handle =
    CreateFileW(
      name,
      desiredAccess,
      (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(),
      security.ptr,
      creationDisposition,
      FILE_ATTRIBUTE_NORMAL.convert(),
      null,
    )
  // CreateFileW reports failure as INVALID_HANDLE_VALUE, which is non-null.
  return if (handle == null || handle == invalidHandleValue()) null else handle
}

@OptIn(ExperimentalForeignApi::class)
private fun invalidHandleValue(): CPointer<CPointed> = (-1L).toCPointer<CPointed>()!!

// Build the child environment block: read the parent env (UTF-16 double-NUL
// block), merge extraEnv via the pure helper, then encode back to UTF-16. The
// parent process environment is never mutated.
@OptIn(ExperimentalForeignApi::class)
private fun MemScope.allocEnvironmentBlock(extraEnv: Map<String, String>): CPointer<*> {
  val parent = readParentEnvironment()
  val block = mergeWindowsEnvironmentBlock(parent, extraEnv)
  return allocWideString(block)
}

@OptIn(ExperimentalForeignApi::class)
private fun readParentEnvironment(): List<String> {
  val raw = GetEnvironmentStringsW() ?: return emptyList()
  val entries = mutableListOf<String>()
  val sb = StringBuilder()
  var i = 0
  while (true) {
    val unit = raw[i].toInt()
    if (unit == 0) {
      if (sb.isEmpty()) break
      entries.add(sb.toString())
      sb.clear()
    } else {
      sb.append(unit.toChar())
    }
    i++
  }
  FreeEnvironmentStringsW(raw)
  // Skip the "=C:=..." drive-letter pseudo entries Windows prepends.
  return entries.filterNot { it.startsWith('=') }
}

// Copy a Kotlin String into a NUL-terminated, writable UTF-16 buffer. The
// block-form environment string already carries its own trailing double-NUL,
// which round-trips through the code units below.
@OptIn(ExperimentalForeignApi::class)
private fun MemScope.allocWideString(value: String): CPointer<UShortVar> {
  val buffer = allocArray<UShortVar>(value.length + 1)
  for (index in value.indices) {
    buffer[index] = value[index].code.toUShort()
  }
  buffer[value.length] = 0u
  return buffer
}
