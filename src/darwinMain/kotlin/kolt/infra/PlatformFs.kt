package kolt.infra

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix.PATH_MAX
import platform.posix.lstat
import platform.posix.mkdir
import platform.posix.readlink
import platform.posix.rename
import platform.posix.stat
import platform.posix.symlink

// darwin `mode_t` is narrower than UInt, so `.convert()` the mode arg.
@OptIn(ExperimentalForeignApi::class)
internal actual fun mkdirCompat(path: String, mode: UInt): Int = mkdir(path, mode.convert())

@OptIn(ExperimentalForeignApi::class)
internal actual fun lstatCompat(path: String, buf: CValuesRef<stat>): Int = lstat(path, buf)

// readlink does not NUL-terminate; reserve one byte and add it.
@OptIn(ExperimentalForeignApi::class)
internal actual fun readSymlinkOrNull(path: String): String? = memScoped {
  val buf = allocArray<ByteVar>(PATH_MAX)
  val n = readlink(path, buf, (PATH_MAX - 1).convert())
  if (n < 0) return@memScoped null
  buf[n] = 0
  buf.toKString()
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun createSymlinkOrCopy(target: String, linkPath: String): Int =
  symlink(target, linkPath)

@OptIn(ExperimentalForeignApi::class)
internal actual fun renameReplacing(from: String, to: String): Int = rename(from, to)
