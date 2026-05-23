package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.map
import kolt.config.KoltConfig
import kolt.config.PublishAuthSpec
import kolt.config.PublishSection
import kolt.config.RepositoryAuth
import kolt.config.toHeaders
import kolt.infra.UploadError
import kolt.infra.computeMd5
import kolt.infra.computeSha1
import kolt.infra.deleteFile
import kolt.infra.uploadFile
import kolt.infra.writeFileAsString
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.getpid

// Resolves the env-referenced secret into a concrete RepositoryAuth. Called by
// the CLI before building so an unset variable fails fast (3.4). Unset, empty,
// or all-whitespace are all treated as missing. The resolved secret is held
// only inside RepositoryAuth (redacted toString), never in PublishError (3.6).
@OptIn(ExperimentalForeignApi::class)
fun resolvePublishAuth(spec: PublishAuthSpec): Result<RepositoryAuth, PublishError.EnvMissing> =
  when (spec) {
    is PublishAuthSpec.Bearer -> readEnv(spec.tokenEnv).map { RepositoryAuth.Bearer(it) }
    is PublishAuthSpec.Basic ->
      readEnv(spec.passwordEnv).map { RepositoryAuth.Basic(spec.username, it) }
  }

@OptIn(ExperimentalForeignApi::class)
private fun readEnv(varName: String): Result<String, PublishError.EnvMissing> {
  val value = getenv(varName)?.toKString()
  if (value == null || value.isBlank()) return Err(PublishError.EnvMissing(varName))
  return Ok(value)
}

// A file staged for upload: its on-disk source path and the layout file name it
// will land under in the repository.
private data class UploadItem(val localPath: String, val fileName: String)

// Orchestrates a single publish: generate POM, compute checksums, then PUT the
// six files in a fixed order (jar and its checksums first, POM and its checksums
// last) so a consumer never sees a resolvable POM without the jar behind it. The
// first upload failure stops the run; its UploadError is translated into publish
// semantics with the already-succeeded file names attached (6.2-6.7). No
// maven-metadata.xml is generated or sent (5.3).
@OptIn(ExperimentalForeignApi::class)
fun publish(
  builtJarPath: String,
  config: KoltConfig,
  publish: PublishSection,
  auth: RepositoryAuth,
  upload:
    (url: String, filePath: String, headers: Map<String, String>?) -> Result<Unit, UploadError> =
    ::uploadFile,
  buildSources: (KoltConfig, String) -> Result<Unit, SourcesJarError> = ::buildSourcesJar,
): Result<PublishReport, PublishError> {
  val artifact = config.name
  val version = config.version
  val coordinates = "${publish.group}:$artifact:$version"
  val jarName = jarFileName(artifact, version)
  val pomName = pomFileName(artifact, version)

  val pomPath = "/tmp/kolt_publish_${getpid()}_$pomName"
  val pomXml = generatePom(config, publish)
  writeFileAsString(pomPath, pomXml).getOrElse {
    return Err(transportFailure(publish, pomName, "failed to stage generated POM", emptyList()))
  }

  val stagedTemp = mutableListOf(pomPath)
  try {
    val jarItems =
      checksumItems(builtJarPath, jarName, publish).getOrElse {
        return Err(it)
      }
    stagedTemp += jarItems.drop(1).map { it.localPath }

    // Build and stage the sources jar BEFORE any upload, so a build failure
    // leaves the remote untouched. Its temp paths register in stagedTemp for
    // the finally cleanup. Inserted between the jar group and the POM group so
    // the upload order is jar -> sources -> pom; the POM stays last so a
    // consumer never resolves a POM without the artifacts behind it.
    val sourcesItems: List<UploadItem>
    if (publish.sources) {
      val sourcesName = sourcesJarFileName(artifact, version)
      val sourcesPath = "/tmp/kolt_publish_${getpid()}_$sourcesName"
      stagedTemp += sourcesPath
      buildSources(config, sourcesPath).getOrElse {
        return Err(PublishError.ArtifactBuildFailed(sourcesJarMessage(it)))
      }
      val staged =
        checksumItems(sourcesPath, sourcesName, publish).getOrElse {
          return Err(it)
        }
      stagedTemp += staged.drop(1).map { it.localPath }
      sourcesItems = staged
    } else {
      sourcesItems = emptyList()
    }

    val pomItems =
      checksumItems(pomPath, pomName, publish).getOrElse {
        return Err(it)
      }
    stagedTemp += pomItems.drop(1).map { it.localPath }

    val items = jarItems + sourcesItems + pomItems
    val headers = auth.toHeaders()
    val base = normalizeBase(publish.repository)
    val uploaded = mutableListOf<String>()

    for (item in items) {
      val url = base + repoFilePath(publish.group, artifact, version, item.fileName)
      val result = upload(url, item.localPath, headers)
      result.getOrElse { error ->
        return Err(classify(error, publish, coordinates, item.fileName, uploaded.toList()))
      }
      uploaded.add(item.fileName)
    }

    return Ok(PublishReport(coordinates, publish.repository, uploaded.toList()))
  } finally {
    for (path in stagedTemp) deleteFile(path)
  }
}

// Stages the file plus its .md5/.sha1 sidecars (bare lowercase hex) under /tmp,
// returning the three upload items in [file, file.md5, file.sha1] order.
@OptIn(ExperimentalForeignApi::class)
private fun checksumItems(
  localPath: String,
  fileName: String,
  publish: PublishSection,
): Result<List<UploadItem>, PublishError> {
  val md5 =
    computeMd5(localPath).getOrElse {
      return Err(transportFailure(publish, fileName, "failed to compute md5", emptyList()))
    }
  val sha1 =
    computeSha1(localPath).getOrElse {
      return Err(transportFailure(publish, fileName, "failed to compute sha1", emptyList()))
    }
  val md5Path = "$localPath.md5"
  val sha1Path = "$localPath.sha1"
  writeFileAsString(md5Path, md5).getOrElse {
    return Err(transportFailure(publish, "$fileName.md5", "failed to stage md5", emptyList()))
  }
  writeFileAsString(sha1Path, sha1).getOrElse {
    return Err(transportFailure(publish, "$fileName.sha1", "failed to stage sha1", emptyList()))
  }
  return Ok(
    listOf(
      UploadItem(localPath, fileName),
      UploadItem(md5Path, "$fileName.md5"),
      UploadItem(sha1Path, "$fileName.sha1"),
    )
  )
}

private fun sourcesJarMessage(error: SourcesJarError): String =
  when (error) {
    is SourcesJarError.NoSources -> "no .kt sources found to package (check [build] sources)"
    is SourcesJarError.ReadFailed -> "failed to read source file ${error.path}"
    is SourcesJarError.WriteFailed -> "failed to write sources jar ${error.path}"
  }

private fun normalizeBase(repository: String): String =
  if (repository.endsWith("/")) repository else "$repository/"

// Translates a raw HTTP/transport error into publish semantics. The secret is
// never read here — only the (already-redacted) repository URL and status.
private fun classify(
  error: UploadError,
  publish: PublishSection,
  coordinates: String,
  file: String,
  uploaded: List<String>,
): PublishError =
  when (error) {
    is UploadError.HttpStatus ->
      when (error.statusCode) {
        401 -> PublishError.AuthRejected(publish.repository, uploaded)
        403 -> PublishError.Forbidden(publish.repository, uploaded)
        409 -> PublishError.VersionConflict(coordinates, uploaded)
        else ->
          PublishError.UploadRejected(
            target = publish.repository,
            file = file,
            status = error.statusCode,
            body = error.responseBody,
            uploaded = uploaded,
          )
      }
    is UploadError.Network ->
      PublishError.NetworkFailure(publish.repository, file, error.message, uploaded)
    // A local read failure means the body could not be sent — surface it as a
    // transport failure naming the file, honestly distinct from an HTTP reject.
    is UploadError.ReadFailed ->
      PublishError.NetworkFailure(
        publish.repository,
        file,
        "failed to read ${error.path}",
        uploaded,
      )
  }

private fun transportFailure(
  publish: PublishSection,
  file: String,
  message: String,
  uploaded: List<String>,
): PublishError = PublishError.NetworkFailure(publish.repository, file, message, uploaded)
