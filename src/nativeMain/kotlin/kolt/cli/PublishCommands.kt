package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.build.Profile
import kolt.build.outputJarPath
import kolt.config.CentralPublishSpec
import kolt.config.KoltConfig
import kolt.config.PublishSection
import kolt.config.PublishingMode
import kolt.config.RepositoryAuth
import kolt.config.resolveKoltPaths
import kolt.infra.output.RenderedDiagnostic
import kolt.infra.output.Severity
import kolt.infra.output.eprintDiagnostic
import kolt.publish.CentralPublisher
import kolt.publish.DeploymentState
import kolt.publish.DokkaJavadocJarProducer
import kolt.publish.PublishError
import kolt.publish.StderrPublishProgressSink
import kolt.publish.publish
import kolt.publish.resolvePublishAuth

// `kolt publish` always builds the artifact itself in the release profile and
// publishes the release-profile JAR; it does not depend on a prior `kolt build`
// (1.5). Ordering of the early gates is load-bearing: config parse ->
// [publish] presence (2.2) -> env auth resolution (3.4) all happen BEFORE any
// build, so an unset secret or missing config fails without spending a compile.
internal fun doPublish(@Suppress("UNUSED_PARAMETER") args: List<String>): Result<Unit, Int> {
  val config =
    loadProjectConfig().getOrElse {
      return Err(it)
    }

  val publishSection =
    config.publish
      ?: run {
        renderPublishError(PublishError.ConfigMissing)
        return Err(EXIT_PUBLISH_ERROR)
      }

  val auth =
    resolvePublishAuth(publishSection.auth).getOrElse { envMissing ->
      renderPublishError(envMissing)
      return Err(EXIT_PUBLISH_ERROR)
    }

  val central = publishSection.central
  if (central != null) {
    return doPublishCentral(config, publishSection, central, auth)
  }

  // Build failure aborts publish with no upload (1.2). The release profile is
  // the single source of truth for the published artifact (ADR 0030): JVM
  // --release is a no-op but the jar still lands under build/release/.
  doBuild(profile = Profile.Release).getOrElse {
    return Err(it)
  }

  val jarPath = outputJarPath(config, Profile.Release)

  val report =
    publish(jarPath, config, publishSection, auth).getOrElse { error ->
      renderPublishError(error)
      return Err(EXIT_PUBLISH_ERROR)
    }
  println("published ${report.coordinates} to ${report.repository}")
  return Ok(Unit)
}

// Central path. The CLI is a thin orchestration layer: it narrows auth to Basic
// (config rejects Bearer for Central at parse time, so a non-Basic value here is
// a config-invariant violation rather than a user error), runs the pre-build
// gate (gpg + POM completeness) so a missing key or field fails without spending
// a compile, then builds and uploads. The deployment-state classification is
// owned by CentralPublisher, not here.
private fun doPublishCentral(
  config: KoltConfig,
  publishSection: PublishSection,
  central: CentralPublishSpec,
  auth: RepositoryAuth,
): Result<Unit, Int> {
  val basicAuth =
    auth as? RepositoryAuth.Basic
      ?: run {
        eprintDiagnostic(
          RenderedDiagnostic(
            severity = Severity.Error,
            headline = "Central publishing requires username/password auth",
          )
        )
        return Err(EXIT_PUBLISH_ERROR)
      }

  // The javadoc producer needs the managed cache base and the build's `java`.
  // ensureJdkBinsFromConfig defaults to the bootstrap JDK when `[build] jdk` is
  // unset (ADR 0017) so the producer never re-derives that fallback.
  val paths =
    resolveKoltPaths().getOrElse {
      eprintDiagnostic(RenderedDiagnostic(severity = Severity.Error, headline = it))
      return Err(EXIT_PUBLISH_ERROR)
    }

  val jdkBins =
    ensureJdkBinsFromConfig(config, paths).getOrElse {
      return Err(it)
    }

  val javadocProducer =
    DokkaJavadocJarProducer(config = config, javaPath = jdkBins.java, cacheBase = paths.cacheBase)

  val publisher = CentralPublisher(config, publishSection, central, basicAuth, javadocProducer)

  publisher.precheck().getOrElse { error ->
    renderPublishError(error)
    return Err(EXIT_PUBLISH_ERROR)
  }

  doBuild(profile = Profile.Release).getOrElse {
    return Err(it)
  }

  val jarPath = outputJarPath(config, Profile.Release)

  val report =
    publisher.publishCentral(jarPath, progress = StderrPublishProgressSink()).getOrElse { error ->
      renderPublishError(error)
      return Err(EXIT_PUBLISH_ERROR)
    }

  println("published ${report.coordinates} (deployment ${report.deploymentId})")
  println("deployment status: ${report.state.name.lowercase()}")
  when (report.mode) {
    PublishingMode.UserManaged ->
      if (report.state == DeploymentState.Validated) {
        println("validation passed; release it from the Central Portal to publish to Maven Central")
      } else {
        println("published to Maven Central")
      }
    PublishingMode.Automatic -> println("published to Maven Central")
  }
  return Ok(Unit)
}

// Pairs the rendered stderr diagnostic with its exit code. Every PublishError
// maps to EXIT_PUBLISH_ERROR; lifting the mapping into a pure function lets each
// variant's wording be asserted directly without a real upload (3.6 at the CLI
// surface: the message never carries a secret because PublishError holds none).
internal data class PublishDiagnostic(val diagnostic: RenderedDiagnostic, val exitCode: Int)

internal fun publishDiagnostic(error: PublishError): PublishDiagnostic {
  val diagnostic =
    when (error) {
      is PublishError.ConfigMissing ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "publish configuration is required: no [publish] table in kolt.toml",
          hint = "add a [publish] table with `group`, `repository`, and an auth field",
        )
      is PublishError.EnvMissing ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "environment variable '${error.varName}' is unset or empty",
          context = listOf("the publish secret is read from this variable at publish time"),
        )
      is PublishError.AuthRejected ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "credentials were rejected (HTTP 401) by ${error.target}",
          context = partialUploadContext(error.uploaded),
          hint = "check the configured token or username/password",
        )
      is PublishError.Forbidden ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "publish forbidden (HTTP 403) by ${error.target}",
          context = partialUploadContext(error.uploaded),
          hint = "the credentials are valid but lack write permission or scope for the target",
        )
      is PublishError.VersionConflict ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "version ${error.coordinates} is already published (HTTP 409)",
          context =
            partialUploadContext(error.uploaded) +
              "kolt did not overwrite it; a partial earlier publish may also leave existing files behind",
          hint = "bump the version and publish again",
        )
      is PublishError.UploadRejected ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "upload of ${error.file} to ${error.target} failed with HTTP ${error.status}",
          context =
            buildList {
              error.body?.let { add("server response: $it") }
              addAll(partialUploadContext(error.uploaded))
            },
        )
      is PublishError.NetworkFailure ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "network error uploading ${error.file} to ${error.target}: ${error.message}",
          context = partialUploadContext(error.uploaded),
        )
      // Fails before any upload, so there is no partial-upload context. The
      // message names the specific artifact (sources / javadoc) and cause.
      is PublishError.ArtifactBuildFailed ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "failed to build publish artifact: ${error.message}",
        )
      is PublishError.IncompletePom ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "POM is missing Central-required fields: ${error.missing.joinToString(", ")}",
          hint = "add the missing fields to the [publish.pom] table in kolt.toml",
        )
      is PublishError.GpgUnavailable ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "gpg was not found on PATH",
          hint = "install gpg and ensure it is on PATH to sign the Central artifacts",
        )
      is PublishError.SigningKeyMissing ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline =
            error.keyId?.let { "no gpg signing key found for '$it'" }
              ?: "no gpg signing key available",
          hint = "generate or import a signing key, or set `signing_key` in [publish.central]",
        )
      is PublishError.SigningFailed ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "gpg failed to sign ${error.file} (exit code ${error.exitCode})",
          hint =
            "for interactive signing export GPG_TTY=\$(tty); in CI configure gpg loopback " +
              "with a preset passphrase. see docs/maven-central.md for the setup recipe",
        )
      is PublishError.BundleAssemblyFailed ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "failed to assemble the Central bundle: ${error.message}",
        )
      is PublishError.CentralUploadRejected ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "Central Portal rejected the upload with HTTP ${error.status}",
          context = error.body?.let { listOf("server response: $it") } ?: emptyList(),
        )
      is PublishError.CentralValidationFailed ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "Central validation failed for deployment ${error.deploymentId}",
          context = error.errors,
        )
      // No terminal state was reached before the timeout. Naming the last state
      // and id lets the user check or release the deployment later in the Portal.
      is PublishError.CentralPollTimeout ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "timed out waiting for Central deployment ${error.deploymentId}",
          context =
            listOf(
              "last observed state: ${error.lastState.name.lowercase()}",
              "the deployment may still be processing; check it later by its id " +
                "(${error.deploymentId}) in the Portal",
            ),
        )
    }
  return PublishDiagnostic(diagnostic, EXIT_PUBLISH_ERROR)
}

// A non-empty `uploaded` list means the publish stopped partway, so the version
// on the remote may be incomplete and unresolvable (6.6).
private fun partialUploadContext(uploaded: List<String>): List<String> {
  if (uploaded.isEmpty()) return emptyList()
  return listOf(
    "already uploaded: ${uploaded.joinToString(", ")}",
    "the published version may be incomplete and unresolvable",
  )
}

private fun renderPublishError(error: PublishError) {
  eprintDiagnostic(publishDiagnostic(error).diagnostic)
}
