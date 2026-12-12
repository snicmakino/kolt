---
status: accepted
date: 2026-04-24
---

# ADR 0028: v1.0 release policy and RC window

## Summary

- v1.0 is gated by the `v1.0` GitHub milestone reaching zero open
  issues, then one or more `1.0.0-rc.N` pre-releases each observed for
  at least 14 calendar days with no `regression-v1`-tagged issue
  opened against them (§1). `v1.0.0` is tagged on a version-only
  commit on top of the final RC (§1).
- SemVer; the 0.x line breaks at will until `rc.1` freezes the surface
  (§2).
- Post-v1 breaking changes require a deprecation window of at least
  one minor release with a release-note call-out and a stderr warning
  on hit (§3).
- v1.0 ships `linuxX64`, `linuxArm64`, `macosArm64`. All
  three are required; a linuxX64-only v1.0 is not a valid cut.
  `mingwX64` (windows-x64) ships as well. The linux-arm64 binary
  builds JVM targets only (§4).
- Yank policy: shipped tags are immutable and their tarballs stay
  reachable; yank status is declared in a `YANKED` manifest that
  `install.sh` consults (§5).
- The `[tools]` surface added in spec #341 — `[tools]` toml schema,
  `tools_bundles` lockfile field, `kolt tool run` CLI subcommand,
  `~/.kolt/tools/bundles/<alias>/<version>/` cache layout, and
  `EXIT_TOOL_ERROR=7` — is v1-stable under §3, with `kolt update`
  extended to refresh `[tools]` pins alongside `[dependencies]` (§3).

## Context and Problem Statement

kolt has a `v1.0` GitHub milestone that tracks the issues blocking v1.0.
CLAUDE.md records "no backward compatibility until v1.0"; past that
line, the project takes on stable-release obligations. Three informal
decisions are not written down: the gate between milestone-clear and
`v1.0`, the post-v1 compatibility commitments, and the target matrix
for v1.0. ADR 0018 §4 covers release tarball packaging but is silent
on when tarballs turn from "0.x continuous" into "release-candidate"
into "stable".

## Decision Drivers

- **Concrete cut criteria.** A maintainer should be able to decide
  "now is or is not the time to tag v1.0" from this ADR without asking.
- **User visibility.** Whatever is committed to must be visible from
  the GitHub Release page or the README, not buried in ADRs only
  contributors read.
- **Observation period that reflects real use.** An RC whose only
  exercise is CI self-host-smoke is not a signal; real users must
  install it.
- **Reversibility.** A policy bug found post-v1 (e.g. yank mechanics)
  must be fixable without a v2.0 cut.

## Decision Outcome

Chosen: the five-bullet Summary above, because each bullet closes an
informal decision that currently lives only in conversation.

### §1 Gate to v1.0

- The `v1.0` GitHub milestone must reach zero open issues. A new issue
  added to the milestone after it cleared re-opens the gate.
- After milestone-clear, the next release is `1.0.0-rc.1`, not
  `1.0.0`. The RC tag fires the release workflow (#230) and publishes
  `kolt-1.0.0-rc.1-<os>-<arch>.tar.gz` on GitHub Releases marked
  pre-release.
- Observation window: **14 calendar days measured from the RC's
  publication timestamp**. The window passes clean when no issue
  tagged `regression-v1` has been opened against that RC during those
  14 days. There is no separate "real user install confirmed" test —
  the time floor plus the absence of a `regression-v1` issue is the
  full criterion.
- **Each new RC resets the full 14 days from its own publication
  timestamp.** A bug found on day 10 of `rc.1` ships as `rc.2` and
  `rc.2` starts a fresh 14-day window. Publishing `rc.(N+1)`
  terminates `rc.N`'s clock; only the newest RC is live. No partial
  carry-over, regardless of how narrow the fix is.
- **Milestone re-opens invalidate the current RC.** If a new milestone
  issue is opened during an RC window, that RC is abandoned and no
  release is cut from it. The next publication is `rc.(N+1)` after
  the milestone is cleared again.
- **RC → v1.0 promotion.** When an RC passes clean, branch from the
  final RC's tag and add one commit that changes only the version
  strings a release commit bumps and adds
  `docs/release-notes/v1.0.0.md`. Tag `v1.0.0` on that commit, then
  merge the branch into `main`. Nothing else from `main` enters it, so
  `v1.0.0` ships the code the RC was observed with. The tag cannot sit
  on the RC's own SHA because the release workflow requires the tag to
  match the `kolt.toml` version. The RC tag stays in place; no tag is
  moved. The release workflow treats the new tag as a stable
  publication and marks it `latest`.
- At least one RC is required; no upper bound.

### §2 Version scheme

- Pre-v1: the `0.x.y` line. Breaking changes land at will, release-note
  guidance per CLAUDE.md (e.g. "run `rm -rf ~/.kolt/daemon/`"). No
  deprecation window is required in 0.x.
- RC: `1.0.0-rc.N`, `N` starts at 1. RCs are GitHub pre-releases, never
  tagged `latest`.
- Stable: `1.0.y` for bug-fix-only patches, `1.x.0` for additive
  features (and compatibility relaxation per §3).
- Pre-release tail (`1.1.0-beta.1` etc.) is reserved for post-v1
  experiments and does not fire `latest`.

### §3 Post-v1 compatibility commitments

- **kolt.toml schema.** Additive fields allowed in any minor; removed
  or semantically-changed fields are minor after a deprecation
  window of at least one released minor, during which the old shape
  continues to work and a stderr warning names the replacement.
  Never patch.
- **Lockfile format** (`kolt.lock`). A new format is written on the
  next regenerate; the old format is read for one minor then rejected
  in the following minor. Users whose lockfiles have not regenerated
  in a year see a clear "please run `kolt update`" error, not silent
  corruption.
- **CLI surface.** Same rule as kolt.toml. Adding a command or flag is
  minor; removing or re-meaning an existing command or flag is minor
  after a deprecation window, never patch.
- **On-disk layout** (`~/.kolt/` and `build/`, including library
  artifact layout per ADR 0025). Reorganisations require either a
  one-time migration on first run or a deprecation window; the
  proposing ADR picks which.
- **Toolchain cache layout.** `~/.kolt/toolchains/{jdk|kotlinc|kotlinc-native-image|konanc}/<version>/`
  is a v1-stable subset of the on-disk layout above: the four
  per-tool subdirectories and their per-version slots will not move
  or rename across 1.x without a major. CI pipelines may cache the
  `~/.kolt/toolchains/` root on a key derived from `kolt.toml` plus
  kolt version and rely on hits surviving patch and minor upgrades.
  The bootstrap JDK (ADR 0017 §1) shares this directory, so caching
  also warms the daemon's first run.
- **`[tools]` surface (spec #341).** Six related surfaces ship together
  and are jointly v1-stable:
  - The `[tools]` `kolt.toml` section follows the additive rule: new
    optional keys may land in any minor; the `coords` field and the
    alias regex `^[a-z][a-z0-9_-]{0,63}$` will not change shape across
    1.x without a major.
  - The `tools_bundles` field in `kolt.lock` follows the additive
    rule: presence is optional (absent = empty map); the
    `Map<alias, Map<group:artifact[:classifier], LockEntry>>` shape
    will not change across 1.x without a major.
  - The `kolt tool run <alias> [-- args...]` CLI surface, including
    the optional `--` separator after the alias and verbatim argv
    passthrough, will not change semantics across 1.x without a
    major. Adding new `kolt tool` sub-actions (`list`, `clear-cache`,
    ...) is a minor.
  - The `~/.kolt/tools/bundles/<alias>/<version>/` cache layout will
    not move or rename across 1.x without a major. It is disjoint
    from the kolt-internal flat `~/.kolt/tools/<filename>` layout
    used for ktfmt / junit-console; the two are not interchangeable.
  - `EXIT_TOOL_ERROR=7` (Main-Class missing / non-runnable jar /
    JDK unavailable) will not change across 1.x without a major.
    The other tool-related exit codes (`EXIT_CONFIG_ERROR=2`,
    `EXIT_DEPENDENCY_ERROR=3`) follow the existing CLI-surface rule
    above.
  - `kolt update` re-resolves both `[dependencies]` and `[tools]` in
    a single invocation. Shrinking that scope is a major; growing it
    (e.g. adding a future `[plugins]` section) is a minor.
- **Wire protocol.** The daemon protocol carries its own version
  (existing `protocolVersion` in the frame header, ADR 0016). A bump
  is allowed at a minor boundary if the native client negotiates down.
  A hard break requires a major.
- **Deprecation warnings** are emitted once per kolt invocation and
  silenced by `KOLT_DEPRECATION_WARNINGS=off` (positive form; `on`
  is the default).

### §4 Platform scope at v1.0

- **All three of `linuxX64`, `linuxArm64`, `macosArm64` must ship
  together.** A `linuxX64`-only v1.0 is not a valid cut;
  if #82 or #83 slip, v1.0 slips. The `v1.0` milestone already holds
  both issues, so this follows from §1 transitively, but the all-three
  rule is called out to prevent a "ship what we have, chase the rest
  as 1.1.0" shortcut.
- `macosX64` left the set before v1.0: Kotlin 2.5.0 rejects the target
  and ships no macos-x86_64 konanc (#559).
- **Windows x64** shipped in `rc.1` (#518). Its release archive follows the same tag and checksum rules.
- **The linux-arm64 binary builds JVM targets only.** JetBrains ships
  no linux-aarch64 `konanc`, so a linux-arm64 host cannot compile any
  native target. The `linuxArm64` target still cross-compiles from a
  linux-x64 host. Native builds on linux-arm64 hosts return as a minor
  once upstream publishes the compiler (#512).
- Target addition post-v1.0 is a minor-release event. Removing a
  supported target is a major.

### §5 Yank policy

- **Shipped tags are immutable.** A tag's SHA is never moved. If a
  release is broken, the fix ships as a new patch.
- **Yanked tarballs stay reachable** at their original URLs so
  existing installs can still re-download. Yank is advisory, not
  destructive.
- **Yank manifest.** The repo ships a top-level `YANKED` text file.
  Each non-empty line is exactly three tab-separated fields —
  `<version>\t<replacement-version>\t<reason>`; comments and blank
  lines are not allowed (parser failure is a release-workflow error).
  Order is newest yank last. `install.sh` (see #230) reads the
  manifest from the HEAD of `main` at install time and refuses a
  yanked version unless the user sets `KOLT_ALLOW_YANKED=1`. The
  manifest is edited by the same PR that publishes the replacement;
  CI fails the release workflow if a yanked version is about to be
  tagged without its replacement landing first.

### Consequences

**Positive**
- "What does kolt commit to post-v1?" has one authoritative answer.
- The milestone is the single checklist; no parallel v1-readiness
  bookkeeping.
- Breaking changes are visible to the user via stderr warning before
  the removal release.

**Negative**
- The 14-day RC floor delays v1.0 by at least two weeks past
  milestone-clear; a bug on day 10 costs another 14 days. No workaround.
- Every deprecation becomes a two-release commitment: a runtime
  warning in `1.N.0` and the removal code in `1.(N+1).0`. Wire-
  protocol and on-disk-layout deprecations carry detection code
  (legacy `protocolVersion` branches, legacy `~/.kolt/` path probes)
  that survives the window and then gets deleted.
- `kolt init` / `kolt new` have a chicken-and-egg question — what
  kolt version does a generated `kolt.toml` pin — that this ADR does
  not answer. Tracked as a follow-up under the `kolt new` feature
  (#28).

### Confirmation

- `v1.0` milestone on GitHub is the source of truth for the gate. No
  separate `v1.0` label on issues.
- Release workflow (#230) enforces SemVer tag format via a pre-publish
  regex; a tag not matching
  `^v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(-(rc|beta)\.[1-9]\d*)?$`
  fails the job. The `-beta.N` arm is reserved for post-v1 experiments
  per §2; pre-v1 tags never carry a pre-release suffix.
- RC publication timestamp and any `regression-v1` tagged issues
  against that RC are the only inputs to "is this RC clean?". Tracked
  by maintainer memo, not automation. An RC with a `regression-v1`
  issue opened after its publication timestamp is not clean and
  blocks promotion.
- Yank status is enforced by the `YANKED` manifest in repo HEAD;
  `install.sh` parsing it is in scope for #230.

## Alternatives considered

1. **Cut `1.0.0` the moment the milestone empties.** Rejected. Even a
   perfect milestone cannot catch integration bugs that only surface
   under real install-and-use flows; the RC window is a cheap safety
   margin against "we forgot to test X on a fresh machine" regressions.
2. **Indefinite beta (no v1.0 promise).** Rejected. Pre-v1 is the
   status quo and the no-back-compat cost is already recorded; keeping
   it indefinitely would leave kolt unrecommendable for real projects,
   which is the entire point of cutting v1.0.
3. **CalVer (`YYYY.MM.N`).** Rejected. kolt's users consume its
   breakage budget, not its release cadence; SemVer communicates the
   breakage budget, CalVer does not.
4. **Drop the 14-day RC floor and ship as soon as an RC is "looks
   fine".** Rejected. Without an explicit floor the observation
   period collapses to whoever is most eager to ship; a hard minimum
   is the cheapest guard against this.

## Related

- #230 — `install.sh` + release workflow that RCs consume (ADR 0018 §4).
- #84 — multi-platform binary distribution, unblocks §4.
- ADR 0018 §4 — release tarball packaging (this ADR sits on top of it).
- ADR 0017 §1 — bootstrap JDK lives under the toolchain cache layout
  this ADR's §3 commits to.
- CLAUDE.md — the "no back-compat until v1.0" rule is the
  contributor-facing side; this ADR is the user-facing counterpart
  that activates when v1.0 ships.
