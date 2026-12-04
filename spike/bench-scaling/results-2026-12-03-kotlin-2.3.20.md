# Phase A daemon scaling benchmark — #96

- Date: 2026-12-03T21:16:43+09:00
- Host: Linux 6.6.87.2-microsoft-standard-WSL2 x86_64
- JDK: openjdk version "25.0.3" 2026-04-21 LTS
- kolt binary: `<outside repo>/kolt.kexe`
- kolt binary mtime: 2026-12-03T20:18:16+09:00
- kolt binary version: kolt 0.28.0
- kolt commit: 136abb2
- JVM daemon jar: `<outside repo>/kolt-jvm-compiler-daemon.jar`
- Kotlin (fixtures): 2.3.20
- Load before series:  21:16:43 up 17 days, 22:50,  2 users,  load average: 0.65, 1.63, 2.09
- N per cell: 10 (warm modes discard first 5)

| Fixture | Mode | N | median (s) | min (s) | max (s) | raw |
|---|---|---|---|---|---|---|
| jvm-1 | nodaemon | 10 | 4.82 | 4.62 | 8.23 | 4.86,4.69,4.64,8.23,4.99,4.85,4.79,4.71,4.62,8.02 |
| jvm-1 | daemon-cold | 10 | 6.91 | 6.76 | 10.13 | 7.78,6.76,6.88,10.13,6.77,7.03,6.92,9.95,6.86,6.90 |
| jvm-1 | daemon-warm | 10 | 1.91 | 1.76 | 2.76 | 1.92,1.82,1.93,2.10,1.76,1.90,1.94,1.79,2.76,1.84 |
| jvm-1 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-1 | daemon-warm-touch | 10 | 1.37 | 1.30 | 4.71 | 1.36,1.38,1.34,1.30,1.38,1.35,2.35,2.29,1.34,4.71 |
| jvm-10 | nodaemon | 10 | 6.555 | 6.33 | 9.97 | 6.50,6.61,6.91,6.35,9.97,6.77,6.33,6.43,9.78,6.44 |
| jvm-10 | daemon-cold | 10 | 8.69 | 8.35 | 12.03 | 8.53,8.40,11.76,8.81,9.00,11.64,8.52,8.35,8.57,12.03 |
| jvm-10 | daemon-warm | 10 | 2.135 | 1.88 | 6.53 | 2.36,6.53,2.19,2.16,2.06,2.11,2.16,1.92,1.88,1.92 |
| jvm-10 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-10 | daemon-warm-touch | 10 | 1.395 | 1.31 | 2.36 | 1.42,1.42,1.38,1.31,1.62,1.41,1.37,2.36,1.37,1.37 |
| jvm-25 | nodaemon | 10 | 8.235 | 7.85 | 11.77 | 11.77,7.95,8.06,11.30,7.85,7.96,8.16,11.59,8.31,8.35 |
| jvm-25 | daemon-cold | 10 | 10.42 | 9.90 | 13.60 | 13.55,9.90,9.92,13.45,10.13,10.55,13.60,10.13,10.29,13.33 |
| jvm-25 | daemon-warm | 10 | 2.35 | 2.20 | 3.35 | 2.87,2.69,3.35,2.47,2.20,2.34,2.36,2.20,2.27,2.33 |
| jvm-25 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-25 | daemon-warm-touch | 10 | 1.4 | 1.34 | 4.77 | 1.37,1.37,1.41,4.77,1.36,1.40,1.40,1.34,1.44,2.36 |
| jvm-50 | nodaemon | 10 | 10.71 | 9.43 | 14.15 | 10.06,9.43,13.19,10.69,13.73,10.24,10.76,14.15,10.73,10.25 |
| jvm-50 | daemon-cold | 10 | 15.695 | 12.02 | 18.61 | 18.61,15.35,17.08,14.19,17.55,13.60,16.59,13.54,16.04,12.02 |
| jvm-50 | daemon-warm | 10 | 2.77 | 2.36 | 5.74 | 3.13,2.97,2.92,3.91,2.62,5.74,2.52,2.40,2.38,2.36 |
| jvm-50 | daemon-warm-noop | 10 | 0.01 | 0.01 | 0.01 | 0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01,0.01 |
| jvm-50 | daemon-warm-touch | 10 | 1.42 | 1.39 | 2.50 | 2.50,1.43,1.40,1.44,1.40,1.45,1.39,1.43,1.41,1.39 |

## Notes

- Host activity log (5 s sampling) saw another checkout's `kolt fmt --check` (a ktfmt JVM, a few seconds) at 21:31:57–21:32:21, during the jvm-50 cells of this series. No other foreign build or test ran.
- `gradle` mode not run: the repo no longer ships a Gradle wrapper.
- An earlier same-day attempt was discarded: a daemon left from a smoke build (different jar path, not matched by the kill pattern) served jvm-1 `daemon-cold`, which then measured a warm daemon.
- Medians: the harness took the lower middle sample for even N; these tables were recomputed from the committed raw samples with the two middle samples averaged, as the harness now does. Results from before 2026-12 use the old convention.
- Provenance: harness at 3d03adf. The JDK line is the PATH `java`; the daemon and the kotlinc subprocess ran on the kolt-managed JDK 25.0.3 (`~/.kolt/toolchains/jdk/25`, installed 2026-04-22). Later harness headers record both.
