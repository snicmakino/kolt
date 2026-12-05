# Directory snapshot warm no-change cost (#644)

Measured on 2026-12-05 after root and JVM daemon builds and complete test suites passed. Linux 6.6.87.2-microsoft-standard-WSL2 x86_64, 16 logical CPUs, 29.2 GiB RAM; fixture and IC state on the Linux ext filesystem in temporary storage. Temurin JDK 25.0.3+9, Kotlin/BTA 2.5.0, daemon heap limited to 1 GiB. No global settings changed, no other kolt job was scheduled, and this task ran no build, test, formatting, or review during measurement. Existing daemons belonging to other sessions were left alone. Load averages before measurement: 3.20, 2.84, 1.99.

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
| before-1 | 51.473, 68.529, 47.308, 46.345, 40.044 | 47.308 |
| after-1 | 49.697, 75.943, 44.725, 50.134, 46.038 | 49.697 |
| after-2 | 51.276, 72.247, 42.468, 67.65, 55.266 | 55.266 |
| before-2 | 44.137, 65.154, 35.735, 44.082, 45.484 | 44.137 |

Pooled medians (10 samples each): before **45.915 ms**, after **50.705 ms**, an increase of **4.790 ms (10.4%)**. The spreads overlap; this small fixture establishes the observed cost, not a precise prediction for larger class directories. Per-entry snapshot timing was 0 ms before and 1 ms after for every measured pair (integer-millisecond metrics); the full wall values also include repeated directory hashing by shrunk lookup/store.

All four series recorded 22 successful daemon compiles (including warm-up), no self-heal, and identical build-directory relative file lists, sizes, timestamps, and SHA-256 hashes before and after the measured samples: 53 files in every series. No output rebuild or deletion accounts for the timing difference. Raw numeric evidence is in [samples.jsonl](samples.jsonl); daemon output and machine-specific paths are not persisted by the harness.

Before daemon JAR SHA-256: `e203a15a859e8ff54f8c95ce1af004f9c7901083d88e9a1dd5dee9b6013646ae`.

After daemon JAR SHA-256: `57cb001618861170b371216528f1d525c3d0b46f0ea5e4881218ad6a9ac66d8e`.

## Review limitations

Production test requests place the main classes directory first, whereas this fixture places it last. The measured unchanged exact-hit path still reads the directory three times: per-entry lookup, shrunk exact lookup, and shrunk store. After a main edit, production prefix searches can add up to eight more directory reads (up to eleven including those three); this changed-input case was not measured. Reusing digests within a request is deferred while snapshot retention policy awaits maintainer judgment.

The after JAR measured here is from `abdbde2a`. The subsequent review fix only converts directory-walk I/O failures to cache errors; it does not change the successful measured path. Content-keyed directory snapshots accumulate in both caches because the current-version reaper excludes their directories. Whether to bound retention here, handle it in a follow-up, or stop caching directory snapshots remains undecided.
