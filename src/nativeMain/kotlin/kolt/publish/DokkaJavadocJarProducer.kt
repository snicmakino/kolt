package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltConfig
import kolt.infra.ProcessError
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.executeCommand
import kolt.infra.formatProcessError
import kolt.infra.removeDirectoryRecursive
import kolt.infra.writeFileAsString
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import platform.posix.getpid

class DokkaJavadocJarProducer(
  private val config: KoltConfig,
  private val javaPath: String,
  private val cacheBase: String,
  private val resolveToolchain: () -> Result<DokkaToolchainJars, String> = {
    DokkaToolchain.resolve(config, cacheBase)
  },
  private val runProcess: (List<String>) -> Result<Int, ProcessError> = ::executeCommand,
) : JavadocJarProducer {

  @OptIn(ExperimentalForeignApi::class)
  override fun build(outputPath: String): Result<Unit, PublishError> {
    val toolchain =
      resolveToolchain().getOrElse {
        return Err(PublishError.ArtifactBuildFailed("failed to provision Dokka toolchain: $it"))
      }

    val workDir = "/tmp/kolt_dokka_${getpid()}"
    val outputDir = "$workDir/html"
    val configPath = "$workDir/dokka-config.json"
    try {
      ensureDirectoryRecursive(outputDir).getOrElse {
        return Err(PublishError.ArtifactBuildFailed("failed to create Dokka work dir: ${it.path}"))
      }

      val configJson = renderDokkaConfig(toolchain, outputDir)
      writeFileAsString(configPath, configJson).getOrElse {
        return Err(
          PublishError.ArtifactBuildFailed("failed to write dokka-config.json: ${it.path}")
        )
      }

      runProcess(listOf(javaPath, "-jar", toolchain.cliJar, configPath)).getOrElse {
        return Err(
          PublishError.ArtifactBuildFailed(
            "Dokka failed to generate documentation: ${formatProcessError(it, "dokka")}"
          )
        )
      }

      buildJarFromDirectory(outputDir, outputPath).getOrElse {
        return Err(
          PublishError.ArtifactBuildFailed("failed to package javadoc jar: ${jarFailure(it)}")
        )
      }

      return Ok(Unit)
    } finally {
      removeDirectoryRecursive(workDir)
    }
  }

  private fun renderDokkaConfig(toolchain: DokkaToolchainJars, outputDir: String): String {
    val moduleName = config.name
    // Dokka's pluginsConfiguration.values is a double-encoded JSON string: the
    // inner object is serialized to a String and placed back as a JSON value.
    // A flat top-level footerMessage is silently ignored, so this nested form is
    // what realizes the best-effort determinism.
    val pluginValues =
      Json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject { put("footerMessage", moduleName) },
      )

    val root = buildJsonObject {
      put("moduleName", moduleName)
      put("outputDir", outputDir)
      putJsonArray("sourceSets") {
        add(
          buildJsonObject {
            putJsonObject("sourceSetID") {
              put("scopeId", moduleName)
              put("sourceSetName", "main")
            }
            putJsonArray("sourceRoots") { config.build.sources.forEach { add(it) } }
            putJsonArray("classpath") {}
          }
        )
      }
      putJsonArray("pluginsClasspath") { toolchain.pluginsClasspath.forEach { add(it) } }
      putJsonArray("pluginsConfiguration") {
        add(
          buildJsonObject {
            put("fqPluginName", "org.jetbrains.dokka.base.DokkaBase")
            put("serializationFormat", "JSON")
            put("values", pluginValues)
          }
        )
      }
    }
    return Json.encodeToString(JsonObject.serializer(), root)
  }

  private fun jarFailure(error: JarPackagingError): String =
    when (error) {
      is JarPackagingError.Empty -> "Dokka produced no output in ${error.rootDir}"
      is JarPackagingError.ReadFailed -> "failed to read ${error.path}"
      is JarPackagingError.WriteFailed -> "failed to write ${error.path}"
    }
}
