package kolt.build

import com.github.michaelbull.result.Result
import kolt.daemon.wire.CompileScope

interface CompilerBackend {
  fun compile(request: CompileRequest): Result<CompileOutcome, CompileError>
}

// Field order kept identical to Message.Compile — divergence goes in DaemonCompilerBackend.
data class CompileRequest(
  val workingDir: String,
  val classpath: List<String>,
  val sources: List<String>,
  val outputPath: String,
  val moduleName: String,
  val extraArgs: List<String> = emptyList(),
  val compileScope: CompileScope = CompileScope.Main,
  val friendPaths: List<String> = emptyList(),
  val commonSources: List<String> = emptyList(),
  val multiPlatform: Boolean = false,
)

data class CompileOutcome(val stdout: String, val stderr: String)

sealed interface CompileError {
  // Daemon path: `stderr` carries the kotlinc-style text the daemon rendered.
  // Subprocess path: empty (kotlinc writes to inherited stderr directly).
  data class CompilationFailed(val exitCode: Int, val stdout: String, val stderr: String) :
    CompileError

  sealed interface BackendUnavailable : CompileError {
    data object ForkFailed : BackendUnavailable

    data object WaitFailed : BackendUnavailable

    data object SignalKilled : BackendUnavailable

    data object PopenFailed : BackendUnavailable

    // Receive-side wire incompatibility (frame error or unexpected reply variant).
    // Carries fallback eligibility from BackendUnavailable; the auto-recycle path
    // owns Shutdown send and stale-daemon notification (ADR 0016 §5).
    data class WireMismatch(val detail: String) : BackendUnavailable

    data class Other(val detail: String) : BackendUnavailable
  }

  data object NoCommand : CompileError

  data class InternalMisuse(val detail: String) : CompileError
}

// Daemon-path only: the subprocess path leaves `stderr` empty because kotlinc
// already wrote to the inherited stream.
internal fun renderCompilationFailure(error: CompileError.CompilationFailed): String =
  error.stderr.trimEnd('\n')

fun formatCompileError(error: CompileError, context: String): String =
  when (error) {
    is CompileError.CompilationFailed -> "error: $context failed with exit code ${error.exitCode}"
    is CompileError.BackendUnavailable.ForkFailed -> "error: failed to start $context process"
    is CompileError.BackendUnavailable.PopenFailed -> "error: failed to start $context process"
    is CompileError.BackendUnavailable.WaitFailed -> "error: failed waiting for $context process"
    is CompileError.BackendUnavailable.SignalKilled -> "error: $context process was killed"
    is CompileError.BackendUnavailable.WireMismatch ->
      "error: $context wire mismatch: ${error.detail}"
    is CompileError.BackendUnavailable.Other ->
      "error: $context backend unavailable: ${error.detail}"
    is CompileError.NoCommand -> "error: no command to execute"
    is CompileError.InternalMisuse -> "error: $context internal bug: ${error.detail}"
  }
