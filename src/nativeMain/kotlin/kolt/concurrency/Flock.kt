package kolt.concurrency

// kolt's flock protocol constants. Values match the Linux/BSD flock(2)
// constants so the posix actuals pass them through unchanged. The mingw
// actual reinterprets these bits as LockFileEx/UnlockFileEx operations.
internal const val LOCK_EX: Int = 2
internal const val LOCK_NB: Int = 4
internal const val LOCK_UN: Int = 8

// flock(2) is bound under platform.linux on Linux but platform.posix on macOS; the LOCK_*
// operation constants are identical and live in platform.posix on both. This expect bridges
// only the function so ProjectLock stays target-agnostic.
internal expect fun flock(fd: Int, operation: Int): Int
