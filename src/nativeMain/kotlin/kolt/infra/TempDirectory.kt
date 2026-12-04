package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kotlin.random.Random
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EEXIST
import platform.posix.errno

@OptIn(ExperimentalForeignApi::class)
internal fun createTempDirectory(parent: String): Result<String, MkdirFailed> {
  ensureDirectoryRecursive(parent).getOrElse {
    return Err(it)
  }
  repeat(10) {
    val path = "$parent/install-${Random.nextLong().toULong().toString(16)}"
    if (mkdirCompat(path, 0b111000000u) == 0) return Ok(path)
    if (errno != EEXIST) return Err(MkdirFailed(path))
  }
  return Err(MkdirFailed(parent))
}
