# Results: grpc

Made by `Report` from `runs.csv`. Each number is the median of the runs, in brackets the lowest and highest. Latency counts from the planned send time. Level: grpc.

| Configuration | Requests/s | p50 | p99 (min–max) | p99.9 (min–max) | max | inside p99 | fallbacks | runs |
|---|---|---|---|---|---|---|---|---|
| whole server | 1,000 | 274 µs | 727 µs (433 µs–2.1 ms) | 1.2 ms (892 µs–8.1 ms) | 8.2 ms | 115 µs | 0.000% | 5 |
| whole server | 5,000 | 187 µs | 524 µs (360 µs–1.1 ms) | 5.6 ms (1.0 ms–5.8 ms) | 11.4 ms | 75 µs | 0.000% | 5 |
| whole server | 10,000 | **overloaded** in 1 of 5 runs | | | | | | |
| whole server | 15,000 | **overloaded** in 2 of 5 runs | | | | | | |
| whole server | 20,000 | **overloaded** in 3 of 5 runs | | | | | | |

Other measurements, medians:

| Configuration | Requests/s | machineCores |
|---|---|---|
| whole server | 1,000 | 1.72 |
| whole server | 5,000 | 3.80 |

![Latency by request rate](charts/latency.svg)

![Latency by percentile](charts/percentiles.svg)

![p99 of each second, warm-up included](charts/over-time.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
