# Results: redis

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: counters.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| Prahari | 1,000 * | 141 µs | 323 µs (293 µs–328 µs) | 1.7 ms (1.2 ms–3.4 ms) | 10.5 ms |  | 0.000% | 3 |
| Redis | 1,000 | 272 µs | 647 µs (636 µs–664 µs) | 1.6 ms (1.5 ms–1.6 ms) | 3.2 ms |  | 0.000% | 3 |
| Prahari | 2,500 * | 118 µs | 281 µs (249 µs–535 µs) | 6.2 ms (3.7 ms–6.6 ms) | 10.2 ms |  | 0.000% | 3 |
| Redis | 2,500 | 222 µs | 1.2 ms (1.1 ms–1.3 ms) | 9.1 ms (7.3 ms–10.3 ms) | 13.6 ms |  | 0.000% | 3 |
| Prahari | 5,000 * | 70 µs | 3.2 ms (2.4 ms–4.2 ms) | 13.2 ms (9.9 ms–13.4 ms) | 19.5 ms |  | 0.000% | 3 |
| Redis | 5,000 * | 224 µs | 5.4 ms (1.8 ms–39.3 ms) | 25.7 ms (16.8 ms–63.5 ms) | 37.3 ms |  | 0.000% | 3 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

As many requests as possible, no fixed rate:

| Configuration | Requests/s (min–max) |
|---|---|
| Redis, 1 threads | 4,594 (4,529–4,943) |
| Redis, 8 threads | 17,961 (17,014–19,617) |
| Redis, 32 threads | 21,739 (20,145–22,203) |

Other measurements, medians:

| Configuration | Requests/s | cores | gcLongestMicros | gcPauses | machineCores | shardBytes | shardsPerRequest |
|---|---|---|---|---|---|---|---|
| Prahari | 1,000 | 1.18 | 15 | 5 | 1.11 | 13,877,904 | 1.82 |
| Redis | 1,000 | 1.20 | 17 | 8 | 1.74 | 0 |  |
| Prahari | 2,500 | 1.35 | 22 | 11 | 1.20 | 33,531,280 | 1.82 |
| Redis | 2,500 | 1.45 | 23 | 17 | 1.85 | 0 |  |
| Prahari | 5,000 | 1.60 | 43 | 28 | 1.47 | 56,142,768 | 1.82 |
| Redis | 5,000 | 1.76 | 30 | 35 | 2.30 | 0 |  |
| Redis, 1 threads | all it can | 0.63 | 26 | 33 | 1.23 | 0 |  |
| Redis, 8 threads | all it can | 1.11 | 332 | 162 | 2.11 | 0 |  |
| Redis, 32 threads | all it can | 1.05 | 46 | 201 | 2.03 | 0 |  |

![Latency by request rate](charts/p99.svg)

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
