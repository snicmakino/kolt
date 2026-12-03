# BuildSession lifetime — warm JVM daemon (#561)

- Date: 2026-12-03T22:08:38+09:00
- Host: Linux 6.6.87.2-microsoft-standard-WSL2 x86_64, 16 CPUs, 29 GiB
- JDK (daemon): openjdk version "25.0.3" 2026-04-21 LTS
- kolt: `<outside repo>/kolt.kexe` (kolt 0.28.0, commit 136abb2)
- Kotlin (fixture, BTA impl): 2.5.0
- Fixture: `spike/bench-scaling/fixtures/2.5.0/jvm-50`, edit file `src/File25.kt`
- Per series: 1 daemon start + 5 warm-up + 10 recorded builds; 3 rounds, variant order alternating
- Load before run: ` 22:08:38 up 17 days, 23:37,  2 users,  load average: 0.81, 1.60, 1.99`

| scenario | session | series | N | median ic.wall_ms | min | max | raw ic.wall_ms | client median (ms) |
|---|---|---|---|---|---|---|---|---|
| full | per-request | full-r1-per-request | 10 | 1143 | 1057 | 1497 | 1497,1422,1456,1116,1161,1078,1178,1057,1069,1125 | 3098 |
| full | held | full-r1-held | 10 | 1203 | 1063 | 1990 | 1990,1441,1383,1140,1211,1130,1063,1082,1197,1209 | 3209 |
| full | held | full-r2-held | 10 | 1171.5 | 1054 | 1595 | 1562,1595,1185,1171,1172,1146,1116,1057,1054,1249 | 3030 |
| full | per-request | full-r2-per-request | 10 | 1190.5 | 966 | 1626 | 1626,1402,1248,1251,1260,1021,966,995,1018,1133 | 3098.5 |
| full | per-request | full-r3-per-request | 10 | 1083.5 | 953 | 1441 | 1441,1317,1120,1047,1151,953,999,980,1017,1124 | 2825 |
| full | held | full-r3-held | 10 | 1128 | 945 | 1508 | 1508,1413,1159,1003,1097,1160,981,1050,945,1217 | 2843.5 |
| edit | per-request | edit-r1-per-request | 10 | 255 | 226 | 311 | 311,282,247,280,233,226,262,229,283,248 | 2099 |
| edit | held | edit-r1-held | 10 | 223 | 194 | 282 | 282,217,261,229,232,248,196,208,194,214 | 2219.5 |
| edit | held | edit-r2-held | 10 | 262.5 | 212 | 298 | 285,272,256,294,269,220,212,218,298,251 | 2426 |
| edit | per-request | edit-r2-per-request | 10 | 239 | 221 | 326 | 301,278,326,255,228,225,221,225,222,250 | 2320.5 |
| edit | per-request | edit-r3-per-request | 10 | 258.5 | 234 | 409 | 311,409,296,288,252,234,242,239,265,249 | 2218.5 |
| edit | held | edit-r3-held | 10 | 234 | 199 | 309 | 309,248,251,236,232,214,199,222,209,255 | 1902 |

## Pooled per condition

| scenario | session | N | median | min | max |
|---|---|---|---|---|---|
| full | per-request | 30 | 1124.5 | 953 | 1626 |
| full | held | 30 | 1165.5 | 945 | 1990 |
| edit | per-request | 30 | 251 | 221 | 409 |
| edit | held | 30 | 234 | 194 | 309 |

## Notes

- JAR_PER_REQUEST is kolt-jvm-compiler-daemon built at 136abb2; JAR_HELD is the same tree with `held-session.patch` applied. The patch is the experiment input only; it is not applied to the tree. The two jars differ only in `BtaIncrementalCompiler` (verified by class listing).
- Another checkout's `kolt fmt --check` / pre-commit hook ran at 22:10:02 and 22:12:40–22:13:05 (about 30 s), during the `full` rounds. Alternating variant order per round mitigates slow drift but does not remove the bias a short burst can put on whichever series it lands in, so the affected `full` samples may be biased toward either variant.
- Mann–Whitney (pooled, normal approximation): full p≈0.30 (held +3.6 % median), edit p≈0.02 (held −6.8 %, −17 ms). The per-round medians of the two variants interleave in both scenarios (edit: per-request 255 / 239 / 258.5, held 223 / 262.5 / 234).
- Provenance: harness at 3d03adf.
