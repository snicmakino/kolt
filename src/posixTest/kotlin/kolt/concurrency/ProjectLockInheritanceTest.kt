package kolt.concurrency

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.deleteFile
import kolt.infra.executeCommand
import kolt.infra.fileExists
import kolt.infra.removeDirectoryRecursive
import kolt.infra.testfixture.createTestTempDir
import kolt.infra.writeFileAsString
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.close

class ProjectLockInheritanceTest {

  private val createdDirs = mutableListOf<String>()

  @AfterTest
  fun cleanup() {
    for (dir in createdDirs) {
      if (fileExists(dir)) removeDirectoryRecursive(dir)
    }
    createdDirs.clear()
  }

  // A compiler or daemon spawned under the lock outlives a SIGKILLed kolt; if it
  // inherited the lock descriptor, the next kolt waits for that child to exit.
  @OptIn(ExperimentalForeignApi::class)
  @Test
  fun lockIsFreeOnceHolderDropsItsDescriptorWhileItsChildStillRuns() {
    val buildDir = createTestTempDir("kolt-lock-inherit-").also { createdDirs.add(it) }
    val held =
      ProjectLock.acquire(buildDir, timeoutMs = 1_000L).getOrElse {
        error("expected Ok on first acquire but got Err: $it")
      }
    val keepAlive = "$buildDir/keep-alive"
    writeFileAsString(keepAlive, "").getOrElse { error("could not write $keepAlive: $it") }
    val child = "while [ -e '$keepAlive' ]; do sleep 0.1; done >/dev/null 2>&1 &"
    executeCommand(listOf("sh", "-c", child)).getOrElse {
      error("could not start the lingering child: $it")
    }
    try {
      // Drop the holder's descriptor without LOCK_UN, as a SIGKILL would.
      close(held.fd)

      val next = ProjectLock.acquire(buildDir, timeoutMs = 0L)
      next.get()?.close()
      assertNull(next.getError(), "a child of the lock holder must not keep the project lock")
    } finally {
      deleteFile(keepAlive)
    }
  }
}
