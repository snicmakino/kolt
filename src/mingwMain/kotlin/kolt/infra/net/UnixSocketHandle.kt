package kolt.infra.net

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import platform.posix.AF_UNIX
import platform.posix.SOCK_STREAM
import platform.posix.WSAData
import platform.posix.connect
import platform.posix.recv
import platform.posix.send
import platform.posix.shutdown
import platform.posix.sockaddr
import platform.posix.socket
import platform.windows.WSACleanup
import platform.windows.WSAEADDRNOTAVAIL
import platform.windows.WSAECONNREFUSED
import platform.windows.WSAGetLastError
import platform.windows.WSAStartup
import platform.windows.closesocket
import un.sockaddr_un

// Kotlin/Native 2.3.20 does not bind Winsock's SD_SEND macro.
private const val SD_SEND = 1

internal actual class UnixSocketHandle(private val socket: ULong) {
  @OptIn(ExperimentalForeignApi::class)
  actual fun send(buffer: CPointer<ByteVar>, length: Int): Result<Int, SocketFailure> =
    socketResult(send(socket, buffer, length, 0))

  @OptIn(ExperimentalForeignApi::class)
  actual fun receive(buffer: CPointer<ByteVar>, length: Int): Result<Int, SocketFailure> =
    socketResult(recv(socket, buffer, length, 0))

  @OptIn(ExperimentalForeignApi::class)
  actual fun shutdownWrite(): Result<Unit, SocketFailure> =
    if (shutdown(socket, SD_SEND) == 0) Ok(Unit) else Err(winsockFailure(WSAGetLastError()))

  @OptIn(ExperimentalForeignApi::class)
  actual fun close() {
    closesocket(socket)
    WSACleanup()
  }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun connectUnixSocket(path: String): Result<UnixSocketHandle, SocketFailure> =
  memScoped {
    val startup = WSAStartup(0x0202u, alloc<WSAData>().ptr)
    if (startup != 0) return@memScoped Err(winsockFailure(startup))
    val socket = socket(AF_UNIX, SOCK_STREAM, 0)
    if (socket == ULong.MAX_VALUE) {
      val error = WSAGetLastError()
      WSACleanup()
      return@memScoped Err(winsockFailure(error))
    }
    val addr = alloc<sockaddr_un>()
    val addrLen = fillSockaddrUn(addr, path.replace('/', '\\').encodeToByteArray())
    if (connect(socket, addr.ptr.reinterpret<sockaddr>(), addrLen) != 0) {
      val error = WSAGetLastError()
      closesocket(socket)
      WSACleanup()
      return@memScoped Err(winsockFailure(error))
    }
    Ok(UnixSocketHandle(socket))
  }

internal actual fun isRetryableUnixSocketError(code: Int): Boolean =
  code == WSAECONNREFUSED || code == WSAEADDRNOTAVAIL

@OptIn(ExperimentalForeignApi::class)
private fun socketResult(count: Int): Result<Int, SocketFailure> =
  if (count >= 0) Ok(count) else Err(winsockFailure(WSAGetLastError()))

private fun winsockFailure(code: Int): SocketFailure = SocketFailure(code, "Winsock error $code")
