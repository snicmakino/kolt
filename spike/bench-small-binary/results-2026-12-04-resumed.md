# smallBinary Stage 1 results (#565)

**Decision: measured, not adopted as a builder default.** The
[Decision (2026-12-04)](https://github.com/snicmakino/kolt/issues/565#issuecomment-7403694339)
supersedes the Stage 1 recommendation to adopt. The executable is 820,664 bytes
smaller (12.1972%); the daemon release-link improvement exceeds the observed
spread at n=3, while subprocess link, no-op and cold self-build differences are
inside the spread. These measurements do not justify making an Experimental
size/performance tradeoff mandatory for every project built with kolt.
[Issue #635](https://github.com/snicmakino/kolt/issues/635) tracks an explicit
configuration key and kolt's own opt-in instead.

This report supersedes the incomplete status in
[the initial attempt](results-2026-12-04.md), retained as the record of the
preflight blocked by job 74. README.md maps primary, excluded and waiting data.
The experiment patch remains under spike and is not applied to the tree;
production sources and ADRs are unchanged.

## Conditions and provenance

The existing bosun job 73 worktree and branch `565/small-binary` were resumed
at `98fc737472f009893b8f3531427ceada9c724b7a`; no additional worktree was created.
Both measured release binaries compile the same unpatched source commit,
`e48825a4ce9e35eef9f3306cf10b034376096abd`, using Kotlin/Native 2.5.0.
The 480 exported source/config files were compared byte for byte with that commit.

Host: Linux 6.6.87.2-microsoft-standard-WSL2, x86_64, glibc 2.39, AMD Ryzen 7 PRO
7840U, 8 cores / 16 logical CPUs. Managed and PATH JDK: Temurin 25.0.3+9 LTS.
The official v0.28.1 linux-x64 release bootstrapped the two debug build drivers;
its archive SHA256 and all driver/subject/daemon hashes are in provenance.json.
The incompatible PATH kolt 0.23.0 was not used.

The second driver contains the temporary `small-binary.patch`, which adds
`-Xbinary=smallBinary=true` only at the Release executable link. Both drivers
then compile the identical unpatched export. Thus the measured binaries differ
in link optimization, not in their own command-builder implementation.
The patch is retained only under spike; the production source tree is unchanged.
The native daemon jar was also built from e48825a.

Each release link and cold self-build cell has three observations. The order is
baseline/small, small/baseline, baseline/small. No-op has 20 such alternating
rounds (40 observations). Five untimed no-op cache hits precede its primary
series, and no compiler daemon runs during those measured cache hits.
The initial no-op series that followed a cold prime is retained separately and
excluded from the primary comparison because its trailing load was elevated.

Non-no-op samples remove only the exported project's build directory, including
cinterop outputs and project-local IC state. Daemon samples start a fresh private
daemon, then compile the library before timing its release link. Subprocess
samples use `--no-daemon`. Global dependency/toolchain caches and OS page cache
remain warm; no system cache is dropped and no foreign daemon is stopped.
No source `touch` is used. Library compilation is outside the release-link timer.
The timer starts on the `linking kolt (native)...` line and ends at process exit,
so it includes request/startup and final artifact/state bookkeeping, not just
LLVM CPU time. Subprocess heap limit is 3 GiB; daemon heap limit is 4 GiB.
Runtime comparisons execute each saved release binary as the build tool and use
plain `kolt build`, meaning the same Debug self-build under ADR 0030.

## Host load and validity

Before each series the harness captured `uptime`, active `bosun ls` rows, and
foreign build/test processes. It sampled processes every 250 ms and at sample
boundaries. Every primary series has successful exits, no observed foreign
build/test, `valid: true`, and successful owned-daemon cleanup.

| Series | Uptime before the series |
|---|---|
| link-subprocess | `14:20:35 up 18 days, 14:59,  2 users,  load average: 1.68, 1.35, 1.38` |
| link-daemon | `14:31:23 up 18 days, 15:08,  2 users,  load average: 0.96, 1.32, 1.38` |
| cold-daemon | `14:43:18 up 18 days, 15:19,  2 users,  load average: 1.03, 2.18, 2.00` |
| cold-subprocess | `14:55:17 up 18 days, 15:30,  2 users,  load average: 1.17, 2.22, 2.31` |
| noop | `15:12:14 up 18 days, 15:46,  2 users,  load average: 1.00, 2.10, 2.16` |

Another project's job was active during the cold self-build series,
but no foreign build/test was observed and the one-minute load was below 2 at
both starts. No other kolt job was active. The primary no-op's after-priming
checkpoint also had one-minute load 1.00. The 5/15-minute values include earlier
work on this shared host; the completed builds themselves raise trailing load.

Three high-load preflights were deferred and are retained in load-waits.json:
one before cold-daemon at load 2.18, and two before the quiet no-op at 5.88 and
2.04. The load settled below 2 within a few minutes, so the authorized fallback
after waiting up to 15 minutes was unnecessary. No reported primary series
uses `--record-under-load`.

Two attempts are explicitly excluded from the primary statistics:

* link-subprocess-discarded.json: the first baseline link took 84.886662 s,
  but foreign `kolt fmt --check` / ktfmt JVMs ran during it. The harness stopped
  that attempt after its first sample and the entire series was repeated.
* noop-after-build.json: 20 pairs completed successfully with no foreign process,
  but the after-priming load was 3.17 following its own cold build. Baseline and
  small medians were 15.903 and 15.561 ms. For a quieter millisecond comparison,
  the final series reused the existing Debug output, required all five priming
  calls to be cache hits, and waited until load was 1.00. The initial no-op series
  is retained as a sensitivity check, not mixed into the primary table.

WSL cannot expose all Windows-side activity, and very short foreign tasks can
escape 250 ms sampling. The raw observations and spread therefore remain part
of the conclusion; these are not confidence intervals or guarantees for other
hosts/workloads. No primary series has known concurrent build/test contamination.

## Executable size

These are unstripped `kolt.kexe` file sizes, not compressed distribution sizes.
All six successful links per variant (three per backend) produced the same size
and SHA256, including agreement between daemon and subprocess backends.

| Variant | Bytes | SHA256 |
|---|---:|---|
| baseline | 6728272 | `305a59992081b8eacd09d824240058eb6af15ac0d081d08a6c6241e5d936fbc0` |
| smallBinary | 5907608 | `f0bcbf8a52486c5a2aa36c5af5b3e0da4159dfea250aaebec6eb78365246f6e7` |

Reduction: **820664 bytes, 12.1972476737%**. Neither binary was stripped.
The full distribution includes daemon jars; its compressed size was not measured.

## Timing results

Raw arrays are chronological within each variant. Release rows use link time;
cold/no-op rows use whole-command wall time. No-op units are milliseconds;
all other units are seconds. JSON retains wall and link observations separately.

| Series | Variant | N | Unit | Median | Min | Max | Raw values |
|---|---|---:|---|---:|---:|---:|---|
| link-subprocess | baseline | 3 | s | 68.235087 | 66.985190 | 75.375566 | 75.375566, 66.98519, 68.235087 |
| link-subprocess | small | 3 | s | 64.711166 | 58.714465 | 68.879026 | 68.879026, 64.711166, 58.714465 |
| link-daemon | baseline | 3 | s | 71.075935 | 68.479295 | 73.162046 | 68.479295, 73.162046, 71.075935 |
| link-daemon | small | 3 | s | 60.195177 | 56.119569 | 62.798780 | 56.119569, 60.195177, 62.79878 |
| cold-daemon | baseline | 3 | s | 75.566907 | 75.263090 | 78.235451 | 78.235451, 75.566907, 75.26309 |
| cold-daemon | small | 3 | s | 77.359860 | 73.975750 | 81.093260 | 81.09326, 73.97575, 77.35986 |
| cold-subprocess | baseline | 3 | s | 71.739825 | 71.229985 | 73.697049 | 71.739825, 73.697049, 71.229985 |
| cold-subprocess | small | 3 | s | 71.320060 | 69.457474 | 72.988470 | 72.98847, 71.32006, 69.457474 |
| noop | baseline | 20 | ms | 14.574500 | 13.424000 | 16.517000 | 15.979, 15.266, 14.467, 13.663, 13.878, 15.23, 14.856, 13.43, 13.954, 13.521, 14.834, 13.539, 16.517, 14.682, 13.959, 14.373, 13.424, 15.957, 16.185, 15.44 |
| noop | small | 20 | ms | 14.810000 | 13.273000 | 16.534000 | 14.529, 16.094, 15.39, 15, 15.087, 15.283, 13.856, 13.98, 14.378, 13.837, 13.273, 14.62, 13.898, 13.704, 15.756, 15.181, 13.464, 16.534, 15.237, 16.41 |

| Series | Small minus baseline median | Baseline spread | Small spread | Interpretation |
|---|---:|---:|---:|---|
| link-subprocess | -3.523921 s | 8.390376 s | 10.164561 s | Inside observed spread; ranges overlap |
| link-daemon | -10.880758 s | 4.682751 s | 6.679211 s | Outside both observed spreads; ranges do not overlap |
| cold-daemon | +1.792953 s | 2.972361 s | 7.117510 s | Inside observed spread; ranges overlap |
| cold-subprocess | -0.419765 s | 2.467064 s | 3.530996 s | Inside observed spread; ranges overlap |
| noop | +0.235500 ms | 3.093000 ms | 3.261000 ms | Inside observed spread; ranges overlap |

Only the daemon release link shows an improvement beyond both observed
max-minus-min spreads: 10.880758 s (15.3086% of its baseline median).
The subprocess link gap is within the observed variation and is not called a win.
Neither cold self-build path nor no-op shows a runtime gain or regression beyond
its spread. This is absence of a detected difference in these workloads, not
proof that `-Oz` preserves performance for all kolt commands or user programs.
Three samples per cold/link cell limit the strength of broader conclusions.

## Compiler option compatibility

option-probes.json contains actual compiler identities, argv, stdout/stderr,
and compile/run exit codes for a tiny optimized program with and without the
flag. No dependency on the kolt source's language version enters these probes.

| konanc | Baseline compile/run | smallBinary compile/run | Compile warnings |
|---|---|---|---|
| 2.5.0 | 0 / 0 | 0 / 0 | None in either variant |
| 2.3.0 (ADR 0022 soft floor) | 0 / 0 | 0 / 0 | None in either variant |
| 2.1.0 (additional best-effort probe) | 0 / 0 | 0 / 0 | None in either variant |

All produced executables printed `smallBinary probe`. Both required versions
accept the option without a warning. No rejecting version was found, including
the additional 2.1.0 check. The separate unqualified `konanc -version` invocation
on 2.3.0 and 2.1.0 emitted JDK 25 native-access warnings; those are retained in
`compiler_identity` and are unrelated to the binary option. Actual compile
commands use kolt's JDK access switches and have empty stderr.

## Final decision

The [decision comment](https://github.com/snicmakino/kolt/issues/565#issuecomment-7403694339)
settles open point 1 as **not adopted in Builder.kt**. The release link builder
serves every project, not just kolt. There is no kolt.toml key to turn the option
off, upstream marks it Experimental with a possible runtime cost, and the speed
measurements here exercise konanc far more than kolt's own code. The smaller
executable and absence of a detected regression in these particular workloads
therefore do not justify a builder-wide default.

Open points 2 and 3 (test-link scope, compiler-version gate, and unmeasured
shipped targets) do not apply to this decision. Their Stage 1 recommendations
at commit 577874f are superseded, not implementation requirements.

[Issue #635](https://github.com/snicmakino/kolt/issues/635) will settle the
configuration key through which projects can opt in and kolt can enable the
option for itself. The key and kolt's opt-in are not implemented in this PR.
No change to Builder, its tests, or ADR 0030 is needed for a measured-only outcome.

## Validation, limitations, and artifacts

All 12 primary release links, 12 cold self-builds and 40 primary no-op commands
succeeded. The native daemon path was verified, fallback invalidation was active,
and every owned daemon was stopped. Both release subjects execute the original
unpatched command builder; only the experimental debug driver contains the flag.

`baseline.kexe test --no-daemon` on the repository passed **2566 tests from 295
test cases**, with test-runner time 95.755 s and total reported time 3m 7.7s.
The branch-built release binary ran `kolt fmt` through scripts/fmt.sh on all
three top-level projects, leaving tracked production source unchanged.
Stage 1 harness safety checks passed, including a red/green regression check that
retained-under-load samples cannot become valid merely because foreign work
ended before the final checkpoint (also covering no-op priming).
Python syntax parsing, shell syntax and `git diff --check` passed. The normal pre-commit formatter hook is retained.

All Stage 1 requested items were measured. The explicitly excluded attempts
above are the unreliable/superseded numbers. Other targets, optimized test
binaries, stripping, compressed distribution size, and additional workloads
were not measured and remain outside this experiment's conclusions.
No unresolved permission or environment failure prevented completion. High
trailing load was handled by waiting, and the one contaminated timing attempt
was discarded and repeated. No other session's daemon or process was stopped.
Result files contain no machine-local absolute paths. Stage 2 redacts foreign
project identities and all session identifiers from the saved bosun snapshots;
job numbers and running state remain, and measurement rows/summaries are unchanged.

Reproduction commands and reset/ownership rules are in README.md. Raw per-series
JSON, compatibility probes, provenance hashes, load waits, and excluded attempts
are committed alongside this report. The earlier job-74 preflight record and
initial-attempt report remain for audit. Stage 2 submits only the harness and
results under this spike, with the measured-not-adopted decision recorded above.
The Stage 1 builds and tests were not rerun during the documentation-only
Stage 2 pass; only formatting and any applicable script syntax checks are run.
