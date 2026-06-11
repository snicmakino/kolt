package kolt.infra

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.stat

// mingw's `struct stat` carries modification time as a plain seconds field
// (`st_mtime`), not a `timespec` like Linux's `st_mtim`. On mingw-w64 with the
// 64-bit time_t this is already a Long, matching the seconds precision used by
// the other targets.
@OptIn(ExperimentalForeignApi::class)
internal actual fun statMtimeSeconds(statBuf: stat): Long = statBuf.st_mtime
