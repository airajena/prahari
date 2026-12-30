# Results: locks

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: counters.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| shards | 1,000 | 76 µs | 147 µs (124 µs–155 µs) | 274 µs (183 µs–275 µs) | 2.7 ms |  | 0.000% | 3 |
| locks | 1,000 | 43 µs | 121 µs (84 µs–128 µs) | 184 µs (171 µs–307 µs) | 1.7 ms |  | 0.000% | 3 |
| map | 1,000 | 41 µs | 121 µs (84 µs–123 µs) | 246 µs (205 µs–252 µs) | 3.2 ms |  | 0.000% | 3 |
| shards | 5,000 | 26 µs | 83 µs (56 µs–97 µs) | 208 µs (155 µs–243 µs) | 3.1 ms |  | 0.000% | 3 |
| locks | 5,000 | 19 µs | 82 µs (74 µs–88 µs) | 254 µs (159 µs–259 µs) | 3.1 ms |  | 0.000% | 3 |
| map | 5,000 | 10 µs | 80 µs (61 µs–83 µs) | 215 µs (215 µs–232 µs) | 6.1 ms |  | 0.000% | 3 |
| shards | 20,000 | 23 µs | 49 µs (44 µs–85 µs) | 327 µs (231 µs–694 µs) | 4.2 ms |  | 0.000% | 3 |
| locks | 20,000 | 14 µs | 65 µs (44 µs–68 µs) | 333 µs (211 µs–405 µs) | 4.8 ms |  | 0.000% | 3 |
| map | 20,000 | 11 µs | 64 µs (44 µs–69 µs) | 309 µs (232 µs–403 µs) | 4.1 ms |  | 0.000% | 3 |

As many requests as possible, no fixed rate:

| Configuration | Requests/s (min–max) |
|---|---|
| shards, 8 threads | 432,263 (306,376–553,851) |
| locks, 8 threads | 621,330 (395,958–630,176) |
| map, 8 threads | 2,128,091 (1,355,612–2,264,226) |
| shards, 32 threads | 559,114 (558,163–581,487) |
| locks, 32 threads | 595,498 (510,775–634,342) |
| map, 32 threads | 1,450,309 (1,435,538–2,083,504) |
| shards, 128 threads | 520,304 (458,450–524,562) |
| locks, 128 threads | 604,278 (519,675–626,884) |
| map, 128 threads | 1,648,340 (1,438,284–1,703,158) |

Other measurements, medians:

| Configuration | Requests/s | cores | gcLongestMicros | gcPauses | machineCores | shardBytes | shardsPerRequest |
|---|---|---|---|---|---|---|---|
| shards | 1,000 | 1.10 | 16 | 5 | 2.15 | 12,916,264 | 2.97 |
| locks | 1,000 | 1.03 | 16 | 5 | 3.50 | 0 |  |
| map | 1,000 | 1.01 | 0 | 0 | 2.72 | 0 |  |
| shards | 5,000 | 1.43 | 26 | 5 | 3.52 | 48,046,872 | 2.98 |
| locks | 5,000 | 1.12 | 29 | 8 | 3.96 | 0 |  |
| map | 5,000 | 1.07 | 0 | 0 | 2.12 | 0 |  |
| shards | 20,000 | 2.03 | 19 | 12 | 3.25 | 103,196,384 | 2.97 |
| locks | 20,000 | 1.17 | 22 | 14 | 1.66 | 0 |  |
| map | 20,000 | 1.70 | 29 | 16 | 1.86 | 0 |  |
| shards, 8 threads | all it can | 9.98 | 26 | 147 | 10.98 | 0 | 2.98 |
| locks, 8 threads | all it can | 6.10 | 57 | 270 | 6.70 | 0 |  |
| map, 8 threads | all it can | 8.51 | 47 | 179 | 9.66 | 0 |  |
| shards, 32 threads | all it can | 11.20 | 54 | 324 | 12 | 0 | 2.98 |
| locks, 32 threads | all it can | 9.71 | 46 | 285 | 12 | 0 |  |
| map, 32 threads | all it can | 9.57 | 50 | 197 | 12 | 0 |  |
| shards, 128 threads | all it can | 11.15 | 66 | 339 | 12 | 0 | 2.98 |
| locks, 128 threads | all it can | 10.52 | 36 | 285 | 11.99 | 0 |  |
| map, 128 threads | all it can | 11.36 | 45 | 225 | 11.99 | 0 |  |

![Latency by request rate](charts/p99.svg)

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
