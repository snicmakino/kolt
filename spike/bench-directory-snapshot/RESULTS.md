# Directory snapshot warm no-change cost (#644)

Measured on 2026-12-06 after root and JVM daemon builds and complete test suites passed. Linux 6.6.87.2-microsoft-standard-WSL2 x86_64, 16 logical CPUs, 29.2 GiB RAM; fixture and IC state on the Linux ext filesystem in temporary storage. Temurin JDK 25.0.3+9, Kotlin/BTA 2.5.0, daemon heap limited to 1 GiB. No global settings changed, no other kolt job was scheduled, and this task ran no build, test, formatting, or review during measurement. Existing daemons belonging to other sessions were left alone.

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
| before-1 | 41.904, 66.408, 33.381, 43.251, 36.919 | 41.904 |
| after-1 | 47.504, 71.167, 47.219, 78.405, 44.976 | 47.504 |
| after-2 | 46.656, 69.493, 40.8, 71.632, 43.854 | 46.656 |
| before-2 | 54.019, 63.789, 40.886, 46.856, 43.619 | 46.856 |

Pooled medians (10 samples each): before **43.435 ms**, after **47.3615 ms**, an increase of **3.9265 ms (9.0%)**. The series vary, so this is not an isolated measurement of hashing cost. Per-entry snapshot timing was 0 ms for every before sample, and 1 or 2 ms for each after sample. The wall values include the entire request and shrunk store as well as that timer. Larger class directories were not measured.

All four series recorded 22 successful daemon compiles (including warm-up), no self-heal, and identical build-directory relative file lists, sizes, timestamps, and SHA-256 hashes before and after the measured samples: 53 files in every series. No output rebuild or deletion accounts for the timing difference. Raw numeric evidence is in [samples.jsonl](samples.jsonl); daemon output and machine-specific paths are not persisted by the harness.

Before daemon JAR SHA-256: `e203a15a859e8ff54f8c95ce1af004f9c7901083d88e9a1dd5dee9b6013646ae`.

After daemon JAR SHA-256: `71329ae2a7d97cb54d9597bcb0189d52c4febd532b1d074a40eab4d0df2dfffa`.

An earlier 2026-12-05 attempt stopped before its fourth series produced samples because the socket existed before it accepted connections. Its three completed series remain in [interrupted-samples.jsonl](interrupted-samples.jsonl), excluded from the complete balanced run above. The harness now waits for a successful startup connection, then executes the unchanged warm-up and measurement protocol; measured requests are never retried.

## Review limitations

Production test requests place the main classes directory first, whereas this fixture places it last. After the required scope-baseline fix, warm requests read directory contents twice (per-entry lookup and shrunk store); shared shrunk lookup seeds only empty scope state. Cold state can add an exact read and up to eight prefix reads. Classpath order does not change the number of reads on the measured warm path. Reusing digests within a request remains outside this key-correctness change.

These final samples were collected after all review fixes and the complete 169-test daemon suite passed. The after JAR includes directory-link traversal, conversion of traversal I/O failures to cache errors, preservation of warm per-scope baselines on A-to-B-to-A ABI changes, exclusion of files that BTA does not snapshot, pruning of root META-INF subtrees before traversal, and forced full compilation when dependency snapshots are unavailable. Content-keyed directory snapshots accumulate in both caches because the current-version reaper excludes their directories. On 2026-12-06, the maintainer decided that JVM daemon users on the v1.0.0-rc1 integration branch keep directory caching when compiling against mutable class directories; #673 follows #644 in the same milestone to bound both caches. Retention is not part of this PR. These measurements were rerun after the traversal and full-compilation guard changes because they can affect the measured compile path.
