# PostgreSQL live relay baseline

What a `PostgresLiveRelay` costs the store's commits, and what the store's commits cost the relay: an opt-in measurement for
RFC 0015, section 8 ([#3458](https://github.com/llm4s/llm4s/issues/3458)), not a CI test. Use a disposable PostgreSQL
server. The runner uses the integration suite's connection settings, and creates and drops a schema of its own.

```sh
export POSTGRES_TEST_ENABLED=true POSTGRES_PASSWORD=postgres
sbt --server 'it/Test/runMain org.llm4s.agent.graph.postgres.PostgresLiveRelayBaseline 4 4 60'
```

The arguments are rounds, seconds a measurement, and commits a second. Eight threads commit an event of 4 KB each through a
`PostgresCheckpointer`, evenly spaced, while 0, 10, 50 and 200 runs stream through a sealed relay, 20 frames a second each,
as at the default `flushEvery`. A second relay receives them. Each round measures every load once. A line gives the commits'
latency, the frames published and received, and why any were dropped.

## Why the lock matters

A transaction that notifies takes one lock of the whole server as it commits. A checkpoint's commit notifies too, and holds
the lock while its WAL is flushed. The relay's transactions write nothing and have no flush to wait for, but wait their turn
behind the commits. So the time a flush takes decides how often the relay gets a turn.

A disk that other work shares made every number noise, so the server's data was on a RAM disk, and `commit_delay` (with
`commit_siblings = 0`) made each flush take a fixed time, slept while the lock is held. Compare runs with the same delay only.

## Measured baseline

Local results on 2026-12-24: PostgreSQL 17.10 (Homebrew), JDK 27, a Mac with other work running, 4 rounds of 4 seconds, 60
commits a second. Latencies are the median of the rounds' p50, then the lowest and highest. "One a transaction" is the same
relay changed to send each frame in a transaction of its own.

| `commit_delay` | Runs | Commit p50 (ms) | Frames received | Commit p50, one a transaction (ms) | Frames received, one a transaction |
| --- | ---: | ---: | ---: | ---: | ---: |
| 9 ms | 0 | 11.5 (11.1 to 13.2) | | 11.5 (11.2 to 16.6) | |
| 9 ms | 10 | 11.2 (11.1 to 13.3) | 100% | 11.4 (11.3 to 11.6) | 100% |
| 9 ms | 50 | 11.7 (11.1 to 12.7) | 100% | 11.3 (11.2 to 11.4) | 100% |
| 9 ms | 200 | 11.1 (10.7 to 11.3) | 100% | 11.4 (10.9 to 15.8) | 31% in one round, else 100% |
| 15 ms | 0 | 19.5 (18.7 to 133) | | 60.8 (24.8 to 133) | |
| 15 ms | 10 | 20.2 (17.7 to 79.9) | 100% | 43.5 (23.1 to 83.8) | 100% |
| 15 ms | 50 | 19.5 (18.8 to 28.3) | 100% | 27.5 (22.4 to 35.3) | 34% to 50% |
| 15 ms | 200 | 19.0 (17.9 to 43.3) | 100% | 33.2 (20.8 to 46.8) | 7% to 10% |

- The relay did not slow the commits at any load measured.
- Sending what waits in one transaction, as the relay does, delivered every frame. One frame a transaction did not.
- At 15 ms, 60 commits a second alone hold the lock for about 90% of the time, so their latency varies widely, with no relay
  too. Do not read a difference between the two latency columns into it: the machine was busier in the second run.

Not measured: a Linux host, PostgreSQL 16 or 18, a real slow disk, more than two processes, and several relays sending at
once.
