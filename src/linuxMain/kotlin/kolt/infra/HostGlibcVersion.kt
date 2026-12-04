package kolt.infra

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix._CS_GNU_LIBC_VERSION
import platform.posix.confstr

@OptIn(ExperimentalForeignApi::class)
internal actual fun hostGlibcVersion(): String? = memScoped {
  val capacity = 64
  val buffer = allocArray<ByteVar>(capacity)
  val size = confstr(_CS_GNU_LIBC_VERSION, buffer, capacity.toULong())
  if (size == 0uL || size > capacity.toULong()) return@memScoped null
  buffer.toKString().takeIf { it.startsWith("glibc ") }?.removePrefix("glibc ")
}
