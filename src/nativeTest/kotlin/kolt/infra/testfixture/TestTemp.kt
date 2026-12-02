package kolt.infra.testfixture

import kolt.infra.isWindowsHost
import kolt.infra.mkdirCompat
import kotlin.random.Random
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.EEXIST
import platform.posix.errno
import platform.posix.getenv
import platform.posix.getpid

@OptIn(ExperimentalForeignApi::class)
internal val testTempRoot: String
  get() =
    if (isWindowsHost) checkNotNull(getenv("TEMP")?.toKString()).replace('\\', '/').trimEnd('/')
    else "/tmp"

@OptIn(ExperimentalForeignApi::class)
internal fun createTestTempDir(prefix: String): String {
  repeat(10) {
    val path = "$testTempRoot/$prefix${getpid()}-${Random.nextInt().toUInt().toString(16)}"
    if (mkdirCompat(path, 0b111000000u) == 0) return path
    check(errno == EEXIST) { "could not create test directory $path (errno $errno)" }
  }
  error("could not find a unique test directory for $prefix")
}
