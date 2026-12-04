package kolt.infra.net

import com.github.michaelbull.result.getError
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WindowsUnixSocketConnectTest {
  // A daemon that is still starting has not created its socket yet. Every
  // connect attempt must surface a code the startup retry accepts; a lost
  // Winsock code (0) made the backend fall back to subprocess (#603). The
  // loss was intermittent, so the test repeats the connect.
  @Test
  fun connectToASocketNotYetCreatedFailsWithARetryableCode() {
    val dir = createTestTempDir("kolt_win_connect_")
    try {
      val path = "$dir/daemon.sock"
      repeat(50) { attempt ->
        val error = UnixSocket.connect(path).getError()
        assertIs<UnixSocketError.ConnectFailed>(error, "attempt $attempt: $error")
        assertTrue(
          isRetryableUnixSocketError(error.errno),
          "attempt $attempt: code ${error.errno} is not retryable ($error)",
        )
      }
    } finally {
      removeDirectoryRecursive(dir)
    }
  }
}
