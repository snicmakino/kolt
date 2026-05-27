package kolt.infra.net

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import platform.posix.AF_UNIX
import platform.posix.memset
import platform.posix.socklen_t
import un.sockaddr_un

// sun_path begins at offset 2 of sockaddr_un on both Linux (2-byte sun_family) and BSD/macOS
// (1-byte sun_len + 1-byte sun_family), so its capacity is the struct size minus that prefix.
// Deriving it from the active target's struct yields 108 on Linux and 104 on macOS without
// hardcoding either; un(7) caps the pathname at this many bytes including the NUL terminator.
private const val SUN_PATH_OFFSET = 2

@OptIn(ExperimentalForeignApi::class)
internal val SUN_PATH_CAPACITY: Int = sizeOf<sockaddr_un>().toInt() - SUN_PATH_OFFSET

@OptIn(ExperimentalForeignApi::class)
internal fun fillSockaddrUn(addr: sockaddr_un, pathBytes: ByteArray): socklen_t {
  memset(addr.ptr, 0, sizeOf<sockaddr_un>().convert())
  addr.sun_family = AF_UNIX.convert()
  val sunPath = addr.sun_path
  for (i in pathBytes.indices) {
    sunPath[i] = pathBytes[i]
  }
  sunPath[pathBytes.size] = 0
  val sunPathOffset = sunPath.rawValue.toLong() - addr.ptr.rawValue.toLong()
  return (sunPathOffset.toInt() + pathBytes.size + 1).convert()
}
