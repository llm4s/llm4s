# PostgreSQL run queue baseline

This is an opt-in measurement for [#3924](https://github.com/llm4s/llm4s/issues/3924), not a CI test.
Use a disposable PostgreSQL database. The runner uses the integration suite's connection settings and
creates and drops an isolated schema.

```sh
export POSTGRES_TEST_ENABLED=true POSTGRES_PASSWORD=postgres
sbt --server 'it/Test/runMain org.llm4s.agent.graph.postgres.PostgresRunQueueBaseline Wide 50000 100 1 20000'
sbt --server 'it/Test/runMain org.llm4s.agent.graph.postgres.PostgresRunQueueBaseline Deep 55000 100 1 20000'
sbt --server 'it/Test/runMain org.llm4s.agent.graph.postgres.PostgresRunQueueBaseline Mixed 50000 100 4 20000'
```

The arguments are workload, open entries, measured rounds, workers, and historical closed entries. Wide has one entry per thread.
Deep puts 5,000 entries at the highest priority on its first thread, followed by one entry per thread.
Mixed uses four entries per thread. Each run distributes threads over 20 tenants and three priorities, analyzes the seeded table, and
discards the first take-and-close round. Takes run concurrently within each round; closes run serially.

Compare commits using the same database version, hardware, workload, and worker count. Report sample
counts alongside p50, p95, and p99. Enqueue includes fixture insertion; take includes candidate selection,
locking, and lease creation; close includes lease completion. History seeding is outside the timings.
The ranked candidate plan is captured once before the warmup round. The runner measures synchronized
batches against a shrinking backlog, not steady-state throughput. Tenant rotation can change which
head ranks first, including on the Deep workload. These results are not exact reproductions of the
issue's SQL-only measurements. No timing threshold gates CI.

## Measured baseline

Local results on commit `1ed6f9eae`, PostgreSQL 18.7 (Homebrew), and JDK 21.
The query plan timings are for selecting the first 16 candidates, not for leasing them.

| Workload | Ranked query (ms) | Shared buffer hits | Take samples | Take p50 / p95 / p99 (ms) | Enqueue p95 (ms) | Close p95 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Wide | 803.03 | 800,343 | 100 | 739.99 / 766.79 / 779.08 | 1.33 | 1.45 |
| Deep | 604.15 | 601,033 | 100 | 751.81 / 774.29 / 791.44 | 2.45 | 1.44 |
| Mixed | 238.57 | 156,666 | 400 | 293.95 / 348.28 / 391.27 | 0.54 | 1.12 |

Wide and Deep each report p99 from 100 takes. Treat those tail estimates as indicative, not precise.
Mixed has fewer distinct open threads than Wide despite the same number of entries, and uses four workers.
Do not read its lower latency as a concurrency speedup. These are local baselines, not a direct
comparison with PostgreSQL 16 or the proposed scheduler.

Run the existing contract separately for ordering, paging, lease expiry, and contention:

```sh
sbt --server 'it/testOnly *PostgresRunQueueContractSpec'
```
