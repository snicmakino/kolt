package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import kolt.infra.ProcessError
import kolt.infra.executeCommand

sealed class SignError {
  data object GpgUnavailable : SignError()

  data class SigningKeyMissing(val keyId: String?) : SignError()

  data class SigningFailed(val file: String, val exitCode: Int) : SignError()
}

// gpg is delegated to as an external tool: kolt never reads, stores, requests,
// or injects the passphrase. The injected runner inherits gpg's stderr to the
// parent terminal, so gpg's own error text reaches the user directly; kolt only
// returns an exit code here and contributes hint diagnostics elsewhere.
class Signer(
  private val keyId: String?,
  private val run: (args: List<String>) -> Result<Int, ProcessError> = { executeCommand(it) },
) {
  fun preflight(): Result<Unit, SignError> {
    val versionError = run(listOf("gpg", "--version")).getError()
    if (versionError != null) return Err(SignError.GpgUnavailable)

    val listArgs =
      if (keyId != null) {
        listOf("gpg", "--list-secret-keys", keyId)
      } else {
        listOf("gpg", "--list-secret-keys")
      }
    val keyError = run(listArgs).getError()
    if (keyError != null) return Err(SignError.SigningKeyMissing(keyId))

    return Ok(Unit)
  }

  fun signDetached(filePath: String): Result<String, SignError> {
    val ascPath = "$filePath.asc"
    val args = buildList {
      add("gpg")
      add("--detach-sign")
      add("--armor")
      if (keyId != null) {
        add("--local-user")
        add(keyId)
      }
      add("--output")
      add(ascPath)
      add(filePath)
    }
    val error = run(args).getError()
    if (error != null) {
      val exitCode = (error as? ProcessError.NonZeroExit)?.exitCode ?: -1
      return Err(SignError.SigningFailed(filePath, exitCode))
    }
    return Ok(ascPath)
  }
}
