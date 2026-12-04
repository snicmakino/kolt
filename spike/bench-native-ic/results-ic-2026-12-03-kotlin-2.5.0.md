# Native IC candidate measurement — 2026-12-03

konanc: `~/.kolt/toolchains/konanc/2.5.0/bin/konanc`
kotlin: `2.5.0`
konan data dir: `~/.kolt/toolchains/konanc/2.5.0/data`
host: `Linux 6.6.87.2-microsoft-standard-WSL2 x86_64`
load before series: ` 23:28:36 up 18 days, 51 min,  2 users,  load average: 0.49, 1.30, 1.60`
runs per cell: 5

## Results

| size | candidate | edit | median (ms) | min (ms) | max (ms) | raw (ms) |
|------|-----------|------|-------------|----------|----------|----------|
| 1 | ic | cold | 6825 | 6618 | 62500 | 62500,6910,6825,6767,6618 |
| 1 | ic | touch | 5969 | 5805 | 7159 | 5805,5910,5969,5999,7159 |
| 1 | ic | abi-neutral | 6084 | 5884 | 6936 | 6936,6001,5884,6402,6084 |
| 1 | lib-cache | cold | 15037 | 14838 | 15751 | 14924,14838,15751,15290,15037 |
| 1 | lib-cache | touch | 14921 | 14491 | 15369 | 14491,15369,15112,14921,14578 |
| 1 | lib-cache | abi-neutral | 15170 | 14824 | 15290 | 15269,15290,15092,14824,15170 |
| 1 | lib-cache-auto | cold | 6552 | 6275 | 6637 | 6519,6581,6552,6637,6275 |
| 1 | lib-cache-auto | touch | 6313 | 6246 | 6527 | 6265,6313,6527,6246,6411 |
| 1 | lib-cache-auto | abi-neutral | 6572 | 6403 | 6900 | 6403,6572,6900,6515,6667 |
| 1 | ic+lib-cache | cold | 6750 | 6639 | 6980 | 6741,6639,6906,6980,6750 |
| 1 | ic+lib-cache | touch | 6133 | 6000 | 6543 | 6105,6133,6321,6543,6000 |
| 1 | ic+lib-cache | abi-neutral | 6226 | 5948 | 6604 | 6604,5948,5964,6315,6226 |
| 10 | ic | cold | 8778 | 8518 | 9340 | 8537,8778,9200,9340,8518 |
| 10 | ic | touch | 7073 | 6889 | 7818 | 6965,6889,7073,7818,7165 |
| 10 | ic | abi-neutral | 7185 | 6839 | 9196 | 9196,7185,7198,6839,6868 |
| 10 | lib-cache | cold | 16864 | 16677 | 17487 | 16677,17187,17487,16780,16864 |
| 10 | lib-cache | touch | 16980 | 16418 | 22132 | 16980,16777,16418,19953,22132 |
| 10 | lib-cache | abi-neutral | 20101 | 18214 | 27073 | 20101,27073,23771,19114,18214 |
| 10 | lib-cache-auto | cold | 8570 | 8223 | 8849 | 8849,8223,8558,8800,8570 |
| 10 | lib-cache-auto | touch | 8137 | 7839 | 8317 | 8317,7839,8137,8211,8109 |
| 10 | lib-cache-auto | abi-neutral | 8415 | 8181 | 8580 | 8181,8580,8267,8429,8415 |
| 10 | ic+lib-cache | cold | 9774 | 9543 | 10143 | 10143,9774,9793,9587,9543 |
| 10 | ic+lib-cache | touch | 7898 | 7682 | 8377 | 7978,7686,8377,7682,7898 |
| 10 | ic+lib-cache | abi-neutral | 8110 | 7625 | 9742 | 9742,8110,8048,8931,7625 |
| 25 | ic | cold | 11907 | 11622 | 12035 | 11622,11951,12035,11711,11907 |
| 25 | ic | touch | 9380 | 9118 | 10654 | 9118,9380,10654,9362,9512 |
| 25 | ic | abi-neutral | 9272 | 9025 | 12960 | 12960,9495,9272,9025,9127 |
| 25 | lib-cache | cold | 21972 | 21910 | 22686 | 21929,21972,21910,22686,21998 |
| 25 | lib-cache | touch | 22009 | 21952 | 22324 | 22250,22009,22324,21952,21956 |
| 25 | lib-cache | abi-neutral | 20490 | 20085 | 22573 | 20490,20182,20085,20593,22573 |
| 25 | lib-cache-auto | cold | 10971 | 10371 | 11383 | 10371,10964,11383,11226,10971 |
| 25 | lib-cache-auto | touch | 10134 | 9420 | 10519 | 9420,9965,10134,10442,10519 |
| 25 | lib-cache-auto | abi-neutral | 10902 | 10583 | 11707 | 11707,11457,10644,10902,10583 |
| 25 | ic+lib-cache | cold | 12697 | 12410 | 12993 | 12993,12697,12692,12756,12410 |
| 25 | ic+lib-cache | touch | 9079 | 8731 | 9563 | 9301,8731,9079,9563,8950 |
| 25 | ic+lib-cache | abi-neutral | 9578 | 8820 | 12748 | 12748,8820,9578,9883,9205 |
| 50 | ic | cold | 16608 | 15155 | 17325 | 15155,16795,16379,16608,17325 |
| 50 | ic | touch | 10907 | 10266 | 11054 | 11054,10624,10266,10907,10992 |
| 50 | ic | abi-neutral | 10697 | 10273 | 14677 | 14677,10697,10566,11402,10273 |
| 50 | lib-cache | cold | 24694 | 23433 | 25266 | 24907,24694,23433,25266,24421 |
| 50 | lib-cache | touch | 26133 | 25835 | 26397 | 26133,25865,26397,26278,25835 |
| 50 | lib-cache | abi-neutral | 25764 | 25271 | 26496 | 26206,25764,25681,26496,25271 |
| 50 | lib-cache-auto | cold | 13109 | 11844 | 15071 | 11844,13109,11871,14552,15071 |
| 50 | lib-cache-auto | touch | 15663 | 13845 | 16666 | 16666,15663,13845,14826,15845 |
| 50 | lib-cache-auto | abi-neutral | 13275 | 12196 | 13965 | 13176,13275,13965,13661,12196 |
| 50 | ic+lib-cache | cold | 15152 | 14032 | 16155 | 14750,16155,15777,15152,14032 |
| 50 | ic+lib-cache | touch | 10025 | 9915 | 12244 | 9915,12244,10025,10537,9954 |
| 50 | ic+lib-cache | abi-neutral | 10303 | 9684 | 14656 | 14656,9684,10175,10582,10303 |

- Cache sizes (native-1): ic-cache=168K, lib-cache=4.0K
- Cache sizes (native-10): ic-cache=780K, lib-cache=4.0K
- Cache sizes (native-25): ic-cache=1.8M, lib-cache=4.0K
- Cache sizes (native-50): ic-cache=3.5M, lib-cache=4.0K

## Notes

- Another checkout's `kolt build` ran at 23:45:30–23:46:15, overlapping the native-10 `lib-cache` cells (by cumulative run time, the abi-neutral cell). Those three cells were re-run alone in `results-ic-2026-12-03-kotlin-2.5.0-rerun-native10-lib-cache.md`. The re-run started at load1 1.47, above the 1.0 gate, so it is an above-gate observation, not a clean replacement; neither set is clean for that size and candidate.
- Brief `kolt fmt --check` runs by other checkouts (a few seconds each) were logged at 22:37:41, 22:53:57 and 23:11:10, during the 2.3.20 series.
- The 2.3.20 and 2.5.0 series ran back to back, not interleaved, so a difference between them cannot be told apart from drift on the host. These results support "no evidence of a speedup on 2.5.0", not "2.5.0 is slower".
- `-Xkonan-data-dir` and `-Xpartial-linkage-loglevel=WARNING` are now passed, matching kolt; konanc runs on the JDK found by run_konan (`$JAVA_HOME` or PATH), not kolt's managed JDK.
- Provenance recovered after the run: harness at 3d03adf; konanc ran on the JDK `run_konan` picks, `$JAVA_HOME` = SDKMAN Temurin 25.0.3 (installed 2026-04-22, unchanged since). Later harness headers record both.
