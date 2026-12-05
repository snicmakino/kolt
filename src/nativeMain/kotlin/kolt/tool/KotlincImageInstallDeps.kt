package kolt.tool

import com.github.michaelbull.result.Result
import kolt.concurrency.LockError
import kolt.concurrency.ProjectLock
import kolt.infra.DownloadError
import kolt.infra.ExtractError
import kolt.infra.ListFilesFailed
import kolt.infra.MkdirFailed
import kolt.infra.OpenFailed
import kolt.infra.RemoveFailed
import kolt.infra.Sha256Error
import kolt.infra.WriteFailed
import kolt.infra.computeSha256
import kolt.infra.createTempDirectory
import kolt.infra.deleteFile
import kolt.infra.downloadFile
import kolt.infra.ensureDirectoryRecursive
import kolt.infra.extractArchive
import kolt.infra.fileExists
import kolt.infra.listSubdirectories
import kolt.infra.readFileAsString
import kolt.infra.removeDirectoryRecursive
import kolt.infra.renameReplacing
import kolt.infra.writeFileAsString

internal class KotlincImageInstallDeps(
  val exists: (String) -> Boolean = ::fileExists,
  val createWorkspace: (String) -> Result<String, MkdirFailed> = ::createTempDirectory,
  val download: (String, String, Map<String, String>?) -> Result<Unit, DownloadError> =
    ::downloadFile,
  val read: (String) -> Result<String, OpenFailed> = ::readFileAsString,
  val write: (String, String) -> Result<Unit, WriteFailed> = ::writeFileAsString,
  val delete: (String) -> Unit = ::deleteFile,
  val hash: (String) -> Result<String, Sha256Error> = ::computeSha256,
  val mkdir: (String) -> Result<Unit, MkdirFailed> = ::ensureDirectoryRecursive,
  val extract: (String, String) -> Result<Unit, ExtractError> = ::extractArchive,
  val directories: (String) -> Result<List<String>, ListFilesFailed> = ::listSubdirectories,
  val lock: (String) -> Result<AutoCloseable, LockError> = { ProjectLock.acquire(it, onWait = {}) },
  val move: (String, String) -> Int = ::renameReplacing,
  val remove: (String) -> Result<Unit, RemoveFailed> = ::removeDirectoryRecursive,
)
