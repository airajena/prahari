# Results: engine

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| 6 shards | 1,000 | 87 µs | 159 µs (151 µs–288 µs) | 300 µs (221 µs–407 µs) | 2.5 ms | 90 µs | 0.000% | 5 |
| 6 shards | 5,000 | 28 µs | 70 µs (63 µs–119 µs) | 220 µs (172 µs–783 µs) | 3.0 ms | 52 µs | 0.000% | 5 |
| 6 shards | 10,000 * | 33 µs | 102 µs (68 µs–124 µs) | 2.0 ms (455 µs–2.8 ms) | 5.3 ms | 79 µs | 0.000% | 5 |
| 6 shards | 20,000 * | 27 µs | 69 µs (54 µs–160 µs) | 1.8 ms (1.4 ms–3.7 ms) | 9.0 ms | 54 µs | 0.000% | 5 |
| 6 shards | 40,000 * | 26 µs | 68 µs (57 µs–163 µs) | 9.0 ms (6.5 ms–11.5 ms) | 15.7 ms | 55 µs | 0.000% | 5 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

Other measurements, medians:

| Configuration | Requests/s | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | machineCores | shardBytes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 6 shards | 1,000 | 15,907 | 6,258 | 7,634 | 1.20 | 535 | 828 | 150 | 15 | 5 | 1,265,552 | 1.55 | 1,737,336 |
| 6 shards | 5,000 | 14,826 | 6,471 | 7,839 | 1.35 | 560 | 1,473 | 157 | 17 | 6 | 1,314,132 | 1.76 | 6,500,280 |
| 6 shards | 10,000 | 15,152 | 6,492 | 7,892 | 2.02 | 636 | 1,561 | 164 | 18 | 12 | 1,373,195 | 2.92 | 39,884,960 |
| 6 shards | 20,000 | 14,867 | 6,406 | 8,015 | 3.10 | 607 | 1,429 | 168 | 31 | 37 | 1,483,716 | 3.59 | 77,042,368 |
| 6 shards | 40,000 | 14,389 | 6,447 | 7,888 | 4.77 | 714 | 1,619 | 172 | 30 | 90 | 1,682,283 | 5.18 | 55,139,416 |

![Latency by request rate](charts/latency.svg)

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
