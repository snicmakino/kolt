package kolt.infra

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.uname
import platform.posix.utsname

@OptIn(ExperimentalForeignApi::class)
internal actual fun hostUname(): HostUname? = memScoped {
  val buf = alloc<utsname>()
  if (uname(buf.ptr) != 0) return@memScoped null
  HostUname(buf.sysname.toKString(), buf.machine.toKString())
}
