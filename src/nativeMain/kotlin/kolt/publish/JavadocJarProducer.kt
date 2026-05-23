package kolt.publish

import com.github.michaelbull.result.Result

// Inversion seam so CentralPublisher does not know about Dokka. Producing the
// javadoc jar fails loudly (no stub fallback) when docs cannot be generated.
interface JavadocJarProducer {
  // On Ok a jar exists at outputPath; on Err no jar is written and the error is
  // PublishError.ArtifactBuildFailed.
  fun build(outputPath: String): Result<Unit, PublishError>
}
