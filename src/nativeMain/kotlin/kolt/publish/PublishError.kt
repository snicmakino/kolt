package kolt.publish

// Result of a fully successful publish: the published coordinates, the target
// repository base URL, and the layout file names that were uploaded.
data class PublishReport(val coordinates: String, val repository: String, val files: List<String>)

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

  // The sources jar is built and staged before any upload, so a build failure
  // leaves the remote untouched — no `uploaded` list. The message names the
  // cause (no .kt sources / read / write) and carries no secret.
  data class SourcesJarFailed(val message: String) : PublishError()
}
