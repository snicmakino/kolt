package kolt.cli

import com.github.michaelbull.result.getOrElse
import kolt.infra.fileExists
import kolt.infra.listFiles
import kolt.infra.listSubdirectories
import kolt.infra.net.UnixSocket
import kolt.infra.removeDirectoryRecursive

data class ReapResult(val reaped: Int, val alive: Int, val failed: Int)

// Sibling of <projectHash> dirs under daemonBaseDir; holds incremental
// compile state, not daemon sockets. Never touched by the reaper.
private const val IC_STATE_DIR_NAME = "ic"

// Invariant: a live daemon is never touched.
internal fun reapStaleDaemons(daemonBaseDir: String): ReapResult {
  if (!fileExists(daemonBaseDir)) return ReapResult(0, 0, 0)
  val projectDirs =
    listSubdirectories(daemonBaseDir).getOrElse {
      return ReapResult(0, 0, 0)
    }

  var reaped = 0
  var alive = 0
  var failed = 0
  for (projectDir in projectDirs) {
    if (projectDir == IC_STATE_DIR_NAME) continue
    val projectFullDir = "$daemonBaseDir/$projectDir"

    val versionDirs = listSubdirectories(projectFullDir).getOrElse { continue }
    var versionsRemaining = 0
    for (versionDir in versionDirs) {
      val versionFullDir = "$projectFullDir/$versionDir"
      val sockets =
        listFiles(versionFullDir)
          .getOrElse { emptyList() }
          .filter { isJvmDaemonSocket(it) || isNativeDaemonSocket(it) }
          .map { "$versionFullDir/$it" }
      val aliveHere = sockets.count { probeAlive(it) }
      if (aliveHere > 0) {
        alive += aliveHere
        versionsRemaining++
        continue
      }
      if (removeDirectoryRecursive(versionFullDir).isOk) {
        reaped++
      } else {
        failed++
        versionsRemaining++
      }
    }
    if (versionsRemaining == 0) {
      removeDirectoryRecursive(projectFullDir)
    }
  }
  return ReapResult(reaped, alive, failed)
}

private fun probeAlive(socketPath: String): Boolean {
  val socket = UnixSocket.connect(socketPath)
  if (socket.isErr) return false
  socket.getOrElse { null }?.close()
  return true
}
