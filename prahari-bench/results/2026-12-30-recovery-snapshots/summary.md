# Results: recovery

Made by `RecoveryBenchmark` from `recovery.csv`. Seconds until the engine is ready: the median, in brackets the lowest and highest.

| Journal | Whole journal | With snapshots | Times faster | Runs |
|---|---|---|---|---|
| 6 hours | 7.60 (6.94–9.54) | 0.87 (0.78–0.89) | 8.7 | 3 |
| 12 hours | 14.25 (13.10–16.88) | 0.93 (0.87–1.10) | 15.3 | 3 |
| 24 hours | 24.32 (23.38–26.79) | 0.95 (0.94–1.08) | 25.6 | 3 |

![Time until ready by hours of journal](charts/recovery.svg)

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
