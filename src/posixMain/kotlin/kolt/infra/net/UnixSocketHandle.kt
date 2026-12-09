package kolt.infra.net

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import platform.posix.AF_UNIX
import platform.posix.ECONNREFUSED
import platform.posix.EINTR
import platform.posix.ENOENT
import platform.posix.MSG_NOSIGNAL
import platform.posix.SHUT_WR
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.recv
import platform.posix.send
import platform.posix.shutdown
import platform.posix.sockaddr
import platform.posix.socket
import platform.posix.strerror
import un.sockaddr_un

internal actual class UnixSocketHandle(private val fd: Int) {
  @OptIn(ExperimentalForeignApi::class)
  actual fun send(buffer: CPointer<ByteVar>, length: Int): Result<Int, SocketFailure> =
    retryInterrupted { send(fd, buffer, length.convert(), MSG_NOSIGNAL).toInt() }

  @OptIn(ExperimentalForeignApi::class)
  actual fun receive(buffer: CPointer<ByteVar>, length: Int): Result<Int, SocketFailure> =
    retryInterrupted { recv(fd, buffer, length.convert(), 0).toInt() }

  @OptIn(ExperimentalForeignApi::class)
  actual fun shutdownWrite(): Result<Unit, SocketFailure> =
    if (shutdown(fd, SHUT_WR) == 0) Ok(Unit) else Err(socketFailure(errno))

  @OptIn(ExperimentalForeignApi::class)
  actual fun close() {
    close(fd)
  }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun connectUnixSocket(path: String): Result<UnixSocketHandle, SocketFailure> {
  val fd = socket(AF_UNIX, SOCK_STREAM, 0)
  if (fd < 0) return Err(socketFailure(errno))
  val connected = memScoped {
    val addr = alloc<sockaddr_un>()
    val addrLen = fillSockaddrUn(addr, path.encodeToByteArray())
    retryInterrupted { connect(fd, addr.ptr.reinterpret<sockaddr>(), addrLen.convert()) }
  }
  connected.getOrElse {
    close(fd)
    return Err(it)
  }
  return Ok(UnixSocketHandle(fd))
}

internal actual fun isRetryableUnixSocketError(code: Int): Boolean =
  code == ENOENT || code == ECONNREFUSED

@OptIn(ExperimentalForeignApi::class)
private inline fun retryInterrupted(operation: () -> Int): Result<Int, SocketFailure> {
  while (true) {
    val result = operation()
    if (result >= 0) return Ok(result)
    val code = errno
    if (code != EINTR) return Err(socketFailure(code))
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun socketFailure(code: Int): SocketFailure =
  SocketFailure(code, strerror(code)?.toKString() ?: "errno=$code")
