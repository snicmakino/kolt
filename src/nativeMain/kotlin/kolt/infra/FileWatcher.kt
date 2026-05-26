package kolt.infra

import com.github.michaelbull.result.Result

val EXCLUDED_DIRS = setOf("build", ".git", ".gradle", "node_modules", ".idea")

sealed class WatchError {
  data class InitFailed(val errno: Int) : WatchError()

  data class WatchFailed(val path: String, val errno: Int) : WatchError()

  data class WatchLimitExceeded(val path: String) : WatchError()

  data class ReadFailed(val errno: Int) : WatchError()
}

data class WatchEvent(
  val wd: Int,
  val name: String,
  val isCreate: Boolean,
  val isDirectory: Boolean,
)

interface FileWatcher {
  fun addWatch(path: String): Result<Int, WatchError>

  fun addWatchRecursive(directory: String): Result<List<Int>, WatchError>

  fun pathForWd(wd: Int): String?

  fun pollEvents(timeoutMs: Int): Result<List<WatchEvent>, WatchError>

  fun close()
}

expect fun createFileWatcher(): Result<FileWatcher, WatchError>

expect fun watchLimitHint(): String
