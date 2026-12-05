# Directory snapshot warm no-change cost (#644)

Measured on 2026-12-05 after root and JVM daemon builds and complete test suites passed. Linux 6.6.87.2-microsoft-standard-WSL2 x86_64, 16 logical CPUs, 29.2 GiB RAM; fixture and IC state on the Linux ext filesystem in temporary storage. Temurin JDK 25.0.3+9, Kotlin/BTA 2.5.0, daemon heap limited to 1 GiB. No global settings changed, no other kolt job was scheduled, and this task ran no build, test, formatting, or review during measurement. Existing daemons belonging to other sessions were left alone. Load averages before measurement: 1.67, 1.23, 1.26.

The binaries are the daemon thin JAR built at base `81f46800` and the daemon thin JAR with this change, both built by the official checksum-verified v0.28.1 bootstrap. The same bootstrap runtime dependencies and JDK were used for both. Each series starts its own daemon with an isolated socket and IC root and stops only that daemon.

The generated project has 50 main classes and one unchanged test-side caller referencing all 50. Its test classpath is stdlib, annotations, and the main classes directory. Each sample times the complete main-then-test compile pair, including socket round trips, both cache layers, and BTA. Requests go directly through the daemon wire protocol; the native client's up-to-date shortcut is intentionally bypassed. These are warm daemon build costs, not ordinary up-to-date CLI latency. Sources use fixed synthetic timestamps. Each series has one cold pair, five warm-up pairs, and five measured pairs. The order is before/after, then after/before.

```sh
python3 spike/bench-directory-snapshot/run.py \
  --java "$JAVA" --runtime "$BOOTSTRAP/libexec" \
  --before build/issue-644/before/daemon.jar \
  --after kolt-jvm-compiler-daemon/build/debug/kolt-jvm-compiler-daemon.jar \
  --runs 5
```

`JAVA` selects the JDK 25 executable; `BOOTSTRAP` selects the extracted official v0.28.1 release tree. The before JAR was copied immediately after building the base production code, before editing it, in the existing worktree.

| Series | Individual main+test wall times (ms) | Median (ms) |
|---|---|---|
| before-1 | 36.872, 59.519, 32.803, 40.097, 35.031 | 36.872 |
| after-1 | 37.785, 59.291, 44.028, 37.754, 38.912 | 38.912 |
| after-2 | 57.164, 90.684, 44.224, 100.183, 77.809 | 77.809 |
| before-2 | 38.767, 55.364, 37.12, 44.756, 35.171 | 38.767 |

Pooled medians (10 samples each): before **37.9435 ms**, after **50.694 ms**, an increase of **12.7505 ms (33.6%)**. The after-2 series is substantially slower than after-1, including BTA operation timing; this spread prevents treating the pooled delta as a precise isolated hashing cost. All samples are retained. Per-entry snapshot timing was 0 ms for every before sample and 1 ms for eight after samples, with the remaining two at 2 and 11 ms. The wall values include the entire request and shrunk store as well as that per-entry timer. Larger class directories were not measured.

All four series recorded 22 successful daemon compiles (including warm-up), no self-heal, and identical build-directory relative file lists, sizes, timestamps, and SHA-256 hashes before and after the measured samples: 53 files in every series. No output rebuild or deletion accounts for the timing difference. Raw numeric evidence is in [samples.jsonl](samples.jsonl); daemon output and machine-specific paths are not persisted by the harness.

Before daemon JAR SHA-256: `e203a15a859e8ff54f8c95ce1af004f9c7901083d88e9a1dd5dee9b6013646ae`.

After daemon JAR SHA-256: `775401504d7432c4c5681c616802004ef6a7d9e8026c3d2da62de264b0fb42e1`.

## Review limitations

Production test requests place the main classes directory first, whereas this fixture places it last. After the required scope-baseline fix, warm requests read directory contents twice (per-entry lookup and shrunk store); shared shrunk lookup seeds only empty scope state. Cold state can add an exact read and up to eight prefix reads. Classpath order does not change the number of reads on the measured warm path. Reusing digests within a request is deferred while snapshot retention policy awaits maintainer judgment.

These final samples were collected after all review fixes and the complete 167-test daemon suite passed. The after JAR includes directory-link traversal, conversion of traversal I/O failures to cache errors, and preservation of warm per-scope baselines on A-to-B-to-A ABI changes. Content-keyed directory snapshots accumulate in both caches because the current-version reaper excludes their directories. Whether to bound retention here, handle it in a follow-up, or stop caching directory snapshots remains undecided.
