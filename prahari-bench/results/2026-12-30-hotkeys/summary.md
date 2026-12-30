# Results: hotkeys

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: engine.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| real shards, usual traffic | 20,000 | 27 µs | 66 µs (66 µs–103 µs) | 1.8 ms (1.8 ms–2.3 ms) | 5.9 ms | 51 µs | 0.000% | 3 |
| real shards, 60% to one payee | 20,000 | 26 µs | 58 µs (58 µs–73 µs) | 1.9 ms (1.6 ms–2.3 ms) | 5.9 ms | 44 µs | 0.000% | 3 |
| real shards, 60% to one split payee | 20,000 * | 26 µs | 56 µs (54 µs–57 µs) | 2.0 ms (1.6 ms–2.3 ms) | 7.0 ms | 43 µs | 0.000% | 3 |
| shards slowed by 80 µs, usual traffic | 20,000 | 272 µs | 2.3 ms (1.3 ms–2.4 ms) | 4.8 ms (4.6 ms–7.9 ms) | 10.6 ms | 2.2 ms | 0.000% | 3 |
| shards slowed by 80 µs, 60% to one payee | 20,000 * | 18.0 ms | 18.1 ms (18.1 ms–18.1 ms) | 19.9 ms (19.5 ms–25.2 ms) | 28.2 ms | 18.1 ms | 76.958% | 3 |
| shards slowed by 80 µs, 60% to one split payee | 20,000 * | 272 µs | 2.1 ms (1.6 ms–2.4 ms) | 6.8 ms (6.8 ms–7.7 ms) | 10.0 ms | 2.0 ms | 0.000% | 3 |

\* In at least one run the sender itself was more than 1 ms late for one request in 1,000. Its delay counts as latency, so the real numbers are at most these.

Other measurements, medians:

| Configuration | Requests/s | busiestShardPercentBusy | busiestShardPercentOfMessages | bytesPerRequest | commitDelayP50Micros | commitDelayP99Micros | cores | fsyncP50Micros | fsyncP99Micros | fsyncsPerSecond | gcLongestMicros | gcPauses | keys | longestQueueMax | longestQueueP99 | machineCores | messagesPerSecond | shardBytes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| real shards, usual traffic | 20,000 | 1.70 | 16.80 | 14,777 | 6,479 | 8,339 | 2.38 | 624 | 1,742 | 166 | 26 | 37 | 1,483,716 | 39 | 1 | 3.53 | 57,420 | 78,218,736 |
| real shards, 60% to one payee | 20,000 | 1.90 | 25.80 | 15,023 | 6,406 | 7,733 | 2.34 | 590 | 1,303 | 167 | 26 | 36 | 1,463,890 | 49 | 1 | 2.65 | 57,369 | 66,231,256 |
| real shards, 60% to one split payee | 20,000 | 1.40 | 16.80 | 14,929 | 6,459 | 7,790 | 3.13 | 585 | 1,058 | 167 | 29 | 34 | 1,463,895 | 35 | 1 | 3.30 | 57,873 | 66,163,560 |
| shards slowed by 80 µs, usual traffic | 20,000 | 80.60 | 16.80 | 15,816 | 6,500 | 10,747 | 7.70 | 672 | 3,190 | 166 | 21 | 43 | 1,483,716 | 62 | 21 | 8.63 | 57,457 | 94,011,216 |
| shards slowed by 80 µs, 60% to one payee | 20,000 | 98.90 | 22.80 | 14,988 | 6,520 | 7,798 | 7.35 | 626 | 1,334 | 172 | 16 | 43 | 1,445,331 | 4,099 | 4,099 | 7.76 | 51,502 | 82,597,080 |
| shards slowed by 80 µs, 60% to one split payee | 20,000 | 80.50 | 16.80 | 15,810 | 6,479 | 7,938 | 7.65 | 633 | 1,600 | 167 | 15 | 40 | 1,463,895 | 87 | 19 | 8.18 | 57,926 | 82,109,752 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
