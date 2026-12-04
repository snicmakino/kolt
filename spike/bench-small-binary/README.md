# smallBinary measurement (#565)

**Measured, not adopted as a builder default.** The
[Decision (2026-12-04)](https://github.com/snicmakino/kolt/issues/565#issuecomment-7403694339)
supersedes the Stage 1 adoption recommendation. Although kolt's executable
shrinks by 12.2%, the shared release builder serves every project, there is no
configuration opt-out, the option is Experimental with a possible runtime cost,
and these build workloads mostly exercise konanc rather than kolt itself.
[Issue #635](https://github.com/snicmakino/kolt/issues/635) tracks a configuration
key through which kolt can opt in for its own release.

The experiment patch is **not applied to the tree**. `small-binary.patch` is an
experiment input that adds the flag only to `nativeLinkCommand` under Release;
preparation temporarily applies it to a debug driver and then reverses it.
Merging this directory does not change `src/` or `docs/adr/`.

## Reading the evidence

Start with [the completed report](results-2026-12-04-resumed.md), which contains
the authoritative numbers and final decision. The measurements were completed
in Stage 1; Stage 2 only reconciles the documentation with the decision and
reviews this spike. No measurements, `kolt build`, or `kolt test` are rerun for
Stage 2, because the Stage 1 validation already passed and another job shares
the host.

| Files | Role in the report |
|---|---|
| `preflight-blocked.json`, [initial attempt](results-2026-12-04.md) | First invocation stopped before measuring because job 74 was testing; no samples exist in this attempt. |
| `provenance.json` | Source commit, bootstrap checksum, and driver/subject/daemon hashes shared by the resumed experiment. |
| `link-subprocess.json`, `link-daemon.json` | Primary release-link and size measurements, three samples per variant per backend. |
| `cold-daemon.json`, `cold-subprocess.json` | Primary cold Debug self-build wall times, using each saved release binary as kolt. |
| `noop.json` | Primary no-op comparison, 20 samples per variant after quiet cache-hit priming. |
| `option-probes.json` | Compiler identity, argv, diagnostics and execution checks for 2.5.0, the 2.3.0 floor, and an additional 2.1.0 probe. |
| `link-subprocess-discarded.json` | First resumed link sample overlapped foreign formatting; excluded and replaced by the entire `link-subprocess.json` series. |
| `noop-after-build.json` | Initial no-op series followed its own cold prime at elevated trailing load; retained as a sensitivity check and replaced by `noop.json` in primary statistics, even though its process checks report `valid: true`. |
| `load-waits.json` | Three refused preflights with empty sample arrays before cold-daemon and the quiet no-op; these are waiting records, not timing observations. |

The excluded attempts remain to make the rerun decisions auditable; none is
pooled into the primary statistics. All retained result paths use repository or
home-relative notation or placeholders instead of machine-local absolute paths.
The commands below document reproduction for a future experiment, not additional
work required to finish this results-only PR.

## Preparation

Use a clean checkout at e48825a or a descendant with identical `src/` and
`kolt.toml` content. The recorded experiment used the existing job worktree on
`565/small-binary`, but reproduction does not require that worktree or branch.
`prepare.sh` records the current HEAD as the source commit, so reproducing from
a later spike-only commit records that commit even though the application
sources are identical to e48825a.
Check `uptime`, `bosun ls`, and running compiler/build/test processes first.
Do not stop another session's processes.

From the repository root, run `bash spike/bench-small-binary/prepare.sh`.
It downloads the official v0.28.1 linux-x64 tarball, verifies its published SHA256,
and uses that binary instead of the incompatible kolt 0.23.0 on PATH.
It builds two debug drivers, temporarily applying the patch to the second,
then restores the source. Neither driver is a runtime measurement subject.
It also builds the native daemon from the same repository and exports the
unchanged committed source into `build/bench-small-binary/project`.
The export is a disposable benchmark fixture, not another Git worktree.

Both drivers compile that identical source export. Only the patched driver
adds `-Xbinary=smallBinary=true` when linking the release measurement subject.
The resulting `baseline.kexe` and `small.kexe` therefore contain identical
application source, including the original unpatched command builder.
An experiment that instead measured a binary containing the patched builder
would confound the runtime comparison with changed build behavior.

The preparation script requires a fresh fixture directory and a clean production
tree. Preserve earlier results before resetting its ignored scratch directory.
The initial run used the same operations interactively; see the results for
exact provenance and the point at which execution stopped.

## Measurement

Run each command separately, after verifying the preceding output is valid:

```sh
python3 -B spike/bench-small-binary/run.py link-subprocess --rounds 3 --output spike/bench-small-binary/link-subprocess.json
python3 -B spike/bench-small-binary/run.py link-daemon --rounds 3 --output spike/bench-small-binary/link-daemon.json
python3 -B spike/bench-small-binary/run.py cold-daemon --rounds 3 --output spike/bench-small-binary/cold-daemon.json
python3 -B spike/bench-small-binary/run.py cold-subprocess --rounds 3 --output spike/bench-small-binary/cold-subprocess.json
python3 -B spike/bench-small-binary/run.py noop --reuse-noop-build --rounds 20 --output spike/bench-small-binary/noop.json
python3 -B spike/bench-small-binary/probe-options.py --versions 2.5.0 2.3.0 2.1.0
```

The harness records `uptime` and active `bosun ls` rows before and after each
series. Stored job rows retain only job number, project and state; foreign
projects are replaced with `<other project>` and all session identifiers are
omitted. It refuses to start when a foreign build/test is found, bosun fails,
a fixture daemon already exists, or the one-minute load exceeds 2.0.
The load threshold is deliberately conservative for this 16-logical-CPU host;
a high value left by preparation needs time to settle.
The resumed measurement request permits recording under persistent load after
waiting up to 15 minutes. Use `--record-under-load` only for that authorized
case: it retains contaminated samples rather than stopping the series, records
preflight load explicitly, and leaves `valid: false` if load or foreign work
affects the series. It never authorizes stopping foreign processes.
During samples it checks Linux processes every 250 ms, plus checks outside
each timed interval. Recognized foreign compilers, build tools and test
runners invalidate the entire series even when `--record-under-load` retains
its samples for an explicitly qualified report. Very short foreign tasks can escape
sampling; inspect the host independently as well. WSL cannot reveal all
Windows-side CPU activity. Stop and discard suspect series.

Rounds alternate baseline/small, small/baseline, baseline/small to balance
position as well as time drift. Each non-no-op run removes only the fixture's
`build/` and stops only daemon PIDs observed by this invocation with the exact
fixture socket and private daemon jar. Global toolchains, Maven cache, compiler
downloads, and OS page cache remain warm. No shared cache is removed.
No source `touch` is used, avoiding the WSL2 same-second mtime problem.

Release samples run a full cold build but time the link separately using
`perf_counter` from the flushed `linking kolt (native)...` line to process exit.
This includes the link request, compiler/JVM startup on the subprocess path,
and the small final artifact/state bookkeeping cost; it is not LLVM-only CPU
time. The daemon starts fresh per sample and has compiled the library before
linking. Its JIT state is therefore consistent with a cold full build, not a
long-lived daemon serving many releases. Fallback or failure invalidates a run.
The subprocess launcher uses a 3 GiB heap limit; the native daemon uses 4 GiB.

Runtime samples execute each saved release binary as the build tool on the
unchanged self-build fixture. Plain `kolt build` means Debug per ADR 0030.
Cold means no local build artifacts, cinterop outputs, IC cache or live fixture
daemon; dependency/toolchain and OS caches remain warm. No-op means preserved
Debug output after five untimed priming invocations. `--reuse-noop-build`
requires all five to be actual cache hits using the preceding cold series output,
so the timed series does not immediately follow a load-generating cold compile.
Without that flag the first priming call performs a cold build. The owned compiler daemon
is then stopped before alternating samples, so its background GC cannot compete
with millisecond client timings. The no-op fast path never contacts a daemon.
These samples must explicitly report `is up to date`. The sample timer excludes
process scans and log writes. The 250 ms monitor normally sleeps throughout
a no-op sample; tiny timings still need enough samples and cautious interpretation.

JSON is saved after each sample so interrupted work is reviewable. Only a series
with `valid: true`, successful daemon cleanup, and no suspect host load is usable.
Report median, minimum, maximum and raw values; do not classify a median difference
inside the observed run-to-run spread as a performance gain or regression.
Review binary sizes and hashes across all release samples before selecting the
runtime subjects. Compiler option probes compile and execute a tiny program,
with a no-flag control at both Kotlin 2.5.0 and the ADR 0022 floor, 2.3.0.
The optional 2.1.0 probe adds evidence below the soft floor.
These are compatibility checks, not timing measurements.

## Checks

```sh
python3 -B spike/bench-small-binary/check.py
bash -n spike/bench-small-binary/prepare.sh
KOLT="$PWD/build/bench-small-binary/driver-baseline.kexe" scripts/fmt.sh
```

The safety checks cover foreign daemon isolation, owned compiler descendants,
foreign build/test detection, temporary-path redaction, and refusal to signal
a matching daemon that this invocation did not observe starting.
Use the same `KOLT` override when committing so the existing pre-commit formatter
hook uses the built branch binary. Do not bypass the hook.
