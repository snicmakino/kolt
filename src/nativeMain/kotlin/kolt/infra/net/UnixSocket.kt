package kolt.infra.net

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

// Socket ownership is confined to the calling thread.
class UnixSocket internal constructor(private val handle: UnixSocketHandle) : AutoCloseable {
  private var closed = false

  @OptIn(ExperimentalForeignApi::class)
  fun sendAll(bytes: ByteArray): Result<Unit, UnixSocketError> {
    if (bytes.isEmpty()) return Ok(Unit)
    var offset = 0
    bytes.usePinned { pinned ->
      while (offset < bytes.size) {
        val n =
          handle.send(pinned.addressOf(offset), bytes.size - offset).getOrElse {
            return Err(UnixSocketError.SendFailed(it.code, it.message))
          }
        if (n == 0) {
          return Err(
            UnixSocketError.SendFailed(
              errno = 0,
              message = "send() returned 0 after $offset of ${bytes.size} bytes",
            )
          )
        }
        offset += n
      }
    }
    return Ok(Unit)
  }

  @OptIn(ExperimentalForeignApi::class)
  fun recvExact(n: Int): Result<ByteArray, UnixSocketError> {
    if (n < 0) {
      return Err(UnixSocketError.InvalidArgument("recvExact length must be non-negative, was $n"))
    }
    val buf = ByteArray(n)
    if (n == 0) return Ok(buf)
    var offset = 0
    buf.usePinned { pinned ->
      while (offset < n) {
        val got =
          handle.receive(pinned.addressOf(offset), n - offset).getOrElse {
            return Err(UnixSocketError.RecvFailed(it.code, it.message))
          }
        if (got == 0) {
          return Err(UnixSocketError.UnexpectedEof(received = offset, expected = n))
        }
        offset += got
      }
    }
    return Ok(buf)
  }

  fun shutdownWrite(): Result<Unit, UnixSocketError> =
    handle.shutdownWrite().mapError { UnixSocketError.ShutdownFailed(it.code, it.message) }

  override fun close() {
    if (closed) return
    closed = true
    handle.close()
  }

  companion object {
    fun connect(path: String): Result<UnixSocket, UnixSocketError> {
      val pathBytes = path.encodeToByteArray()
      if (pathBytes.size >= SUN_PATH_CAPACITY) {
        return Err(
          UnixSocketError.InvalidArgument(
            "socket path exceeds sun_path capacity ($SUN_PATH_CAPACITY bytes): $path"
          )
        )
      }

      return connectUnixSocket(path).map(::UnixSocket).mapError {
        UnixSocketError.ConnectFailed(path, it.code, it.message)
      }
    }
  }
}

internal data class SocketFailure(val code: Int, val message: String)

internal expect class UnixSocketHandle {
  @OptIn(ExperimentalForeignApi::class)
  fun send(buffer: CPointer<ByteVar>, length: Int): Result<Int, SocketFailure>

  @OptIn(ExperimentalForeignApi::class)
  fun receive(buffer: CPointer<ByteVar>, length: Int): Result<Int, SocketFailure>

  fun shutdownWrite(): Result<Unit, SocketFailure>

  fun close()
}

internal expect fun connectUnixSocket(path: String): Result<UnixSocketHandle, SocketFailure>

internal expect fun isRetryableUnixSocketError(code: Int): Boolean

sealed interface UnixSocketError {
  data class ConnectFailed(val path: String, val errno: Int, val message: String) : UnixSocketError

  data class SendFailed(val errno: Int, val message: String) : UnixSocketError

  data class RecvFailed(val errno: Int, val message: String) : UnixSocketError

  data class UnexpectedEof(val received: Int, val expected: Int) : UnixSocketError

  data class ShutdownFailed(val errno: Int, val message: String) : UnixSocketError

  data class InvalidArgument(val detail: String) : UnixSocketError
}
