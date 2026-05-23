package kolt.publish

import kolt.config.PublishingMode

// Result of a fully successful publish: the published coordinates, the target
// repository base URL, and the layout file names that were uploaded.
data class PublishReport(val coordinates: String, val repository: String, val files: List<String>)

// Central Portal deployment lifecycle. Unknown is the fallback for any status
// string the Portal returns that does not map to a known state.
enum class DeploymentState {
  Pending,
  Validating,
  Validated,
  Publishing,
  Published,
  Failed,
  Unknown,
}

// Result of a successful Central publish: coordinates, the Portal deployment id,
// the terminal state reached, and the publishing mode the deployment was uploaded with.
data class CentralPublishReport(
  val coordinates: String,
  val deploymentId: String,
  val state: DeploymentState,
  val mode: PublishingMode,
)

// Publish-phase error ADT. `uploaded` carries the file names that were already
// PUT successfully before the failing one, so the CLI can warn that a partial
// publish may have left an unresolvable version on the remote (6.6). Secret
// values are never stored here — auth lives only inside RepositoryAuth, whose
// toString is redacted (3.6).
sealed class PublishError {
  object ConfigMissing : PublishError()

  data class EnvMissing(val varName: String) : PublishError()

  data class AuthRejected(val target: String, val uploaded: List<String>) : PublishError()

  data class Forbidden(val target: String, val uploaded: List<String>) : PublishError()

  data class VersionConflict(val coordinates: String, val uploaded: List<String>) : PublishError()

  data class UploadRejected(
    val target: String,
    val file: String,
    val status: Int,
    val body: String?,
    val uploaded: List<String>,
  ) : PublishError()

  data class NetworkFailure(
    val target: String,
    val file: String,
    val message: String,
    val uploaded: List<String>,
  ) : PublishError()

  // An artifact (sources jar or stub javadoc jar) is built and staged before any
  // upload, so a build failure leaves the remote untouched — no `uploaded` list.
  // The message names the cause (no .kt sources / read / write, or the artifact
  // kind) and carries no secret.
  data class ArtifactBuildFailed(val message: String) : PublishError()

  // Central variants. POM completeness is enforced before signing, so missing
  // required fields are collected and surfaced together rather than one at a time.
  data class IncompletePom(val missing: List<String>) : PublishError()

  object GpgUnavailable : PublishError()

  data class SigningKeyMissing(val keyId: String?) : PublishError()

  data class SigningFailed(val file: String, val exitCode: Int) : PublishError()

  data class BundleAssemblyFailed(val message: String) : PublishError()

  data class CentralUploadRejected(val status: Int, val body: String?) : PublishError()

  data class CentralValidationFailed(val deploymentId: String, val errors: List<String>) :
    PublishError()

  data class CentralPollTimeout(val deploymentId: String, val lastState: DeploymentState) :
    PublishError()
}
