# Native IC candidate measurement — 2026-12-04

konanc: `/home/makino/.kolt/toolchains/konanc/2.5.0/bin/konanc`
kotlin: `2.5.0`
konan data dir: `/home/makino/.kolt/toolchains/konanc/2.5.0/data`
host: `Linux 6.6.87.2-microsoft-standard-WSL2 x86_64`
load before series: ` 00:26:02 up 18 days,  1:48,  2 users,  load average: 1.47, 1.70, 1.80`
runs per cell: 5

## Results

| size | candidate | edit | median (ms) | min (ms) | max (ms) | raw (ms) |
|------|-----------|------|-------------|----------|----------|----------|
| 10 | lib-cache | cold | 17947 | 16761 | 18657 | 17947,18657,18360,16761,17594 |
| 10 | lib-cache | touch | 17591 | 17008 | 18658 | 17974,17591,17413,17008,18658 |
| 10 | lib-cache | abi-neutral | 17713 | 17573 | 22032 | 17573,17713,18904,22032,17583 |

Cache sizes (native-10): ic-cache=4.0K, lib-cache=4.0K

