package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.config.CentralPublishSpec
import kolt.config.KoltConfig
import kolt.config.PublishSection
import kolt.config.PublishingMode
import kolt.config.RepositoryAuth
import kolt.infra.deleteFile
import kolt.infra.writeFileAsString
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.getpid
import platform.posix.sleep
import platform.posix.time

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
  // Time seams: real impls sleep on a monotonic clock; tests inject a no-op
  // sleep and an advanceable clock so the poll loop runs instantly and timeout
  // is simulable without wall-clock waits.
  private val sleep: (Long) -> Unit = ::defaultSleepSeconds,
  private val nowSeconds: () -> Long = ::defaultNowSeconds,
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
        return Err(PublishError.ArtifactBuildFailed(sourcesJarFailureMessage(it)))
      }

      val javadocPath = tempPath(javadocName)
      stagedTemp += javadocPath
      buildStubJavadocJar(javadocPath).getOrElse {
        return Err(PublishError.ArtifactBuildFailed(javadocJarFailureMessage(it)))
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

  // Front half (assemble + upload) composed with the deployment-status poll loop.
  // The deployment id is announced before polling so an interrupted run still
  // leaves the user a handle (7.1). The loop is owned here — it drives
  // portal.fetchStatus at the configured cadence and classifies each observed
  // state by publishing mode.
  fun publishCentral(
    builtJarPath: String,
    progress: PublishProgressSink = PublishProgressSink.NoOp,
  ): Result<CentralPublishReport, PublishError> {
    val deploymentId =
      assembleAndUpload(builtJarPath).getOrElse {
        return Err(it)
      }
    progress.onDeploymentSubmitted(deploymentId, central.publishingMode)

    val start = nowSeconds()
    var lastState = DeploymentState.Pending
    while (true) {
      val status =
        portal.fetchStatus(deploymentId).getOrElse {
          // A transient fetch error mid-poll is propagated rather than retried:
          // keeps the loop simple and never reports a publish as successful on
          // an unobserved state. Retry/backoff is out of scope here.
          return Err(it)
        }
      lastState = status.state
      val elapsed = nowSeconds() - start
      progress.onPollTick(lastState, elapsed)

      classify(deploymentId, status)?.let {
        return it
      }

      if (nowSeconds() - start >= pollTimeoutSeconds) {
        return Err(PublishError.CentralPollTimeout(deploymentId, lastState))
      }
      sleep(pollIntervalSeconds)
    }
  }

  // Returns a terminal result for the observed state, or null when the loop
  // should keep polling. USER_MANAGED stops at Validated or Published (7.4);
  // AUTOMATIC treats Validated as intermediate and stops only at Published
  // (7.5); Failed is terminal in both modes (7.6).
  private fun classify(
    deploymentId: String,
    status: DeploymentStatus,
  ): Result<CentralPublishReport, PublishError>? {
    if (status.state == DeploymentState.Failed) {
      return Err(PublishError.CentralValidationFailed(deploymentId, status.errors))
    }
    val terminal =
      when (central.publishingMode) {
        PublishingMode.UserManaged ->
          status.state == DeploymentState.Validated || status.state == DeploymentState.Published
        PublishingMode.Automatic -> status.state == DeploymentState.Published
      }
    if (!terminal) return null
    return Ok(
      CentralPublishReport(
        coordinates = "${publish.group}:${config.name}:${config.version}",
        deploymentId = deploymentId,
        state = status.state,
        mode = central.publishingMode,
      )
    )
  }
}

@OptIn(ExperimentalForeignApi::class) private fun defaultNowSeconds(): Long = time(null)

@OptIn(ExperimentalForeignApi::class)
private fun defaultSleepSeconds(seconds: Long) {
  if (seconds > 0) sleep(seconds.toUInt())
}

@OptIn(ExperimentalForeignApi::class)
private fun tempPath(fileName: String): String = "/tmp/kolt_publish_${getpid()}_$fileName"

private fun sourcesJarFailureMessage(error: SourcesJarError): String =
  when (error) {
    is SourcesJarError.NoSources -> "no .kt sources found to package (check [build] sources)"
    is SourcesJarError.ReadFailed -> "failed to read source file ${error.path}"
    is SourcesJarError.WriteFailed -> "failed to write sources jar ${error.path}"
  }

// The stub javadoc jar has a fixed single entry and reads no project sources, so
// the only reachable failure is a write error; keep the wording javadoc-specific
// so the diagnostic never misattributes it to the sources jar.
private fun javadocJarFailureMessage(error: SourcesJarError): String =
  when (error) {
    is SourcesJarError.WriteFailed -> "failed to write javadoc jar ${error.path}"
    is SourcesJarError.NoSources -> "failed to build javadoc jar"
    is SourcesJarError.ReadFailed -> "failed to build javadoc jar: ${error.path}"
  }

private fun mapSignError(error: SignError): PublishError =
  when (error) {
    is SignError.GpgUnavailable -> PublishError.GpgUnavailable
    is SignError.SigningKeyMissing -> PublishError.SigningKeyMissing(error.keyId)
    is SignError.SigningFailed -> PublishError.SigningFailed(error.file, error.exitCode)
  }
