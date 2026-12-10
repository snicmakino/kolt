package kolt.infra

import com.github.michaelbull.result.Result

sealed class ProcessError {
  data object EmptyArgs : ProcessError()

  data object ForkFailed : ProcessError()

  data object WaitFailed : ProcessError()

  data class NonZeroExit(val exitCode: Int) : ProcessError()

  data object SignalKilled : ProcessError()

  data object PopenFailed : ProcessError()
}

fun formatProcessError(error: ProcessError, context: String): String =
  when (error) {
    is ProcessError.NonZeroExit -> "$context failed with exit code ${error.exitCode}"
    is ProcessError.EmptyArgs -> "no command to execute"
    is ProcessError.ForkFailed -> "failed to start $context process"
    is ProcessError.WaitFailed -> "failed waiting for $context process"
    is ProcessError.SignalKilled -> "$context process was killed"
    is ProcessError.PopenFailed -> "failed to start $context process"
  }

// With `outputPath`, the child's stdout and stderr replace that file's contents.
// If the file cannot be opened, the child inherits kolt's stdout and stderr.
expect fun executeCommand(
  args: List<String>,
  extraEnv: Map<String, String> = emptyMap(),
  outputPath: String? = null,
): Result<Int, ProcessError>

expect fun executeCommandQuiet(args: List<String>): Result<Int, ProcessError>

expect fun executeAndCapture(command: String): Result<String, ProcessError>

// Double-fork detach. Ok(Unit) means the fork chain completed, not
// that execvp succeeded — callers must poll the socket to confirm.
expect fun spawnDetached(
  args: List<String>,
  logPath: String? = null,
  extraEnv: Map<String, String> = emptyMap(),
): Result<Unit, ProcessError>
