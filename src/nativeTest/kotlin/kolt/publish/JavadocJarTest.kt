package kolt.publish

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.extractArchive
import kolt.infra.fileExists
import kolt.infra.readFileBytes
import kolt.infra.removeDirectoryRecursive
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.mkdtemp

@OptIn(ExperimentalForeignApi::class)
class JavadocJarTest {

  @Test
  fun buildStubJavadocJarProducesValidArchiveWithPlaceholderEntry() {
    withTempDir { dir ->
      val jarPath = "$dir/lib-1.0.0-javadoc.jar"
      val result = buildStubJavadocJar(jarPath)
      assertNull(result.getError(), "buildStubJavadocJar should succeed")
      assertTrue(fileExists(jarPath), "javadoc jar file must exist")

      val destDir = "$dir/extracted"
      ensureDirectoryRecursive(destDir).getError()?.let { fail("mkdir extracted failed: $it") }
      extractArchive(jarPath, destDir).getError()?.let { fail("extractArchive failed: $it") }

      val placeholder = readFileBytes("$destDir/README").get()
      assertNotNull(placeholder, "extracted archive must contain the placeholder README entry")
      assertTrue(placeholder.isNotEmpty(), "placeholder entry must carry stub-notice content")
    }
  }

  @Test
  fun buildStubJavadocJarIsByteDeterministic() {
    withTempDir { dir ->
      val first = "$dir/first.jar"
      val second = "$dir/second.jar"
      assertNull(buildStubJavadocJar(first).getError())
      assertNull(buildStubJavadocJar(second).getError())

      val a = readFileBytes(first).get() ?: fail("read first jar failed")
      val b = readFileBytes(second).get() ?: fail("read second jar failed")
      assertTrue(a.contentEquals(b), "stub javadoc jars must be byte-identical")
    }
  }

  private fun withTempDir(body: (dir: String) -> Unit) {
    val dir = createTempDir("kolt_javadocjar_")
    try {
      body(dir)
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
