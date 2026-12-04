---
status: accepted
date: 2026-05-26
---

# ADR 0035: Single-target expect/actual and per-target source sets

## Summary

- The full-KMP non-goal is partially retracted: single-target `expect` / `actual` over a flat `commonMain` + per-target leaf split is supported at v1. Full HMPP (multiple targets compiled together, intermediate source-set hierarchy, `-Xfragment-*` flags) stays deferred to v2+ (§1).
- `[build] target = "X"` (scalar) is the sole selector of the one active target per invocation. `[build.targets.Y] sources = [...]` tables declare per-target leaf source dirs and may coexist with the scalar; multiple tables are allowed. This supersedes ADR 0023 §3's "scalar XOR tables" exclusion and its ">1 table is not yet implemented" rejection (§2).
- Effective source dirs for a build are `[build] sources` (common) plus the active target's leaf dirs. A single pure function supplies this list to both the compiler invocation and the mtime cache, so excluded leaves never invalidate the cache and selected sources always do (§3).
- A build is in "platform-split" mode when any `[build.targets.*] sources` is declared. Only then does kolt pass `-Xmulti-platform` plus `-Xcommon-sources=<common dir>` to konanc; non-split projects compile with byte-identical args to today (§4).
- `[build.targets.X]` admits `sources` and `test_sources` (the latter added #463 with the same compose-pattern); per-target `dependencies` / `cinterop` remain out of scope (§5).

## Context and Problem Statement

kolt compiles a single flat `[build] sources` list for one `target`. Kotlin/Native has no preprocessor, so an OS-specific symbol that does not resolve on another target (Linux `inotify_*` on macOS) is a hard compile error that cannot be guarded by a runtime `if`. Supporting macOS (#82) therefore requires compiling different sources per target — the file-watching layer (#459) needs `inotify` on Linux and `kqueue` on macOS behind one interface.

`kolt-target-model.md` previously locked kolt as non-KMP for v1, citing the instability of HMPP fragment flags. That objection targets *full* HMPP. It does not apply to single-target expect/actual: compiling one leaf target with `commonMain` + one leaf source set is an ordinary konanc invocation that resolves expect/actual without fragment flags. This ADR draws the line there.

ADR 0023 §3 reserved `[build.targets.X]` as the surface "a future KMP ADR would build on". This is that ADR.

## Decision Drivers

- macOS file watching (#459) must compile platform-divergent code for the active target without the other target's symbols leaking in.
- No dependency on internal/unstable compiler flags (`-Xfragment-refines` / `-Xfragment-sources` / `-Xfragments`).
- `kolt.toml` stays self-describing: what is compiled is a function of the config, not host detection (ADR 0023 driver).
- Projects that do not opt into a split must build byte-identically to today.
- The mtime build cache (ADR 0007) and native daemon (ADR 0024) stay correct with no new wire fields.

## Decision Outcome

Chosen option: **single-target expect/actual with `[build.targets.X] sources` augmenting a scalar-selected active target**, because it solves #459's symbol problem using only stable konanc flags while keeping `kolt.toml` self-describing and the non-split path untouched.

### §1 Single-target expect/actual is in; full HMPP stays out

A project may split sources into `commonMain` (the `[build] sources`) plus per-target leaf sets and use `expect` / `actual` across that split. kolt compiles exactly one leaf target per invocation, passing common + leaf to a single konanc call. The compiler resolves expect/actual within that one compilation.

Deferred to v2+: compiling multiple targets together, the intermediate source-set hierarchy, `-Xfragment-*` flags, per-target dependencies, and a `multiplatform lib` preset. `kolt-target-model.md` records the same line.

### §2 `[build] target` selects; `[build.targets.X] sources` declares

```toml
[build]
target = "linuxX64"            # the one active target for this invocation
sources = ["src/commonMain/kotlin"]

[build.targets.linuxX64]
sources = ["src/linuxMain/kotlin"]

[build.targets.macosArm64]
sources = ["src/darwinMain/kotlin"]
```

The scalar `target` names the active target. Each `[build.targets.Y]` table declares leaf source dirs for target `Y`. The active target's leaf dirs are added to the common `sources`; non-active tables are validated (key is one of the six native targets or `jvm`) but contribute nothing to the compile.

This replaces ADR 0023 §3 in three ways: the scalar and the tables now coexist (the scalar is required as the selector), two or more tables are legal rather than rejected, and the old "exactly one table de-sugars to the scalar" rule is dropped. A config with `[build.targets.X]` tables but no scalar `target` is now a hard error (`[build] target is required`), not a de-sugar. Cross-compiling is still done by changing the scalar `target` (e.g. the release CI's `sed`), which now also switches the leaf.

### §3 Effective source dirs feed both compile and cache from one function

`effectiveSourceDirs(config) = [build].sources + [build.targets.<active>].sources`. A single pure function (`kolt.build.SourceSets`) is the only supplier of this list. The konanc free-source args, the JVM `CompileRequest.sources`, and the `newestMtime(...)` cache inputs all route through it.

Because `newestMtime` only walks the dirs it is given, an excluded leaf's changes never enter the cache key (no spurious rebuild), and common / active-leaf changes always do. No `BuildState` field is added. The native daemon has no reuse fingerprint: its socket is scoped by HOME, project hash, and effective compiler version, and sources and plugins reach konanc as per-invocation args the daemon passes through.

### §4 `-Xmulti-platform` is gated on the split, attached to the klib stage

A build is platform-split when any `[build.targets.*] sources` is declared. Only then does kolt add `-Xmulti-platform` and `-Xcommon-sources=<dir>` (one per common dir, marking `[build] sources` as the common module so `expect` actualizes against the active leaf). A non-split project gets none of these flags and compiles with the same args as before this ADR.

konanc 2.0+ forbids producing a multiplatform library directly from sources, so these flags attach to **stage 1 of the existing two-stage native build** (the `-p library -nopack` klib compile), not a single pass. The link stage (`-p program -Xinclude=<klib>`) is unchanged. `-Xcommon-sources` accepts a directory argument, so the native dir-based source passing needs no file expansion; the JVM path passes files and matches `-Xcommon-sources` to file granularity.

The JVM daemon receives the main compile's split mode explicitly as a defaulted per-request flag, independently of the common-file list, so an empty common directory still enables multiplatform mode. Both fields are omitted for non-split main compiles (ADR 0019 §4 / §9).

A split project whose active target has no `[build.targets.<active>]` table, or an empty one, still compiles in multiplatform mode with common sources only — a missing `actual` for any common `expect` then surfaces as a konanc error.

`-Xexpect-actual-classes` (Beta) is added only if a consumer needs expect/actual *classes*; the v1 seam is exercised with top-level `expect`/`actual` functions.

### §5 `[build.targets.X]` admits `sources` and `test_sources`

The per-target table vocabulary is `sources` and `test_sources`. Per-target `dependencies` / `cinterop` / other overrides are out of scope and rejected as unknown keys. Future widenings of the vocabulary must re-check §3's cache/daemon reasoning.

`test_sources` (added #463) follows the same compose-pattern as `sources`: the active target's leaf list is concatenated with `[build] test_sources` to form the effective test source set. A Linux-only fixture lives in the linux leaf and stays out of the macOS test compile by virtue of being absent from macOS's leaf, mirroring how `sources` keeps linux/darwin actuals apart. §3's reasoning carries over unchanged: the active target's leaf test dirs feed the same effective set that drives mtime cache keying and the daemon project key, so a target switch invalidates the per-target test klib for the same reason it invalidates the main klib.

JVM test compilation stays single-platform on both daemon and subprocess paths: test requests carry no common sources or multiplatform mode. Tests can call main's expect/actual API through the main classes, including `internal` declarations through friend paths; expect/actual declarations inside JVM test sources are unsupported. Native test compilation is unchanged.

### Consequences

**Positive**
- #459 can place `inotify` and `kqueue` in mutually exclusive leaves behind a common `expect`, compiling cleanly for whichever target is active.
- `kolt.toml` remains the single source of truth; release cross-compile (#82/#83) needs only the existing scalar-`target` swap.
- Cache and native daemon need no new fields; non-split projects are provably unchanged. The JVM daemon carries common files and the split mode per request (ADR 0019 §4 / §9, #658).

**Negative**
- ADR 0023 §3's reserved semantics change; its parse tests are replaced (not deleted).
- kolt now carries two build modes (split / non-split). The split path is opt-in and gated by config.
- expect/actual *classes* (Beta flag) are deferred until a consumer needs them.

### Confirmation

`SourceSets` unit tests and `Config` parse tests cover §2/§3; `Builder` arg tests assert MP-flag presence under split and byte-identical args without it (§4). A real linuxX64 build of a common-`expect` / leaf-`actual` fixture proves the seam (§1). ADR text and parser stay in sync via PR review.

## Alternatives considered

1. **Directory-naming convention (auto-detect `linuxMain` siblings).** Rejected. Hardcodes a layout and is not self-describing; it conflicts with the existing model where users list arbitrary source dirs in `[build] sources`.
2. **Plain duplicate top-level declarations per leaf, no `expect`/`actual`.** Works because only one leaf compiles, and needs no `-Xmulti-platform`. Rejected as the *requirement*, kept as an *allowed* style: the user asked for expect/actual's compile-time guarantee that every `expect` has an `actual`. §4's mechanism still permits the plain style for those who prefer it.
3. **Full HMPP now.** Rejected. Pulls in `-Xfragment-*` instability for no v1 benefit; see `kolt-target-model.md`.

## Related

- #82 — macOS support (parent); #458 — this ADR's implementing spec; #459 — first consumer (file watching).
- #460 — second consumer: `flock` is bridged via expect/actual (it binds under `platform.linux` on Linux but `platform.posix` on macOS), and a global `un` cinterop over `sys/un.h` supplies `sockaddr_un` because Konan ships no usable macOS binding for it. `un` is a single global cinterop, so §5's per-target-cinterop exclusion is unaffected.
- ADR 0023 — §3 `[build.targets.X]` reservation; §3 is superseded here (noted in 0023's Related).
- ADR 0007 — mtime build cache (inputs routed through `effectiveSourceDirs`).
- ADR 0024 — native compiler daemon (socket scope unchanged; arguments forwarded per invocation).
- `.kiro/steering/kolt-target-model.md` — records the partial retraction.
