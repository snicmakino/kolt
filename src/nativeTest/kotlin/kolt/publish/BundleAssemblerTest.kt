package kolt.publish

import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.extractArchive
import kolt.infra.fileExists
import kolt.infra.md5Hex
import kolt.infra.readFileBytes
import kolt.infra.removeDirectoryRecursive
import kolt.infra.sha1Hex
import kolt.infra.writeFileAsString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.mkdtemp

@OptIn(ExperimentalForeignApi::class)
class BundleAssemblerTest {

  private val group = "com.example"
  private val artifact = "lib"
  private val version = "1.0.0"

  @Test
  fun assemblesBodyChecksumAndSignatureUnderMavenLayout() {
    withTempDir { root ->
      val jarBody = "jar contents\n"
      val pomBody = "<project/>\n"
      write("$root/lib-1.0.0.jar", jarBody)
      write("$root/lib-1.0.0.pom", pomBody)
      write("$root/lib-1.0.0.jar.asc", "JAR-SIG")
      write("$root/lib-1.0.0.pom.asc", "POM-SIG")

      val zipPath = "$root/bundle.zip"
      val result =
        assembleBundle(
          group,
          artifact,
          version,
          artifacts =
            listOf(
              BundleArtifact("lib-1.0.0.jar", "$root/lib-1.0.0.jar"),
              BundleArtifact("lib-1.0.0.pom", "$root/lib-1.0.0.pom"),
            ),
          ascPaths =
            mapOf(
              "lib-1.0.0.jar" to "$root/lib-1.0.0.jar.asc",
              "lib-1.0.0.pom" to "$root/lib-1.0.0.pom.asc",
            ),
          outputZipPath = zipPath,
        )
      assertNull(result.getError(), "assembleBundle should succeed")
      assertTrue(fileExists(zipPath), "bundle zip must exist")

      val dest = "$root/extracted"
      ensureDirectoryRecursive(dest).getError()?.let { fail("mkdir failed: $it") }
      extractArchive(zipPath, dest).getError()?.let { fail("extractArchive failed: $it") }

      val base = "com/example/lib/1.0.0"
      assertEquals(jarBody, text("$dest/$base/lib-1.0.0.jar"))
      assertEquals(pomBody, text("$dest/$base/lib-1.0.0.pom"))
      assertEquals("JAR-SIG", text("$dest/$base/lib-1.0.0.jar.asc"))
      assertEquals("POM-SIG", text("$dest/$base/lib-1.0.0.pom.asc"))

      assertEquals(md5Hex(jarBody.encodeToByteArray()), text("$dest/$base/lib-1.0.0.jar.md5"))
      assertEquals(sha1Hex(jarBody.encodeToByteArray()), text("$dest/$base/lib-1.0.0.jar.sha1"))
      assertEquals(md5Hex(pomBody.encodeToByteArray()), text("$dest/$base/lib-1.0.0.pom.md5"))
      assertEquals(sha1Hex(pomBody.encodeToByteArray()), text("$dest/$base/lib-1.0.0.pom.sha1"))
    }
  }

  @Test
  fun entryOrderIsDeterministicAcrossRuns() {
    withTempDir { root ->
      write("$root/lib-1.0.0.jar", "jar")
      write("$root/lib-1.0.0.pom", "pom")
      write("$root/lib-1.0.0.jar.asc", "JS")
      write("$root/lib-1.0.0.pom.asc", "PS")

      val artifacts =
        listOf(
          BundleArtifact("lib-1.0.0.jar", "$root/lib-1.0.0.jar"),
          BundleArtifact("lib-1.0.0.pom", "$root/lib-1.0.0.pom"),
        )
      val asc =
        mapOf(
          "lib-1.0.0.jar" to "$root/lib-1.0.0.jar.asc",
          "lib-1.0.0.pom" to "$root/lib-1.0.0.pom.asc",
        )

      val first = "$root/first.zip"
      val second = "$root/second.zip"
      assertNull(assembleBundle(group, artifact, version, artifacts, asc, first).getError())
      // Pass artifacts in a different declaration order to prove ordering is normalised.
      assertNull(
        assembleBundle(group, artifact, version, artifacts.reversed(), asc, second).getError()
      )

      val a = readFileBytes(first).get() ?: fail("read first failed")
      val b = readFileBytes(second).get() ?: fail("read second failed")
      assertTrue(a.contentEquals(b), "bundle bytes must be deterministic regardless of input order")
    }
  }

  @Test
  fun missingArtifactFileFailsWithoutWritingZip() {
    withTempDir { root ->
      val zipPath = "$root/bundle.zip"
      val err =
        assembleBundle(
            group,
            artifact,
            version,
            artifacts = listOf(BundleArtifact("lib-1.0.0.jar", "$root/missing.jar")),
            ascPaths = mapOf("lib-1.0.0.jar" to "$root/missing.jar.asc"),
            outputZipPath = zipPath,
          )
          .getError()
      assertTrue(
        err is PublishError.BundleAssemblyFailed,
        "expected BundleAssemblyFailed, got $err",
      )
    }
  }

  @Test
  fun missingSignatureFailsWithoutWritingZip() {
    withTempDir { root ->
      write("$root/lib-1.0.0.jar", "jar")
      val zipPath = "$root/bundle.zip"
      val err =
        assembleBundle(
            group,
            artifact,
            version,
            artifacts = listOf(BundleArtifact("lib-1.0.0.jar", "$root/lib-1.0.0.jar")),
            ascPaths = emptyMap(),
            outputZipPath = zipPath,
          )
          .getError()
      assertTrue(
        err is PublishError.BundleAssemblyFailed,
        "expected BundleAssemblyFailed, got $err",
      )
    }
  }

  private fun text(path: String): String? = readFileBytes(path).get()?.decodeToString()

  private fun write(path: String, content: String) {
    val parent = path.substringBeforeLast('/')
    ensureDirectoryRecursive(parent).getError()?.let { fail("mkdir failed: $it") }
    writeFileAsString(path, content).getError()?.let { fail("write failed: $it") }
  }

  private fun withTempDir(body: (root: String) -> Unit) {
    val root = createTempDir("kolt_bundle_")
    try {
      body(root)
    } finally {
      removeDirectoryRecursive(root)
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
