package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltConfig
import kolt.config.MAVEN_CENTRAL_BASE
import kolt.config.Repository
import kolt.resolve.Coordinate
import kolt.resolve.ResolveError
import kolt.resolve.ResolverDeps
import kolt.resolve.defaultResolverDeps
import kolt.resolve.resolveSingleArtifact
import kolt.resolve.resolveTransitive

data class DokkaToolchainJars(val cliJar: String, val pluginsClasspath: List<String>)

// Dokka is the first multi-jar tool kolt provisions: a self-contained CLI
// runner (the `-jar` slot) plus a transitive plugins classpath. Pinning only
// the root coordinates and letting the transitive resolver compute the closure
// keeps the plugins classpath correct-by-construction; a hand-listed jar set
// would drift and fail only at Dokka runtime with ClassNotFoundException.
object DokkaToolchain {
  const val DOKKA_VERSION = "2.2.0"

  private const val DOKKA_GROUP = "org.jetbrains.dokka"

  private val pluginSeeds =
    mapOf(
      "$DOKKA_GROUP:dokka-base" to DOKKA_VERSION,
      "$DOKKA_GROUP:javadoc-plugin" to DOKKA_VERSION,
      "$DOKKA_GROUP:kotlin-as-java-plugin" to DOKKA_VERSION,
      "$DOKKA_GROUP:analysis-kotlin-descriptors" to DOKKA_VERSION,
    )

  fun resolve(
    config: KoltConfig,
    cacheBase: String,
    deps: ResolverDeps = defaultResolverDeps(),
  ): Result<DokkaToolchainJars, String> {
    // Force Maven Central + a JVM target so resolution treats Dokka jars as
    // JVM artifacts regardless of the project's own repos/target. resolveTransitive
    // is called directly to bypass resolve()'s native-target routing.
    val centralRepo = Repository(name = "central", url = MAVEN_CENTRAL_BASE, auth = null)
    val dokkaConfig =
      config.copy(
        repositories = mapOf("central" to centralRepo),
        build = config.build.copy(target = "jvm"),
      )

    val cli =
      resolveSingleArtifact(
          coord = Coordinate(DOKKA_GROUP, "dokka-cli", DOKKA_VERSION),
          classifier = null,
          repos = listOf(centralRepo),
          cacheBase = cacheBase,
          deps = deps,
        )
        .getOrElse {
          return errorOf("dokka-cli", it)
        }

    val plugins =
      resolveTransitive(
          config = dokkaConfig,
          existingLock = null,
          cacheBase = cacheBase,
          deps = deps,
          mainSeeds = pluginSeeds,
          testSeeds = emptyMap(),
        )
        .getOrElse {
          return errorOf("plugins", it)
        }

    return Ok(
      DokkaToolchainJars(
        cliJar = cli.cachePath,
        pluginsClasspath = plugins.deps.map { it.cachePath },
      )
    )
  }

  private fun errorOf(part: String, error: ResolveError): Result<DokkaToolchainJars, String> =
    Err("failed to resolve Dokka $part: $error")
}
