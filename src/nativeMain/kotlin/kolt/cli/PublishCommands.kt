package kolt.cli

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.build.Profile
import kolt.build.outputJarPath
import kolt.infra.output.RenderedDiagnostic
import kolt.infra.output.Severity
import kolt.infra.output.eprintDiagnostic
import kolt.publish.PublishError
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
      // Fails before any upload, so there is no partial-upload context.
      is PublishError.SourcesJarFailed ->
        RenderedDiagnostic(
          severity = Severity.Error,
          headline = "failed to build sources jar: ${error.message}",
        )
      // Generic fallback diagnostic — carries no secret, like every PublishError variant.
      else -> RenderedDiagnostic(severity = Severity.Error, headline = "publish failed")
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
