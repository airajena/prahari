# Results: commit

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| every 1 ms | 5,000 | 28 µs | 73 µs (59 µs–100 µs) | 258 µs (230 µs–593 µs) | 4.3 ms | 53 µs | 0.000% | 3 |
| every 5 ms | 5,000 | 33 µs | 94 µs (63 µs–103 µs) | 222 µs (188 µs–355 µs) | 5.5 ms | 76 µs | 0.000% | 3 |
| every 20 ms | 5,000 | 32 µs | 95 µs (60 µs–104 µs) | 269 µs (138 µs–486 µs) | 5.4 ms | 77 µs | 0.000% | 3 |
| every record | 5,000 | 39 µs | 94 µs (69 µs–98 µs) | 241 µs (235 µs–259 µs) | 5.8 ms | 76 µs | 0.000% | 3 |
| every 1 ms | 20,000 * | 26 µs | 62 µs (59 µs–82 µs) | 3.7 ms (3.1 ms–3.7 ms) | 14.9 ms | 47 µs | 0.000% | 3 |
| every 5 ms | 20,000 * | 30 µs | 81 µs (58 µs–847 µs) | 3.1 ms (2.9 ms–9.4 ms) | 11.6 ms | 68 µs | 0.000% | 3 |
| every 20 ms | 20,000 * | 26 µs | 62 µs (58 µs–81 µs) | 3.0 ms (2.9 ms–3.0 ms) | 12.4 ms | 47 µs | 0.000% | 3 |
| every record | 20,000 * | 12 µs | 85 µs (65 µs–86 µs) | 2.8 ms (2.4 ms–4.4 ms) | 13.1 ms | 62 µs | 91.115% | 3 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

Other measurements, medians:

| Configuration | Requests/s | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | machineCores | shardBytes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| every 1 ms | 5,000 | 14,963 | 2,605 | 3,921 | 1.49 | 535 | 797 | 396 | 12 | 8 | 1,320,842 | 1.89 | 6,695,504 |
| every 5 ms | 5,000 | 14,937 | 6,488 | 7,897 | 1.49 | 598 | 1,405 | 158 | 16 | 5 | 1,320,842 | 1.73 | 6,845,176 |
| every 20 ms | 5,000 | 15,076 | 21,413 | 23,003 | 1.38 | 624 | 1,581 | 46 | 17 | 6 | 1,320,842 | 1.63 | 6,866,856 |
| every record | 5,000 | 13,538 | 9,143,582 | 13,027,508 | 1.65 | 524 | 720 | 1,802 | 15 | 6 | 1,320,842 | 2.19 | 6,846,096 |
| every 1 ms | 20,000 | 14,753 | 2,611 | 4,214 | 2.70 | 567 | 1,461 | 419 | 31 | 36 | 1,506,835 | 3.31 | 64,148,096 |
| every 5 ms | 20,000 | 14,716 | 6,467 | 8,015 | 2.85 | 616 | 1,685 | 167 | 34 | 34 | 1,506,835 | 3.43 | 64,529,792 |
| every 20 ms | 20,000 | 14,778 | 20,594 | 22,118 | 3.18 | 688 | 1,741 | 76 | 20 | 34 | 1,506,835 | 3.61 | 64,157,304 |
| every record | 20,000 | 3,617 | 12,935,233 | 18,438,160 | 1.98 | 537 | 707 | 1,756 | 30 | 22 | 1,321,769 | 2.52 | 2,887,288 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
