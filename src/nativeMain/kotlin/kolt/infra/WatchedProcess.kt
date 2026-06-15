package kolt.infra

// Opaque handle for a watched application launched as its own process group.
// Ordering contract: a WatchedProcess must not be reused after
// terminateWatchedProcess returns, or after hasWatchedProcessExited returns
// true — the actual releases its underlying resources at that point.
internal expect class WatchedProcess

// Spawns the application as its own process group. Returns null on spawn
// failure (mirrors the prior pid < 0 failure signal).
internal expect fun spawnWatchedProcess(args: List<String>): WatchedProcess?

// Terminates the process group, including descendants.
internal expect fun terminateWatchedProcess(process: WatchedProcess)

// Non-blocking exit check.
internal expect fun hasWatchedProcessExited(process: WatchedProcess): Boolean
