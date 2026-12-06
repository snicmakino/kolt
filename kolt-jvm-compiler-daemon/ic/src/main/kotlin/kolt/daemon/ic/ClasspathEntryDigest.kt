package kolt.daemon.ic

import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal fun classpathEntryDigest(entry: Path): ByteArray {
  val digest = MessageDigest.getInstance("SHA-256")
  if (Files.isDirectory(entry)) {
    digest.update("${entry.toAbsolutePath()}|directory|".toByteArray(Charsets.UTF_8))
    Files.list(entry).use { paths ->
      paths
        .filter { !it.fileName.toString().equals("META-INF", ignoreCase = true) }
        .flatMap { Files.walk(it, FileVisitOption.FOLLOW_LINKS) }
        // Mirrors Kotlin 2.5.0 ClasspathEntrySnapshotter.DEFAULT_CLASS_FILTER.
        // Never omit a file BTA snapshots; extra files may cause unnecessary invalidation.
        .filter { file ->
          val relative = entry.relativize(file).joinToString("/")
          relative.endsWith(".class", ignoreCase = true) &&
            !relative.equals("module-info.class", ignoreCase = true) &&
            !relative.startsWith("meta-inf/", ignoreCase = true) &&
            Files.isRegularFile(file)
        }
        .sorted()
        .forEach { file ->
          digest.update(entry.relativize(file).toString().toByteArray(Charsets.UTF_8))
          digest.update(0.toByte())
          val content = MessageDigest.getInstance("SHA-256")
          Files.newInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            var count = input.read(buffer)
            while (count != -1) {
              content.update(buffer, 0, count)
              count = input.read(buffer)
            }
          }
          digest.update(content.digest())
        }
    }
  } else {
    val (mtime, size) =
      if (Files.exists(entry)) {
        val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java)
        attrs.lastModifiedTime().toMillis() to attrs.size()
      } else {
        // Stable sentinel for missing entries: keys for missing files
        // do not collide with present-file keys at the same path.
        0L to -1L
      }
    digest.update("${entry.toAbsolutePath()}|$mtime|$size".toByteArray(Charsets.UTF_8))
  }
  return digest.digest()
}
