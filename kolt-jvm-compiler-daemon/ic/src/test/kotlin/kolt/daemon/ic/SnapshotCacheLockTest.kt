package kolt.daemon.ic

import com.github.michaelbull.result.getOrElse
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

class SnapshotCacheLockTest {
  @Test
  fun `retention lock excludes another JVM until the reader finishes`() {
    val workDir = Files.createTempDirectory("snapshot-lock-")
    try {
      val directory = workDir.resolve("group")
      val probe = SnapshotLockProbe(workDir)
      SnapshotCacheLock.withLock(directory) {
          assertEquals("locked", probe.probe(directory.resolve("LOCK")))
        }
        .getOrElse { fail("lock failed: $it") }
      assertEquals("available", probe.probe(directory.resolve("LOCK")))
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }
}
