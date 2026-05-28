package kolt.infra

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.stat

@OptIn(ExperimentalForeignApi::class)
internal actual fun statMtimeSeconds(statBuf: stat): Long = statBuf.st_mtimespec.tv_sec
