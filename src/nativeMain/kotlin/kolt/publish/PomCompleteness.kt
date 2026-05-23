package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kolt.config.KoltConfig
import kolt.config.PublishSection

// Maven Central rejects deployments whose POM omits any required field. This
// pure check surfaces every missing field at once (no short-circuit) so the
// author fixes them in one pass rather than round-tripping through Central.
// A whitespace-only value counts as missing. <name> is sourced from config.name
// (guaranteed non-empty upstream) and is therefore not checked here.
fun enforceCentralPom(
  config: KoltConfig,
  publish: PublishSection,
): Result<Unit, PublishError.IncompletePom> {
  val pom = publish.pom
  val missing = mutableListOf<String>()

  if (pom.description.isNullOrBlank()) missing.add("description")
  if (pom.url.isNullOrBlank()) missing.add("url")

  val hasCompleteLicense = pom.licenses.any { it.name.isNotBlank() && !it.url.isNullOrBlank() }
  if (!hasCompleteLicense) missing.add("licenses")

  val hasNamedDeveloper = pom.developers.any { it.name.isNotBlank() }
  if (!hasNamedDeveloper) missing.add("developers")

  val scm = pom.scm
  val hasCompleteScm = scm != null && !scm.url.isNullOrBlank() && !scm.connection.isNullOrBlank()
  if (!hasCompleteScm) missing.add("scm")

  return if (missing.isEmpty()) Ok(Unit) else Err(PublishError.IncompletePom(missing))
}
