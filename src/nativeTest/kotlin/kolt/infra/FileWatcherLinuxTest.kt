package kolt.infra

import com.github.michaelbull.result.getOrElse
import kolt.infra.testfixture.testTempRoot
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import platform.posix.getpid

class FileWatcherLinuxTest {

  @Test
  fun subdirCreationMapsToCreateAndDirectory() {
    val dir = "$testTempRoot/kolt_filewatcher_dir_${getpid()}"
    ensureDirectoryRecursive(dir).getOrElse { fail("mkdir failed") }
    try {
      val watcher = createFileWatcher().getOrElse { fail("createFileWatcher failed: $it") }
      try {
        watcher.addWatchRecursive(dir).getOrElse { fail("addWatchRecursive failed: $it") }

        val subName = "newsub"
        ensureDirectoryRecursive("$dir/$subName").getOrElse { fail("mkdir sub failed") }

        val events =
          watcher.pollEvents(timeoutMs = 3000).getOrElse { fail("pollEvents failed: $it") }
        val match = events.singleOrNull { it.name == subName && it.isCreate && it.isDirectory }
        assertTrue(match != null, "expected a create+directory event for '$subName', got: $events")
      } finally {
        watcher.close()
      }
    } finally {
      removeDirectoryRecursive(dir)
    }
  }

  @Test
  fun fileCreationIsNotMarkedDirectory() {
    val dir = "$testTempRoot/kolt_filewatcher_file_${getpid()}"
    ensureDirectoryRecursive(dir).getOrElse { fail("mkdir failed") }
    try {
      val watcher = createFileWatcher().getOrElse { fail("createFileWatcher failed: $it") }
      try {
        watcher.addWatchRecursive(dir).getOrElse { fail("addWatchRecursive failed: $it") }

        val fileName = "Created.kt"
        writeFileAsString("$dir/$fileName", "class Created").getOrElse { fail("write failed") }

        val events =
          watcher.pollEvents(timeoutMs = 3000).getOrElse { fail("pollEvents failed: $it") }
        val match = events.singleOrNull { it.name == fileName && it.isCreate }
        assertTrue(match != null, "expected a create event for '$fileName', got: $events")
        assertTrue(!match.isDirectory, "expected isDirectory == false for a file, got: $match")
      } finally {
        watcher.close()
      }
    } finally {
      removeDirectoryRecursive(dir)
    }
  }
}
