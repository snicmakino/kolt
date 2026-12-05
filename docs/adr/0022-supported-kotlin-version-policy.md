---
status: implemented
date: 2026-04-18
---

# ADR 0022: Minimum supported Kotlin version and re-evaluation policy

## Summary

- **Soft floor: Kotlin 2.4.0.** Effective compilers >= 2.4.0 use the daemon path; older compilers use subprocess with one warning per cache-miss compile unit. Not a hard reject. (§1, §2)
- **Native-image subprocess compiler:** linuxX64 with x86-64-v3 CPU/OS support, glibc >= 2.34, compiler >= 2.5.0, and verified plugins; ineligibility silently selects the JVM launcher, while eligible-image provisioning failure warns and suppresses later attempts until explicit `kolt toolchain install`; complete images take precedence. (§1)
- **Forward policy: event-driven at each language release.** On each new `x.y.0` stable, re-run `spike/bta-compat-138/`. GREEN extends the supported range; RED holds and defers to the next release. No pre-commitment to future Kotlin versions. (§3)
- **Backward policy: event-driven at Kotlin 2.6.0 stable** (projected ~summer 2027). Apply a `(subprocess still functional × observed < 2.3 user base)` matrix to decide soft-floor continuation vs. migration to a hard floor. (§4, §5)
- **Forward-backward coupling.** If 2.4.0 and 2.5.0 forward spikes both go RED, defer the backward evaluation one language release. Every deferral names the next concrete trigger; never open-ended. (§6)
- **Per-version daemon spawn** supersedes ADR 0019 §1's single-version pin. Socket path becomes `~/.kolt/daemon/<projectHash>/<kotlinVersion>/daemon.sock`; BTA-API/impl JARs are fetched per Kotlin version via `BtaImplFetcher`. Working directories share the bundled baseline segment; configuration-input tracking handles impl changes (ADR 0019 §5). (§7, §9)
- **`KOLT_DAEMON_KOTLIN_VERSION` repositioned** from contract to "tested default baseline" — the CI-exercised primary path and the default when `config.kotlin` is omitted. The 6-pin consistency check stays (migrated to `DriftGuardsTest` in #268). (§8)

## Context and Problem Statement

### What the #138 spike established

`spike/bta-compat-138/` drove the same cold-then-incremental adapter wiring that ADR 0019 ships against a matrix of `kotlin-build-tools-api` / `kotlin-build-tools-impl` versions:

| Impl version | Verdict | Failure mode |
|---|---|---|
| 2.1.0 | RED | `KotlinToolchains.loadImplementation` → `NoImplementationFoundException` wrapping `ClassNotFoundException: org.jetbrains.kotlin.buildtools.internal.compat.KotlinToolchainsV1Adapter` |
| 2.2.20 | RED | same as above |
| 2.3.0  | GREEN | cold + incremental succeed |
| 2.3.10 | GREEN | cold + incremental succeed |
| 2.3.20 | GREEN | cold + incremental succeed (ADR 0019 baseline) |

The `KotlinToolchains` entry point is a 2.3.x addition. Pre-2.3 releases reach it through an internal V1 compatibility shim (`internal.compat.KotlinToolchainsV1Adapter`) that is not visible to the `SharedApiClassesClassLoader` topology ADR 0019 §3 relies on. BTA is `@ExperimentalBuildToolsApi` precisely so JetBrains can make that kind of cross-minor break. Full details and the reproducible harness live in `spike/bta-compat-138/REPORT.md`.

### Kotlin's release model (as of 2026-04)

JetBrains does not publish an LTS. Language releases (`x.y.0`) stabilise new features roughly every 6 months — current schedule projects 2.4.0 around summer 2026, 2.5.0 around winter 2026/27, 2.6.0 around summer 2027. Tooling releases (`x.y.20`) fix bugs within the same line. Each language release produces a new BTA surface, and the spike confirmed BTA can break binary compatibility across those.

### kolt's value proposition

Phase A measurements (#96, `a1b9a8f`, 2026-04-14) showed daemon-warm compiles run ~7× faster than subprocess and 1.28–1.67× faster than Gradle on the same fixtures. Phase B (ADR 0019) adds incremental compile on top. Both wins require the compiler daemon; subprocess exists as a safety net, not a supported primary path. A Kotlin version that cannot run the daemon is a version on which kolt delivers no value beyond "wraps `kotlinc`".

### The problem this ADR resolves

Before this ADR, kolt's position on Kotlin versions was implicit: the daemon was hard-pinned to a bundled 2.3.20 compiler, and a `kolt.toml` `kotlin = "<other>"` silently used 2.3.20 for compile (Bug 1 of #135). PR #139 added a subprocess fallback when `config.kotlin != BUNDLED_DAEMON_KOTLIN_VERSION`, but left the broader policy question open. This ADR closes it.

## Decision Drivers

- User contract for which Kotlin versions get daemon vs. subprocess must be explicit and written down.
- Forward and backward policies must be event-driven, not date-driven, so they move with Kotlin's cadence.
- Silent wrong output (Bug 1) must be structurally prevented, not patched per-release.
- The `< 2.3` path must remain usable (subprocess) while clearly marked as best-effort.

## Decision Outcome

Chosen option: **soft floor at 2.4.0 with event-driven re-evaluation**. Decision #623 (2026-12-04) raises the original 2.3.0 daemon floor for correctness: older impls ignore configuration-input tracking.

### §1 Soft floor: Kotlin 2.4.0

From the release shipping #623, every user's JVM compile uses the subprocess path when `config.kotlin.effectiveCompiler < 2.4.0`.
The check precedes daemon JDK provisioning, BTA fetching and daemon startup.
Effective compilers >= 2.4.0 remain eligible for the warm incremental daemon, including projects that pin language/API version 2.3.x separately.
The default compiler remains 2.5.0.

Kotlin 2.3.x projects still build and run through subprocess, covered by a CI smoke check, but lose incremental daemon compilation.
This is a correctness boundary, not a binary-compatibility boundary: BTA 2.3.0 accepts `TRACK_CONFIGURATION_INPUTS` but ignores it and can return stale output after an option change (§7).
No kolt-side argument stamp is added.
Versions below 2.3.0 retain the existing best-effort subprocess policy; the older-version backward evaluation in §4–§6 is unchanged.

The native-image subprocess compiler is eligible only on linuxX64 with x86-64-v3 CPU/OS support and glibc >= 2.34 for compiler versions >= 2.5.0, with serialization, allopen, noarg, or no plugins; all other combinations retain the managed JVM launcher (#566).
This is independent of daemon eligibility. Static host, CPU, libc, version, or plugin ineligibility is silent; an eligible-image provisioning failure or suppression due to a remembered failure emits a selection warning before selecting the JVM launcher, without failing compilation merely because the image is unavailable (Decision 2026-12-04, review round 1 of #648).
From the release shipping #649, any eligible-image provisioning error is remembered without expiry for every project using the same machine-local state directory and effective compiler version; ordinary selection skips provisioning and emits one warning naming the version, the earlier failure and `kolt toolchain install` to retry.
Only a successful explicit retry from `kolt toolchain install` in a JVM project clears the record, which remains during the retry; a complete installed image always wins, and language-version changes, elapsed time, kolt upgrades, `kolt clean`, JVM launcher installs and JDK installs do not clear it (Decision 2026-12-04, #649).
`kolt info` reads this state without provisioning and reports the same subprocess selection, including the retry command when a failure record selects the JVM launcher (Decision 2026-12-05, #649).

### §2 Warning frequency: cache-miss only

The below-2.4.0 warning is emitted when daemon use is enabled and the compile unit misses BuildCache.
Cache hits and `--no-daemon` do not emit it.
A normal `kolt build` warns once when it compiles; `kolt test` may warn separately for main and test if both compile units miss their caches.
A repeated unchanged build stays quiet.

> warning: kolt daemon supports Kotlin >= 2.4.0; your kolt.toml requests <version> — falling back to subprocess compile. Pass --no-daemon to silence this warning.

### §3 Forward re-evaluation: event-driven at each language release

When a new Kotlin language release (`x.y.0`) reaches stable, re-run `spike/bta-compat-138/` against the new BTA-API/impl pair. The harness is checked in for exactly this purpose; see `spike/bta-compat-138/README.md`.

- **GREEN**: extend the daemon's BTA-impl bundle to include the new version. The soft floor does not move. The supported range widens upward.
- **RED**: daemon continues to support the prior range only. Append the failure mode to the spike report. Repeat at the next language release.

Tooling releases (`x.y.20`) do not trigger re-evaluation unless a user reports a regression — BTA's within-line compatibility has held in the 2.3.x spike.

Evaluations so far:

| Release | Date | Verdict | Notes |
|---|---|---|---|
| 2.4.0 | 2026-12-02 | GREEN | No adapter change needed (also 2.4.21). |
| 2.5.0 | 2026-12-02 | GREEN after #539 | RED until path-valued arguments (`-classpath`, `-Xfriend-paths`) moved to `applyArgumentStrings`; BTA 2.5.0 retyped the structured keys. |

### §4 Backward re-evaluation: event-driven at Kotlin 2.6.0 stable

Re-evaluate the soft floor when Kotlin 2.6.0 stable ships (projected summer 2027). Using the §5 matrix, decide whether to keep the soft floor and schedule the next evaluation at 2.7.0 stable, or migrate to a hard floor (`kolt build` on `config.kotlin < 2.3.0` exits with an actionable error). The 2.6.0 trigger is two language lines beyond the current floor — enough time for the ecosystem to move on from 2.2.x and for the §2 warning path to accumulate signal.

The trigger is a release event, not a date. If Kotlin's cadence slips, the evaluation slips with it.

### §5 Backward-evaluation decision matrix

| Is `< 2.3` subprocess still functional? | Observed `< 2.3` user base | Decision |
|---|---|---|
| Yes | Significant | Keep soft floor; schedule next evaluation at the next language release |
| Yes | Negligible | Migrate to hard floor 2.3.0 |
| No (subprocess has degraded) | Any | Migrate to hard floor 2.3.0 |

"Functional" means the subprocess path produces a successful compile and runnable output on the standard kolt smoke test. "Significant" and "negligible" are judgment calls from the evidence at the evaluation point — issue tracker traffic, `reportFallback` signal, community questions.

### §6 Forward-backward coupling: deferral rule

If forward spikes at 2.4.0 **and** 2.5.0 both result in RED — daemon support is still 2.3.x only by the time 2.6.0 stable arrives — defer the backward evaluation one language release (to 2.7.0 stable) **regardless of §5's matrix outcome**. Narrowing kolt's usable Kotlin range to a single `x.y` line is not a position kolt should take as a pre-1.0 tool.

Each deferral names the next concrete trigger. A nested deferral applies the same rule again, always naming the next language release explicitly.

### §7 Per-version daemon spawn (supersedes ADR 0019 §1)

The single-version pin from ADR 0019 §1 (`kotlin-build-tools-api:2.3.20`) is replaced by a per-version scheme. Implementation is tracked in #138; the load-bearing commitments are:

- **Socket path segmentation**: `~/.kolt/daemon/<projectHash>/<kotlinVersion>/daemon.sock`, one daemon per `(project, kotlin version)` pair.
- **BTA-impl JAR fetching**: `BtaImplFetcher` mirrors `PluginJarFetcher` (#65) and follows the ADR 0009 `ensureKotlincBin` template. Per-version BTA-API/impl artifacts are downloaded on first use and cached under `~/.kolt/`.
- **Daemon CLI `--bta-impl-jars <path>`**: the native client passes the resolved per-version JAR set at daemon spawn time. The daemon's classloader hierarchy (ADR 0019 §3) is unchanged in shape; only the URLs loaded into the impl loader vary.
- **IC state isolation**: the `<kotlinVersion>` segment of `~/.kolt/daemon/ic/<kotlinVersion>/` (ADR 0019 §5) is the *bundled* baseline, shared by every daemon regardless of the impl it loaded, so it isolates nothing between impls. The two snapshot caches under it are partitioned by the loaded impl's compiler version (`classpath-snapshots/<implVersion>/`, `shrunk-snapshots/<implVersion>/`) because snapshot files are impl-format-specific (#543). Per-project working directories are not partitioned; a Kotlin version change is a full rebuild through BTA's configuration-input tracking (ADR 0019 §5), honoured from impl 2.4.0 (seen on 2.4.0, 2.4.20, 2.5.0). Impl 2.3.0 accepts the key and ignores it, so 2.3.x is excluded from the daemon path by §1; subprocess compiles invalidate project IC state before writing outputs (ADR 0019 §5).
- **First-build cost**: a one-time BTA-impl fetch on the order of seconds, not tens of seconds. Subsequent builds hit the cached JARs.

`BtaImplFetcher` is not invoked on the `< 2.4.0` path — that path goes through subprocess and has no BTA coupling.

### §8 `KOLT_DAEMON_KOTLIN_VERSION` is a baseline, not a contract

The constant now names "the tested default baseline" — the version kolt's CI exercises as the primary path and the default when a user omits `config.kotlin`. Other supported compiler versions run via `BtaImplFetcher` (§7). The constant's sole remaining purpose is CI baseline + default, not a hard floor on `kolt.toml`.

The baseline moved from 2.3.20 to 2.5.0 in #540. The adapter now compiles against BTA API 2.5.0, so the cross-version direction CI covers is downward: `BtaFloorImplCompatTest` runs it against the §1 floor impl (2.4.0). The cross-scope corruption regression keeps 2.3.0 as an explicit old-impl dependency, separate from the product floor.

The 6-pin consistency check (covering `BundledKotlinVersion.kt`, both daemon `Main.kt` files, and the kotlinc/BTA artifact pins on both the daemon and IC subprojects) remains in place — migrated from the Gradle `verifyDaemonKotlinVersion` task to `DriftGuardsTest` in #268.

### §9 Interaction with the #136 stop-gap

PR #139's subprocess fallback is preserved.
Eligibility follows the effective compiler: versions >= 2.4.0 use the per-version daemon scheme, while older versions use subprocess.
The supported daemon range retains incremental compilation, self-healing and classpath snapshot caching unchanged.

### Consequences

**Positive**
- User contract is explicit: effective compilers >= 2.4.0 use the daemon; older compilers use subprocess with one warning per cache-miss compile unit.
- Forward and backward policies are symmetric — both event-driven at language releases, both using the checked-in spike harness.
- Bug 1 (silent wrong compiler) cannot recur: per-version daemon spawn means `config.kotlin.version = "2.3.10"` cannot transparently use a 2.3.20 compiler.
- `spike/bta-compat-138/` becomes a durable forward-re-evaluation tool.

**Negative**
- Multiple daemons per developer machine: a user with projects on 2.4.0, 2.4.20, and 2.5.0 will run three daemon processes. RSS cost is real but bounded.
- First-build cost per new Kotlin version: BTA-impl JAR fetch adds seconds on the first build of a new version.
- Test matrix grows with the supported range; each additional GREEN version is another CI configuration.
- Backward deferral can chain across multiple language releases if forward spikes stay RED. Each deferral is individually bounded (§6), but the chain has no pre-committed terminus.
- `--no-daemon` bypasses the daemon floor policy and its warning; §1's subprocess image selection still applies.

### Confirmation

#623 pins the daemon boundary with `kotlin23ShortCircuitsBeforeExternalSetup` and `versionAtFloorIsAccepted`; `scripts/test-jvm-daemon-floor.sh` exercises Kotlin 2.3.20 subprocess compilation, output execution and warning suppression in CI.

Per-version daemon spawn verified in #138 implementation PR. The native `DriftGuardsTest` (#268) enforces baseline coherence in CI. Forward re-evaluation trigger: file an issue when each Kotlin `x.y.0` stable ships.

## Alternatives considered

1. **Hard floor 2.3.0 from day one.** Rejected — cuts off users with existing 2.2.x projects before they can evaluate kolt. Reconsidered at each backward evaluation point per §4.
2. **Pure soft floor with no sunset path.** Rejected — "best-effort" becomes "permanent second class" with no triage priority ever improving. The §4/§5 evaluation gives the soft floor a concrete graduation path.
3. **Load 2.2.x via a V1 compatibility shim + custom parent loader.** Expose `internal.compat.KotlinToolchainsV1Adapter` by widening the parent loader beyond `api.*`. Rejected: the shim is `internal.*` and can be renamed or removed by JetBrains in any tooling patch with no binary-compat obligation; 2.2.x daemon support is not load-bearing for kolt's target audience. Documented here for the future maintainer who will consider it again.
4. **Per-minor-line adapter JARs (2.2.x + 2.3.x adapters).** 2.2.x's entry point is `CompilationService`, a different surface from 2.3.x's `KotlinToolchains`. Rejected: estimated 1 week up-front plus continuous maintenance, against a user base kolt is not targeting at floor 2.3.0.
5. **Declare `< 2.3` subprocess a first-class path.** Rejected: the subprocess path is not a kolt-value-delivering path and CI does not exercise it. A first-class contract kolt cannot keep.
6. **Time-based sunset ("hard floor at 2027-07-01").** Rejected: a date-driven decision cannot account for Kotlin cadence changes, multiple RED forward spikes, or significant `< 2.3` usage at evaluation time. §4 and §6 keep the decision attached to the evidence.

## Related

- #623 — raise the daemon floor to 2.4.0 for configuration-input tracking correctness

- #135 — unified bug tracker (Bug 1: daemon silently uses bundled Kotlin; Bug 2: daemon IC state survives `kolt clean`, resolved in PR #137)
- #136 — Bug 1 stop-gap, merged as PR #139 (`d1f96d0`)
- #138 — per-version daemon spawn; implementation vehicle for §7
- #140 — BTA binary-compat spike, merged as `ce9c851`
- ADR 0009 — `ensureKotlincBin` provisioning (template for `BtaImplFetcher`)
- ADR 0016 — warm JVM compiler daemon (the process this ADR version-segments)
- ADR 0019 — incremental compile via BTA (§1's single-version pin superseded here; every other section stands)
- ADR 0020 — daemon scope is compile-only (unaffected)
- `spike/bta-compat-138/REPORT.md` — full matrix results, failure stack traces, and the reproducible harness
