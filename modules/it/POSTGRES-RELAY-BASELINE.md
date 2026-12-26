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
as at the default `flushEvery`. No graph runs: one thread publishes the frames of all of them, evenly spaced, each
with one event of 400 characters, so each is one notification. A second relay receives them. Each round measures every load once. A line gives the commits'
latency, the frames published and received, and why any were dropped.

## Why the lock matters

A transaction that notifies takes one lock of the whole server as it commits. A checkpoint's commit notifies too, and holds
the lock while its WAL is flushed. The relay's transactions do not wait for a flush, but wait their turn
behind the commits. So the time a flush takes decides how often the relay gets a turn.

A disk that other work shares made every number noise, so the server's data was on a RAM disk, and `commit_delay` (with
`commit_siblings = 0`) made each flush take a fixed time, slept while the lock is held. Compare runs with the same delay only.

## Measured baseline

Local results on 2026-12-24: PostgreSQL 17.10 (Homebrew), JDK 27, a Mac with other work running, 4 rounds of 4 seconds, 60
commits a second. Each latency is the median of the four rounds, then the lowest and the highest of them. "A frame" is the
same relay changed to send each frame in a transaction of its own; "what waits" is the relay as it is. Every frame that was
not received was dropped by the sender for lack of room (`outbound_full`).

| `commit_delay` | In one transaction | Runs | Commit p50 (ms) | Commit p95 (ms) | Commit p99 (ms) | Frames received |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 9 ms | what waits | 0 | 11.4 (11.1 to 13.2) | 14.0 (11.9 to 15.0) | 15.9 (12.8 to 22.6) |  |
| 9 ms | what waits | 10 | 11.2 (11.1 to 13.3) | 12.7 (11.3 to 14.9) | 14.1 (11.7 to 15.7) | 100% |
| 9 ms | what waits | 50 | 11.7 (11.1 to 12.7) | 13.8 (11.5 to 41.5) | 17.7 (14.1 to 71.2) | 100% |
| 9 ms | what waits | 200 | 11.1 (10.7 to 11.2) | 11.7 (10.9 to 13.0) | 12.5 (11.0 to 17.3) | 100% |
| 9 ms | a frame | 0 | 11.5 (11.2 to 16.6) | 12.3 (12.0 to 81.1) | 13.0 (12.3 to 179) |  |
| 9 ms | a frame | 10 | 11.4 (11.3 to 11.6) | 12.0 (11.7 to 12.8) | 12.5 (11.9 to 15.7) | 100% |
| 9 ms | a frame | 50 | 11.3 (11.2 to 11.4) | 12.5 (12.0 to 13.2) | 14.1 (13.2 to 21.6) | 100% |
| 9 ms | a frame | 200 | 11.4 (10.8 to 15.8) | 12.8 (11.4 to 58.2) | 17.3 (11.8 to 83.5) | 31% to 100% |
| 15 ms | what waits | 0 | 19.4 (18.7 to 133) | 25.0 (24.2 to 186) | 26.0 (25.5 to 196) |  |
| 15 ms | what waits | 10 | 20.2 (17.6 to 79.8) | 25.7 (22.1 to 118) | 26.9 (23.1 to 121) | 100% |
| 15 ms | what waits | 50 | 19.5 (18.8 to 28.3) | 33.4 (23.5 to 44.9) | 35.9 (24.1 to 51.1) | 100% |
| 15 ms | what waits | 200 | 18.9 (17.9 to 43.3) | 25.2 (22.5 to 68.0) | 27.7 (23.5 to 77.2) | 100% |
| 15 ms | a frame | 0 | 60.8 (24.8 to 133) | 93.4 (33.0 to 169) | 101 (38.5 to 181) |  |
| 15 ms | a frame | 10 | 43.5 (23.1 to 83.8) | 70.7 (30.6 to 160) | 75.5 (32.9 to 291) | 100% |
| 15 ms | a frame | 50 | 27.5 (22.4 to 35.3) | 38.9 (31.3 to 52.2) | 43.8 (35.4 to 55.1) | 34% to 50% |
| 15 ms | a frame | 200 | 33.2 (20.8 to 46.8) | 47.1 (25.7 to 80.0) | 49.7 (27.0 to 84.5) | 7% to 10% |

- With the relay the median commit stayed within the range measured without it, at every load. The tails are too noisy to
  say.
- Sending what waits in one transaction, as the relay does, delivered every frame. One frame a transaction did not.
- At 15 ms, 60 commits a second alone hold the lock for about 90% of the time, so their latency varies widely, with no relay
  too. Compare a row with the one for 0 runs above it, not with the other relay's: the machine was busier then.

Not measured: a Linux host, PostgreSQL 16 or 18, a real slow disk, more than two processes, and several relays sending at
once.
