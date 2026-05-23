package kolt.publish

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.extractArchive
import kolt.infra.fileExists
import kolt.infra.listFiles
import kolt.infra.listSubdirectories
import kolt.infra.readFileBytes
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.mkdtemp

@OptIn(ExperimentalForeignApi::class)
class DirectoryJarTest {

  @Test
  fun packsNestedTreeWithForwardSlashRelativeNames() {
    withTempDir { root ->
      val tree = "$root/tree"
      write("$tree/a.txt", "alpha")
      write("$tree/sub/b.txt", "bravo")
      write("$tree/sub/deep/c.txt", "charlie")

      val jar = "$root/out.jar"
      assertNull(buildJarFromDirectory(tree, jar).getError(), "build should succeed")
      assertTrue(fileExists(jar), "jar must exist")

      val dest = "$root/extracted"
      ensureDirectoryRecursive(dest).getError()?.let { fail("mkdir extracted failed: $it") }
      extractArchive(jar, dest).getError()?.let { fail("extractArchive failed: $it") }

      assertEquals(listOf("a.txt", "sub/b.txt", "sub/deep/c.txt"), relativeFiles(dest))
      assertEquals("alpha", readFileBytes("$dest/a.txt").get()?.decodeToString())
      assertEquals("bravo", readFileBytes("$dest/sub/b.txt").get()?.decodeToString())
      assertEquals("charlie", readFileBytes("$dest/sub/deep/c.txt").get()?.decodeToString())
    }
  }

  @Test
  fun sameTreePackedTwiceIsByteIdentical() {
    withTempDir { root ->
      val tree = "$root/tree"
      write("$tree/zeta/z.txt", "z")
      write("$tree/alpha/a.txt", "a")
      write("$tree/mid.txt", "m")

      val first = "$root/first.jar"
      val second = "$root/second.jar"
      assertNull(buildJarFromDirectory(tree, first).getError())
      assertNull(buildJarFromDirectory(tree, second).getError())

      val a = readFileBytes(first).get() ?: fail("read first jar failed")
      val b = readFileBytes(second).get() ?: fail("read second jar failed")
      assertTrue(a.contentEquals(b), "identical tree must yield byte-identical jars")
    }
  }

  @Test
  fun emptyDirectoryYieldsEmptyErrorAndWritesNoFile() {
    withTempDir { root ->
      val tree = "$root/empty"
      ensureDirectoryRecursive(tree).getError()?.let { fail("mkdir empty failed: $it") }

      val jar = "$root/out.jar"
      val err = buildJarFromDirectory(tree, jar).getError()
      assertIs<JarPackagingError.Empty>(err)
      assertEquals(tree, err.rootDir)
      assertFalse(fileExists(jar), "no jar should be written for an empty tree")
    }
  }

  private fun relativeFiles(dest: String): List<String> {
    val out = mutableListOf<String>()
    collect(dest, "", out)
    return out.sorted()
  }

  private fun collect(dir: String, prefix: String, out: MutableList<String>) {
    val files = listFiles(dir).get() ?: fail("listFiles failed for $dir")
    for (f in files) out.add(if (prefix.isEmpty()) f else "$prefix/$f")
    val subs = listSubdirectories(dir).get() ?: fail("listSubdirectories failed for $dir")
    for (s in subs) collect("$dir/$s", if (prefix.isEmpty()) s else "$prefix/$s", out)
  }

  private fun withTempDir(body: (root: String) -> Unit) {
    val root = createTempDir("kolt_dirjar_")
    try {
      body(root)
    } finally {
      removeDirectoryRecursive(root)
    }
  }

  private fun write(path: String, content: String) {
    val parent = path.substringBeforeLast('/')
    ensureDirectoryRecursive(parent).getError()?.let {
      fail("ensureDirectoryRecursive failed: $it")
    }
    writeFileAsString(path, content).getError()?.let { fail("writeFileAsString failed: $it") }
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
