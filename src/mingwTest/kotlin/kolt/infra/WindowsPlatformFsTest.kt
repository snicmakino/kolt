package kolt.infra

import com.github.michaelbull.result.get
import kolt.infra.testfixture.createTestTempDir
import kotlin.test.Test
import kotlin.test.assertEquals

class WindowsPlatformFsTest {
  @Test
  fun absolutisePreservesDriveAndNetworkPaths() {
    val cwd = "C:\\project\\"
    assertEquals("D:/cache/archive.zip", absolutise("D:/cache/archive.zip", cwd))
    assertEquals("D:\\cache\\archive.zip", absolutise("D:\\cache\\archive.zip", cwd))
    assertEquals(
      "\\\\server\\share\\archive.zip",
      absolutise("\\\\server\\share\\archive.zip", cwd),
    )
    assertEquals("C:\\project/archive.zip", absolutise("archive.zip", cwd))
  }

  @Test
  fun createSymlinkOrCopyPlacesReadableFile() {
    val dir = createTestTempDir("kolt_windows_link_")
    try {
      val target = "$dir/target.exe"
      val link = "$dir/link.exe"
      writeFileAsString(target, "payload").get()
      assertEquals(0, createSymlinkOrCopy(target, link))
      assertEquals("payload", readFileAsString(link).get())
    } finally {
      removeDirectoryRecursive(dir)
    }
  }
}
