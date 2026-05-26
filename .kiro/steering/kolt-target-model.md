# Target Model

kolt's stance on multi-target / KMP support for v1. Background and the full
route comparison live in #411; this document records what is committed. The
KMP non-goal was partially retracted on 2026-05-26 (#82, ADR 0035) — see
Summary.

## Summary

- **v1 build model**: per-project single primary target with `--target=<value>`
  for cross-compile invocation. Cargo / `go build` mental model. One leaf target
  per invocation — kolt never compiles multiple targets simultaneously.
- **Single-target `expect` / `actual` + platform source sets are permitted at
  v1** (ADR 0035). A project may split sources into `commonMain` plus per-target
  leaf sets (`linuxMain` / `darwinMain` / ...); kolt selects the leaf for the
  resolved target and feeds common + leaf to konanc together. Because only one
  leaf is ever compiled at a time, this needs no HMPP / `-Xfragment-*`
  machinery.
- **What stays deferred to v2+**: full HMPP (multiple targets compiled
  together, intermediate source-set hierarchy, `-Xfragment-refines` /
  `-Xfragment-sources`), per-target dependencies, and the `multiplatform lib`
  preset. These depend on Kotlin compiler API stability and Amper standalone
  backend maturity.
- **`kolt new` presets are single-axis**: `jvm app` / `jvm lib` / `native app` /
  `native lib`. No `multiplatform lib` preset at v1.
- **Ecosystem positioning**: full HMPP / Compose Multiplatform DX is Amper's
  territory; kolt covers the single-target Kotlin niche (server / CLI / lib),
  now including platform-divergent native code via single-target expect/actual.

## Build model: Route A

Single `[build] target = "..."` per project. Cross-compile via
`kolt build --target=<other>` is a v1 first-class feature; multi-target
distribution is a CI concern (matrix-build N artifacts, attach to release).

The five supported native targets at v1 are `linuxX64`, `linuxArm64`,
`macosArm64`, `mingwX64`, and `macosX64` (deprecated). The set is stable for
v1; expansion to iOS / Android Native / watchOS / tvOS is a Phase 2 question.

Per-target dependencies and multi-artifact layout are out of scope. A single
common/leaf source-set split for one target at a time is in scope (ADR 0035);
the full intermediate source-set hierarchy is not. Projects that need
per-target dependencies or HMPP should reach for Gradle KMP or Amper, not kolt.

## Why single-target expect/actual but not full HMPP

The strict definition of a KMP project is (1) `kotlin("multiplatform")` plugin,
(2) source set hierarchy, (3) `expect` / `actual`. kolt v1 adopts (3) in its
single-target form and a flat common/leaf split, but not the plugin or the
intermediate-fragment hierarchy. The line is drawn at compiler-API risk:

1. **Single-target expect/actual is cheap.** Compiling one leaf target with
   `commonMain` + one leaf source set is an ordinary konanc invocation — the
   compiler resolves expect/actual within a single compilation without HMPP
   fragment flags. No internal-API surface is touched.
2. **Full HMPP is the expensive part.** Driving multi-target HMPP builds without
   Gradle requires `-Xfragment-refines` / `-Xfragment-sources` and adjacent
   flags, which Kotlin marks internal and changes between releases (HMPP default
   1.9+, K2 fragment representation 2.0+, klib metadata still evolving).
   Tracking that surface is a continuous tax kolt does not pay back at v1.
3. **Niche split.** JetBrains is investing in Amper as the standalone build tool
   for KMP and Compose Multiplatform — the use cases that benefit from full
   HMPP. Building a parallel HMPP backend in kolt duplicates work without
   serving a distinct user.

If full HMPP support enters kolt later, the path is most likely to consume
Amper's backend as a library rather than reinvent it. That option opens once
Amper's standalone backend ships and stabilizes; until then, the hold is
deliberate.

## v1 commitments

- `kolt.toml` schema: `[build] target = "..."` is single-valued.
- `kolt build --target=<value>` runs cross-compile for any value in the v1
  five-target set, compiling exactly one leaf target.
- A project's sources may split into `commonMain` + per-target leaf source sets;
  `expect` / `actual` across that split is supported for the single compiled
  target (ADR 0035).
- `kolt new` presets are the four single-axis combinations
  (`jvm app` / `jvm lib` / `native app` / `native lib`).
- Multiple-target-at-once builds, per-target dependencies, the intermediate
  source-set hierarchy / HMPP fragment flags, and `multiplatform lib`
  scaffolding are explicitly NOT shipped in v1.

## Revisit triggers

These triggers now govern the remaining hold — **full HMPP / multi-target**
(single-target expect/actual already shipped per ADR 0035). Reopen when one of
these happens:

- Amper ships a stable standalone backend with a public driver API.
- Kotlin promotes the relevant K2 fragment / HMPP flags to non-internal
  status with a stability guarantee.
- Concrete dogfood evidence (multiple users, real projects) shows the
  single-target ceiling is hit by users kolt cares about (not Mobile / Compose
  audiences, where Amper / Gradle KMP are the right tools).
- A specific feature request can only be satisfied by per-target dependencies
  and is large enough on its own to justify B2.

## References

- #411 — the canonical discussion, including the Route A / B1 / B2
  classification and the Amper positioning analysis.
- #412 — `kolt new` 4-preset flow, the first concrete consumer of this stance.
- `project_macos_selfhost_v1.md` (memory) — kolt's own multi-target plan;
  follows the manual cross-compile model described here.
