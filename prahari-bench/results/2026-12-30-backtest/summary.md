# Results: backtest

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: grpc.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| alone | 5,000 | 226 µs | 616 µs (581 µs–672 µs) | 5.2 ms (3.4 ms–14.0 ms) | 14.7 ms | 115 µs | 0.000% | 3 |
| with a back-test | 5,000 | 217 µs | 691 µs (428 µs–735 µs) | 4.9 ms (1.2 ms–7.3 ms) | 15.5 ms | 115 µs | 0.001% | 3 |

Other measurements, medians:

| Configuration | Requests/s | machineCores |
|---|---|---|
| alone | 5,000 | 6.22 |
| with a back-test | 5,000 | 5.72 |

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
