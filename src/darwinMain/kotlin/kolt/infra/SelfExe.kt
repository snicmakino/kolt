package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.PATH_MAX
import platform.posix.errno
import platform.posix.realpath
import platform.posix.strerror
import selfexe._NSGetExecutablePath

@OptIn(ExperimentalForeignApi::class)
actual fun readSelfExe(): Result<String, SelfExeError> {
  return memScoped {
    val buf = allocArray<ByteVar>(PATH_MAX)
    val size = alloc<UIntVar>()
    size.value = PATH_MAX.convert()
    // Returns -1 (and writes the required size back) only when the path
    // exceeds the buffer; PATH_MAX is the kernel limit, so this never trips.
    if (_NSGetExecutablePath(buf, size.ptr) != 0) {
      return@memScoped Err(
        SelfExeError(errno = 0, message = "_NSGetExecutablePath: path exceeds PATH_MAX")
      )
    }
    // _NSGetExecutablePath may hand back a non-canonical path (symlinks, ..);
    // realpath resolves it to match the linux /proc/self/exe shape.
    val resolved = allocArray<ByteVar>(PATH_MAX)
    // realpath's path arg is a @CCall.CString (kotlin String?) in konan's
    // posix binding, so hand it the decoded path rather than the raw buffer.
    if (realpath(buf.toKString(), resolved) == null) {
      val e = errno
      return@memScoped Err(
        SelfExeError(errno = e, message = strerror(e)?.toKString() ?: "errno=$e")
      )
    }
    Ok(resolved.toKString())
  }
}
