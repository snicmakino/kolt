package kolt.infra

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.stat

// `struct stat`'s modification-time field is named differently per platform
// (`st_mtim` on Linux, `st_mtimespec` on macOS/BSD), so the seconds accessor
// is expect/actual rather than shared. Both expose a `timespec` with `tv_sec`.
@OptIn(ExperimentalForeignApi::class) internal expect fun statMtimeSeconds(statBuf: stat): Long
