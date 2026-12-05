# Directory snapshot warm no-change cost (#644)

Measured on 2026-12-05 after root and JVM daemon builds and complete test suites passed. Linux 6.6.87.2-microsoft-standard-WSL2 x86_64, 16 logical CPUs, 29.2 GiB RAM; fixture and IC state on the Linux ext filesystem in temporary storage. Temurin JDK 25.0.3+9, Kotlin/BTA 2.5.0, daemon heap limited to 1 GiB. No global settings changed, no other kolt job was scheduled, and this task ran no build, test, formatting, or review during measurement. Existing daemons belonging to other sessions were left alone. Load averages before measurement: 1.65, 1.56, 1.52.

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
| before-1 | 43.034, 54.76, 32.152, 39.146, 35.999 | 39.146 |
| after-1 | 42.109, 66.103, 35.002, 41.696, 38.402 | 41.696 |
| after-2 | 40.822, 65.225, 36.34, 42.545, 39.977 | 40.822 |
| before-2 | 36.676, 58.708, 33.516, 40.536, 35.228 | 36.676 |

Pooled medians (10 samples each): before **37.911 ms**, after **41.259 ms**, an increase of **3.348 ms (8.8%)**. The spreads overlap; this small fixture establishes the observed cost, not a precise prediction for larger class directories. Per-entry snapshot timing was 0 ms before and 1 ms after for every measured pair (integer-millisecond metrics); the full wall values also include repeated directory hashing by shrunk lookup/store.

All four series recorded 22 successful daemon compiles (including warm-up), no self-heal, and identical build-directory relative file lists, sizes, timestamps, and SHA-256 hashes before and after the measured samples: 53 files in every series. No output rebuild or deletion accounts for the timing difference. Raw numeric evidence is in [samples.jsonl](samples.jsonl); daemon output and machine-specific paths are not persisted by the harness.

Before daemon JAR SHA-256: `e203a15a859e8ff54f8c95ce1af004f9c7901083d88e9a1dd5dee9b6013646ae`.

After daemon JAR SHA-256: `4b50f2fc62f7b9b14fcabfcabc3b765602c99066fd5bee8f3230f6683725a388`.

## Review limitations

Production test requests place the main classes directory first, whereas this fixture places it last. The measured unchanged exact-hit path still reads the directory three times: per-entry lookup, shrunk exact lookup, and shrunk store. After a main edit, production prefix searches can add up to eight more directory reads (up to eleven including those three); this changed-input case was not measured. Reusing digests within a request is deferred while snapshot retention policy awaits maintainer judgment.

These final samples were collected after all review fixes and the complete 167-test daemon suite passed. The after JAR includes directory-link traversal and conversion of traversal I/O failures to cache errors. Content-keyed directory snapshots accumulate in both caches because the current-version reaper excludes their directories. Whether to bound retention here, handle it in a follow-up, or stop caching directory snapshots remains undecided.
