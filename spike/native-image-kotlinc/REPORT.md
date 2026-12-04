# Stage 1 report: native-image kotlinc (#566)

Measured on 2026-12-04 from integration base `d63f07f`, using the official
Kotlin 2.5.0 release on Linux x86_64. The adoption rule is evaluated below;
production code and ADRs are unchanged.

## Release inventory

The [GitHub release API](https://api.github.com/repos/JetBrains/kotlin/releases)
was queried across all pages. [assets.json](assets.json) preserves every matched
asset name, release URL, publication date, and API digest, including prereleases
published after the 2.3.0 floor. This distinguishes the JVM compiler's native
image from Kotlin/Native (`kotlin-native-prebuilt-*` is a different compiler).

| Stable release | Native-image archive names | Targets | Hash availability |
|---|---|---|---|
| [2.3.0](https://github.com/JetBrains/kotlin/releases/tag/v2.3.0) | None | None | Not applicable |
| [2.3.10](https://github.com/JetBrains/kotlin/releases/tag/v2.3.10) | None | None | Not applicable |
| [2.3.20](https://github.com/JetBrains/kotlin/releases/tag/v2.3.20) | None | None | Not applicable |
| [2.3.21](https://github.com/JetBrains/kotlin/releases/tag/v2.3.21) | None | None | Not applicable |
| [2.4.0](https://github.com/JetBrains/kotlin/releases/tag/v2.4.0) | None | None | Not applicable |
| [2.4.10](https://github.com/JetBrains/kotlin/releases/tag/v2.4.10) | None | None | Not applicable |
| [2.4.20](https://github.com/JetBrains/kotlin/releases/tag/v2.4.20) | `kotlin-native-image-linux-x86_64-2.4.20.tar.gz`<br>`kotlin-native-image-macos-aarch64-2.4.20.tar.gz`<br>`kotlin-native-image-windows-x86_64-2.4.20.zip` | Linux x86_64, macOS aarch64, Windows x86_64 | Every archive has a `.sha256` sidecar and SHA-256 API digest |
| [2.4.21](https://github.com/JetBrains/kotlin/releases/tag/v2.4.21) | `kotlin-native-image-linux-x86_64-2.4.21.tar.gz`<br>`kotlin-native-image-macos-aarch64-2.4.21.tar.gz`<br>`kotlin-native-image-windows-x86_64-2.4.21.zip` | Linux x86_64, macOS aarch64, Windows x86_64 | Every archive has a `.sha256` sidecar and SHA-256 API digest |
| [2.5.0](https://github.com/JetBrains/kotlin/releases/tag/v2.5.0) | `kotlin-compiler-graalvm-native-image-linux-x86_64-2.5.0.tar.gz`<br>`kotlin-compiler-graalvm-native-image-macos-aarch64-2.5.0.tar.gz`<br>`kotlin-compiler-graalvm-native-image-windows-x86_64-2.5.0.zip` | Linux x86_64, macOS aarch64, Windows x86_64 | Every archive has a `.sha256` sidecar and SHA-256 API digest |

The first stable release with an image is **2.4.20**, not 2.5.0.
The first prerelease in this inventory with one is **2.4.20-Beta2**.
The `kotlin-native-image-<platform>-<version>` family continues through
2.4.20-RC, RC2, RC3, 2.4.20, 2.4.21-RC, and 2.4.21.
The `kotlin-compiler-graalvm-native-image-<platform>-<version>` family appears
in 2.5.0-Beta2, RC, RC2, and 2.5.0.
Each of those releases has the same three target archives, their `.sha256`
sidecars, and per-target `.spdx.json` metadata, all with API SHA-256 digests.
Linux and macOS archives use `.tar.gz`; Windows uses `.zip`.
Every other prerelease in the snapshot has no image, including 2.5.0-Beta1;
availability cannot be inferred from publication date alone.
No linuxArm64 image appears in this range.

## Functional probes

The Linux 2.5.0 native image compiled the small and medium fixtures without
plugins and compiled serialization through the same non-embeddable Maven
`-Xplugin` jar kolt selects today. Every successful probe and timed compile
was executed outside the timed interval. Both variants printed the same
small and medium outputs and the serialization JSON
`{"value":"native image","count":7}`. The serialization fixture also checked
that decoding with the generated serializer restores the original value.
Removing `-Xplugin` makes both variants exit 1 with unresolved `serializer`
references. Thus the positive result requires the plugin to take effect.
This establishes serialization support, not arbitrary custom plugin support.

The error fixture exits 1 on both variants, with byte-identical stdout and
stderr before any redaction:

```text
error/Error.kt:1:21: error: return type mismatch: expected 'Int', actual 'String'.
fun broken(): Int = "wrong type"
                    ^^^^^^^^^^^^
```

The warning fixture exits 0 on both variants, again with byte-identical output:

```text
warning/Warning.kt:4:11: warning: 'fun oldApi(): Int' is deprecated. Use replacement.
  println(oldApi())
          ^^^^^^
```

These probes require no diagnostic normalization in kolt. They do not prove
parity for every diagnostic, colored output, or plugin diagnostic.

## Measurement conditions

The host was Linux x86_64 under WSL2 with 16 logical CPUs. Both launchers used
Temurin JDK 25.0.3+9 through the same `JAVA_HOME`. The native image reports its
embedded GraalVM runtime as 25.0.5.1; that is part of the official artifact,
not a separately chosen JDK. The JVM compiler reports JRE 25.0.3+9-LTS.
Environment option overrides were removed; `NO_COLOR=1` and `LC_ALL=C.UTF-8`
were set identically. The JVM launcher kept its shipped heap defaults.

Small is the existing scaling fixture with 1 generated source plus its utility
file; medium is 25 generated sources plus the utility file. Serialization is
one source with serialization core and JSON 1.7.3. Exact redacted argv and all
artifact SHA-256 values are in [results.json](results.json).
Both variants receive the same compiler argument suffix and a fresh output
directory. Compilation alone is timed, excluding dependency downloads,
packaging, and runtime validation. Each measurement starts a new process;
OS page caches are retained. Functional probes precede the timed series.

Each series has 10 rounds. Odd rounds run JVM then image; even rounds reverse
the order. Medians average the middle two observations. No outliers were
removed. Other builds seen: **yes**; every series is marked as a shared-host
measurement. No other processes or daemons were stopped. Initial load was
modest compared with CPU count, so no settling wait was needed.

| Series | Load average before (1, 5, 15 min) | Other builds seen |
|---|---|---|
| small | 2.50, 2.83, 2.61 | yes |
| medium | 3.56, 3.08, 2.72 | yes |
| serialization | 3.48, 3.25, 2.83 | yes |

All values below are seconds; all 60 timed compiles and runtime checks passed.

| Fixture | Variant | Median | Min | Max | Raw values in round order |
|---|---|---|---|---|---|
| small | jvm | 6.235623 | 5.998104 | 8.222587 | 6.226740, 7.447237, 7.189184, 6.244506, 6.155133, 6.314458, 8.222587, 5.998104, 6.002606, 6.114146 |
| small | image | 0.415477 | 0.381307 | 0.436128 | 0.424940, 0.419043, 0.419591, 0.426972, 0.392188, 0.436128, 0.411912, 0.407590, 0.381307, 0.391435 |
| medium | jvm | 10.674464 | 9.492248 | 12.232573 | 11.666628, 11.852973, 10.831314, 12.232573, 10.106921, 10.959345, 10.517614, 9.961273, 9.492248, 9.878185 |
| medium | image | 0.970460 | 0.869670 | 1.267600 | 1.114144, 1.267600, 0.958116, 1.047686, 0.907939, 0.982805, 0.897499, 0.869670, 0.914196, 1.020007 |
| serialization | jvm | 5.499167 | 4.919037 | 6.842416 | 4.919037, 5.749890, 5.659829, 5.276085, 4.972874, 5.338505, 6.842416, 6.140336, 5.199580, 5.720813 |
| serialization | image | 0.373035 | 0.346239 | 0.439208 | 0.349548, 0.360467, 0.376315, 0.439208, 0.381130, 0.346239, 0.388828, 0.395153, 0.366216, 0.369755 |

## Adopt-or-close result

**Qualifies for an adoption decision; do not close and do not open a PR yet.**
None of the agreed rejection conditions holds in this Linux 2.5.0 probe:
serialization works through `-Xplugin`, the error and warning text match
exactly, and every fixture has `image.max < jvm.min`. The smallest observed
JVM versus largest image times are 5.998104 versus 0.436128 seconds for small,
9.492248 versus 1.267600 for medium, and 4.919037 versus 0.439208 for
serialization. These differences are outside the observed spread, not merely
lower medians within overlapping ranges. Median speed ratios are approximately
15.0, 11.0, and 14.7 respectively.

The result justifies asking for the adoption design decision, not shipping a
backend change. Stage 2 still requires the prerequisite diagnostics work to
merge and an adoption decision comment. The same argv suffix and sources were used in each comparison;
there is no packaging or dependency-resolution difference to explain away.
Shared-host scheduling affects the exact ratios, but the measured intervals
remain widely separated. No quiet-host or cross-platform performance guarantee
is inferred. The branch contains only the spike harness and evidence.

## Open points for an adoption decision

### 1. Provisioning

The alternatives are a separate toolchain kind alongside `kotlinc`, or an
extra artifact inside the existing kotlinc directory. Recommend a separate
kind: the image has an independent release matrix, archive layout, and
integrity checks, and a partial download must not make the existing JVM
installation look complete. Reuse the fresh staging directory and atomic
promotion pattern from the konanc installer. Keep the JVM installation usable
for hosts and versions without an eligible image. Test checksum failure and
partial extraction explicitly. Unsupported host/version selection should
return the JVM launcher; a failed download must never select a partial image.

Initially enable only the measured Linux x86_64 / 2.5.0 combination. The asset
inventory enables future expansion but does not establish functional support
for 2.4.20, 2.4.21, macOS, Windows, or arbitrary plugins. Broadening that matrix
needs separate probes or explicit acceptance of that limitation. Preserve the
release wrapper's JDK and Kotlin-home setup; pointing at the bare ELF image
without those settings is not the invocation measured here.

### 2. Call sites

The alternatives are changing only the daemon fallback, or selecting the same
launcher for fallback, `--no-daemon`, test compiles, and `kolt check`.
Recommend a shared selector for all four, with the daemon implementation
unchanged. They already receive the same managed kotlinc path, and divergent
selection would make build/test/check behavior harder to explain. Before that
change ships, exercise friend paths, module names, check semantics, and the
diagnostic cases added by the prerequisite work. The current main-compilation
probe alone does not establish those call-site contracts.

### 3. Injectable installation I/O

The alternatives are refactoring the existing kotlinc installer in the adoption
PR, or leaving it unchanged and giving only the new image installer an
injectable I/O boundary. Recommend the latter, following `KonancInstallDeps`:
it permits deterministic archive, digest, partial-download, and fallback tests
without expanding this change into an unrelated JVM installer refactor.
If the selected design places both artifacts under one installation directory,
that recommendation changes: the combined transaction needs an injectable
boundary in the same PR to test completeness and recovery.

## Limits and environment

Only Linux x86_64 and Kotlin 2.5.0 were executed. Other release checks were
metadata-only; non-Linux archives were not downloaded or hash-verified locally.
Only serialization was tested as a plugin, using a matching 2.5.0 jar.
Colored diagnostics, arbitrary third-party plugins, all diagnostics, and the
other three compilation call-site shapes remain unverified. No daemon-path
or end-to-end kolt speedup is claimed. The retained OS page cache means these
are process-cold times, not disk-cold or machine-reboot times.

Every series is shared-host data, with other builds seen recorded as yes;
exact timings and ratios should not be treated as portable estimates. None of
the observations was discarded. The stock JVM default heap and the native
image's own runtime defaults were kept, so this compares the shipped launchers
rather than a tuned JVM against a tuned image.

The PATH kolt was too old for the current configuration, so repository
validation uses the official v0.28.1 Linux x64 release, verified against its
SHA-256 sidecar (`f9db857c8b7ffe93972a815f30a59f7ed4f504000f2835353354ffa3c82d58c7`).
The Maven plugin SHA-256 sidecar returned HTTP 404; matching its bytes against
the verified compiler ZIP supplied the integrity check instead. This did not
prevent plugin testing. No elevated permission or process termination was
needed, and no additional worktree was created.

## Validation

`prepare.sh` completed successfully again after measurement, including archive
and dependency verification. `summarize.py` reported PASS for all 60 samples,
execution order, recomputed medians and ranges, runtime equivalence, diagnostic
controls, and the negative plugin controls. Running it against the in-progress
snapshot had correctly rejected the incomplete medium and serialization series.
Python syntax checks and `bash -n prepare.sh` passed. `scripts/fmt.sh` ran
`kolt fmt` with the verified v0.28.1 bootstrap across all three repository
projects and left production files unchanged. `kolt build --no-daemon` exited
0 and reported `built executable build/debug/linuxX64/kolt.kexe in 1m 11.2s`.
Existing compiler warnings were emitted; no production source was changed.
`kolt test --no-daemon -- --ktest_logger=SIMPLE` exited 0 and reported
`tests passed in 2m 41.7s`. Environment-gated integration tests kept their
normal defaults; the output explicitly skipped the opt-in per-target seam
integration test. This is not a claim that every opt-in end-to-end suite ran.
The new spike's 12 files passed a scan for machine-local absolute paths,
session identifiers, and job names before commit and push. Historical spike
files contain old path references and were left unchanged.
