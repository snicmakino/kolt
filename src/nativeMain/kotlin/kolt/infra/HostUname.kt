package kolt.infra

internal data class HostUname(val sysname: String, val machine: String)

// null = detection failed (callers keep their existing per-site fallbacks:
// ToolchainManager warns, SelfUpdater/InfoCommand fall back to "unknown").
internal expect fun hostUname(): HostUname?
