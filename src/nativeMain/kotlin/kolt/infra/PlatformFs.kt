package kolt.infra

import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.stat

// Returns 0 on success, -1 with errno on failure (existing POSIX-shim convention).
@OptIn(ExperimentalForeignApi::class) internal expect fun mkdirCompat(path: String, mode: UInt): Int

// lstat where available; mingw delegates to stat (no symlink concept to not-follow).
@OptIn(ExperimentalForeignApi::class)
internal expect fun lstatCompat(path: String, buf: CValuesRef<stat>): Int

// Resolves a symlink's target. null = not a symlink, unsupported, or unreadable.
internal expect fun readSymlinkOrNull(path: String): String?

// Creates a symlink at linkPath pointing to target; platforms without
// unprivileged symlinks fall back to a content copy (junction-or-copy).
internal expect fun createSymlinkOrCopy(target: String, linkPath: String): Int

// rename(2) that replaces an existing destination atomically on every platform.
internal expect fun renameReplacing(from: String, to: String): Int
