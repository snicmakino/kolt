package kolt.daemon.ic

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

internal object SnapshotCacheLock {
  private val cacheLocks = Array(64) { Any() }
  private val scopeLocks = Array(64) { Any() }

  fun <T> withLock(directory: Path, action: () -> T): Result<T, IOException> =
    withLock(directory, cacheLocks, action)

  // Scope locks span compilation; separate stripes prevent cycles with nested cache locks.
  fun <T> withScopeLock(directory: Path, action: () -> T): Result<T, IOException> =
    withLock(directory, scopeLocks, action)

  private fun <T> withLock(
    directory: Path,
    locks: Array<Any>,
    action: () -> T,
  ): Result<T, IOException> =
    try {
      Files.createDirectories(directory)
      val path = directory.toRealPath().resolve(IcStateLayout.LOCK_FILE)
      synchronized(locks[(path.hashCode() and Int.MAX_VALUE) % locks.size]) {
        FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
          channel.lock().use { Ok(action()) }
        }
      }
    } catch (ioe: UncheckedIOException) {
      Err(ioe.cause ?: IOException(ioe))
    } catch (ioe: IOException) {
      Err(ioe)
    }
}
