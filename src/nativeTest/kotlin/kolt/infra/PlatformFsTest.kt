package kolt.infra

import com.github.michaelbull.result.get
import kolt.infra.testfixture.createTestTempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
class PlatformFsTest {

  // renameReplacing with an EXISTING destination still succeeds and replaces.
  // Catches: "rename that can replace" contract mistake.
  @Test
  fun renameReplacingReplacesExistingDestination() {
    val dir = createTestTempDir("kolt_pfs_rename_")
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
}
