package kolt.infra

import com.github.michaelbull.result.get
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.mkdtemp
import platform.posix.stat

@OptIn(ExperimentalForeignApi::class)
class PlatformFsTest {

  // readSymlinkOrNull on a symlink returns the target; on a regular file returns null.
  // Catches: lstat+S_IFLNK judgment mis-rewritten to stat (would mis-handle the dangling case).
  @Test
  fun readSymlinkOrNullResolvesSymlinkAndRejectsRegularFile() {
    val dir = createTempDir("kolt_pfs_readlink_")
    try {
      val regular = "$dir/regular.txt"
      writeFileAsString(regular, "content")
      assertNull(readSymlinkOrNull(regular), "regular file is not a symlink")

      val link = "$dir/link"
      assertEquals(0, createSymlinkOrCopy("regular.txt", link))
      assertEquals("regular.txt", readSymlinkOrNull(link), "symlink resolves to its target")
    } finally {
      removeDirectoryRecursive(dir)
    }
  }

  // lstatCompat on a DANGLING symlink succeeds (returns 0) where stat would fail.
  // Catches: lstat -> stat silent substitution.
  @Test
  fun lstatCompatSucceedsOnDanglingSymlink() {
    val dir = createTempDir("kolt_pfs_lstat_")
    try {
      val link = "$dir/dangling"
      assertEquals(0, createSymlinkOrCopy("does-not-exist", link))
      memScoped {
        val buf = alloc<stat>()
        assertEquals(
          0,
          lstatCompat(link, buf.ptr),
          "lstat sees the link itself, not its missing target",
        )
      }
    } finally {
      removeDirectoryRecursive(dir)
    }
  }

  // createSymlinkOrCopy on linux creates a REAL symlink (not a content copy).
  // Catches: posix actual falling to the copy branch.
  @Test
  fun createSymlinkOrCopyCreatesRealSymlinkOnLinux() {
    val dir = createTempDir("kolt_pfs_symlink_")
    try {
      val target = "$dir/target.txt"
      writeFileAsString(target, "payload")
      val link = "$dir/link"
      assertEquals(0, createSymlinkOrCopy("target.txt", link))
      memScoped {
        val buf = alloc<stat>()
        assertEquals(0, lstatCompat(link, buf.ptr))
        assertTrue(
          (buf.st_mode.toInt() and S_IFMT) == S_IFLNK,
          "link must be a symlink inode, not a copied regular file",
        )
      }
    } finally {
      removeDirectoryRecursive(dir)
    }
  }

  // renameReplacing with an EXISTING destination still succeeds and replaces.
  // Catches: "rename that can replace" contract mistake.
  @Test
  fun renameReplacingReplacesExistingDestination() {
    val dir = createTempDir("kolt_pfs_rename_")
    try {
      val from = "$dir/from.txt"
      val to = "$dir/to.txt"
      writeFileAsString(from, "new")
      writeFileAsString(to, "old")
      assertEquals(0, renameReplacing(from, to))
      assertEquals("new", readFileAsString(to).get(), "destination holds the source content")
      assertTrue(!fileExists(from), "source is gone after rename")
    } finally {
      removeDirectoryRecursive(dir)
    }
  }

  private fun createTempDir(prefix: String): String {
    val template = "/tmp/${prefix}XXXXXX"
    val buf = template.encodeToByteArray().copyOf(template.length + 1)
    buf.usePinned { pinned ->
      val result = mkdtemp(pinned.addressOf(0)) ?: error("mkdtemp failed")
      return result.toKString()
    }
  }
}
