package kolt.concurrency

// flock(2) is bound under platform.linux on Linux but platform.posix on macOS; the LOCK_*
// operation constants are identical and live in platform.posix on both. This expect bridges
// only the function so ProjectLock stays target-agnostic.
internal expect fun flock(fd: Int, operation: Int): Int
