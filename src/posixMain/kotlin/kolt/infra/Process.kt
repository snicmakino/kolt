package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.EINTR
import platform.posix.errno
import platform.posix.fgets
import platform.posix.pclose
import platform.posix.popen
import platform.posix.waitpid
import spawn.KOLT_SPAWN_DETACH
import spawn.KOLT_SPAWN_OUTPUT_FILE
import spawn.KOLT_SPAWN_QUIET
import spawn.kolt_spawn

// Every fork goes through kolt_spawn (spawn.def) so that the child never runs
// Kotlin code before exec (#583).
@OptIn(ExperimentalForeignApi::class)
internal fun forkExec(
  args: List<String>,
  extraEnv: Map<String, String>,
  flags: Int,
  logPath: String? = null,
): Int = memScoped {
  val argv = allocArray<CPointerVar<ByteVar>>(args.size + 1)
  args.forEachIndexed { i, arg -> argv[i] = arg.cstr.ptr }
  argv[args.size] = null
  val env = allocArray<CPointerVar<ByteVar>>(extraEnv.size + 1)
  extraEnv.entries.forEachIndexed { i, (key, value) -> env[i] = "$key=$value".cstr.ptr }
  env[extraEnv.size] = null
  kolt_spawn(argv, env, flags, logPath)
}

@OptIn(ExperimentalForeignApi::class)
private fun waitForExit(pid: Int): Result<Int, ProcessError> = memScoped {
  val status = alloc<IntVar>()
  while (waitpid(pid, status.ptr, 0) == -1) {
    if (errno != EINTR) return Err(ProcessError.WaitFailed)
  }
  val raw = status.value
  if ((raw and 0x7F) == 0) {
    val exitCode = (raw shr 8) and 0xFF
    if (exitCode == 0) Ok(0) else Err(ProcessError.NonZeroExit(exitCode))
  } else {
    Err(ProcessError.SignalKilled)
  }
}

@OptIn(ExperimentalForeignApi::class)
actual fun executeCommand(
  args: List<String>,
  extraEnv: Map<String, String>,
  outputPath: String?,
): Result<Int, ProcessError> {
  if (args.isEmpty()) return Err(ProcessError.EmptyArgs)
  val flags = if (outputPath != null) KOLT_SPAWN_OUTPUT_FILE else 0
  val pid = forkExec(args, extraEnv, flags, outputPath)
  if (pid < 0) return Err(ProcessError.ForkFailed)
  return waitForExit(pid)
}

// Ok(Unit) means the fork chain completed, not that execvp succeeded —
// callers must poll the socket to confirm.
@OptIn(ExperimentalForeignApi::class)
actual fun spawnDetached(
  args: List<String>,
  logPath: String?,
  extraEnv: Map<String, String>,
): Result<Unit, ProcessError> {
  if (args.isEmpty()) return Err(ProcessError.EmptyArgs)
  val pid = forkExec(args, extraEnv, KOLT_SPAWN_DETACH, logPath)
  if (pid < 0) return Err(ProcessError.ForkFailed)
  // The intermediate child's exit status carries nothing; only a failed
  // wait is an error.
  return if (waitForExit(pid).getError() == ProcessError.WaitFailed) {
    Err(ProcessError.WaitFailed)
  } else {
    Ok(Unit)
  }
}

// Same as `executeCommand` but redirects stdout and stderr to /dev/null
// in the child. Use when the exit code is the only signal of interest
// and stderr noise from the expected non-zero-exit path is undesirable.
@OptIn(ExperimentalForeignApi::class)
actual fun executeCommandQuiet(args: List<String>): Result<Int, ProcessError> {
  if (args.isEmpty()) return Err(ProcessError.EmptyArgs)
  val pid = forkExec(args, emptyMap(), KOLT_SPAWN_QUIET)
  if (pid < 0) return Err(ProcessError.ForkFailed)
  return waitForExit(pid)
}

@OptIn(ExperimentalForeignApi::class)
actual fun executeAndCapture(command: String): Result<String, ProcessError> {
  val fp = popen(command, "r") ?: return Err(ProcessError.PopenFailed)
  val output = StringBuilder()
  memScoped {
    val buffer = allocArray<ByteVar>(4096)
    while (true) {
      val line = fgets(buffer, 4096, fp) ?: break
      output.append(line.toKString())
    }
  }
  val status = pclose(fp)
  val exitCode =
    if ((status and 0x7F) == 0) {
      (status shr 8) and 0xFF
    } else {
      return Err(ProcessError.SignalKilled)
    }
  return if (exitCode == 0) {
    Ok(output.toString())
  } else {
    Err(ProcessError.NonZeroExit(exitCode))
  }
}
