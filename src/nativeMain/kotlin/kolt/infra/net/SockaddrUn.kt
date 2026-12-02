package kolt.infra.net

import kolt.infra.isWindowsHost
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import platform.posix.AF_UNIX
import platform.posix.memset
import un.sockaddr_un

// Linux and Windows use a two-byte family. BSD/macOS use one byte each for length and family.
private const val SUN_PATH_OFFSET = 2

@OptIn(ExperimentalForeignApi::class)
internal val SUN_PATH_CAPACITY: Int = sizeOf<sockaddr_un>().toInt() - SUN_PATH_OFFSET

// OpenJDK 25 on Windows rejects paths over 106 bytes in UnixDomainSockets.bind0.
internal val javaUnixSocketMaxBytes: Int = if (isWindowsHost) 106 else SUN_PATH_CAPACITY - 1

@OptIn(ExperimentalForeignApi::class)
internal fun fillSockaddrUn(addr: sockaddr_un, pathBytes: ByteArray): Int {
  memset(addr.ptr, 0, sizeOf<sockaddr_un>().convert())
  addr.sun_family = AF_UNIX.convert()
  val sunPath = addr.sun_path
  for (i in pathBytes.indices) {
    sunPath[i] = pathBytes[i]
  }
  sunPath[pathBytes.size] = 0
  return SUN_PATH_OFFSET + pathBytes.size + 1
}
