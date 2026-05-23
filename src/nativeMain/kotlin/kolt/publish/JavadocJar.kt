package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.infra.ZipEntry
import kolt.infra.writeStoredZip

private const val STUB_README_NOTICE =
  "This is a stub javadoc jar produced by kolt. Maven Central requires a javadoc jar to exist; " +
    "its contents are not validated.\n"

// Maven Central requires a javadoc jar to be present but does not inspect its
// contents, so a single placeholder entry suffices. Determinism comes from
// ZipWriter's fixed DOS timestamp.
fun buildStubJavadocJar(outputPath: String): Result<Unit, SourcesJarError> {
  val entries = listOf(ZipEntry(name = "README", content = STUB_README_NOTICE.encodeToByteArray()))
  writeStoredZip(outputPath, entries).getOrElse {
    return Err(SourcesJarError.WriteFailed(outputPath))
  }
  return Ok(Unit)
}
