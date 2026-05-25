package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.mapError
import kolt.infra.ZipEntry
import kolt.infra.listFiles
import kolt.infra.listSubdirectories
import kolt.infra.readFileBytes
import kolt.infra.writeStoredZip

sealed class JarPackagingError {
  data class Empty(val rootDir: String) : JarPackagingError()

  data class ReadFailed(val path: String) : JarPackagingError()

  data class WriteFailed(val path: String) : JarPackagingError()
}

fun buildJarFromDirectory(rootDir: String, outputPath: String): Result<Unit, JarPackagingError> {
  val entries = mutableListOf<ZipEntry>()
  collectEntries(rootDir, "", entries).getOrElse {
    return Err(it)
  }

  if (entries.isEmpty()) return Err(JarPackagingError.Empty(rootDir))

  entries.sortBy { it.name }
  return writeStoredZip(outputPath, entries).mapError { JarPackagingError.WriteFailed(outputPath) }
}

private fun collectEntries(
  dir: String,
  prefix: String,
  out: MutableList<ZipEntry>,
): Result<Unit, JarPackagingError> {
  val files =
    listFiles(dir).getOrElse {
      return Err(JarPackagingError.ReadFailed(dir))
    }
  for (file in files) {
    val name = if (prefix.isEmpty()) file else "$prefix/$file"
    val content =
      readFileBytes("$dir/$file").getOrElse {
        return Err(JarPackagingError.ReadFailed(it.path))
      }
    out.add(ZipEntry(name, content))
  }

  val subdirs =
    listSubdirectories(dir).getOrElse {
      return Err(JarPackagingError.ReadFailed(dir))
    }
  for (subdir in subdirs) {
    val nextPrefix = if (prefix.isEmpty()) subdir else "$prefix/$subdir"
    collectEntries("$dir/$subdir", nextPrefix, out).getOrElse {
      return Err(it)
    }
  }
  return Ok(Unit)
}
