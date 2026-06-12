package kolt.infra

import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.posix.EIO
import platform.posix._set_errno
import platform.posix.mkdir
import platform.posix.stat
import platform.windows.CopyFileW
import platform.windows.CreateSymbolicLinkW
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW
import platform.windows.SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE

// Windows `mkdir` is single-argument; the mode is not representable, so it is
// ignored. The directory inherits its parent's ACL.
@OptIn(ExperimentalForeignApi::class)
internal actual fun mkdirCompat(path: String, mode: UInt): Int = mkdir(path)

// mingw has no lstat: there is no symlink-vs-target distinction to preserve here,
// so stat is the faithful equivalent.
@OptIn(ExperimentalForeignApi::class)
internal actual fun lstatCompat(path: String, buf: CValuesRef<stat>): Int = stat(path, buf)

// The Windows self-update path places a content copy rather than a symlink, so
// nothing on this target is ever a readable link target.
internal actual fun readSymlinkOrNull(path: String): String? = null

// Prefer a real symlink (unprivileged when policy allows); fall back to a content
// copy where symlink creation is denied, matching the junction-or-copy contract.
@OptIn(ExperimentalForeignApi::class)
internal actual fun createSymlinkOrCopy(target: String, linkPath: String): Int {
  val symlinked =
    CreateSymbolicLinkW(linkPath, target, SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE.convert())
  if (symlinked.toInt() != 0) return 0
  // bFailIfExists = FALSE: overwrite an existing placement, mirroring symlink replace.
  if (CopyFileW(target, linkPath, 0) != 0) return 0
  _set_errno(EIO)
  return -1
}

// MoveFileExW with MOVEFILE_REPLACE_EXISTING gives the atomic-replace rename that
// posix `rename` does not guarantee on Windows.
@OptIn(ExperimentalForeignApi::class)
internal actual fun renameReplacing(from: String, to: String): Int {
  if (MoveFileExW(from, to, MOVEFILE_REPLACE_EXISTING.convert()) != 0) return 0
  _set_errno(EIO)
  return -1
}
