package kolt.publish

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kolt.config.KoltConfig
import kolt.infra.ZipEntry
import kolt.infra.isDirectory
import kolt.infra.isRegularFile
import kolt.infra.listKotlinFiles
import kolt.infra.readFileBytes
import kolt.infra.writeStoredZip

sealed class SourcesJarError {
  object NoSources : SourcesJarError()

  data class ReadFailed(val path: String) : SourcesJarError()

  data class WriteFailed(val path: String) : SourcesJarError()
}

internal data class SourceEntry(val name: String, val sourcePath: String)

// Maps each `config.build.sources` root to in-jar entries. A directory root
// contributes its `.kt` files recursively with names relative to that root; a
// single `.kt` file root contributes its basename. A non-existent root matches
// neither branch and contributes nothing. Overall emptiness is the only failure
// (NoSources); a directory whose listing fails for a real IO reason (e.g.
// permissions) is silently skipped, so a partial-loss case is not surfaced.
internal fun collectSourceEntries(config: KoltConfig): Result<List<SourceEntry>, SourcesJarError> {
  val collected = mutableListOf<SourceEntry>()
  for (root in config.build.sources) {
    when {
      isDirectory(root) -> {
        val files = listKotlinFiles(root).getOrElse { continue }
        val prefix = root.trimEnd('/') + "/"
        for (file in files) {
          val name = if (file.startsWith(prefix)) file.removePrefix(prefix) else file
          collected.add(SourceEntry(name = name, sourcePath = file))
        }
      }
      isRegularFile(root) && root.endsWith(".kt") -> {
        collected.add(SourceEntry(name = root.substringAfterLast('/'), sourcePath = root))
      }
    }
  }

  // First-wins on duplicate in-jar names (dedupe in collection order), then a
  // stable sort by name so identical inputs always yield the same entry order.
  val deduped = LinkedHashMap<String, SourceEntry>(collected.size)
  for (entry in collected) {
    deduped.getOrPut(entry.name) { entry }
  }
  val entries = deduped.values.sortedBy { it.name }

  if (entries.isEmpty()) return Err(SourcesJarError.NoSources)
  return Ok(entries)
}

fun buildSourcesJar(config: KoltConfig, outputPath: String): Result<Unit, SourcesJarError> {
  val sources =
    collectSourceEntries(config).getOrElse {
      return Err(it)
    }

  val zipEntries =
    sources.map { entry ->
      val content =
        readFileBytes(entry.sourcePath).getOrElse {
          return Err(SourcesJarError.ReadFailed(entry.sourcePath))
        }
      ZipEntry(name = entry.name, content = content)
    }

  writeStoredZip(outputPath, zipEntries).getOrElse {
    return Err(SourcesJarError.WriteFailed(outputPath))
  }
  return Ok(Unit)
}
