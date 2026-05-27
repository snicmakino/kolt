package kolt.infra

import com.github.michaelbull.result.Result

internal val EXCLUDED_DIRS = setOf("build", ".git", ".gradle", "node_modules", ".idea")

internal sealed class WatchError {
  data class InitFailed(val errno: Int) : WatchError()

  data class WatchFailed(val path: String, val errno: Int) : WatchError()

  data class WatchLimitExceeded(val path: String) : WatchError()

  data class ReadFailed(val errno: Int) : WatchError()
}

internal data class WatchEvent(
  val wd: Int,
  val name: String,
  val isCreate: Boolean,
  val isDirectory: Boolean,
)

internal interface FileWatcher {
  fun addWatch(path: String): Result<Int, WatchError>

  fun addWatchRecursive(directory: String): Result<List<Int>, WatchError>

  fun pathForWd(wd: Int): String?

  fun pollEvents(timeoutMs: Int): Result<List<WatchEvent>, WatchError>

  fun close()
}

internal expect fun createFileWatcher(): Result<FileWatcher, WatchError>

internal expect fun watchLimitHint(): String
