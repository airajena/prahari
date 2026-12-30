# Results: shards

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| 1 shards | 5,000 | 24 µs | 79 µs (70 µs–89 µs) | 270 µs (177 µs–356 µs) | 4.7 ms | 52 µs | 0.000% | 3 |
| 2 shards | 5,000 | 26 µs | 81 µs (69 µs–87 µs) | 266 µs (195 µs–383 µs) | 4.1 ms | 50 µs | 0.000% | 3 |
| 4 shards | 5,000 | 27 µs | 64 µs (60 µs–66 µs) | 248 µs (213 µs–1.3 ms) | 6.3 ms | 49 µs | 0.000% | 3 |
| 6 shards | 5,000 | 28 µs | 76 µs (62 µs–102 µs) | 278 µs (262 µs–743 µs) | 5.5 ms | 53 µs | 0.000% | 3 |
| 8 shards | 5,000 | 29 µs | 77 µs (64 µs–85 µs) | 230 µs (220 µs–319 µs) | 5.8 ms | 57 µs | 0.000% | 3 |
| 1 shards | 20,000 * | 24 µs | 52 µs (51 µs–361 µs) | 2.8 ms (2.3 ms–5.7 ms) | 11.1 ms | 40 µs | 0.000% | 3 |
| 2 shards | 20,000 * | 24 µs | 53 µs (46 µs–89 µs) | 3.6 ms (2.6 ms–3.7 ms) | 10.8 ms | 41 µs | 0.000% | 3 |
| 4 shards | 20,000 * | 25 µs | 51 µs (50 µs–85 µs) | 2.8 ms (2.4 ms–2.8 ms) | 12.4 ms | 39 µs | 0.000% | 3 |
| 6 shards | 20,000 * | 26 µs | 56 µs (53 µs–70 µs) | 2.5 ms (2.3 ms–4.3 ms) | 12.2 ms | 43 µs | 0.000% | 3 |
| 8 shards | 20,000 * | 26 µs | 52 µs (52 µs–54 µs) | 2.7 ms (2.3 ms–2.7 ms) | 10.9 ms | 40 µs | 0.000% | 3 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

Other measurements, medians:

| Configuration | Requests/s | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | shardBytes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 shards | 5,000 | 10,039 | 6,471 | 7,688 | 1.40 | 544 | 1,016 | 152 | 20 | 6 | 1,320,842 | 8,500,512 |
| 2 shards | 5,000 | 12,039 | 6,463 | 7,618 | 1.36 | 546 | 838 | 152 | 23 | 8 | 1,320,842 | 6,889,952 |
| 4 shards | 5,000 | 14,006 | 6,455 | 7,700 | 1.40 | 542 | 882 | 152 | 16 | 6 | 1,320,842 | 6,701,448 |
| 6 shards | 5,000 | 14,957 | 6,471 | 7,688 | 1.43 | 550 | 1,176 | 152 | 33 | 6 | 1,320,842 | 6,640,944 |
| 8 shards | 5,000 | 15,470 | 6,451 | 7,696 | 1.36 | 563 | 969 | 153 | 15 | 6 | 1,320,842 | 6,574,328 |
| 1 shards | 20,000 | 9,876 | 6,410 | 7,716 | 2.28 | 593 | 1,500 | 164 | 44 | 20 | 1,506,835 | 33,364,360 |
| 2 shards | 20,000 | 11,705 | 6,475 | 7,712 | 2.67 | 589 | 1,190 | 163 | 25 | 23 | 1,506,835 | 27,071,872 |
| 4 shards | 20,000 | 13,713 | 6,471 | 7,806 | 3.03 | 587 | 1,097 | 163 | 20 | 29 | 1,506,835 | 26,458,680 |
| 6 shards | 20,000 | 14,804 | 6,467 | 7,766 | 2.81 | 589 | 1,067 | 163 | 19 | 33 | 1,506,835 | 64,238,448 |
| 8 shards | 20,000 | 15,100 | 6,467 | 7,733 | 3.32 | 590 | 1,186 | 163 | 32 | 32 | 1,506,835 | 26,198,512 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
