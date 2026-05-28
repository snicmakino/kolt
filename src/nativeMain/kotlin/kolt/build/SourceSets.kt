package kolt.build

import kolt.config.KoltConfig

// Per-target source-set selection (ADR 0035 §3/§4). Pure, total functions: no
// IO, no exceptions, no Result — a parsed KoltConfig fully determines the
// output. The single supplier of effective source dirs to both the compiler
// invocation and the mtime cache, so an excluded leaf never invalidates the
// cache and selected sources always do.

// The shared source dirs (= [build] sources).
fun commonSourceDirs(config: KoltConfig): List<String> = config.build.sources

// The active target's leaf source dirs. Empty when the active target declares
// no [build.targets.<active>] table.
fun leafSourceDirs(config: KoltConfig): List<String> =
  config.build.targets[config.build.target]?.sources ?: emptyList()

// Shared + active leaf. Both compile and cache inputs route through this.
fun effectiveSourceDirs(config: KoltConfig): List<String> =
  commonSourceDirs(config) + leafSourceDirs(config)

// True iff any [build.targets.*] entry declares non-empty sources — the signal
// that the project opted into the split. Only then does kolt pass the
// multiplatform flags to konanc; a non-split project compiles byte-identically.
fun isPlatformSplit(config: KoltConfig): Boolean =
  config.build.targets.values.any { it.sources.isNotEmpty() }

// The `-Xcommon-sources=<dir>` args (one per common dir) marking the common set
// for expect/actual resolution. Empty when not split, so non-split builds carry
// no multiplatform flags (ADR 0035 §4).
fun commonSourceArgs(config: KoltConfig): List<String> =
  if (isPlatformSplit(config)) commonSourceDirs(config).map { "-Xcommon-sources=$it" }
  else emptyList()

// The active target's leaf test source dirs (per-target `test_sources`).
// Empty when the active target declares no entry or no `test_sources`.
fun leafTestSourceDirs(config: KoltConfig): List<String> =
  config.build.targets[config.build.target]?.testSources ?: emptyList()

// Shared + active leaf for tests. Same compose-pattern as effectiveSourceDirs:
// common tests always compile; only the active target's leaf tests join them,
// so a Linux-only fixture stays out of the macOS test compile.
fun effectiveTestSourceDirs(config: KoltConfig): List<String> =
  config.build.testSources + leafTestSourceDirs(config)
