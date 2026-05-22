package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.ProcessError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private class RecordingRunner(private val results: List<Result<Int, ProcessError>>) {
  val calls = mutableListOf<List<String>>()
  private var index = 0

  fun run(args: List<String>): Result<Int, ProcessError> {
    calls += args
    val result = results.getOrElse(index) { Ok(0) }
    index += 1
    return result
  }
}

class SignerTest {
  @Test
  fun preflightFailsWhenGpgVersionFails() {
    val runner = RecordingRunner(listOf(Err(ProcessError.NonZeroExit(127))))
    val signer = Signer(keyId = null, run = runner::run)

    val error = signer.preflight().getError()

    assertTrue(error is SignError.GpgUnavailable)
    assertEquals(listOf("gpg", "--version"), runner.calls.first())
  }

  @Test
  fun preflightTreatsForkFailureOfVersionAsGpgUnavailable() {
    val runner = RecordingRunner(listOf(Err(ProcessError.ForkFailed)))
    val signer = Signer(keyId = null, run = runner::run)

    val error = signer.preflight().getError()

    assertTrue(error is SignError.GpgUnavailable)
  }

  @Test
  fun preflightFailsWhenSecretKeyMissing() {
    val runner = RecordingRunner(listOf(Ok(0), Err(ProcessError.NonZeroExit(2))))
    val signer = Signer(keyId = "ABC123", run = runner::run)

    val error = signer.preflight().getError()

    assertTrue(error is SignError.SigningKeyMissing)
    assertEquals("ABC123", error.keyId)
    assertEquals(listOf("gpg", "--list-secret-keys", "ABC123"), runner.calls[1])
  }

  @Test
  fun preflightOmitsKeyIdArgWhenNull() {
    val runner = RecordingRunner(listOf(Ok(0), Ok(0)))
    val signer = Signer(keyId = null, run = runner::run)

    val result = signer.preflight()

    assertNull(result.getError())
    assertEquals(listOf("gpg", "--list-secret-keys"), runner.calls[1])
  }

  @Test
  fun preflightSucceedsWhenBothChecksPass() {
    val runner = RecordingRunner(listOf(Ok(0), Ok(0)))
    val signer = Signer(keyId = "KEY", run = runner::run)

    val result = signer.preflight()

    assertNull(result.getError())
  }

  @Test
  fun signDetachedSuccessReturnsAscPathAndArgs() {
    val runner = RecordingRunner(listOf(Ok(0)))
    val signer = Signer(keyId = null, run = runner::run)

    val ascPath = signer.signDetached("/tmp/lib.jar").getOrElse { fail("expected Ok, got $it") }

    assertEquals("/tmp/lib.jar.asc", ascPath)
    val args = runner.calls.single()
    assertTrue(args.contains("--detach-sign"), "args: $args")
    assertTrue(args.contains("--armor"), "args: $args")
    val outputIdx = args.indexOf("--output")
    assertTrue(outputIdx >= 0, "args: $args")
    assertEquals("/tmp/lib.jar.asc", args[outputIdx + 1])
    assertEquals("/tmp/lib.jar", args.last())
    assertTrue(!args.contains("--local-user"), "args: $args")
  }

  @Test
  fun signDetachedPassesLocalUserWhenKeyIdSet() {
    val runner = RecordingRunner(listOf(Ok(0)))
    val signer = Signer(keyId = "DEADBEEF", run = runner::run)

    signer.signDetached("/tmp/pom.xml").getOrElse { fail("expected Ok, got $it") }

    val args = runner.calls.single()
    val luIdx = args.indexOf("--local-user")
    assertTrue(luIdx >= 0, "args: $args")
    assertEquals("DEADBEEF", args[luIdx + 1])
  }

  @Test
  fun signDetachedNonZeroExitMapsToSigningFailed() {
    val runner = RecordingRunner(listOf(Err(ProcessError.NonZeroExit(2))))
    val signer = Signer(keyId = null, run = runner::run)

    val error = signer.signDetached("/tmp/lib.jar").getError()

    assertTrue(error is SignError.SigningFailed)
    assertEquals("/tmp/lib.jar", error.file)
    assertEquals(2, error.exitCode)
  }

  @Test
  fun signDetachedForkFailureMapsToSigningFailed() {
    val runner = RecordingRunner(listOf(Err(ProcessError.ForkFailed)))
    val signer = Signer(keyId = null, run = runner::run)

    val error = signer.signDetached("/tmp/lib.jar").getError()

    assertTrue(error is SignError.SigningFailed)
    assertEquals("/tmp/lib.jar", error.file)
  }

  @Test
  fun signDetachedMissingKeyIdHasNullKeyId() {
    val runner = RecordingRunner(listOf(Ok(0), Err(ProcessError.NonZeroExit(2))))
    val signer = Signer(keyId = null, run = runner::run)

    val error = signer.preflight().getError()

    assertTrue(error is SignError.SigningKeyMissing)
    assertNull(error.keyId)
  }
}
