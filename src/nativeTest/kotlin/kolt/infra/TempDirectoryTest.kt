package kolt.infra

import com.github.michaelbull.result.get
import kolt.infra.testfixture.createTestTempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TempDirectoryTest {
  @Test
  fun eachInstallGetsAnEmptyDirectoryWithoutReusingPreviousContents() {
    val parent = createTestTempDir("kolt_install_workspace_")
    try {
      val first = assertNotNull(createTempDirectory(parent).get())
      assertTrue(writeFileAsString("$first/previous-download", "interrupted install").isOk)
      val second = assertNotNull(createTempDirectory(parent).get())
      assertNotEquals(first, second)
      assertEquals(emptyList(), listFiles(second).get())
      assertEquals(emptyList(), listSubdirectories(second).get())
      assertTrue(fileExists("$first/previous-download"))
    } finally {
      removeDirectoryRecursive(parent)
    }
  }
}
