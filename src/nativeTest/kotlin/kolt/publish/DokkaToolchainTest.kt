package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import kolt.config.MAVEN_CENTRAL_BASE
import kolt.config.Repository
import kolt.infra.DownloadError
import kolt.infra.MkdirFailed
import kolt.infra.OpenFailed
import kolt.infra.Sha256Error
import kolt.resolve.ResolverDeps
import kolt.testConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DokkaToolchainTest {

  private val pluginSeeds =
    listOf("dokka-base", "javadoc-plugin", "kotlin-as-java-plugin", "analysis-kotlin-descriptors")

  private fun minimalPom(artifact: String) =
    """
        <project>
            <groupId>org.jetbrains.dokka</groupId>
            <artifactId>$artifact</artifactId>
            <version>${DokkaToolchain.DOKKA_VERSION}</version>
        </project>
    """
      .trimIndent()

  // POM + jar paths for the four plugin seeds, plus the dokka-cli jar.
  private fun fullCache(): Map<String, String> {
    val base = "/cache/org/jetbrains/dokka"
    val v = DokkaToolchain.DOKKA_VERSION
    val sha = mutableMapOf<String, String>()
    val poms = mutableMapOf<String, String>()
    for (a in pluginSeeds) {
      sha["$base/$a/$v/$a-$v.jar"] = "hash-$a"
      poms["$base/$a/$v/$a-$v.pom"] = minimalPom(a)
    }
    sha["$base/dokka-cli/$v/dokka-cli-$v.jar"] = "hash-cli"
    return sha + poms
  }

  // Maven Central must be the only repository the resolver ever contacts,
  // regardless of what the project config declared. A regression that forgot
  // the `config.copy(repositories = central)` override would leak the project's
  // own repos here.
  @Test
  fun forcesMavenCentralRegardlessOfProjectRepos() {
    val downloads = mutableListOf<String>()
    val deps = fakeDeps(canned = fullCache(), recordDownloads = downloads)
    val config =
      testConfig(
        repositories =
          mapOf("internal" to Repository(name = "internal", url = "https://nexus.internal/repo"))
      )

    val result = DokkaToolchain.resolve(config, "/cache", deps)
    assertNotNull(result.get(), "expected Ok: ${result.getError()}")

    assertTrue(downloads.isNotEmpty(), "resolver must have requested something")
    assertTrue(
      downloads.all { it.startsWith(MAVEN_CENTRAL_BASE) },
      "all requests must hit Maven Central, got: $downloads",
    )
  }

  // dokka-cli is the self-contained `-jar` runner (single artifact); the four
  // plugin roots drive the transitive `-pluginsClasspath`. A regression that
  // dropped a seed, or routed dokka-cli through the transitive walk, would
  // change the assembled jar set.
  @Test
  fun cliFromSingleArtifactPluginsFromTransitiveSeeds() {
    val deps = fakeDeps(canned = fullCache())

    val jars = assertNotNull(DokkaToolchain.resolve(testConfig(), "/cache", deps).get())

    val v = DokkaToolchain.DOKKA_VERSION
    assertEquals("/cache/org/jetbrains/dokka/dokka-cli/$v/dokka-cli-$v.jar", jars.cliJar)
    for (a in pluginSeeds) {
      val jar = "/cache/org/jetbrains/dokka/$a/$v/$a-$v.jar"
      assertTrue(
        jar in jars.pluginsClasspath,
        "missing plugin jar $jar in ${jars.pluginsClasspath}",
      )
    }
    // The runner must NOT pollute the plugins classpath.
    assertTrue(
      jars.pluginsClasspath.none { it.contains("dokka-cli") },
      "dokka-cli must stay off the plugins classpath: ${jars.pluginsClasspath}",
    )
  }

  // Warm cache (Req 2.2): when every jar/POM is already on disk, a resolve must
  // perform no downloads.
  @Test
  fun warmCachePerformsNoDownload() {
    val downloads = mutableListOf<String>()
    val canned = fullCache()
    // A genuine warm cache also has the per-seed .module probes resolved on
    // disk (cached as 404-or-present on the cold run), so the resolver does
    // not re-hit the network for redirect metadata.
    val v = DokkaToolchain.DOKKA_VERSION
    val warm = canned.keys.toMutableSet()
    for (a in pluginSeeds) {
      warm.add("/cache/org/jetbrains/dokka/$a/$v/$a-$v.module")
    }
    val deps = fakeDeps(canned = canned, cachedFiles = warm, recordDownloads = downloads)

    assertNotNull(DokkaToolchain.resolve(testConfig(), "/cache", deps).get())

    assertTrue(downloads.isEmpty(), "warm cache must not trigger network: got $downloads")
  }

  // Provisioning failure (Req 2.4): a download failure surfaces as Err.
  @Test
  fun resolverErrorPropagatesAsErr() {
    val deps =
      fakeDeps(
        canned = emptyMap(),
        downloadResult = { url, _ -> Err(DownloadError.NetworkError(url, "boom")) },
      )

    val err = DokkaToolchain.resolve(testConfig(), "/cache", deps).getError()
    assertNotNull(err, "expected Err on resolver failure")
  }

  private fun fakeDeps(
    canned: Map<String, String>,
    cachedFiles: MutableSet<String> = mutableSetOf(),
    recordDownloads: MutableList<String>? = null,
    downloadResult: ((String, String) -> Result<Unit, DownloadError>)? = null,
  ): ResolverDeps =
    object : ResolverDeps {
      override fun fileExists(path: String): Boolean = path in cachedFiles

      override fun ensureDirectoryRecursive(path: String): Result<Unit, MkdirFailed> = Ok(Unit)

      override fun downloadFile(
        url: String,
        destPath: String,
        headers: Map<String, String>?,
      ): Result<Unit, DownloadError> {
        recordDownloads?.add(url)
        if (downloadResult != null) return downloadResult.invoke(url, destPath)
        cachedFiles.add(destPath)
        return Ok(Unit)
      }

      override fun computeSha256(filePath: String): Result<String, Sha256Error> {
        val hash = canned[filePath] ?: return Err(Sha256Error(filePath))
        return Ok(hash)
      }

      override fun readFileContent(path: String): Result<String, OpenFailed> {
        val content = canned[path] ?: return Err(OpenFailed(path))
        return Ok(content)
      }
    }
}
