package kolt.concurrency

import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
internal actual fun flock(fd: Int, operation: Int): Int = platform.linux.flock(fd, operation)
