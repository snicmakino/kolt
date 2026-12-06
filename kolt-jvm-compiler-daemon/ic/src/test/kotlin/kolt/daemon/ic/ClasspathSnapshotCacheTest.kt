@file:OptIn(ExperimentalBuildToolsApi::class)

package kolt.daemon.ic

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.jar.JarFile
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.KotlinToolchains
import org.jetbrains.kotlin.buildtools.api.SharedApiClassesClassLoader
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue

class ClasspathSnapshotCacheTest {

  private val snapshotsDestination = Files.createTempDirectory("cp-request-")

  @org.junit.jupiter.api.AfterEach
  fun cleanRequestSnapshots() {
    snapshotsDestination.toFile().deleteRecursively()
  }

  private val btaImplJars: List<Path> = systemClasspath("kolt.ic.btaImplClasspath")
  private val fixtureClasspath: List<Path> = systemClasspath("kolt.ic.fixtureClasspath")

  private fun loadToolchain(): KotlinToolchains {
    val urls = btaImplJars.map { it.toUri().toURL() }.toTypedArray()
    val loader = URLClassLoader(urls, SharedApiClassesClassLoader())
    return KotlinToolchains.loadImplementation(loader)
  }

  @Test
  fun `directory edits retain only the latest snapshot across cache restarts`() {
    val workDir = Files.createTempDirectory("cp-retention-")
    try {
      val classes = Files.createDirectories(workDir.resolve("classes"))
      val snapshots = workDir.resolve("snapshots")
      val toolchain = loadToolchain()
      var cache = ClasspathSnapshotCache(toolchain, snapshots)
      val retainedCopies = mutableListOf<Pair<Path, ByteArray>>()
      JarFile(fixtureClasspath.last().toFile()).use { jar ->
        val entries =
          jar.entries().asSequence().filter { it.name.endsWith(".class") }.take(5).toList()
        assertEquals(5, entries.size)
        for ((index, entry) in entries.withIndex()) {
          val file = classes.resolve(entry.name)
          Files.createDirectories(file.parent)
          jar.getInputStream(entry).use { Files.copy(it, file) }
          if (index == 3) cache = ClasspathSnapshotCache(toolchain, snapshots)
          val result = cache.getOrComputeSnapshots(listOf(classes), snapshotsDestination)
          assertEquals(1, result.size)
          assertTrue(Files.size(result.single()) > 0)
          retainedCopies.forEach { (path, bytes) ->
            assertContentEquals(bytes, Files.readAllBytes(path))
          }
          retainedCopies += result.single() to Files.readAllBytes(result.single())
          Files.walk(snapshots).use { files ->
            assertEquals(1L, files.filter { it.toString().endsWith(".snapshot") }.count())
          }
        }
      }
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun `excluded metadata directories are pruned before traversal`() {
    val workDir = Files.createTempDirectory("cp-excluded-directory-")
    try {
      assumeTrue(Files.getFileStore(workDir).supportsFileAttributeView("posix"))
      val classes = Files.createDirectories(workDir.resolve("classes"))
      val cache = ClasspathSnapshotCache(loadToolchain(), workDir.resolve("snapshots"))
      val shrunk = ShrunkClasspathSnapshotCache(workDir.resolve("shrunk"))
      val before = cache.getOrComputeSnapshots(listOf(classes), snapshotsDestination)
      assertEquals(1, before.size)
      val shrunkBefore = shrunk.classpathKey(listOf(classes))
      val metadata = Files.createDirectories(classes.resolve("mEtA-InF"))
      val permissions = Files.getPosixFilePermissions(metadata)
      try {
        Files.setPosixFilePermissions(metadata, emptySet())
        assumeFalse(Files.isReadable(metadata), "requires an unprivileged user")

        assertEquals(before, cache.getOrComputeSnapshots(listOf(classes), snapshotsDestination))
        assertEquals(shrunkBefore, shrunk.classpathKey(listOf(classes)))
      } finally {
        Files.setPosixFilePermissions(metadata, permissions)
      }
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun `files excluded from BTA snapshots do not change either directory cache key`() {
    val workDir = Files.createTempDirectory("cp-ignored-files-")
    try {
      val classes = Files.createDirectories(workDir.resolve("classes"))
      val cache = ClasspathSnapshotCache(loadToolchain(), workDir.resolve("snapshots"))
      val shrunk = ShrunkClasspathSnapshotCache(workDir.resolve("shrunk"))
      val before = cache.getOrComputeSnapshots(listOf(classes), snapshotsDestination)
      assertEquals(1, before.size)
      val shrunkBefore = shrunk.classpathKey(listOf(classes))
      Files.writeString(classes.resolve("Module-Info.ClAsS"), "ignored module descriptor")
      val metadata = Files.createDirectories(classes.resolve("mEtA-InF"))
      Files.writeString(metadata.resolve("Ignored.class"), "ignored metadata class")
      val resource = Files.writeString(classes.resolve("asset.bin"), "unrelated resource")
      if (Files.getFileStore(workDir).supportsFileAttributeView("posix")) {
        Files.setPosixFilePermissions(resource, emptySet())
      }

      assertEquals(before, cache.getOrComputeSnapshots(listOf(classes), snapshotsDestination))
      assertEquals(shrunkBefore, shrunk.classpathKey(listOf(classes)))
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun `removing a class behind a directory link invalidates both snapshot caches`() {
    val workDir = Files.createTempDirectory("cp-directory-link-")
    try {
      assumeTrue(Files.getFileStore(workDir).supportsFileAttributeView("posix"))
      val target = Files.createDirectories(workDir.resolve("target"))
      val classes =
        JarFile(fixtureClasspath.last().toFile()).use { jar ->
          jar
            .entries()
            .asSequence()
            .filter { it.name.endsWith(".class") }
            .map { entry ->
              val file = target.resolve(entry.name)
              Files.createDirectories(file.parent)
              jar.getInputStream(entry).use { Files.copy(it, file) }
              file
            }
            .toList()
        }
      val link = Files.createSymbolicLink(workDir.resolve("classes"), target)
      val cache = ClasspathSnapshotCache(loadToolchain(), workDir.resolve("snapshots"))
      val shrunk = ShrunkClasspathSnapshotCache(workDir.resolve("shrunk"))
      Files.setLastModifiedTime(target, FileTime.fromMillis(1_700_000_000_000))
      val before = cache.getOrComputeSnapshots(listOf(link), snapshotsDestination).single()
      val shrunkBefore = shrunk.classpathKey(listOf(link))

      Files.delete(classes.first())
      Files.setLastModifiedTime(target, FileTime.fromMillis(1_700_000_002_000))

      assertNotEquals(
        before,
        cache.getOrComputeSnapshots(listOf(link), snapshotsDestination).single(),
      )
      assertNotEquals(shrunkBefore, shrunk.classpathKey(listOf(link)))
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun `jar keys retain the original path mtime size digest in both caches`() {
    val workDir = Files.createTempDirectory("cp-jar-key-")
    try {
      val jar = Files.copy(fixtureClasspath.last(), workDir.resolve("dependency.jar"))
      val timestamp = FileTime.fromMillis(1_700_000_000_000)
      Files.setLastModifiedTime(jar, timestamp)
      val digest = MessageDigest.getInstance("SHA-256")
      val expected =
        digest.digest(
          "${jar.toAbsolutePath()}|${timestamp.toMillis()}|${Files.size(jar)}"
            .toByteArray(Charsets.UTF_8)
        )
      assertContentEquals(expected, classpathEntryDigest(jar))
      val cache = ClasspathSnapshotCache(loadToolchain(), workDir.resolve("snapshots"))
      val entryHex = expected.take(16).joinToString("") { "%02x".format(it) }
      assertEquals(
        "dependency-$entryHex.snapshot",
        cache.getOrComputeSnapshots(listOf(jar), snapshotsDestination).single().fileName.toString(),
      )
      val shrunkHex = digest.digest(expected).take(16).joinToString("") { "%02x".format(it) }
      assertEquals(
        ShrunkClasspathSnapshotCache.ClasspathKey(shrunkHex),
        ShrunkClasspathSnapshotCache(workDir.resolve("shrunk")).classpathKey(listOf(jar)),
      )
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun `second call for same classpath returns cached snapshots without recomputation`() {
    val toolchain = loadToolchain()
    val snapshotsDir =
      Files.createTempDirectory("cp-cache-hit-").resolve("snapshots").apply { createDirectories() }

    val metrics = RecordingMetricsSink()
    val cache = ClasspathSnapshotCache(toolchain, snapshotsDir, metrics)

    // First call: all misses
    val first = cache.getOrComputeSnapshots(fixtureClasspath, snapshotsDestination)
    assertEquals(fixtureClasspath.size, first.size)
    first.forEach { assertTrue(Files.exists(it), "snapshot file must exist: $it") }

    val firstMetrics = metrics.snapshotAndReset()
    val firstMisses = firstMetrics.count { it.first == ClasspathSnapshotCache.METRIC_MISS }
    assertEquals(fixtureClasspath.size, firstMisses, "first call should miss for every entry")

    // Second call: all hits
    val second = cache.getOrComputeSnapshots(fixtureClasspath, snapshotsDestination)
    assertEquals(first, second, "cached result must equal first result")

    val secondMetrics = metrics.snapshotAndReset()
    val secondHits = secondMetrics.count { it.first == ClasspathSnapshotCache.METRIC_HIT }
    val secondMisses = secondMetrics.count { it.first == ClasspathSnapshotCache.METRIC_MISS }
    assertEquals(fixtureClasspath.size, secondHits, "second call should hit for every entry")
    assertEquals(0, secondMisses, "second call should have zero misses")
  }

  @Test
  fun `cache miss when file mtime changes`() {
    val toolchain = loadToolchain()
    val workDir = Files.createTempDirectory("cp-cache-mtime-")
    val snapshotsDir = workDir.resolve("snapshots").apply { createDirectories() }

    // Create a small jar to control mtime
    val jarFile = workDir.resolve("test.jar")
    Files.copy(fixtureClasspath.last(), jarFile)

    val metrics = RecordingMetricsSink()
    val cache = ClasspathSnapshotCache(toolchain, snapshotsDir, metrics)

    val classpath = listOf(jarFile)

    // First call: miss
    cache.getOrComputeSnapshots(classpath, snapshotsDestination)
    metrics.snapshotAndReset()

    // Touch mtime
    val newMtime =
      java.nio.file.attribute.FileTime.fromMillis(
        Files.getLastModifiedTime(jarFile).toMillis() + 2000
      )
    Files.setLastModifiedTime(jarFile, newMtime)

    // Second call: miss (mtime changed)
    cache.getOrComputeSnapshots(classpath, snapshotsDestination)
    val secondMetrics = metrics.snapshotAndReset()
    val misses = secondMetrics.count { it.first == ClasspathSnapshotCache.METRIC_MISS }
    assertEquals(1, misses, "mtime change should cause cache miss")
  }

  @Test
  fun `file-backed recovery after in-memory cache is lost`() {
    val toolchain = loadToolchain()
    val snapshotsDir =
      Files.createTempDirectory("cp-cache-recovery-").resolve("snapshots").apply {
        createDirectories()
      }

    val metrics1 = RecordingMetricsSink()
    val cache1 = ClasspathSnapshotCache(toolchain, snapshotsDir, metrics1)

    // Populate cache and snapshot files
    val first = cache1.getOrComputeSnapshots(fixtureClasspath, snapshotsDestination)

    // Create a NEW cache instance (simulates daemon restart), same snapshotsDir
    val metrics2 = RecordingMetricsSink()
    val cache2 = ClasspathSnapshotCache(toolchain, snapshotsDir, metrics2)

    val second = cache2.getOrComputeSnapshots(fixtureClasspath, snapshotsDestination)
    assertEquals(first, second, "file-backed recovery must return same paths")

    val secondMetrics = metrics2.snapshotAndReset()
    val hits = secondMetrics.count { it.first == ClasspathSnapshotCache.METRIC_HIT }
    assertEquals(fixtureClasspath.size, hits, "file-backed recovery should count as hits")
  }

  @Test
  fun `deleted snapshot file triggers recomputation`() {
    val toolchain = loadToolchain()
    val snapshotsDir =
      Files.createTempDirectory("cp-cache-deleted-").resolve("snapshots").apply {
        createDirectories()
      }

    val metrics = RecordingMetricsSink()
    val cache = ClasspathSnapshotCache(toolchain, snapshotsDir, metrics)

    val first = cache.getOrComputeSnapshots(fixtureClasspath, snapshotsDestination)
    metrics.snapshotAndReset()

    // Delete the first snapshot file (simulates self-heal wipe)
    Files.delete(first[0])

    val second = cache.getOrComputeSnapshots(fixtureClasspath, snapshotsDestination)
    assertTrue(Files.exists(second[0]), "snapshot must be recomputed after deletion")

    val postDeleteMetrics = metrics.snapshotAndReset()
    val misses = postDeleteMetrics.count { it.first == ClasspathSnapshotCache.METRIC_MISS }
    assertTrue(misses >= 1, "at least one miss expected after file deletion")
  }

  @Test
  fun `non-existent classpath entry causes all-or-nothing fallback to empty list`() {
    val toolchain = loadToolchain()
    val snapshotsDir =
      Files.createTempDirectory("cp-cache-aon-").resolve("snapshots").apply { createDirectories() }

    val metrics = RecordingMetricsSink()
    val cache = ClasspathSnapshotCache(toolchain, snapshotsDir, metrics)

    val classpath = fixtureClasspath + Path.of("/nonexistent/bogus.jar")

    val result = cache.getOrComputeSnapshots(classpath, snapshotsDestination)
    assertEquals(emptyList<Path>(), result, "any failure must fall back to empty list")

    val events = metrics.snapshotAndReset()
    val errors = events.count { it.first == ClasspathSnapshotCache.METRIC_ERROR }
    assertEquals(0, errors, "non-existent entry returns null, not an error")
  }

  private class RecordingMetricsSink : IcMetricsSink {
    private val events: MutableList<Pair<String, Long>> = mutableListOf()

    override fun record(name: String, value: Long) {
      events += name to value
    }

    fun snapshotAndReset(): List<Pair<String, Long>> {
      val snap = events.toList()
      events.clear()
      return snap
    }
  }

  private fun systemClasspath(key: String): List<Path> {
    val raw =
      System.getProperty(key)
        ?: error(
          "$key system property not set — check kolt-jvm-compiler-daemon/kolt.toml [test.sys_props]"
        )
    return raw.split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
  }
}
