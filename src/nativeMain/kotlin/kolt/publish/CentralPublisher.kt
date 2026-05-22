package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.CentralPublishSpec
import kolt.config.KoltConfig
import kolt.config.PublishSection
import kolt.config.RepositoryAuth
import kolt.infra.deleteFile
import kolt.infra.writeFileAsString
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.getpid

const val DEFAULT_POLL_INTERVAL = 10L
const val DEFAULT_POLL_TIMEOUT = 1200L

// Orchestrates the Central path: gpg/POM preflight, then assemble the four
// signed artifacts plus their checksums into one Maven-layout bundle and upload
// it to the Portal. The poll loop and terminal classification live in a separate
// step. The Signer is owned here so preflight and the actual signing use the
// same key (no drift). The credential lives only inside RepositoryAuth.Basic and
// is never read here — PortalClient builds the Authorization header itself.
class CentralPublisher(
  private val config: KoltConfig,
  private val publish: PublishSection,
  private val central: CentralPublishSpec,
  private val auth: RepositoryAuth.Basic,
  private val signer: Signer = Signer(central.signingKeyId),
  private val portal: PortalClient = PortalClient(auth),
  private val pollIntervalSeconds: Long = DEFAULT_POLL_INTERVAL,
  private val pollTimeoutSeconds: Long = DEFAULT_POLL_TIMEOUT,
) {
  // Build-time gate run before the project build: gpg availability + signing key
  // presence, then POM completeness. Both must pass so a missing field or absent
  // key fails fast rather than after a wasted build and upload round-trip.
  fun precheck(): Result<Unit, PublishError> {
    signer.preflight().getError()?.let {
      return Err(mapSignError(it))
    }
    enforceCentralPom(config, publish).getError()?.let {
      return Err(it)
    }
    return Ok(Unit)
  }

  // Stage POM + sources + stub javadoc next to the built jar, sign all four,
  // assemble the bundle, and upload it. Every kolt-owned temp registers in a
  // single list cleaned in the finally on every path. The built jar is the build
  // output and is NOT staged for deletion.
  @OptIn(ExperimentalForeignApi::class)
  internal fun assembleAndUpload(builtJarPath: String): Result<String, PublishError> {
    val artifact = config.name
    val version = config.version
    val jarName = jarFileName(artifact, version)
    val pomName = pomFileName(artifact, version)
    val sourcesName = sourcesJarFileName(artifact, version)
    val javadocName = "$artifact-$version-javadoc.jar"

    val stagedTemp = mutableListOf<String>()
    try {
      val pomPath = tempPath(pomName)
      stagedTemp += pomPath
      writeFileAsString(pomPath, generatePom(config, publish)).getOrElse {
        return Err(PublishError.BundleAssemblyFailed("failed to stage generated POM"))
      }

      val sourcesPath = tempPath(sourcesName)
      stagedTemp += sourcesPath
      buildSourcesJar(config, sourcesPath).getOrElse {
        return Err(PublishError.SourcesJarFailed(sourcesJarFailureMessage(it)))
      }

      val javadocPath = tempPath(javadocName)
      stagedTemp += javadocPath
      buildStubJavadocJar(javadocPath).getOrElse {
        return Err(PublishError.SourcesJarFailed(sourcesJarFailureMessage(it)))
      }

      val toSign =
        listOf(
          jarName to builtJarPath,
          pomName to pomPath,
          sourcesName to sourcesPath,
          javadocName to javadocPath,
        )
      val ascPaths = mutableMapOf<String, String>()
      for ((fileName, path) in toSign) {
        val asc =
          signer.signDetached(path).getOrElse {
            return Err(mapSignError(it))
          }
        stagedTemp += asc
        ascPaths[fileName] = asc
      }

      val bundlePath = tempPath("bundle.zip")
      stagedTemp += bundlePath
      val artifacts =
        listOf(
          BundleArtifact(jarName, builtJarPath),
          BundleArtifact(pomName, pomPath),
          BundleArtifact(sourcesName, sourcesPath),
          BundleArtifact(javadocName, javadocPath),
        )
      assembleBundle(publish.group, artifact, version, artifacts, ascPaths, bundlePath).getOrElse {
        return Err(it)
      }

      return portal.uploadBundle(bundlePath, central.publishingMode)
    } finally {
      for (path in stagedTemp) deleteFile(path)
    }
  }
}

@OptIn(ExperimentalForeignApi::class)
private fun tempPath(fileName: String): String = "/tmp/kolt_publish_${getpid()}_$fileName"

private fun sourcesJarFailureMessage(error: SourcesJarError): String =
  when (error) {
    is SourcesJarError.NoSources -> "no .kt sources found to package (check [build] sources)"
    is SourcesJarError.ReadFailed -> "failed to read source file ${error.path}"
    is SourcesJarError.WriteFailed -> "failed to write jar ${error.path}"
  }

private fun mapSignError(error: SignError): PublishError =
  when (error) {
    is SignError.GpgUnavailable -> PublishError.GpgUnavailable
    is SignError.SigningKeyMissing -> PublishError.SigningKeyMissing(error.keyId)
    is SignError.SigningFailed -> PublishError.SigningFailed(error.file, error.exitCode)
  }
