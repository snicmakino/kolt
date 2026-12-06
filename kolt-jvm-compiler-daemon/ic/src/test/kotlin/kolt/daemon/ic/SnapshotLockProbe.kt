package kolt.daemon.ic

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class SnapshotLockProbe(private val workDir: Path) {
  private val source =
    Files.writeString(
      workDir.resolve("Probe.java"),
      """
        import java.nio.channels.FileChannel;
        import java.nio.file.Path;
        import java.nio.file.StandardOpenOption;
        class Probe {
          public static void main(String[] args) throws Exception {
            try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
              System.out.println(lock == null ? "locked" : "available");
            }
          }
        }
      """
        .trimIndent(),
    )

  fun probe(lockPath: Path): String {
    val output = workDir.resolve("probe.out")
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    val process =
      ProcessBuilder(java, source.toString(), lockPath.toString())
        .redirectErrorStream(true)
        .redirectOutput(output.toFile())
        .start()
    try {
      assertTrue(process.waitFor(30, TimeUnit.SECONDS), "lock probe timed out")
      assertEquals(0, process.exitValue(), Files.readString(output))
      return Files.readString(output).trim()
    } finally {
      if (process.isAlive) process.destroyForcibly().waitFor()
    }
  }
}
