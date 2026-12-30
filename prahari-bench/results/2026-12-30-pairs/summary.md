# Results: pairs

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: counters.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| by key | 5,000 | 26 µs | 82 µs (80 µs–84 µs) | 182 µs (180 µs–189 µs) | 3.3 ms |  | 0.000% | 3 |
| pairs with their user | 5,000 | 26 µs | 79 µs (77 µs–80 µs) | 183 µs (160 µs–188 µs) | 3.6 ms |  | 0.000% | 3 |
| by key | 20,000 | 24 µs | 66 µs (65 µs–66 µs) | 317 µs (257 µs–330 µs) | 4.1 ms |  | 0.000% | 3 |
| pairs with their user | 20,000 | 23 µs | 64 µs (63 µs–65 µs) | 252 µs (216 µs–271 µs) | 4.9 ms |  | 0.000% | 3 |

As many requests as possible, no fixed rate:

| Configuration | Requests/s (min–max) |
|---|---|
| by key, 32 threads | 586,495 (570,703–600,227) |
| pairs with their user, 32 threads | 656,275 (618,748–675,465) |

Other measurements, medians:

| Configuration | Requests/s | cores | gcLongestMicros | gcPauses | machineCores | shardBytes | shardsPerRequest |
|---|---|---|---|---|---|---|---|
| by key | 5,000 | 1.31 | 17 | 8 | 1.56 | 48,434,440 | 2.98 |
| pairs with their user | 5,000 | 1.28 | 14 | 5 | 1.56 | 48,565,136 | 2.44 |
| by key | 20,000 | 1.94 | 18 | 14 | 2.19 | 103,622,656 | 2.97 |
| pairs with their user | 20,000 | 2.60 | 18 | 11 | 2.86 | 103,713,168 | 2.43 |
| by key, 32 threads | all it can | 11.36 | 139 | 484 | 12 | 0 | 2.98 |
| pairs with their user, 32 threads | all it can | 11.31 | 51 | 395 | 12 | 0 | 2.43 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
