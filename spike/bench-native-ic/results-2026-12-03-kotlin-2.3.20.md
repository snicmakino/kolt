# Native IC spike — 2026-12-03

kolt: `<outside repo>/kolt.kexe` (2026-12-03 20:18:16, kolt 0.28.0, commit 136abb2)
kolt flags: `build `, native daemon jar: `<outside repo>/kolt-native-compiler-daemon.jar`
kotlin: `2.3.20`
host: `Linux 6.6.87.2-microsoft-standard-WSL2 x86_64`
load before series: ` 21:59:50 up 17 days, 23:29,  2 users,  load average: 0.48, 1.84, 2.18`
runs per cell: 5

| size | mode | median (ms) | min (ms) | max (ms) | raw (ms) |
|------|------|-------------|----------|----------|----------|
| 1 | cold | 1288 | 821 | 5951 | 5951,1515,1288,1229,821 |
| 1 | noop | 13 | 12 | 14 | 13,12,13,13,14 |
| 1 | touch | 432 | 400 | 452 | 452,432,433,400,405 |
| 1 | abi-neutral | 393 | 367 | 568 | 568,393,404,367,370 |
| 10 | cold | 2117 | 1790 | 8968 | 8968,6561,2117,1953,1790 |
| 10 | noop | 14 | 13 | 15 | 15,14,14,13,14 |
| 10 | touch | 753 | 573 | 783 | 712,755,753,783,573 |
| 10 | abi-neutral | 536 | 488 | 1605 | 1605,575,488,536,499 |
| 25 | cold | 3180 | 2810 | 14959 | 14959,4506,3180,2818,2810 |
| 25 | noop | 14 | 14 | 16 | 16,16,14,14,14 |
| 25 | touch | 743 | 666 | 887 | 887,756,743,711,666 |
| 25 | abi-neutral | 622 | 590 | 2136 | 2136,646,590,597,622 |
| 50 | cold | 6245 | 4145 | 17605 | 17605,6245,4627,4145,7473 |
| 50 | noop | 15 | 14 | 16 | 14,14,15,15,16 |
| 50 | touch | 931 | 861 | 1035 | 1035,931,892,953,861 |
| 50 | abi-neutral | 731 | 658 | 3530 | 3530,734,658,731,715 |


Notes: builds take the native daemon path (warm across cells of a size; `cold` removes build/ only, so after the first run it is a warm-daemon full rebuild). The 2026-04-19 results predate the native daemon's use in this harness and are not comparable. `abi-neutral` now bumps mtime after the comment append; before the fix it timed kolt's up-to-date path (13 ms).

- Provenance recovered after the run: harness at 3d03adf plus the `abi-neutral` mtime fix later committed as 227d98d; the native daemon ran on the kolt-managed JDK 25.0.3 (`~/.kolt/toolchains/jdk/25`, installed 2026-04-22). Later harness headers record both.
