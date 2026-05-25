package kolt.publish

import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.cli.ensureJdkBinsFromConfig
import kolt.config.resolveKoltPaths
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.eprintln
import kolt.infra.extractArchive
import kolt.infra.listFiles
import kolt.infra.listSubdirectories
import kolt.infra.readFileBytes
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.getenv
import platform.posix.mkdtemp
import platform.posix.remove

// End-to-end Dokka run: real `DokkaToolchain.resolve` downloads the Dokka jar
// closure over libcurl from Maven Central AND `DokkaJavadocJarProducer.build`
// forks a `java -jar dokka-cli` subprocess via `executeCommand` — in the same
// test kexe. The libcurl-then-fork combination leaks pthread/socket state that
// deadlocks a later fork()ing test in the shared suite (the measured ~2h hang
// behind #444 / #443). It is therefore env-gated (KOLT_DOKKA_WIRE_IT=1, mirroring
// CentralPublishWireIT) so the default `kolt test` skips it, and CI runs it by
// selecting ONLY this class via --ktest_filter so it executes in its own process
// with no forking test present. Never add a forking test to this class or to
// that filter selection.
//
// Scope: prove the real Dokka pipeline produces a usable javadoc jar — toolchain
// downloaded (2.1), Dokka generates HTML in javadoc format (1.1, 1.2) for a
// public declaration (1.4) over a tiny one-source-root fixture. Uses the real
// resolveToolchain + real executeCommand seams (DokkaJavadocJarProducer
// defaults), a real resolved JDK java, and the real ~/.kolt cache so the ~85MB
// analysis jar caches across runs.
@OptIn(ExperimentalForeignApi::class)
class DokkaJavadocWireTest {

  private var skipNoticePrinted = false

  private fun enabled(): Boolean {
    val on = getenv("KOLT_DOKKA_WIRE_IT")?.toKString() == "1"
    if (!on && !skipNoticePrinted) {
      skipNoticePrinted = true
      eprintln(
        "DokkaJavadocWireTest: skipped (set KOLT_DOKKA_WIRE_IT=1 to enable; " +
          "run it isolated via --ktest_filter, never alongside a forking test)"
      )
    }
    return on
  }

  @Test
  fun realDokkaRunProducesHtmlForPublicDeclaration() {
    if (!enabled()) return

    val projectRoot = createTempDir("kolt_dokka_wire_it_")
    val outputJar = "$projectRoot/javadoc.jar"
    val extractDir = "$projectRoot/extracted"
    try {
      // One directory source root holding a single public declaration; Dokka
      // must render HTML naming it.
      val sourceRoot = "$projectRoot/src"
      val pkgDir = "$sourceRoot/pkg"
      ensureDirectoryRecursive(pkgDir).getError()?.let { fail("mkdir source root failed: $it") }
      writeFileAsString(
          "$pkgDir/WireProbe.kt",
          "package pkg\n\npublic class WireProbe {\n  public fun documentedFn() {}\n}\n",
        )
        .getError()
        ?.let { fail("failed to stage source: $it") }

      val config = testConfig(name = "WireProbeLib", sources = listOf(sourceRoot))

      val paths = resolveKoltPaths().getOrElse { fail("resolveKoltPaths failed: $it") }
      val jdkBins =
        ensureJdkBinsFromConfig(config, paths).getOrElse { fail("ensureJdkBins failed: $it") }

      // Default seams: real DokkaToolchain.resolve over libcurl + real
      // executeCommand fork. Real cache base so the heavy analysis jar persists.
      val producer =
        DokkaJavadocJarProducer(
          config = config,
          javaPath = jdkBins.java,
          cacheBase = paths.cacheBase,
        )

      producer.build(outputJar).getError()?.let { fail("Dokka build failed: $it") }

      ensureDirectoryRecursive(extractDir).getError()?.let { fail("mkdir extracted failed: $it") }
      extractArchive(outputJar, extractDir).getError()?.let { fail("extractArchive failed: $it") }

      val htmlFiles = collectFiles(extractDir).filter { it.endsWith(".html") }
      assertTrue(
        htmlFiles.isNotEmpty(),
        "javadoc jar must contain at least one .html file, found: ${collectFiles(extractDir)}",
      )

      val mentionsDeclaration =
        htmlFiles.any { rel ->
          val bytes =
            readFileBytes("$extractDir/$rel").getOrElse {
              return@any false
            }
          val text = bytes.decodeToString()
          text.contains("WireProbe") || text.contains("documentedFn")
        }
      assertTrue(
        mentionsDeclaration,
        "some HTML must document the public declaration (WireProbe / documentedFn)",
      )
    } finally {
      remove(outputJar)
      removeDirectoryRecursive(projectRoot)
    }
  }

  private fun collectFiles(root: String): List<String> {
    val out = mutableListOf<String>()
    walk(root, "", out)
    return out.sorted()
  }

  private fun walk(dir: String, prefix: String, out: MutableList<String>) {
    val files =
      listFiles(dir).getOrElse {
        return
      }
    for (f in files) out.add(if (prefix.isEmpty()) f else "$prefix/$f")
    val subs =
      listSubdirectories(dir).getOrElse {
        return
      }
    for (s in subs) walk("$dir/$s", if (prefix.isEmpty()) s else "$prefix/$s", out)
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
