# Results: micro-benchmarks (JMH)

From `results.json`. The error is the 99.9% confidence interval of JMH.

| Benchmark | Variant | Time per call | Error | Bytes per call |
|---|---|---|---|---|
| CounterTableBenchmark.payeeTableWithDistinct | 10000 | 60.3 ns | ± 2.2 ns | 0 |
| CounterTableBenchmark.payeeTableWithDistinct | 200000 | 166 ns | ± 5.4 ns | 0 |
| CounterTableBenchmark.userTable | 10000 | 100 ns | ± 7.8 ns | 0 |
| CounterTableBenchmark.userTable | 200000 | 268 ns | ± 49.6 ns | 0 |
| DistinctBenchmark.payment | 10 | 27.9 ns | ± 4.9 ns | 0 |
| DistinctBenchmark.payment | 1000 | 27.9 ns | ± 7.2 ns | 0 |
| DistinctBenchmark.payment | 9999 | 39.3 ns | ± 18.4 ns | 0 |
| RuleBenchmark.compileTenRules |  | 75,571 ns | ± 7,380 ns | 90,729 |
| RuleBenchmark.compileTwoHundredRules |  | 1,139,775 ns | ± 520,121 ns | 1,626,144 |
| RuleBenchmark.evaluateTenRules |  | 163 ns | ± 64.1 ns | 105 |

How long a caller waits for another thread that only answers (the `ask` methods, sampled):

| Callers | Queue | p50 | p99 | p99.9 |
|---|---|---|---|---|
| 4 | ARRAY_BLOCKING | 3.2 µs | 188.9 µs | 1,698.7 µs |
| 4 | JCTOOLS | 0.4 µs | 0.8 µs | 20.9 µs |
| 4 | PRAHARI_RING | 0.4 µs | 0.8 µs | 40.4 µs |
| 1 | ARRAY_BLOCKING | 0.3 µs | 2.5 µs | 22.6 µs |
| 1 | JCTOOLS | 0.2 µs | 0.4 µs | 16.1 µs |
| 1 | PRAHARI_RING | 0.3 µs | 0.5 µs | 19.7 µs |

Messages moved through a queue of 1,024 places (`polled`, millions per second):

| Benchmark | Queue | Messages | Error |
|---|---|---|---|
| QueueBenchmark.fourProducers | ARRAY_BLOCKING | 8.4 | ± 1.5 |
| QueueBenchmark.fourProducers | JCTOOLS | 16.1 | ± 2.1 |
| QueueBenchmark.fourProducers | PRAHARI_RING | 16.4 | ± 2.1 |
| QueueBenchmark.oneProducer | ARRAY_BLOCKING | 7.2 | ± 1.6 |
| QueueBenchmark.oneProducer | JCTOOLS | 19.7 | ± 15.5 |
| QueueBenchmark.oneProducer | PRAHARI_RING | 30.1 | ± 6.4 |
