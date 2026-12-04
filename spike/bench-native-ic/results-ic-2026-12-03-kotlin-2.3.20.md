# Native IC candidate measurement — 2026-12-03

konanc: `~/.kolt/toolchains/konanc/2.3.20/bin/konanc`
kotlin: `2.3.20`
konan data dir: `~/.kolt/toolchains/konanc/2.3.20/data`
host: `Linux 6.6.87.2-microsoft-standard-WSL2 x86_64`
load before series: ` 22:34:24 up 18 days, 0 min,  2 users,  load average: 0.53, 1.43, 1.64`
runs per cell: 5

## Results

| size | candidate | edit | median (ms) | min (ms) | max (ms) | raw (ms) |
|------|-----------|------|-------------|----------|----------|----------|
| 1 | ic | cold | 6750 | 6282 | 9713 | 7272,6623,6282,9713,6750 |
| 1 | ic | touch | 5750 | 5522 | 9201 | 5522,5750,9201,5635,6063 |
| 1 | ic | abi-neutral | 5597 | 5448 | 9748 | 9748,5617,5538,5597,5448 |
| 1 | lib-cache | cold | 17878 | 14441 | 20954 | 17878,14441,18818,14912,20954 |
| 1 | lib-cache | touch | 18029 | 15050 | 19205 | 18666,15050,18029,15187,19205 |
| 1 | lib-cache | abi-neutral | 17916 | 14592 | 18337 | 17916,14592,18034,15635,18337 |
| 1 | lib-cache-auto | cold | 5986 | 5865 | 9217 | 5865,6020,5942,9217,5986 |
| 1 | lib-cache-auto | touch | 6205 | 5926 | 9462 | 6078,5926,9462,6383,6205 |
| 1 | lib-cache-auto | abi-neutral | 5881 | 5858 | 9293 | 5879,9293,5881,5947,5858 |
| 1 | ic+lib-cache | cold | 6978 | 6141 | 9458 | 6141,9458,6456,7064,6978 |
| 1 | ic+lib-cache | touch | 5660 | 5505 | 8774 | 5660,5670,5655,5505,8774 |
| 1 | ic+lib-cache | abi-neutral | 5926 | 5546 | 9390 | 6069,5546,5926,5865,9390 |
| 10 | ic | cold | 7976 | 7888 | 11765 | 7966,7888,11765,7976,8200 |
| 10 | ic | touch | 6689 | 6266 | 9662 | 9662,6749,6689,6266,6277 |
| 10 | ic | abi-neutral | 6366 | 6255 | 9646 | 8073,6343,6255,9646,6366 |
| 10 | lib-cache | cold | 16952 | 15747 | 19164 | 16952,19110,15747,19164,16610 |
| 10 | lib-cache | touch | 19344 | 16101 | 20434 | 19344,16406,19771,16101,20434 |
| 10 | lib-cache | abi-neutral | 19279 | 15728 | 19590 | 19590,16766,19347,15728,19279 |
| 10 | lib-cache-auto | cold | 7480 | 7146 | 10735 | 7529,7362,10735,7146,7480 |
| 10 | lib-cache-auto | touch | 7592 | 7252 | 11081 | 10162,7252,7295,7592,11081 |
| 10 | lib-cache-auto | abi-neutral | 7584 | 7228 | 10545 | 7584,10545,7537,7615,7228 |
| 10 | ic+lib-cache | cold | 8360 | 7843 | 11336 | 11161,8316,8360,7843,11336 |
| 10 | ic+lib-cache | touch | 7175 | 6771 | 8386 | 6945,7416,8386,6771,7175 |
| 10 | ic+lib-cache | abi-neutral | 7013 | 6749 | 10382 | 10382,6749,6751,7013,7883 |
| 25 | ic | cold | 10730 | 10457 | 12140 | 10508,10457,12140,10960,10730 |
| 25 | ic | touch | 7865 | 7264 | 8645 | 7264,7362,8001,8645,7865 |
| 25 | ic | abi-neutral | 7799 | 7661 | 11537 | 11537,7683,7799,7661,8140 |
| 25 | lib-cache | cold | 20214 | 19271 | 20869 | 19271,20869,20214,19577,20526 |
| 25 | lib-cache | touch | 19707 | 19184 | 20628 | 19184,19904,20628,19350,19707 |
| 25 | lib-cache | abi-neutral | 20298 | 19572 | 21194 | 19572,20298,19590,20518,21194 |
| 25 | lib-cache-auto | cold | 9143 | 8811 | 9884 | 9143,9415,9884,8960,8811 |
| 25 | lib-cache-auto | touch | 9533 | 9269 | 10065 | 9269,10065,10059,9337,9533 |
| 25 | lib-cache-auto | abi-neutral | 9414 | 8846 | 10358 | 10005,9369,9414,10358,8846 |
| 25 | ic+lib-cache | cold | 10654 | 10404 | 11864 | 10416,11864,10654,10404,11481 |
| 25 | ic+lib-cache | touch | 7646 | 7487 | 8120 | 7534,8120,7646,7487,7714 |
| 25 | ic+lib-cache | abi-neutral | 8807 | 8015 | 10738 | 10738,8807,9393,8015,8251 |
| 50 | ic | cold | 15216 | 14607 | 15960 | 14865,15960,15216,15235,14607 |
| 50 | ic | touch | 8848 | 8522 | 9842 | 8747,9725,8522,8848,9842 |
| 50 | ic | abi-neutral | 8831 | 8436 | 14067 | 14067,8549,8831,8436,9277 |
| 50 | lib-cache | cold | 23071 | 21893 | 24005 | 23609,22519,23071,24005,21893 |
| 50 | lib-cache | touch | 23675 | 22269 | 24004 | 23865,24004,22269,22897,23675 |
| 50 | lib-cache | abi-neutral | 24430 | 22421 | 26921 | 22421,26921,24365,24430,26086 |
| 50 | lib-cache-auto | cold | 11323 | 10752 | 11789 | 11754,11789,11101,10752,11323 |
| 50 | lib-cache-auto | touch | 11133 | 11057 | 11356 | 11057,11133,11068,11240,11356 |
| 50 | lib-cache-auto | abi-neutral | 11647 | 10889 | 11853 | 11734,11853,10889,11647,11021 |
| 50 | ic+lib-cache | cold | 14278 | 13442 | 14500 | 14278,14328,14500,13442,13465 |
| 50 | ic+lib-cache | touch | 8764 | 8501 | 9617 | 8932,8605,9617,8764,8501 |
| 50 | ic+lib-cache | abi-neutral | 8903 | 8467 | 13386 | 13386,8925,8467,8527,8903 |

- Cache sizes (native-1): ic-cache=152K, lib-cache=4.0K
- Cache sizes (native-10): ic-cache=692K, lib-cache=4.0K
- Cache sizes (native-25): ic-cache=1.6M, lib-cache=4.0K
- Cache sizes (native-50): ic-cache=3.1M, lib-cache=4.0K

## Notes

- Provenance recovered after the run: harness at 3d03adf; konanc ran on the JDK `run_konan` picks, `$JAVA_HOME` = SDKMAN Temurin 25.0.3 (installed 2026-04-22, unchanged since). Later harness headers record both.
- The 2.3.20 and 2.5.0 series ran back to back, not interleaved; see the 2.5.0 file's notes.
