# Results: snapshots

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| no snapshots | 5,000 | 28 µs | 85 µs (67 µs–97 µs) | 449 µs (227 µs–474 µs) | 3.8 ms | 58 µs | 0.000% | 3 |
| all shards every 3 s | 5,000 | 28 µs | 77 µs (76 µs–88 µs) | 309 µs (235 µs–949 µs) | 2.9 ms | 58 µs | 0.000% | 3 |
| no snapshots | 20,000 * | 27 µs | 71 µs (64 µs–74 µs) | 1.6 ms (1.5 ms–4.6 ms) | 7.9 ms | 56 µs | 0.000% | 3 |
| all shards every 3 s | 20,000 | 27 µs | 71 µs (70 µs–76 µs) | 1.5 ms (1.3 ms–1.7 ms) | 6.6 ms | 57 µs | 0.000% | 3 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

Other measurements, medians:

| Configuration | Requests/s | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | machineCores | shardBytes | snapshotCopyP50Micros | snapshotKiloBytes | snapshotPauseMaxMicros | snapshotPauseP50Micros | snapshotWholeP50Micros | snapshots |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| no snapshots | 5,000 | 14,912 | 6,471 | 7,802 | 1.43 | 564 | 1,072 | 156 | 17 | 8 | 1,314,267 | 2.09 | 6,352,904 |  |  |  |  |  |  |
| all shards every 3 s | 5,000 | 14,993 | 6,492 | 8,327 | 1.56 | 565 | 1,848 | 157 | 15 | 9 | 1,314,267 | 2.07 | 6,672,336 | 10,321 | 7,455 | 171 | 100 | 22,134 | 24 |
| no snapshots | 20,000 | 14,632 | 6,467 | 8,056 | 3 | 617 | 1,615 | 167 | 31 | 32 | 1,483,716 | 3.67 | 76,988,920 |  |  |  |  |  |  |
| all shards every 3 s | 20,000 | 14,581 | 6,479 | 8,544 | 2.42 | 617 | 1,881 | 167 | 31 | 37 | 1,483,716 | 2.87 | 77,259,448 | 11,624 | 8,263 | 305 | 194 | 23,314 | 24 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
