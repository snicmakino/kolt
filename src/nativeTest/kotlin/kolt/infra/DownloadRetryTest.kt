package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadRetryTest {

  private val url = "https://repo.example/a.jar"

  private class Script(private val outcomes: List<Result<Unit, DownloadError>>) {
    var attempts = 0
    val slept = mutableListOf<Long>()

    fun run(delaysMs: List<Long> = listOf(10L, 20L, 40L)): Result<Unit, DownloadError> =
      retryTransientDownload(delaysMs = delaysMs, sleep = { slept += it }, onRetry = { _, _ -> }) {
        outcomes[attempts++]
      }
  }

  // Maven Central's per-IP limit answers 429 to callers who did nothing
  // wrong; giving up on the first one fails the whole resolve.
  @Test
  fun rateLimitedDownloadSucceedsOnALaterAttempt() {
    val script = Script(listOf(Err(DownloadError.HttpFailed(url, 429)), Ok(Unit)))

    assertEquals(Unit, script.run().get())
    assertEquals(listOf(10L), script.slept)
  }

  @Test
  fun persistentGatewayErrorIsReportedOnceDelaysAreExhausted() {
    val failure = Err(DownloadError.HttpFailed(url, 503))
    val script = Script(List(4) { failure })

    assertEquals(DownloadError.HttpFailed(url, 503), script.run().getError())
    assertEquals(4, script.attempts)
    assertEquals(listOf(10L, 20L, 40L), script.slept)
  }

  // The resolver falls through to the next repository on 404; a retry here
  // would add the whole backoff to every such fallthrough.
  @Test
  fun notFoundIsNotRetried() {
    val script = Script(listOf(Err(DownloadError.HttpFailed(url, 404))))

    assertEquals(DownloadError.HttpFailed(url, 404), script.run().getError())
    assertEquals(1, script.attempts)
    assertEquals(emptyList(), script.slept)
  }

  // Offline or DNS failure: waiting does not help and the user is watching.
  @Test
  fun connectionFailureIsNotRetried() {
    val error = DownloadError.NetworkError(url, "Could not connect to server")
    val script = Script(listOf(Err(error)))

    assertEquals(error, script.run().getError())
    assertEquals(1, script.attempts)
  }
}
