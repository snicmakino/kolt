package kolt.infra

// Windows watches via ReadDirectoryChangesW, which has no inotify-style
// per-user watch cap, so there is no limit to raise.
internal actual fun watchLimitHint(): String =
  "hint: file watching uses ReadDirectoryChangesW; no watch limit applies on Windows"
