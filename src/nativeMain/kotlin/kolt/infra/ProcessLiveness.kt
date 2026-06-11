package kolt.infra

// true = no process bears this pid (debris reclaimable); false = alive, or
// existence/permission/errno unknown (conservatively left untouched).
internal expect fun isProcessDead(pid: Int): Boolean
