package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import kolt.infra.ZipEntry
import kolt.infra.md5Hex
import kolt.infra.readFileBytes
import kolt.infra.sha1Hex
import kolt.infra.writeStoredZip

data class BundleArtifact(val fileName: String, val localPath: String)

// Assemble a single STORED zip laying out each artifact, its `.md5`/`.sha1`
// checksums, and its `.asc` signature under the Maven default repository path.
// Entry order is normalised (artifacts sorted by file name; body → md5 → sha1
// → asc within each) so identical inputs yield byte-identical bundles
// regardless of the caller's argument order.
fun assembleBundle(
  group: String,
  artifact: String,
  version: String,
  artifacts: List<BundleArtifact>,
  ascPaths: Map<String, String>,
  outputZipPath: String,
): Result<Unit, PublishError.BundleAssemblyFailed> {
  val entries = mutableListOf<ZipEntry>()

  for (item in artifacts.sortedBy { it.fileName }) {
    val body =
      readFileBytes(item.localPath).getOrElse {
        return Err(PublishError.BundleAssemblyFailed("failed to read artifact ${item.localPath}"))
      }
    val ascPath =
      ascPaths[item.fileName]
        ?: return Err(PublishError.BundleAssemblyFailed("missing signature for ${item.fileName}"))
    val asc =
      readFileBytes(ascPath).getOrElse {
        return Err(PublishError.BundleAssemblyFailed("failed to read signature $ascPath"))
      }

    val md5 = md5Hex(body)
    val sha1 = sha1Hex(body)

    entries.add(ZipEntry(entryPath(group, artifact, version, item.fileName), body))
    entries.add(
      ZipEntry(entryPath(group, artifact, version, "${item.fileName}.md5"), md5.encodeToByteArray())
    )
    entries.add(
      ZipEntry(
        entryPath(group, artifact, version, "${item.fileName}.sha1"),
        sha1.encodeToByteArray(),
      )
    )
    entries.add(ZipEntry(entryPath(group, artifact, version, "${item.fileName}.asc"), asc))
  }

  val writeError = writeStoredZip(outputZipPath, entries).getError()
  return if (writeError != null) {
    Err(PublishError.BundleAssemblyFailed("failed to write bundle ${writeError.path}"))
  } else {
    Ok(Unit)
  }
}

private fun entryPath(group: String, artifact: String, version: String, fileName: String): String =
  repoFilePath(group, artifact, version, fileName)
