# Native IC spike — 2026-12-03

kolt: `<outside repo>/kolt.kexe` (2026-12-03 20:18:16, kolt 0.28.0, commit 136abb2)
kolt flags: `build `, native daemon jar: `<outside repo>/kolt-native-compiler-daemon.jar`
kotlin: `2.5.0`
host: `Linux 6.6.87.2-microsoft-standard-WSL2 x86_64`
load before series: ` 22:04:08 up 17 days, 23:33,  2 users,  load average: 0.66, 1.66, 2.06`
runs per cell: 5

| size | mode | median (ms) | min (ms) | max (ms) | raw (ms) |
|------|------|-------------|----------|----------|----------|
| 1 | cold | 1031 | 907 | 9262 | 9262,1619,1031,916,907 |
| 1 | noop | 15 | 12 | 21 | 15,14,12,21,15 |
| 1 | touch | 443 | 423 | 521 | 487,521,443,423,443 |
| 1 | abi-neutral | 395 | 377 | 893 | 893,417,395,377,395 |
| 10 | cold | 2985 | 1805 | 8437 | 8437,2985,2186,1805,4942 |
| 10 | noop | 14 | 13 | 15 | 15,14,13,14,14 |
| 10 | touch | 646 | 582 | 809 | 809,730,646,582,583 |
| 10 | abi-neutral | 559 | 509 | 1222 | 1222,580,509,548,559 |
| 25 | cold | 4212 | 2631 | 10911 | 10911,4212,6235,2636,2631 |
| 25 | noop | 14 | 14 | 16 | 15,16,14,14,14 |
| 25 | touch | 803 | 700 | 822 | 822,803,815,714,700 |
| 25 | abi-neutral | 685 | 624 | 2187 | 2187,685,693,624,659 |
| 50 | cold | 4591 | 3988 | 17559 | 17559,6430,4591,4229,3988 |
| 50 | noop | 14 | 13 | 14 | 14,13,14,13,14 |
| 50 | touch | 868 | 843 | 1062 | 1062,924,859,868,843 |
| 50 | abi-neutral | 755 | 727 | 3455 | 3455,727,752,755,801 |


Notes: builds take the native daemon path (warm across cells of a size; `cold` removes build/ only, so after the first run it is a warm-daemon full rebuild). The 2026-04-19 results predate the native daemon's use in this harness and are not comparable. `abi-neutral` now bumps mtime after the comment append; before the fix it timed kolt's up-to-date path (13 ms).

- The 2.3.20 and 2.5.0 series ran back to back, not interleaved, so a difference between them cannot be told apart from drift on the host. These results support "no evidence of a speedup on 2.5.0", not "2.5.0 is slower".

- Provenance recovered after the run: harness at 3d03adf plus the `abi-neutral` mtime fix later committed as 227d98d; the native daemon ran on the kolt-managed JDK 25.0.3 (`~/.kolt/toolchains/jdk/25`, installed 2026-04-22). Later harness headers record both.
