package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKStringFromUtf16
import platform.windows.GetLastError
import platform.windows.GetModuleFileNameW
import platform.windows.MAX_PATH

// GetModuleFileNameW returns nSize (not -1) when the buffer is too small and
// truncates without NUL-terminating, so a return value equal to the buffer size
// means "grow and retry". A 0 return is a genuine failure.
@OptIn(ExperimentalForeignApi::class)
actual fun readSelfExe(): Result<String, SelfExeError> {
  var size = MAX_PATH
  repeat(5) {
    val result = memScoped {
      val buf = allocArray<UShortVar>(size)
      val written = GetModuleFileNameW(null, buf, size.convert()).toInt()
      when {
        written == 0 -> {
          val e = GetLastError().toInt()
          ReadAttempt.Failed(SelfExeError(errno = e, message = "GetModuleFileNameW failed: GetLastError=$e"))
        }
        written >= size -> ReadAttempt.Truncated
        else -> ReadAttempt.Done(buf.toKStringFromUtf16())
      }
    }
    when (result) {
      is ReadAttempt.Done -> return Ok(result.path)
      is ReadAttempt.Failed -> return Err(result.error)
      ReadAttempt.Truncated -> size *= 2
    }
  }
  // Last buffer actually tried is MAX_PATH shifted left 4 times (the 5th attempt).
  return Err(SelfExeError(errno = 0, message = "GetModuleFileNameW path exceeds ${MAX_PATH * 16} wide chars"))
}

private sealed interface ReadAttempt {
  data class Done(val path: String) : ReadAttempt

  data class Failed(val error: SelfExeError) : ReadAttempt

  object Truncated : ReadAttempt
}
