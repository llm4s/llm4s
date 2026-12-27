---
layout: page
title: "RFC 0015: A relay for live events across instances"
description: "LiveRelay, an @Experimental SPI in llm4s-agent, a GraphRuntime parameter and a LiveEvent ReadWriter: a run's text reaches other instances, never stored."
parent: RFCs
grand_parent: Reference
nav_exclude: true
type: project
module: llm4s-agent
---

# RFC 0015: A relay for live events across instances

- **Status:** Accepted (2026-12-22), with the two amendments under [Decisions](#decisions); slices R1 to R4
  implemented for 1.2.0
- **Author(s):** @Somay-kousis
- **Tracking issue:** [#3458](https://github.com/llm4s/llm4s/issues/3458)
- **Pull request:** [#4006](https://github.com/llm4s/llm4s/pull/4006); the design is [#3534](https://github.com/llm4s/llm4s/pull/3534),
  [`docs/superpowers/specs/2026-12-03-live-event-relay-design.md`][design]

## Summary

A subscriber on one instance sees the text, reasoning and tool calls of a run that executes on another instance over
the same store, without any of that content being stored. The [design] (#3534) settles ordering, gaps, sealing and the
PostgreSQL transport, and splits the work into slices R0 to R4. This RFC is slice R0. It decides only what the RFC
process asks for (`docs/rfcs/README.md`, "When an RFC is required": a new or changed public type or member of a Frozen
module, `@Experimental` included):

1. **A new SPI in `llm4s-agent`**: `LiveRelay`, with its data types `RelayFrame`, `RelayBody`, `RelayRoute`,
   `RelayOrigin`, `RelaySettings` and `RelaySubscription`, and the in-process `InMemoryLiveRelay` (slice R1).
2. **A changed public constructor**: `GraphRuntime` gains a last, defaulted `relay` parameter (slice R1).
3. **New public members**: a `ReadWriter[LiveEvent]`, since a frame carries live events, and a
   `RuntimeConfigLoader.runtime(checkpointer, relay)` overload (slice R1).
4. **Documented behaviour of existing types**: what `StreamEvent.LiveGap` counts for a relayed run, and the weaker
   upper bound a relayed live event has against durable events.

`EncryptingLiveRelay` (slice R2) is a new type in the same module and is listed here too. `PostgresLiveRelay` and
`RelayProtection` (slice R3) are in the Beta `llm4s-agent-checkpoint-postgres` and need no RFC; they are described
because the SPI is shaped by them.

## Motivation

A queued run is executed by whichever worker leases it (`AgentWorker.scala:799-813` on main), so no load balancer can
route a client to the instance running it. Today a subscriber on another instance gets the durable events, through the
store watch, and none of the live ones: `GraphRuntime`'s Scaladoc says "Live progress events are never stored, so
another runtime's do not arrive" (`GraphRuntime.scala:232-233`), and the streaming guide says the same
(`streaming.md`, "Subscriptions across runtimes"). Since 1.1.0 the AG-UI module follows a queued run at durable fidelity
only: `AguiRun.follow` sends no text, reasoning or tool call events, "which are never stored"
(`AguiRun.scala:69-74`), and the example service's `GET /agui/runs/{entryId}` documents the same
(`AguiRoutes.scala:35-37`). A chat UI that shows nothing until the turn ends is the gap #3458 names.

Storing live events is not an option: the content rule keeps them out of every store (`streaming.md`, "Durable vs
live, and the content rule"), and the Stage 5 anti-goals allow no broker beyond the one database
(`docs/superpowers/specs/2026-10-20-stage-5-production-design.md:65-66`).

## Detailed design

All the new types are in `llm4s-agent`, package `org.llm4s.agent.graph` unless named otherwise, and all are
`@Experimental`, companions included. The module gains no dependency.

### 1. The SPI

```scala
@Experimental
trait LiveRelay:
  /** Bounds every runtime sharing this relay applies alike: frame size, flush, hold, age. */
  def settings: RelaySettings
  /** Never blocks and never throws into the run: a frame that cannot be queued or sent is dropped and counted. */
  def publish(frame: RelayFrame): Unit
  /** `onFrame` runs on the relay's listener thread and must hand off and return at once. */
  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription]
  def close(): Unit

@Experimental
object LiveRelay:
  /** Publishes nothing and delivers nothing: the default, with which a runtime behaves as today. */
  val none: LiveRelay

@Experimental
trait RelaySubscription:
  def cancel(): Unit

@Experimental
final class InMemoryLiveRelay(settings: RelaySettings = RelaySettings.default) extends LiveRelay
```

**Why an SPI passed to the runtime, not a store capability.** Durable events cross runtimes because the store holds
them. Live events must not be stored, so their transport is not part of the `Checkpointer` contract, and a store
wrapper (`EncryptingCheckpointer`, `MeteredCheckpointer`) does not have to forward it. A separate value is also opt-in
per runtime: a batch worker nobody watches need not publish.

**Why settings on the relay.** Two runtimes that share one relay must agree on frame size and hold bounds; settings on
`GraphRuntime` would let them disagree ([design], decision 1).

**Why `subscribe` per thread, given one PostgreSQL channel per schema.** The SPI does not say how a transport
multiplexes. `PostgresLiveRelay` listens on one channel and drops frames whose route it does not follow before opening
them; a transport with per-topic channels (a service mesh, a bring-your-own broker) can subscribe per thread.

The implementer's contract, which `LiveRelayContract` in `llm4s-agent-testkit` will check (slice R1): `publish` returns
without waiting on the network; a frame published is delivered to every live subscription of its route at most once;
**frames of one publisher arrive in the order it published them**, with none promised across publishers; `onFrame` is
never called after `cancel` returns; a failure is a drop, never an exception into the caller.

The order rule is required, not a nicety: a receiver refuses a frame whose `relaySeq` is not above the last it saw for
the claim (section 7, "Replay"), so a transport that reorders one publisher's frames would turn text into a `LiveGap`.
A transport that cannot keep the order reorders before calling `onFrame` or does not implement `LiveRelay`.
`InMemoryLiveRelay` delivers in publish order; `PostgresLiveRelay` sends one publisher's frames on one autocommit
connection, which PostgreSQL delivers in commit order (section 8). `LiveRelayContract` publishes a run of frames from
one publisher and checks they arrive in order.

### 2. Frames

```scala
// 16 lower-case hex digits: the first 64 bits of SHA-256 of the thread id's UTF-8 bytes
@Experimental opaque type RelayRoute = String
@Experimental object RelayRoute:
  def of(threadId: ThreadId): RelayRoute
  def parse(hex: String): Result[RelayRoute]           // a transport reading a route off the wire: 16 hex digits
  extension (route: RelayRoute) def value: String
  given ReadWriter[RelayRoute]                         // a JSON string

// a runtime's random id, drawn when it is built; a runtime drops its own frames
@Experimental opaque type RelayOrigin = String
@Experimental object RelayOrigin:
  def random(): RelayOrigin                            // 128 random bits, hex
  def parse(value: String): Result[RelayOrigin]
  extension (origin: RelayOrigin) def value: String
  given ReadWriter[RelayOrigin]

// what a transport carries: a route in plain and an envelope, a RelayBody as JSON, sealed whole under R2
@Experimental final case class RelayFrame private (route: RelayRoute, envelope: ujson.Value)     // growth-prone
@Experimental object RelayFrame:
  def apply(route: RelayRoute, envelope: ujson.Value): RelayFrame
  given ReadWriter[RelayFrame]

@Experimental final case class RelayBody private (
  threadId: ThreadId,
  tenantId: Option[TenantId],
  token: FencingToken,      // the publishing run's claim
  origin: RelayOrigin,
  relaySeq: Long,           // 1, 2, ... per claim: a replayed frame is refused
  sentAt: Instant,          // the publisher's clock: a frame older or newer than maxAge is refused
  afterSeq: Long,           // the hub's hand-over mark for the thread when the frame opened
  firstIndex: Long,         // live events the run published under the claim before this frame's first, drops included
  last: Boolean,            // the frame closed at the run's terminal hand-over
  events: Vector[LiveEvent]
)                                                                                                  // growth-prone
@Experimental object RelayBody:
  def apply(threadId: ThreadId, tenantId: Option[TenantId], token: FencingToken, origin: RelayOrigin, relaySeq: Long,
            sentAt: Instant, afterSeq: Long, firstIndex: Long, last: Boolean, events: Vector[LiveEvent]): RelayBody
  given ReadWriter[RelayBody]                          // needs ReadWriter[LiveEvent], section 4

@Experimental final case class RelaySettings private (
  maxFrameBytes: Int,               // 4 KiB
  flushEvery: FiniteDuration,       // 50 ms
  outboundFrames: Int,              // 1024
  holdFor: FiniteDuration,          // 2 s
  maxAge: FiniteDuration,           // 30 s, clock skew included
  maxEventBytes: Int                // 256 KiB
)                                                                                                  // growth-prone
```

All three case classes follow RFC 0002 (a private constructor, a companion `apply`, `with*` setters, no public
`copy`), and RFC 0003 for times. `RelayFrame` and `RelayBody` get public `apply`s and `ReadWriter`s, and
`RelayRoute` and `RelayOrigin` a `parse`, a `value` and a `ReadWriter`, so a transport in another module can build,
carry and read a frame: `PostgresLiveRelay` writes the route into its part header and parses it back. `ThreadId`,
`TenantId` and `FencingToken` already have codecs. `RelayOrigin.random` is for a transport's tests and for
`GraphRuntime`, which draws one per runtime. `RelaySettings` follows `WatchPolicy`
(`WatchPolicy.scala:53-62`): `apply` throws `IllegalArgumentException` for a value out of range, `of` returns a
`Result`, and `default` holds the values above. The `of` form is this RFC's addition to the [design], for settings read
from untrusted configuration. It holds only what every transport needs: the PostgreSQL relay's queue guard and silence
warning are settings of `PostgresLiveRelay` (section 8).

`RelayRoute.of` hashes with core's `org.llm4s.util.Hex.sha256` (`Hex.scala:13-16`, `private[llm4s]`, shared since
#3928), as the PostgreSQL store's notification payload does (`ChangeNotifier.scala:264`, `.take(16)`). The route
carries nothing of the thread; two threads whose routes collide only make each receiver open and drop the other's
frames.

### 3. The `GraphRuntime` parameter

```scala
@Experimental
final class GraphRuntime(
  checkpointer: Checkpointer,
  clock: Clock = Clock.systemUTC(),
  claims: ClaimPolicy = ClaimPolicy.default,
  watch: WatchPolicy = WatchPolicy.default,
  relay: LiveRelay = LiveRelay.none          // new, last, defaulted
):
  // new: keeps the 1.1.0 four-argument constructor in the bytecode, for code compiled against it
  def this(checkpointer: Checkpointer, clock: Clock, claims: ClaimPolicy, watch: WatchPolicy) =
    this(checkpointer, clock, claims, watch, LiveRelay.none)
  // unchanged: the three-, two- and one-argument overloads (GraphRuntime.scala:257-268)
```

A runtime with a relay other than `LiveRelay.none` publishes the live events its own runs send
(`hub.live`, `GraphRuntime.scala:4260-4261`) and merges relayed frames into its subscriptions to the thread.
`GraphRuntime.inMemory` keeps its signature; a test that wants a relay builds the runtime with `new`.

**A relay needs the store watch.** A receiver holds each relayed frame until it has delivered the durable events up to
the frame's `afterSeq`, and only the store watch brings another runtime's commits in steady state. So building a
`GraphRuntime` with a relay other than `LiveRelay.none` and a watch that is not enabled (`!watch.enabled`, which
`WatchPolicy.disabled` is one case of: `WatchPolicy(enabled = false, ...)` is another) throws
`IllegalArgumentException` naming both settings, as `WatchPolicy.apply` does for a bad interval
(`WatchPolicy.scala:53-57`). The check is per runtime because the watch is fixed per runtime, and fails at startup
rather than on every relayed subscription. This is the rule the review of #3534 asked for.

**Configured runtimes.** `RuntimeConfigLoader.runtime(checkpointer)` (`RuntimeConfigLoader.scala:43-50`,
`@Experimental`, returns `Result`) builds its runtime from `llm4s.agent.runtime`'s claims and watch, with no relay. R1
adds an overload, `runtime(checkpointer: Checkpointer, relay: LiveRelay): Result[GraphRuntime]`, which returns a
`Left(ConfigurationError)` naming `llm4s.agent.runtime.watch.enabled` when the configured watch is off and the relay
is not `LiveRelay.none`, instead of throwing. The relay itself stays a value, not a config key: it holds connections
and keys.

`Agent` needs no change: `AgentBuilder.withRuntime` (`@Experimental`) already takes the runtime, so an application
passes `new GraphRuntime(store, relay = relay)` to it.

### 4. A `ReadWriter` for `LiveEvent`

```scala
@Experimental
object LiveEvent:
  def apply(...): LiveEvent                               // unchanged (RunEvent.scala:446-457)
  given ReadWriter[LiveEvent]                              // new
```

`LiveEvent` has none on main (`RunEvent.scala:425-457`); `EventRecord` has one (`RunEvent.scala:347`) and
`FencingToken` one (`GraphIds.scala:195`). The codec writes the eight fields by name, `token` as a number and
`payload` as the JSON value it is. It is a given in the companion, not a wildcard-importable implicit (RFC 0004);
upickle and ujson are already allowed in frozen signatures (`project/StabilityTiers.scala:333-345`).

This is not a published wire format. A frame is never persisted, and a receiver drops and counts a frame it cannot
decode, as one it cannot open. Instances of different llm4s versions on one channel (a rolling upgrade) can lose live
detail across the version line, never a durable event; the documented upgrade is a full stop anyway
([Upgrades](../guide/agents/multiple-machines#upgrades)).

### 5. The ordering contract, and what the docs say

The local promise is that a live event is delivered "after the durable events committed before it and before those
committed after it" (`GraphRuntime.scala:379-381`). A relayed event keeps the first half and not the second:

- **Lower bound, kept.** A relayed event is never delivered before the durable events committed before it was sent.
  The publisher closes its open frame at every hand-over of a commit on the thread, so no frame straddles a commit,
  and stamps each frame with `afterSeq`. The receiver holds a frame until its subscription's replay is done and it has
  delivered the durable events up to `afterSeq`. Live events get no `seq`: they are not in the log, and two runtimes
  would race for numbers.
- **Upper bound, weaker.** A relayed event can be delivered after durable events committed after it, when the next
  commit reaches the receiver through the store watch before the frame does. It is delivered late, in its frame's
  order, not dropped: dropping would cost text at every superstep.
- **The terminal event waits, bounded.** A subscription that has accepted a frame of a claim holds that run's terminal
  durable event until the claim's `last` frame is delivered, at most `RelaySettings.holdFor`. Past that the terminal
  event is delivered.
- **Nothing of a claim after its terminal event.** Once a subscription has delivered a claim's terminal durable event
  (`RunCompleted`, `RunSuspended`, `RunFailed`, `RunCancelled`, `RunTimedOut`), every later frame of that claim is
  dropped and counted (`reason="hold_expired"`), whatever its `afterSeq` or `last`, and with no `LiveGap` after it.
  "Later" means taken off the subscription's inbox after the terminal event was delivered, whenever it arrived.
  Without this rule the weaker upper bound reaches past the run's end: a short run's only frame, closed `last = true`
  at the terminal hand-over and sent from the outbound thread, can lose the race to the terminal commit's `NOTIFY`
  (`PostgresCheckpointer.scala:306`); the subscription has then accepted no frame of the claim, so nothing holds the
  terminal event, and the frame (token at the bar, `afterSeq` delivered) would be shown after `RunCompleted`. The
  same holds for a frame that is not `last` and arrives after `holdFor` expired. The AG-UI mapper ignores events after
  its end (`AguiMapper.scala:33-34`), but a plain `subscribe` and the fs2, ZIO and Pekko streams built on it would show
  them. The subscription keeps the ended claims beside its bar, for as long as it lives: one subscription follows one
  thread, so the set is per thread, keyed by the claim's token (thread and token, since a token is unique only within
  its thread). The
  cost: such a run's text is lost to that subscriber, counted, and the answer is in the result and the closing
  checkpoint. Holding every terminal event for `holdFor` in case a frame comes would delay every run's end on a
  runtime with a relay, including runs whose runtime publishes nothing.
- **The claim bar.** Each subscription keeps the highest `FencingToken` among the durable events it has delivered,
  raised only by durable events, never by a frame, and drops a relayed event whose token is below it when offered.
  A subscription whose replay delivered nothing (one made at the tip, `afterSeq` at the thread's last event) seeds
  its bar by reading the thread's last event once, on its dispatcher thread (one `eventsAfter` call), so it does not
  start with no bar and accept a lost claim's frames until the next commit. If the event it reads is a terminal event,
  its claim is recorded as ended too, so a subscription made just after a run ended drops that run's pending `last`
  frame instead of showing live text with no terminal event after it. The bar lives on the subscription and
  ends with it; a runtime restart starts every subscription from its replay again.
  This is the cross-runtime form of the `current()` check `EventHub.live` makes in process (`EventHub.scala:535-539`):
  today only a run's own observer filters by claim (`superseded`, `EventHub.scala:695`; `offerLive`, `:933-946`), and
  a thread-scoped `subscribe` (`GraphRuntime.scala:400`, which reaches the hub at `:457`) has no filter. A worker
  that lost its lease cannot stream into the next run, and a forged frame with a huge token cannot silence the thread.

R1 adds these tests to the [design]'s R1 list, for rules this RFC adds or restores:

- A run whose only frame is `last = true` and reaches the receiver after its `RunCompleted` (the frame withheld until
  the terminal event is delivered): the subscriber sees no live event after `RunCompleted`, and
  `llm4s.relay.dropped{reason="hold_expired"}` counts the frame's events. The same with a frame that is not `last`,
  released after `holdFor` expired.
- A subscription made at the tip, whose replay delivers nothing, with a lost claim's frame (token below the thread's
  last event's) arriving before any commit: refused as superseded, from the seeded bar. And one made at the tip just
  after a run ended (`afterSeq` at its `RunCompleted`), then that run's withheld `last` frame released: dropped as
  `hold_expired`, no live event delivered.
- `LiveRelayContract`: frames of one publisher arrive in publish order, for `InMemoryLiveRelay` and every transport
  that runs the contract.
- `RuntimeConfigLoader.runtime(checkpointer, relay)` with `watch.enabled = false` configured: a `Left` naming the key,
  no exception; with `LiveRelay.none`, the runtime as today.

Slice R1 changes these docs, with the code that makes them true:

- `GraphRuntime`'s class Scaladoc (`:228-233`) and `subscribe`'s (`:370-381`), and `streaming.md`, "Subscriptions
  across runtimes" and "Ordering across runtimes": with a relay, another runtime's live events do arrive; the lower
  bound holds, the upper bound is the weaker one above, and "Ordering across runtimes" still holds for durable events
  only. A consumer that needs one order across runtimes still orders `Durable` records by `seq`.
- `StreamEvent.LiveGap`'s Scaladoc (`RunEvent.scala:395-401`), proposed text: "`dropped` live events were discarded
  at this point: because the subscriber's queue was full, or, for a run on another runtime reached through a
  `LiveRelay`, because they were lost on the way. A subscription that joins a relayed run mid-run gets one first, for
  the events it missed, where a late local subscription misses them silently. Inside a `Nested`, `0` means ...
  (unchanged)."

### 6. Gaps and backpressure

Locally, a slow listener loses live detail, never the turn (`streaming.md`, "Falling behind"). The relay keeps that
rule at every hop:

- **Publisher.** `publish` hands a frame to a bounded outbound queue (`outboundFrames`) drained by one thread per
  relay. A frame that does not fit or fails to send is dropped; the next frame's `firstIndex` counts its events. The
  run never sees either.
- **Receiver.** `onFrame` copies the frame into a bounded per-thread inbox and returns; a full inbox drops it, counted.
  Per claim, a subscription keeps `accounted`, the events it has delivered or already reported; a frame with
  `firstIndex > accounted` is preceded by `LiveGap(firstIndex - accounted)`, an event count as `LiveGap` defines it.
  `LiveGap` carries an `Int` and `firstIndex` is a `Long`, so a gap is capped at `Int.MaxValue`. Events of a frame
  refused as superseded are accounted with no `LiveGap`, so a lost claim's events never show as a gap in the new run.
- **Trailing loss.** A `last` frame that never arrives leaves the events after the last frame received uncounted.
  Any frame of a claim, `last` or not, that arrives after the subscription delivered the claim's terminal event (held
  until `holdFor` expired, or never held because no frame of the claim had been accepted) is dropped and counted
  (`reason="hold_expired"`), with no `LiveGap` after a terminal event (section 5). The final answer is in the
  `AgentResult` and the closing checkpoint.
- **Relay down.** Subscriptions keep their durable events from the watch; the next frame after reconnecting shows the
  gap. Nothing falls back to polling for content, since nothing is stored.

Not a `LiveGap(0)` on reconnect: `0` already means a nested child's events were unreachable
(`RunEvent.scala:395-399`).

### 7. Content and tenancy on the wire

- **In plain**: only the route and, under `Sealed`, the key id the envelope names (and on PostgreSQL a part header,
  section 8). The tenant and thread ids are inside the envelope.
- **Sealing** (slice R2): `EncryptingLiveRelay(inner, keys, settings)` in `org.llm4s.agent.encryption`, beside
  `EncryptingRunQueue`, seals the whole envelope with the store's AES-256-GCM cipher (`PayloadCipher`,
  `PayloadCipher.scala:31`, keyed per thread by `ofThread`, `:121`), bound to the place `relay / <threadId>`. Every
  field of `RelayBody` is under the tag, so a forged or altered frame is refused, and `PayloadCipher` stays
  `private[encryption]`. A frame names its key id, so a retired key needs only to stay readable through
  `EncryptionKeySource.key(keyId)` (`EncryptionKeySource.scala:31`) for `maxAge`; nothing is stored, so nothing is
  rewrapped.
- **Tenancy.** A relayed event reaches only subscriptions to its thread, each tenant-checked at subscribe and screened
  on every durable event as today (`GraphRuntime.scala:387-398`); a frame whose `tenantId` is not the subscription's
  is dropped and counted (`reason="tenant"`).
- **Replay.** A frame whose `relaySeq` is not above the last seen for its claim is refused; one with `sentAt` more than
  `maxAge` from the receiver's clock is refused, so hosts need clocks within `maxAge` (NTP). Inside `maxAge`, a sealed
  frame replayed to a receiver with no state for its claim can only repeat that run's own recent text.
- **Retention.** llm4s keeps nothing: the outbound queue, the inbox and the hold are memory, bounded.
- **No content in telemetry.** Metrics `llm4s.relay.published`, `.received`, `.dropped` and `.rejected` (with a
  `reason`), `.silent`, and the outbound queue depth; no thread, run or tenant id as a label.

### 8. PostgreSQL `LISTEN`/`NOTIFY` (slice R3, Beta module)

```scala
// llm4s-agent-checkpoint-postgres
enum RelayProtection:
  case Sealed(keys: EncryptionKeySource, settings: EncryptionSettings)
  case Plaintext
object PostgresLiveRelay:
  def open(jdbcUrl: String, user: String, password: Secret, protection: RelayProtection,
           config: PostgresCheckpointerConfig = PostgresCheckpointerConfig.default,
           settings: RelaySettings = RelaySettings.default,
           postgres: PostgresRelaySettings = PostgresRelaySettings.default,
           metrics: MetricsCollector = MetricsCollector.noop): Result[LiveRelay]

final case class PostgresRelaySettings private (
  queueGuard: Double,               // 0.25 of PostgreSQL's notification queue
  silenceWarn: FiniteDuration       // 60 s
)                                                                                                  // growth-prone
```

`RelayProtection` has no default: a deployment names `Plaintext` to send content in the clear, as an AG-UI server names
`AguiScope.Unscoped`. One channel per schema, `llm4s_live_<schema>` (hashed past 63 bytes, by
`ChannelListener.channelFor`, as the store's is), on two dedicated connections outside the store's pool: one listens, one sends in
autocommit.

What the PostgreSQL documentation says, and what the relay does about it (checked 2026-12-15 against the
[`NOTIFY` page](https://www.postgresql.org/docs/current/sql-notify.html) of PostgreSQL 19, the same text in
[PostgreSQL 16's](https://www.postgresql.org/docs/16/sql-notify.html), and
[`max_notify_queue_pages`](https://www.postgresql.org/docs/17/runtime-config-resource.html) in PostgreSQL 17):

- **Payload.** "In the default configuration it must be shorter than 8000 bytes." A frame over 7000 bytes after
  sealing and encoding is split into parts, sent in order; each part's plain header is the route, a random 64-bit
  group id per frame and `i of n`. A group not complete within `holdFor` is dropped. One event over `maxEventBytes` is
  not sent and is counted in the next `firstIndex`.
- **Order.** Notifications of one transaction arrive in the order sent, and those of different transactions in commit
  order. One connection sends a relay's parts, so one publisher's parts arrive in order; nothing is promised across
  publishers, and nothing needs to be. Identical payloads in one transaction are folded into one; each part's header
  differs, so none are.
- **Queue size.** The queue is "8GB in a standard installation" and is cluster-wide. From PostgreSQL 17 its size is
  `max_notify_queue_pages` (default 1048576 pages of 8 KB, set at server start); PostgreSQL 16's documentation names
  no setting. "If this queue becomes full, transactions calling `NOTIFY` will fail at commit": the store's own commit
  hint is a `NOTIFY` inside each checkpoint commit (`PostgresCheckpointer.scala:306`, `:847-848`), so relay traffic
  filling the queue would fail commits. The sender therefore reads `pg_notification_queue_usage()` ("the fraction of
  the queue that is currently occupied") at most once a second and drops frames, counted, above `queueGuard` (0.25).
- **The commit lock.** A transaction that sent a `NOTIFY` takes one lock for the whole cluster as it commits and holds
  it until the commit is complete
  ([pgsql-hackers](https://www.postgresql.org/message-id/54e97953-34e2-4400-8ae1-8128671df3a0%40app.fastmail.com)), so
  such commits run one at a time, and every checkpoint commit takes the same lock for its hint. A checkpoint holds it
  across its WAL flush. The relay's transactions do not: one that only notifies has written no WAL when it commits, and
  `RecordTransactionCommit` waits for a flush only `if ((wrote_xlog && markXidCommitted && ...` (`xact.c`, read in the 16, 17 and
  18 stable branches on 2026-12-24; this RFC first said that each part holds the lock for a flush). So the relay hardly
  delays the store, but the store delays the relay, whose every transaction waits behind the commits before it. With a
  transaction for each part, a server that takes long to flush lets through little more than a part for each commit,
  and frames are lost. The relay therefore sends what waits in one transaction, up to 256 parts. It sets no
  `synchronous_commit`, which changes nothing for it, and `flushEvery` keeps its default. The measurements are in
  `modules/it/POSTGRES-RELAY-BASELINE.md`.
- **A stalled listener.** "No cleanup can take place if a session executes `LISTEN` and then enters a transaction for
  a very long time." The listener connection never opens a transaction, and `onFrame` never blocks it.
- **Silent failures.** A hot standby refuses `LISTEN` and `NOTIFY`
  ([26.4.1](https://www.postgresql.org/docs/current/hot-standby.html)); a pgjdbc multi-host URL that fails over loses
  what was in flight; behind a transaction-pooling PgBouncer, `LISTEN` succeeds and nothing arrives
  (`postgres-checkpointer.md:82`). So each instance checks its own echo, and warns, at most once a minute, after
  `silenceWarn` with frames published and none of its own received.

Slice R3 checks the queue facts again against the server version its `modules/it` tests run.

## Alternatives

- **Redis or another broker** (LangGraph Platform streams through Redis pub/sub beside Postgres). One more service to
  run, secure and monitor, which the Stage 5 anti-goals rule out. An application that has one can implement
  `LiveRelay` over it; the SPI is what makes that possible. Rejected as the shipped transport.
- **A `Checkpointer` method**, as `awaitEventsAfter` is. Every store and wrapper would carry a transport for data it
  must never store, and a store without one would have to refuse it. Rejected.
- **A relay table with a short TTL, or polling it.** Stores content, which the content rule forbids, and polling adds a
  read per subscription per interval. Rejected.
- **Polling the store for durable events only** (what `AguiRun.follow` and `RunSubmitter.follow` do today). Keeps
  queued runs without text. Kept as the default: the relay is opt-in.
- **Run where the connection is**, routing clients to the worker (sticky sessions, a mesh). A queued run is leased by
  any worker; routing is the HTTP server project's concern, and a mesh could implement `LiveRelay` itself.
- **A `seq` on live events.** They are not in the log, and two runtimes would race for numbers. Rejected for
  `afterSeq`.
- **Drop late frames as a gap**, keeping the local upper bound. Loses text whenever a commit's notification wins the
  race. Rejected for the weaker bound.
- **One channel per thread.** `LISTEN`/`UNLISTEN` churn on one connection, and a channel name that carries the thread;
  design record 4.51 rejected it for the store's notifications. Rejected; the cost is fan-out.
- **Plaintext by default on PostgreSQL**, with a warning in the guide. Any role that can connect can `LISTEN` and
  `pg_notify`. Recommended against (decision 2).

## Compatibility impact

- **Modules and tiers:** `llm4s-agent` (Frozen): new `@Experimental` types (`LiveRelay`, `RelaySubscription`,
  `RelayFrame`, `RelayBody`, `RelayRoute`, `RelayOrigin`, `RelaySettings`, `InMemoryLiveRelay`,
  `EncryptingLiveRelay`), a new parameter and constructor on `GraphRuntime` (`@Experimental`), a new `runtime`
  overload on `RuntimeConfigLoader` (`@Experimental`), and a new given on
  `LiveEvent`'s `@Experimental` companion. No `@Stable` type changes, and no `@Stable` member names a new type, so
  `stabilityTierCheck`'s rule for Stable signatures is not engaged. `llm4s-agent-checkpoint-postgres` (Beta): new types.
  `llm4s-agent-testkit`: `LiveRelayContract`. `llm4s-core`: no change.
- **Binary:** `agent/mimaReportBinaryIssues` should pass with no filter: MiMa skips `@Experimental` types and their
  companions (`mimaExcludeAnnotations`, [API Stability](../reference/api-stability)), and `GraphRuntime`, `LiveEvent`
  and every new type are such. Beyond MiMa, the four-argument constructor overload keeps
  `GraphRuntime.<init>(Checkpointer, Clock, ClaimPolicy, WatchPolicy)` in the bytecode, so a library compiled against
  1.1.0 that calls it (a Java or Kotlin caller, or a Scala one that passed all four) still links. Not yet run: R1 is not
  built.
- **Source:** additive. A positional four-argument call resolves to the new overload, since Scala prefers an
  alternative that needs no default argument; the one-to-three-argument calls and named arguments are unchanged.
  Only the primary constructor has defaults, as Scala requires. R1's compile of the existing call sites (`new
  GraphRuntime(` in about 50 test files and 9 main sources across `llm4s-agent`, `llm4s-java-api`,
  `llm4s-agent-testkit` and the samples; the deploy service's main sources construct none) confirms it.
- **Behaviour:** none with `LiveRelay.none`; the streaming suites must pass unchanged. With a relay: another runtime's
  live events arrive, a mid-run join gets a `LiveGap`, relayed events have the weaker upper bound, and a run's terminal
  event can wait up to `holdFor`. A runtime built with a relay and a watch that is not enabled throws at
  construction (`RuntimeConfigLoader`'s new overload returns a `Left` instead).
- **Wire formats:** none persisted. The relay envelope crosses instances but is never stored; it is Experimental and
  may change in a minor release. No checkpoint, event log, schema or config key changes.

## Migration

None: everything is opt-in. R1 adds a `changelog.d/agent-runtime/3458.md` fragment (one **Added** line) and the guide
sections; R3 adds the PostgreSQL module's line. A deployment turns the relay on per runtime:

```scala
val relay   = PostgresLiveRelay.open(jdbcUrl, user, password, RelayProtection.Sealed(keys))
val runtime = relay.map(r => new GraphRuntime(store, relay = r))
```

## What moved on main since the design (2026-12-03)

Checked against main at 717cba7ab:

- **AG-UI U4 shipped the queued follow mode on the store, not on a subscription.** The [design]'s decision 6 assumed
  the follow mode would subscribe through `GraphRuntime.subscribe` on a runtime with a relay and needed no new type.
  It is `AguiRun.follow(agent, submitter, entryId, ...)` (`AguiRun.scala:89-98`), which pages `RunSubmitter.follow`
  (`RunSubmitter.scala:239`), and the agent's runtime is `private[agent]` (`Agent.scala:52`). So slice R4 must give
  the follow mode a subscription: an `AguiRun.follow` overload that takes the relayed `GraphRuntime` (the AG-UI module
  is Experimental, so no RFC), not a read of `Agent.runtime`, which RFC 0012 rejected as unguarded. (Superseded by
  [decision 7](#decisions): there is no overload, and the module subscribes through the agent's runtime itself.)
- **AG-UI U3 made a late delta split a message.** With a state view on, the mapper closes the open text message at
  every commit (`AguiMapper.scala:361-368`), so a relayed delta that lands after a later commit (the weaker upper
  bound) opens a second segment, `<run>.<task>.<attempt>.2` (`AguiMapper.scala:281-295`), after the `STATE_DELTA`.
  No text is lost and the closing `MESSAGES_SNAPSHOT` still repairs it, but decision 6's "harmless" holds only for
  content, not for message boundaries. R4 documents it; its route test should cover a state view.
- **Line numbers moved.** `GraphRuntime`'s progress call is at `:4260-4261` (design: `:4128-4129`), the observer's
  `hub.observe` at `:2507` (`:2400-2404`), the local ordering promise at `:379-381` (`:376-381`); `PayloadCipher` at
  `:31` and `ofThread` at `:121` (`:22-30`, `:119`); the store's notification at `ChangeNotifier.scala:215-221`, `:227`
  and `:262` (`:221-223`, `:229`, `:264`) and `PostgresCheckpointer.scala:847-848` (`:821-822`). The PgBouncer
  caveat moved from `durable-checkpointers.md:627` to `postgres-checkpointer.md:82` when the guides were split (#3830).
  `RunSubmitter.follow` is at `:239` (`:174`) and `AgentRoutes` follows at `:140`.
- **SHA-256 hex has one helper.** `org.llm4s.util.Hex.sha256` (#3928) replaces the store's own digest;
  `RelayRoute.of` uses it.
- **The store's channel carries more.** Queue entry closes notify on it too (`ChangeNotifier.payload(entryId)`,
  `:233`, from #3092, before the design). The relay's own channel is unaffected.

The rest of the design's citations hold on main.

## Decisions

The [design]'s five questions and the two raised by this RFC, decided by the maintainers on 2026-12-22:

1. **Build the relay, opt-in per runtime?** Yes.
2. **Sealed by default on PostgreSQL**, `Plaintext` named by the deployment? Yes.
3. **One channel per schema**, not per thread? Yes, if R3's measurements support it (section 8, "The commit lock").
4. **A mid-run join gets a `LiveGap`**, stricter than a late local `subscribe`? Yes.
5. **An RFC before R1?** Yes: this one is accepted before R1 merges.
6. **`RelaySettings.of`**, a `Result` form beside the throwing `apply`, as `WatchPolicy` has? Yes.
7. **The AG-UI follow mode's entry point**, an `AguiRun.follow` overload taking a relayed `GraphRuntime`? No:
   decided in R4, without an overload. `AguiRun.follow` already takes an agent, whose runtime has the relay, and a second
   runtime beside it could be over another store. The AG-UI module subscribes through that runtime itself, inside its
   scope and for the entry's thread only, so `Agent.runtime` stays private and nothing unguarded is exposed (RFC 0012).

Accepted with two amendments, both in the text above:

- **R3 measures what `NOTIFY`'s commit lock costs** checkpoint commits, and sets its defaults from the result
  (section 8).
- **`queueGuard` and `silenceWarn` are settings of the PostgreSQL relay**, not of `RelaySettings`: no other transport
  uses them, and `llm4s-agent` is Frozen (sections 2 and 8). Where the [design] still lists them together, this RFC
  decides.

[design]: https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-12-03-live-event-relay-design.md
