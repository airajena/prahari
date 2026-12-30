# Results: queues

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| ARRAY_BLOCKING | 5,000 | 33 µs | 96 µs (76 µs–99 µs) | 235 µs (223 µs–300 µs) | 5.5 ms | 78 µs | 0.000% | 3 |
| JCTOOLS | 5,000 | 33 µs | 100 µs (97 µs–108 µs) | 252 µs (240 µs–283 µs) | 6.3 ms | 80 µs | 0.000% | 3 |
| PRAHARI_RING | 5,000 | 32 µs | 100 µs (97 µs–101 µs) | 292 µs (276 µs–333 µs) | 5.9 ms | 78 µs | 0.000% | 3 |
| ARRAY_BLOCKING | 20,000 * | 31 µs | 83 µs (83 µs–85 µs) | 3.2 ms (2.7 ms–4.7 ms) | 12.7 ms | 71 µs | 0.000% | 3 |
| JCTOOLS | 20,000 * | 33 µs | 87 µs (83 µs–2.0 ms) | 3.5 ms (3.2 ms–18.0 ms) | 13.3 ms | 72 µs | 0.034% | 3 |
| PRAHARI_RING | 20,000 * | 32 µs | 80 µs (64 µs–1.4 ms) | 2.8 ms (2.7 ms–8.9 ms) | 11.7 ms | 68 µs | 0.000% | 3 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

Other measurements, medians:

| Configuration | Requests/s | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | shardBytes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| ARRAY_BLOCKING | 5,000 | 15,114 | 6,504 | 7,725 | 1.60 | 583 | 1,121 | 153 | 18 | 7 | 1,320,842 | 7,296,488 |
| JCTOOLS | 5,000 | 15,136 | 6,488 | 7,798 | 1.55 | 578 | 994 | 153 | 22 | 8 | 1,320,842 | 7,144,888 |
| PRAHARI_RING | 5,000 | 14,965 | 6,488 | 7,671 | 1.62 | 569 | 888 | 153 | 20 | 8 | 1,320,842 | 7,242,728 |
| ARRAY_BLOCKING | 20,000 | 14,911 | 6,455 | 7,839 | 2.96 | 627 | 1,596 | 165 | 17 | 39 | 1,506,835 | 64,708,784 |
| JCTOOLS | 20,000 | 14,935 | 6,410 | 7,979 | 2.92 | 678 | 1,671 | 166 | 24 | 37 | 1,506,835 | 64,686,808 |
| PRAHARI_RING | 20,000 | 14,813 | 6,479 | 7,942 | 3.16 | 635 | 1,504 | 165 | 34 | 40 | 1,506,835 | 65,021,640 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
