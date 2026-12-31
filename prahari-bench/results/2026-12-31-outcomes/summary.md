# Results: outcomes

Made by `OutcomeBenchmark` from `outcomes.csv`. Milliseconds from sending an outcome to Kafka until the first decision that knows it: the median of the runs, in brackets the lowest and highest. The sender collects messages for up to 5 ms, and that is part of it.

| Outcomes per second | p50 | p99 | Longest | Runs |
|---|---|---|---|---|
| 100 | 7.0 (6.9–8.0) | 9.1 (8.8–10.2) | 9.4 (9.1–14.3) | 3 |
| 1,000 | 5.1 (5.0–5.9) | 8.6 (7.9–9.9) | 10.4 (8.9–20.0) | 3 |
| 5,000 | 5.8 (5.7–6.1) | 9.6 (9.1–15.1) | 10.8 (10.3–16.8) | 3 |

Many outcomes at once, as after a pause of the feed: **38,176 per second** (37,991–38,259).

Machine: [env.txt](env.txt). Again: [reproduce.sh](reproduce.sh).
