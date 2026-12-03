# Phase A daemon scaling benchmark — #96

- Date: 2026-12-03T21:38:04+09:00
- Host: Linux 6.6.87.2-microsoft-standard-WSL2 x86_64
- JDK: openjdk version "25.0.3" 2026-04-21 LTS
- kolt binary: `<outside repo>/kolt.kexe`
- kolt binary mtime: 2026-12-03T20:18:16+09:00
- kolt binary version: kolt 0.28.0
- kolt commit: 136abb2
- JVM daemon jar: `<outside repo>/kolt-jvm-compiler-daemon.jar`
- Kotlin (fixtures): 2.5.0
- Load before series:  21:38:04 up 17 days, 23:09,  2 users,  load average: 0.57, 2.07, 2.36
- N per cell: 10 (warm modes discard first 5)

| Fixture | Mode | N | median (s) | min (s) | max (s) | raw |
|---|---|---|---|---|---|---|
| jvm-1 | nodaemon | 10 | 4.555 | 4.43 | 7.85 | 7.85,4.50,4.50,4.84,4.51,4.43,7.82,4.54,4.57,4.94 |
| jvm-1 | daemon-cold | 10 | 7.18 | 6.91 | 10.83 | 8.88,10.40,6.97,6.96,7.11,10.57,6.91,7.20,7.16,10.83 |
| jvm-1 | daemon-warm | 10 | 2.125 | 1.90 | 5.25 | 2.20,2.14,2.11,2.15,5.25,1.90,2.99,1.97,2.09,1.94 |
| jvm-1 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-1 | daemon-warm-touch | 10 | 1.55 | 1.47 | 2.55 | 1.47,1.62,1.50,1.53,2.55,1.59,1.57,1.69,1.53,1.49 |
| jvm-10 | nodaemon | 10 | 6.32 | 6.04 | 9.61 | 6.04,9.61,6.12,6.16,6.21,6.21,9.52,6.43,6.57,6.95 |
| jvm-10 | daemon-cold | 10 | 8.92 | 8.67 | 12.32 | 12.00,8.68,8.97,12.16,8.67,8.84,9.28,12.32,8.70,8.87 |
| jvm-10 | daemon-warm | 10 | 2.36 | 2.12 | 5.70 | 2.38,2.39,2.50,2.50,5.70,2.34,2.20,2.12,2.33,2.15 |
| jvm-10 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-10 | daemon-warm-touch | 10 | 1.605 | 1.57 | 2.63 | 1.74,1.60,1.59,1.61,1.63,1.58,1.61,2.63,1.59,1.57 |
| jvm-25 | nodaemon | 10 | 7.985 | 7.63 | 11.07 | 11.07,8.12,8.11,7.75,10.90,7.73,7.86,11.00,7.72,7.63 |
| jvm-25 | daemon-cold | 10 | 11.26 | 10.71 | 16.64 | 10.78,14.43,11.16,13.75,10.71,11.29,14.61,11.08,11.23,16.64 |
| jvm-25 | daemon-warm | 10 | 2.845 | 2.42 | 6.07 | 3.08,3.55,2.91,2.78,2.59,2.56,6.07,2.42,2.54,3.48 |
| jvm-25 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-25 | daemon-warm-touch | 10 | 1.61 | 1.50 | 2.58 | 1.61,1.52,1.66,1.63,1.59,2.58,1.61,1.63,1.61,1.50 |
| jvm-50 | nodaemon | 10 | 9.94 | 9.55 | 13.66 | 13.06,9.63,9.57,13.09,9.96,9.55,13.66,9.92,9.79,12.92 |
| jvm-50 | daemon-cold | 10 | 12.64 | 12.12 | 16.46 | 12.18,12.25,16.30,12.67,15.49,12.12,15.89,12.61,16.46,12.18 |
| jvm-50 | daemon-warm | 10 | 2.915 | 2.42 | 5.99 | 3.14,2.90,3.06,3.86,2.68,5.99,2.93,2.66,2.57,2.42 |
| jvm-50 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-50 | daemon-warm-touch | 10 | 1.605 | 1.55 | 4.88 | 1.56,1.62,1.56,1.56,1.55,1.64,1.61,1.60,2.57,4.88 |

## Notes

- Host activity log saw another checkout's `kolt fmt --check` (a few seconds) at 21:49:52, during the jvm-25 cells. No other foreign build or test ran.
- `gradle` mode not run: the repo no longer ships a Gradle wrapper.
- The 2.3.20 and 2.5.0 series ran back to back, not interleaved, so a difference between them cannot be told apart from drift on the host. These results support "no evidence of a speedup on 2.5.0", not "2.5.0 is slower".
- daemon-cold > nodaemon is not cache invalidation: for jvm-10, the build/ file sets of both paths match (only the `.kotlin_module` name differs, `kolt-<projectId>` on the daemon path by design). The cold daemon pays JVM start, a from-scratch classpath snapshot (`ic.classpath_snapshot_ms` 972, because the mode wipes `~/.kolt/daemon/ic`) and a first BTA compile in a cold JVM (`ic.wall_ms` 6630), against 7.9 s for the whole `--no-daemon` build.
- daemon-warm-touch is almost entirely outside the compiler: a warm touch build of jvm-10 took 1826 ms with `ic.wall_ms` 64 (BTA sees no content change); the `jar` subprocess starts at ~1700 ms.
- Medians: the harness took the lower middle sample for even N; these tables were recomputed from the committed raw samples with the two middle samples averaged, as the harness now does. Results from before 2026-12 use the old convention.
- Provenance: harness at 3d03adf. The JDK line is the PATH `java`; the daemon and the kotlinc subprocess ran on the kolt-managed JDK 25.0.3 (`~/.kolt/toolchains/jdk/25`, installed 2026-04-22). Later harness headers record both.
