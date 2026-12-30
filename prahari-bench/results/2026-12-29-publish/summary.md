# Results: publish

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| no publishes | 5,000 | 33 µs | 97 µs (96 µs–100 µs) | 229 µs (219 µs–265 µs) | 5.9 ms | 77 µs | 0.000% | 3 |
| one every 1000 ms | 5,000 | 33 µs | 97 µs (96 µs–103 µs) | 244 µs (192 µs–308 µs) | 5.5 ms | 77 µs | 0.000% | 3 |
| one every 100 ms | 5,000 | 32 µs | 96 µs (93 µs–99 µs) | 220 µs (206 µs–258 µs) | 5.5 ms | 78 µs | 0.000% | 3 |
| one every 10 ms | 5,000 | 33 µs | 97 µs (94 µs–100 µs) | 275 µs (245 µs–299 µs) | 5.7 ms | 77 µs | 0.000% | 3 |

Other measurements, medians:

| Configuration | Requests/s | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | compileP50Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | publishes | shardBytes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| no publishes | 5,000 | 15,117 | 6,471 | 7,655 |  | 1.48 | 568 | 863 | 153 | 12 | 6 | 1,320,842 |  | 7,358,448 |
| one every 1000 ms | 5,000 | 15,204 | 6,467 | 7,675 | 1,954 | 1.43 | 572 | 1,012 | 154 | 14 | 6 | 1,320,842 | 21 | 7,154,168 |
| one every 100 ms | 5,000 | 15,460 | 6,467 | 7,675 | 644 | 1.50 | 575 | 996 | 154 | 15 | 6 | 1,320,842 | 210 | 7,140,184 |
| one every 10 ms | 5,000 | 17,866 | 6,488 | 7,716 | 160 | 1.51 | 580 | 1,085 | 154 | 18 | 8 | 1,320,842 | 2,099 | 7,119,224 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
