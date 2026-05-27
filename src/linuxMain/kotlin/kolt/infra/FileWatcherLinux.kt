package kolt.infra

import com.github.michaelbull.result.Result
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import platform.linux.IN_CREATE
import platform.linux.IN_ISDIR

internal class InotifyFileWatcher(private val inner: InotifyWatcher) : FileWatcher {
  override fun addWatch(path: String): Result<Int, WatchError> =
    inner.addWatch(path, DEFAULT_WATCH_MASK).mapError { it.toWatchError() }

  override fun addWatchRecursive(directory: String): Result<List<Int>, WatchError> =
    inner.addWatchRecursive(directory).mapError { it.toWatchError() }

  override fun pathForWd(wd: Int): String? = inner.pathForWd(wd)

  override fun pollEvents(timeoutMs: Int): Result<List<WatchEvent>, WatchError> =
    inner
      .pollEvents(timeoutMs)
      .map { events -> events.map { it.toWatchEvent() } }
      .mapError { it.toWatchError() }

  override fun close() = inner.close()
}

private fun InotifyEvent.toWatchEvent(): WatchEvent =
  WatchEvent(
    wd = wd,
    name = name,
    isCreate = mask and IN_CREATE.toUInt() != 0u,
    isDirectory = mask and IN_ISDIR.toUInt() != 0u,
  )

private fun InotifyError.toWatchError(): WatchError =
  when (this) {
    is InotifyError.InitFailed -> WatchError.InitFailed(errno)
    is InotifyError.WatchFailed -> WatchError.WatchFailed(path, errno)
    is InotifyError.WatchLimitExceeded -> WatchError.WatchLimitExceeded(path)
    is InotifyError.ReadFailed -> WatchError.ReadFailed(errno)
  }

internal actual fun createFileWatcher(): Result<FileWatcher, WatchError> =
  InotifyWatcher.create().map { InotifyFileWatcher(it) }.mapError { it.toWatchError() }

internal actual fun watchLimitHint(): String =
  "hint: increase with: sudo sysctl -w fs.inotify.max_user_watches=65536"
