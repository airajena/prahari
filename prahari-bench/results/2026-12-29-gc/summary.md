# Results: gc

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| G1 | 5,000 * | 26 µs | 58 µs (58 µs–99 µs) | 9.0 ms (8.4 ms–9.4 ms) | 20.4 ms | 47 µs | 0.001% | 5 |
| G1 with a 5 ms goal | 5,000 * | 27 µs | 74 µs (61 µs–98 µs) | 2.8 ms (2.6 ms–3.1 ms) | 4.7 ms | 53 µs | 0.000% | 5 |
| ZGC | 5,000 | 27 µs | 67 µs (61 µs–95 µs) | 232 µs (182 µs–5.4 ms) | 6.0 ms | 52 µs | 0.000% | 5 |
| G1 | 20,000 * | 25 µs | 2.3 ms (2.0 ms–4.1 ms) | 26.8 ms (25.4 ms–29.5 ms) | 32.1 ms | 279 µs | 0.001% | 5 |
| G1 with a 5 ms goal | 20,000 * | 25 µs | 2.1 ms (2.0 ms–3.2 ms) | 4.8 ms (4.7 ms–7.9 ms) | 6.6 ms | 202 µs | 0.000% | 5 |
| ZGC | 20,000 * | 26 µs | 63 µs (53 µs–97 µs) | 3.8 ms (2.7 ms–4.7 ms) | 12.8 ms | 48 µs | 0.000% | 5 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

Other measurements, medians:

| Configuration | Requests/s | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | shardBytes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| G1 | 5,000 | 11,325 | 6,467 | 7,667 | 1.49 | 541 | 1,050 | 152 | 19,884 | 1 | 1,320,731 | 6,753,472 |
| G1 with a 5 ms goal | 5,000 | 11,370 | 6,459 | 8,011 | 1.45 | 545 | 1,009 | 153 | 4,315 | 9 | 1,320,731 | 6,780,896 |
| ZGC | 5,000 | 14,966 | 6,459 | 7,679 | 1.53 | 546 | 875 | 153 | 17 | 6 | 1,320,731 | 6,833,640 |
| G1 | 20,000 | 11,216 | 6,414 | 8,060 | 2.20 | 589 | 1,590 | 163 | 31,450 | 7 | 1,506,835 | 64,115,776 |
| G1 with a 5 ms goal | 20,000 | 11,259 | 6,463 | 10,043 | 3.12 | 592 | 1,549 | 162 | 6,366 | 45 | 1,506,835 | 64,320,520 |
| ZGC | 20,000 | 14,767 | 6,455 | 7,835 | 2.21 | 596 | 1,334 | 163 | 35 | 37 | 1,506,835 | 64,487,192 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
