# Live events across instances: a relay SPI beside the checkpointer, sliced

Issue #3458. Follows from the AG-UI design (`2026-12-01-agui-protocol-design.md`, settled point 1) and RFC 0012
(`docs/rfcs/0012-agui-protocol.md`), which settled in-process runs only; the maintainer asked on #3449 for "a
cross-instance relay of live events" to be its own issue. This document settles the issue's open points (ordering, the
cost of a notify per delta, encryption on the wire) and slices the work. All its slices, R1 to R4, are built, and
"As built" below says where they depart from this.

## Open questions for the maintainer

Each has a recommendation, and the rest of the document assumes it. None could be settled from the code.

1. **Relay at all, or keep runs where the connection is?** The AG-UI design's answer today is to run in the process
   that holds the connection and follow queued runs at durable fidelity. Recommended: build the relay, opt-in per
   runtime. A queued run is executed by whichever worker leases it (`AgentWorker`, `AgentWorker.scala:789-802`), so
   no load balancer can route the client to it, and a chat UI that shows no text until the turn ends is the gap
   #3458 names.
2. **Sealed by default on PostgreSQL.** Any role that can connect to the database can `LISTEN` on a channel and
   `pg_notify` into it, and a server with `log_statement = 'all'` logs `pg_notify`'s parameters. Recommended:
   `PostgresLiveRelay` takes a `RelayProtection` with no default, `Sealed(keys)` (AES-GCM through the key source the
   store's `EncryptingCheckpointer` uses) or `Plaintext`, which a deployment must name, as the AG-UI design makes a
   server name `AguiScope.Unscoped`. The alternative is plaintext by default with a warning in the guide.
3. **One channel per schema, not per thread.** Recommended: follow design record 4.51, which rejected per-thread
   channels for the checkpointer's notifications (`LISTEN`/`UNLISTEN` churn on one connection, a channel name that
   carries the thread). Every listening instance then receives every frame of the schema and drops the ones whose
   route it does not follow, before opening them. The cost is fan-out: N instances each receive all frames.
4. **A subscriber that joins mid-run gets a `LiveGap`.** A late local `subscribe` misses earlier live events silently
   (`streaming.md`, "`stream*` vs `subscribe`"). A relayed run numbers its events, so the receiver knows how many it
   missed. Recommended: report them as `LiveGap(n)`, as the issue's tests ask, and say in the guide that this is
   stricter than the local case.
5. **The RFC.** `LiveRelay` is a new SPI and changes `GraphRuntime`'s constructor in the frozen `llm4s-agent`, and
   R1 adds a `ReadWriter` for `LiveEvent` there too; all
   require an RFC (`docs/rfcs/README.md:25-29`, "When an RFC is required"), `@Experimental` included. Recommended:
   one short RFC, accepted before slice R1 merges, as RFC 0012 was for the AG-UI module.

## Intent

A subscriber on one instance sees the text, reasoning and tool calls of a run that executes on another instance over
the same store, as a subscriber in the run's own process does, without any of that content being stored.

### Goals

1. A `GraphRuntime.subscribe` on a runtime with a relay receives another runtime's live events for the thread, as
   `StreamEvent.Live`, never before the durable events committed before each was sent (decision 2 states the weaker
   upper bound).
2. Live events stay never stored by llm4s. What PostgreSQL holds in transit is ciphertext unless the deployment names
   `Plaintext` (open question 2).
3. Lost events are reported as `LiveGap(n)`, `n` an event count, except a run's tail when its last frame is lost; a
   relay that is down costs live detail, never a durable event, a run or a commit.
4. Tenancy holds as it does for local live events: a relayed event reaches only subscriptions of the run's tenant.
5. No broker beyond the one database (Stage 5 anti-goals, `2026-10-20-stage-5-production-design.md:65-66`).

### Non-goals

- **A relay for SQLite.** A SQLite file has no notification channel; processes sharing one poll it. The SPI lets an
  application bring its own transport.
- **Nested events** (`StreamEvent.Nested`) of a delegated child running elsewhere. A nested subscription keeps its
  `Nested(child, LiveGap(0))` marker (`EventHub.scala:286-311`). A later slice can relay them.
- **Replay of live events**, or catching up on what was sent before a subscriber listened. Nothing is kept to replay.
- **Exactly-once or lossless live delivery.** Live events are best effort locally (`LiveGap`); relayed ones too.
- **Routing a client to the instance running its run** (sticky sessions, a service mesh). That is the HTTP server
  project's (Stage 5 Decision 2); a mesh could implement `LiveRelay` itself.

### Anti-goals

- A table, a log line, a metric label or a trace attribute that holds relayed content.
- A run that slows, fails or loses its claim because the relay is slow, full or down.
- A checkpoint commit that fails because relay traffic filled PostgreSQL's notification queue.
- A frame from a claim that lost the thread, or a replayed frame older than `RelaySettings.maxAge`, shown as the run's
  own output; with `Sealed`, a forged or altered frame too (with `Plaintext` a role that can `pg_notify` can forge
  one, which the guide says). A sealed frame replayed within `maxAge` to a receiver that has seen nothing of its claim
  can show that run's own recent text again (decision 2).

## What exists today (checked against the code, 2026-12-03)

Paths are under `modules/agent/src/main/scala/org/llm4s/agent` unless named otherwise.

- **Live events are offered in process only.** A node's `progress` calls `hub.live(threadId, ...)`
  (`graph/GraphRuntime.scala:4128-4129`), and `EventHub.live` offers the event to the thread's dispatchers in that
  runtime, under `hubLock`, only while `current()` holds: the run has neither found its claim lost nor released it
  (`graph/EventHub.scala:535-539`). Nothing else receives it.
- **`LiveEvent`** (`graph/RunEvent.scala:426-435`): `threadId`, `runId`, `token: FencingToken`, `taskId`, `nodeId`,
  `name`, `version`, `payload`. The agent's live events (`events/AgentEvents.scala:18-34`) are `ModelCallStarted`
  (no content), `TextDelta`, `ThinkingDelta`, `ToolCallStarted`, `ToolCallResult` (content).
- **Only run-scoped observers filter live events by claim.** `offerLive` drops an event when `superseded(token)`
  (`EventHub.scala:695`, `:933-946`), but `observing` is set only through `Observation.claimed`, for a run's own
  observer (`hub.observe`, `GraphRuntime.scala:2400-2404`). A thread-scoped `GraphRuntime.subscribe` goes through
  `hub.subscribe` (`:455-458`) with `observing = None`, so `superseded` is always false there. In one runtime the
  `current()` check at send time is what keeps a lost run's progress out; it cannot see another runtime's claims.
- **The local ordering promise**: a live event is delivered "after the durable events committed before it and
  before those committed after it" (`GraphRuntime.scala:376-381`).
- **The hub knows how far each thread has been handed over**: `handed`, the highest `seq` per thread a run holds
  (`EventHub.scala:276-280`). A run's claim commit is handed over before any of its live events is sent.
  `EventRecord` carries the committing claim's `token` (`graph/RunEvent.scala:292`).
- **Durable events already cross runtimes** through the subscription's store watch (`WatchPolicy`,
  `graph/WatchPolicy.scala:38`; `Checkpointer.awaitEventsAfter`, `graph/Checkpointer.scala:348`). Live ones never do
  (`docs/guide/agents/streaming.md`, "Subscriptions across runtimes" and Limits).
- **PostgreSQL already uses `LISTEN`/`NOTIFY`**, as a hint only: `ChangeNotifier`
  (`modules/agent-checkpoint-postgres/.../ChangeNotifier.scala:20-37`, `private[postgres]`) holds one dedicated
  connection per store, channel `llm4s_checkpoint_<schema>` (`:221-223`), payload a 64-bit hash of the thread id
  (`:229`), sent by `SELECT pg_notify(?, ?)` (`:264`) inside the commit's transaction (`PostgresCheckpointer.scala:306`,
  `:821-822`). Design record 4.51 sets the rules: a notification carries nothing of the thread, a missed one changes
  only when a waiter reads, the payload stays under `NOTIFY`'s 8000 bytes. Behind a transaction-pooling proxy such as
  PgBouncer, `LISTEN` succeeds but nothing arrives (`docs/guide/agents/durable-checkpointers.md:627`).
- **Sealing**: `PayloadCipher` (`encryption/PayloadCipher.scala:22-30`, `private[encryption]`) is AES-256-GCM bound
  to a `place`, keyed per thread through `EncryptionKeySource` (`ofThread`, `:119`); a sealed value names its key id,
  which `EncryptionKeySource.key(keyId)` resolves (`encryption/EncryptionKeySource.scala:31`). `EncryptingRunQueue`
  (`encryption/EncryptingRunQueue.scala:5-42`) is the precedent for sealing another SPI beside the checkpointer.
- **The example service follows a queued run from the store**, not from a subscription: `RunSubmitter.follow`
  (`service/RunSubmitter.scala:174`) pages `eventsAfter`, and `AgentRoutes` writes them as SSE
  (`modules/deploy-service/.../AgentRoutes.scala:138-149`).

## Placement

| What | Where |
|---|---|
| `LiveRelay` SPI, `RelayFrame`, `RelayBody`, `RelayRoute`, `RelayOrigin`, `RelaySettings`, `LiveRelay.none`, `InMemoryLiveRelay`, the `GraphRuntime` parameter, `EventHub` changes | `llm4s-agent`, `org.llm4s.agent.graph`, all `@Experimental` (RFC, open question 5) |
| `EncryptingLiveRelay` | `llm4s-agent`, `org.llm4s.agent.encryption`, beside `EncryptingRunQueue` |
| `LiveRelayContract` | `llm4s-agent-testkit` |
| `PostgresLiveRelay`, `RelayProtection` | `llm4s-agent-checkpoint-postgres` |
| Example wiring, the follow route on a subscription | `modules/deploy-service` (unpublished) |
| Two-instance tests | `modules/it`, `@Docker` tier |
| The AG-UI follow mode with live events | `llm4s-agent-agui` (the AG-UI design's slice U4), no new type |

Core changes: none. `llm4s-agent` gains no dependency.

## Decisions

### 1. A relay SPI passed to the runtime, not a store capability

**Decision.** `LiveRelay` is its own SPI: `publish(frame)` and `subscribe(threadId)(onFrame)`. A `GraphRuntime` takes
one (`LiveRelay.none` by default). A runtime with a relay publishes the live events its own runs send and merges
relayed frames into its subscriptions to the thread. Settings belong to the relay (`LiveRelay.settings`), so runtimes
that share one relay batch and hold alike.

**Reasoning.** Durable events cross runtimes because the store holds them. Live events must not be stored, so their
transport is not part of the store's contract, and a store wrapper (`EncryptingCheckpointer`, `MeteredCheckpointer`)
should not have to forward it. A separate SPI is also opt-in per runtime: a batch worker that nobody watches need not
publish.

**Rejected.** *A `Checkpointer` method* (as `awaitEventsAfter` is): every store and wrapper would carry a transport
for data it must never store. *A relay table with a short TTL*: stores content, which the content rule forbids
(`streaming.md`, "Durable vs live"). *No relay* (open question 1): queued runs stay without text. *Settings on
`GraphRuntime`*: two runtimes sharing one relay could disagree on frame sizes and hold bounds.

### 2. Frames: batched, counted, placed, fenced

**Decision.** A `RelayFrame` is a `route` and an `envelope`, nothing else. The route is a `RelayRoute`, the first
64 bits of the SHA-256 of the thread id in hex, computed in `llm4s-agent` (`ChangeNotifier.payload` is
`private[postgres]`). The envelope is a `RelayBody` as JSON, sealed whole under `Sealed` (decision 4):

- `threadId`, `tenantId`, the run's `FencingToken`, `origin` (a `RelayOrigin`, the runtime's random id);
- `relaySeq`, 1, 2, ... per claim, for replay detection;
- `sentAt`, the publisher's clock when the frame was sent;
- `afterSeq`, the hub's `handed` mark for the thread when the frame opened;
- `firstIndex`, how many live events the run had published under the claim before this frame's first one, those the
  publisher dropped included, so every loss is counted in events;
- `last`, set on the frame closed at the run's terminal hand-over;
- `events`, the `LiveEvent`s.

The publisher closes a run's open frame when it reaches `RelaySettings.maxFrameBytes` (4 KiB), `flushEvery` (50 ms)
after its first event, or at any hand-over of a commit on the thread, so no frame straddles a commit. At the run's
terminal hand-over it sends the closing frame with `last = true`, even when empty.

On receipt the runtime drops, and counts, a frame that does not open, whose `origin` is its own (delivered locally),
whose `threadId` or `tenantId` is not the subscription's, whose `sentAt` is more than `RelaySettings.maxAge` (30
seconds, clock skew included) in the past or the future, or whose `relaySeq` is not above the last seen for the claim (a
replay; that `relaySeq` is kept per dispatcher beside the bar below and ends with it). Hosts need clocks within `maxAge`
of each other (NTP); a host past it has all its frames refused as `stale`, which the metrics show. Each dispatcher then
holds an accepted frame's events until **its replay is done** and it has delivered the durable events up to `afterSeq`,
as local live events wait for the replay (`GraphRuntime.scala:376-381`), and checks the token **when it offers them**,
not only at receipt.

**A relay needs the store watch.** That hold depends on the subscription seeing other runtimes' commits, which only the
store watch delivers in steady state (`WatchPolicy`, `graph/WatchPolicy.scala:38`; a hand-over's gap read and the
initial replay are the other two paths, `GraphRuntime.scala:239-241`). With `WatchPolicy.disabled` (`:68`) a subscription
never sees another runtime's commits, so every frame after the first superstep would wait until the inbox overflowed,
and the terminal hold would expire on every run. So a `GraphRuntime` given a relay other than `LiveRelay.none` together with a
disabled watch is refused when it is built: the constructor throws `IllegalArgumentException` naming both settings, as
`WatchPolicy.apply` does for a bad interval. The check is per runtime, not per relayed subscription, because the watch
is fixed per runtime: every relayed subscription would fail the same way, and checking at build time surfaces it at
startup. A runtime that only publishes is refused too: any runtime can be subscribed to, and the relay delivers to
every subscription it serves. *Rejected*: holding such frames (they overflow); delivering them without the hold (relayed text would land
before the commits it follows); dropping them as a `LiveGap` (a relay that silently delivers nothing).

**The claim bar** is new: no filter applies to thread-scoped subscriptions today ("What exists today"). Each
dispatcher keeps the highest `FencingToken` among the `EventRecord`s it has delivered, raised only by durable events,
never by a frame, so a forged frame with a huge token cannot silence the thread. An event whose token is below the bar
when offered is dropped and counted (`reason="superseded"`). A dispatcher whose replay delivered nothing (a
subscription at the tip) seeds its bar by reading the thread's last event once, on its dispatcher thread (one
`eventsAfter` call). The bar lives on the dispatcher and ends with it; a runtime restart starts every subscription
from its replay again.

**Placement, both bounds.** A relayed event is never delivered before the durable events committed before it was
sent. It can be delivered after durable events committed after it: the next commit's events can reach the receiver
through the store watch before the frame. Such an event is delivered late, in its frame's order, not dropped: the
gap would cost text at every superstep. The guide states this weaker bound beside `GraphRuntime.scala:376-381`. One
case is held instead: a dispatcher that has accepted a frame of a claim holds that run's terminal durable event until
the claim's `last` frame is delivered, at most `RelaySettings.holdFor` (2 seconds). Past that it delivers the terminal
event, since a run-scoped subscription ends there; what happens to the tail is decision 3's "Trailing loss".

**Reasoning.** `afterSeq` keeps the lower bound across runtimes without giving live events a `seq`. The highest-token
bar is the cross-runtime form of `current()`: when a worker loses its lease mid-pause and another claims the
thread with a higher token, the old worker's deltas are refused once the new claim's commit has been delivered,
instead of appearing inside the new run. Waiting for the replay and checking at offer time means a frame accepted
early is still judged against the claims the replay shows. `sentAt` bounds what a replay can do to a receiver with no
state for the claim (a new subscription, a restarted runtime): a recorded frame is refused after `maxAge`, and inside
it can only repeat that run's own recent text, never move text into another run. Batching turns one notification
per token into at most twenty a second per streaming run.

**Rejected.** *A `seq` on live events*: they are not in the log, and two runtimes would race for numbers. *Deliver on
arrival*: a delta could come before its own run's `RunStarted`. *Drop late frames as a gap*: keeps the local upper
bound, loses text whenever the commit's notification wins the race. *Hold durable events for frames in general*: a
slow relay would delay durable delivery. *A plain header*: decision 4.

### 3. Gaps, backpressure and failure

**Decision.**

- **Publisher.** `publish` never blocks a run: frames go to a bounded outbound queue (`RelaySettings.outboundFrames`,
  1024) drained by one thread per relay. A frame that does not fit, or fails to send, is dropped; the next frame's
  `firstIndex` counts its events. The run never sees either.
- **Receiver gaps.** Per claim, each dispatcher keeps `accounted`: the events it has delivered plus those it has already
  reported in a `LiveGap`, its own drops (a full dispatcher) included; events of a frame refused at offer (superseded)
  are added to `accounted` with no `LiveGap`, so a lost claim's events never show as a gap inside the new run. A frame
  with `firstIndex > accounted` is preceded by `LiveGap(firstIndex - accounted)`, an event count as
  `RunEvent.scala:395-397` defines it, so nothing is counted twice. `LiveGap` carries an `Int` (`RunEvent.scala:401`)
  and `firstIndex` is a `Long`, so a gap is capped at `Int.MaxValue`; a run that loses more than that many live events
  in one gap reports the cap. A subscriber's first frame of a claim with
  `firstIndex > 0` is that gap (open question 4).
- **Trailing loss.** Two cases. The `last` frame never arrives: events after the last frame received cannot be counted,
  and the terminal event is delivered after `holdFor` with no gap for them. The `last` frame arrives after `holdFor`: it
  is dropped, its events and any before it counted in `llm4s.relay.dropped{reason="hold_expired"}`, but no `LiveGap`
  follows a run-scoped subscription's terminal event. The final answer is in the `AgentResult` and the closing
  checkpoint; the guide says so.
- **`onFrame` never blocks.** A relay calls `onFrame` on its listener thread. The runtime copies the frame into a
  bounded per-thread inbox and returns; a full inbox drops the frame, counted, and the next frame's `firstIndex` shows
  the gap. On PostgreSQL this matters beyond one process: a listener that stops reading holds the tail of the
  cluster-wide notification queue (decision 5).
- **Relay down.** Subscriptions keep their durable events from the watch. When the listener reconnects, the next frame
  of each run shows the gap. Nothing falls back to polling for content, since nothing is stored.
- **`Disconnected(lastSeq, Lagging)`.** Unchanged: resubscribe from `lastSeq` for durable events; live events lost
  meanwhile are a gap.

**Reasoning.** Locally, a slow listener loses live detail, never the turn (`streaming.md`, "Falling behind"). The
relay keeps that rule at every hop, and a running index makes every count an event count.

**Rejected.** *Blocking the publisher*: a slow database would slow every run on the instance. *Counting dropped
frames, not events*: `LiveGap(n)` is defined as events. *A gap of unknown size (`LiveGap(0)`) on every reconnect*:
`0` already means a nested child's events were unreachable (`RunEvent.scala:395-401`), and the next frame gives the
real count.

### 4. Content on the wire: tenancy, sealing, retention

**Decision.**

- **What is in plain.** Only the route (a hash, nothing of the thread) and, under `Sealed`, the key id the envelope
  names. The tenant id is inside the envelope: the receiver opens it with `EncryptionKeySource.key(keyId)` and then
  checks `tenantId` and `threadId` against its subscription. A key id names a key, not a tenant, unless an operator
  names keys after tenants; the guide says so.
- **Sealing.** `EncryptingLiveRelay(inner, keys, settings)` seals the whole envelope with `PayloadCipher`, bound to the
  place `relay / <threadId>`, and opens it in the subscription's `onFrame`, which knows the thread it follows. Every
  field, `afterSeq`, `firstIndex`, `origin`, `relaySeq`, `sentAt` and `last` included, is under the tag.
  PostgreSQL's part header (decision 5) is outside it, but parts are cut from the sealed envelope, so a tampered,
  reordered or mixed part makes the joined envelope fail to open.
- **Tenancy.** Relayed events go only to dispatchers of the thread, each checked against the thread's tenant at
  subscribe and screened on every durable event (`GraphRuntime.scala:385-398`); a frame whose `tenantId` is not the
  subscription's is dropped and counted (`reason="tenant"`).
- **PostgreSQL.** `PostgresLiveRelay` takes `RelayProtection.Sealed(keys, settings)` or `Plaintext`, no default (open
  question 2). `Sealed` wraps the relay in `EncryptingLiveRelay`, so `PayloadCipher` stays `private[encryption]`. With
  `Plaintext`, content, the tenant and thread ids, the origin and the run's timing (frame by frame) pass through
  PostgreSQL's notification queue and, with statement logging on, its server log, and any role that can `pg_notify`
  can forge a frame; the guide says so.
- **Retention.** llm4s keeps nothing: the outbound queue, the inbox and the hold are memory, bounded above. PostgreSQL
  keeps a notification in its queue until every listener has read it, typically milliseconds; under `Sealed`, that
  is ciphertext.

**Reasoning.** On PostgreSQL the channel is not access-controlled: any connected role can listen and notify. Sealing
the whole envelope covers reading, forging and header tampering with the key source operators already run for the
store, and keeps the tenant and thread off the wire as design 4.51 keeps the thread off the checkpointer's payload.
In process, `InMemoryLiveRelay` has no wire and needs no sealing.

**Rejected.** *Sealing only the events, ids in plain*: a reader learns tenants and run timing, and a writer could move
`afterSeq` or counts to misplace or hide text. *Content read back from the store*: nothing is stored. *TLS alone*:
protects the connection, not the channel, which every role on the database shares.

### 5. PostgreSQL: one channel, its own connections, a queue guard

**Decision.** `PostgresLiveRelay` uses the channel `llm4s_live_<schema>` (hashed past 63 bytes, as `channelFor`
does) and two dedicated connections, neither from the checkpointer's pool: one `LISTEN`s, opened with the first
relayed subscription and kept until `close`, reconnecting with backoff as `ChangeNotifier` does; one sends, in
autocommit. A frame over 7000 bytes after sealing and encoding is split into parts sent in order. Each part's plain
header is the route, a random 64-bit group id drawn per frame, and `i of n`; nothing of the claim, the origin or
`relaySeq`. The receiver joins a group's parts and opens the result; a group not complete within `holdFor` is
dropped (a lost part loses the frame, and the next frame counts it). A single event over `maxEventBytes`
(256 KiB) is not sent and is counted in the next `firstIndex`. Before each batch of sends, at most once a second, the
sender reads `pg_notification_queue_usage()`; above `RelaySettings.queueGuard` (0.25) it drops frames, counted, until
usage falls.

**Caveats, each failing silently** (no frame arrives, so no `LiveGap` either; durable events are unaffected):

- A hot standby refuses `LISTEN` and `NOTIFY`; the relay must connect to the primary.
- A pgjdbc multi-host URL that fails over opens a new connection; notifications in flight to the old one are lost.
- Behind a transaction-pooling PgBouncer, `LISTEN` succeeds and nothing arrives (`durable-checkpointers.md:627`).

So the relay checks its own echo: each instance receives its own frames back on the channel (and drops them by
`origin`). A relay that publishes opens its listener on its first publish, even with no relayed subscription, so a
publish-only worker (slice R4) is checked too. A relay that has published frames and received none of its own for
`RelaySettings.silenceWarn` (60 seconds) logs a warning naming these causes, at most once a minute, and counts
`llm4s.relay.silent`. Its listener then receives every frame of the schema, dropped by route at once: the fan-out
cost of open question 3, now for publishers too.

**Reasoning.** PostgreSQL's notification queue is one for the whole cluster, 8 GB by default and sized by
`max_notify_queue_pages` from PostgreSQL 17 (PostgreSQL docs, `NOTIFY`; to be checked in slice R3), and the
checkpointer's own `NOTIFY` runs inside each commit (`PostgresCheckpointer.scala:306`). A queue filled by relay
traffic would make commits fail, which the anti-goals forbid; the guard keeps the relay well below that. Separate
connections keep a burst of frames from delaying commit hints or holding a pooled connection. One channel follows
design 4.51 (open question 3).

**Rejected.** *Reusing `ChangeNotifier`'s connection*: its notifications are hints, read by waiters that must never
wait on data. *A channel per thread*: design 4.51's reasons. *Dropping every event over 8000 bytes*: tool results are
often larger, and a client would lose them all.

### 6. What AG-UI does with it

**Decision.** Nothing changes in `AguiMapper`: a relayed event is a `StreamEvent.Live`, and a gap a `LiveGap`, which
map to the content events and `CUSTOM` `llm4s.live_gap` as today (AG-UI design, decision 2). A relayed delta that
lands after a later durable event is harmless to it: content comes from live events, and the durable events it maps
carry no text. The in-process mode stays the default (settled point 1). The queued follow mode of slice U4 subscribes
through `GraphRuntime.subscribe` on a runtime with a relay, with the scope's `RunConfig`, and so streams text,
reasoning and tool calls; without a relay it stays at durable fidelity. The closing `MESSAGES_SNAPSHOT` still
repairs whatever a gap lost.

**Rejected.** *Relayed follow as the AG-UI default*: the protocol's quality would depend on an optional transport.

### 7. Metrics

`llm4s.relay.published`, `llm4s.relay.received`, `llm4s.relay.dropped` (`reason`: `outbound_full`, `send_failed`,
`too_large`, `queue_guard`, `inbox_full`, `hold_expired`), `llm4s.relay.rejected` (`reason`: `seal`, `tenant`, `replay`,
`superseded`, `stale`), `llm4s.relay.silent`, and a gauge of the outbound queue's depth. No thread, run or tenant id as
a label (Stage 5 rule 10).

## Public API

All `@Experimental`.

```scala
// llm4s-agent, org.llm4s.agent.graph
trait LiveRelay:
  def settings: RelaySettings
  def publish(frame: RelayFrame): Unit                       // never blocks; drops and counts instead
  // onFrame must hand off and return at once: it runs on the relay's listener thread
  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription]
  def close(): Unit
object LiveRelay:
  val none: LiveRelay

trait RelaySubscription:
  def cancel(): Unit

opaque type RelayRoute = String                              // 16 hex digits of SHA-256(thread id)
object RelayRoute:
  def of(threadId: ThreadId): RelayRoute
opaque type RelayOrigin = String                             // a runtime's random id

// public apply and ReadWriter, so other modules and transports build and carry frames. RelayBody carries
// LiveEvents, which have no ReadWriter on main (RunEvent.scala:426): R1 adds one, a new public member of the frozen
// llm4s-agent, so it is part of the R0 RFC
final case class RelayFrame private (route: RelayRoute, envelope: ujson.Value)       // growth-prone
final case class RelayBody private (threadId: ThreadId, tenantId: Option[TenantId], token: FencingToken,
  origin: RelayOrigin, relaySeq: Long, sentAt: Instant, afterSeq: Long, firstIndex: Long, last: Boolean,
  events: Vector[LiveEvent])                                                           // growth-prone

final case class RelaySettings private (maxFrameBytes: Int, flushEvery: FiniteDuration, outboundFrames: Int,
  holdFor: FiniteDuration, maxAge: FiniteDuration, maxEventBytes: Int, queueGuard: Double,
  silenceWarn: FiniteDuration)                                                         // growth-prone

final class InMemoryLiveRelay(settings: RelaySettings = RelaySettings.default) extends LiveRelay

// a new GraphRuntime constructor parameter, last, defaulted, with a Java-friendly overload
final class GraphRuntime(checkpointer: Checkpointer, clock: Clock, claims: ClaimPolicy, watch: WatchPolicy,
                         relay: LiveRelay = LiveRelay.none)

// llm4s-agent, org.llm4s.agent.encryption
final class EncryptingLiveRelay private (inner: LiveRelay, keys: EncryptionKeySource, settings: EncryptionSettings)
    extends LiveRelay

// llm4s-agent-checkpoint-postgres
enum RelayProtection:
  case Sealed(keys: EncryptionKeySource, settings: EncryptionSettings)
  case Plaintext
object PostgresLiveRelay:
  def open(config: PostgresCheckpointerConfig, protection: RelayProtection,
           settings: RelaySettings = RelaySettings.default): Result[LiveRelay]
```

## Slice plan

Each slice is one PR. R1 needs R0; R2 and R3 need R1; R4 needs R3.

| Slice | Delivers | Tested by |
|---|---|---|
| **R0** RFC | The RFC (open question 5): the SPI, the `GraphRuntime` parameter, a `ReadWriter` for `LiveEvent`, `StreamEvent` docs for relayed gaps and the weaker upper bound. | Review only. |
| **R1** SPI and in-memory | `LiveRelay`, `RelayFrame`, `RelayBody`, `RelayRoute`, `RelaySettings`, `InMemoryLiveRelay`; a `ReadWriter` for `LiveEvent`; publishing from `EventHub.live`, frames closed at hand-overs; receipt, `sentAt` and replay drops, the per-dispatcher claim bar from durable events checked at offer, delivery only after replay, `afterSeq` hold, origin and replay drops, `firstIndex` gaps, the terminal hold; `LiveRelayContract`; guide sections; metrics; a `changelog.d` fragment. | A `GraphRuntime` built with a relay and `WatchPolicy.disabled` throws `IllegalArgumentException` naming both settings. A `LiveEvent` round trip through its `ReadWriter`. Two runtimes over one `InMemoryCheckpointer` and one relay: a run on one, a subscriber on the other gets its `TextDelta`s, none before the durable events committed before it; no frame spans a commit; a late frame after a later durable event is delivered, not dropped; the answer's tail arrives before the terminal event, and with the `last` frame withheld the terminal comes after `holdFor`; a mid-run join gets `LiveGap(n)`, `n` the events missed; a lost frame and publisher drops give exact event counts (up to the `Int.MaxValue` cap); **a superseded claim**: worker A (token T) keeps sending after B claims with T+1, and the subscriber shows none of A's events after B's claim commit; a replayed frame dropped, and one older than `maxAge` refused by a fresh subscription at the tip and by a restarted runtime; an `afterSeq = 0` subscriber gets no frame before its replay ends, and none of a claim its replay shows superseded; a forged frame with a huge token does not raise the bar (later frames of the real run still delivered); a receiver-side drop is not counted twice; the `last` frame arriving after `holdFor` counted as `hold_expired`; own frames not delivered twice; a full outbound queue and a full inbox drop and count, and the run's result is unchanged; a blocking listener does not stall `onFrame`; another tenant's thread receives nothing; `LiveRelay.none` changes nothing (the streaming suites pass unchanged). |
| **R2** sealing | `EncryptingLiveRelay`, the whole envelope sealed, tenant inside; rotation: a frame names its key id, so a retired key stays readable through `EncryptionKeySource.key(keyId)` for `maxAge`; frames are never stored, so there is nothing to rewrap. `EncryptingCheckpointer.rewrap` re-seals the checkpointer's stored rows; like the run queue, whose retired key is kept until the entries sealed under it have closed (`EncryptingCheckpointer.scala:265`), the relay only keeps the old key readable, here for `maxAge`. `KeyRotationContract` in agent-testkit is the checkpointer's rotation test, not a runtime type. | Round trip; a change to any envelope field (`afterSeq`, `firstIndex`, `origin`, `relaySeq`, `sentAt`, `last`, `tenantId`) refused (`seal`); an envelope moved to another thread refused; an unknown key counted, never thrown into the run; rotation. |
| **R3** PostgreSQL | `PostgresLiveRelay`, `RelayProtection`, parts, the queue guard, reconnect, the echo check. | Unit: parts round trip, a lost part, a tampered part and parts of two groups mixed fail to open, the part header carries nothing of the claim, an oversize event, guard on and off (a fake usage reader), the silence warning (a listener double that receives nothing), and a publish-only relay opens its listener on first publish. `modules/it` (`@Docker`): two runtimes over one database, text deltas cross; a killed listener backend reconnects and the next frame reports the gap; `Plaintext` and `Sealed`; a raw `LISTEN` session on the channel sees neither content nor tenant id under `Sealed`; a forged `pg_notify` refused; with the guard forced low, checkpoint commits keep succeeding; the queue size and `max_notify_queue_pages` facts checked against the server version used. |
| **R4** service and AG-UI | `modules/deploy-service` wires a relay into worker and route runtimes and follows a queued run by subscription; the AG-UI follow mode uses it (AG-UI slice U4); guide updates. | A route test: a queued run on one worker, SSE on another instance carries text before the run ends; the AG-UI follow mode emits `TEXT_MESSAGE_*` for a queued run, `llm4s.live_gap` on a gap, and a closing `MESSAGES_SNAPSHOT` with the full text. |

## As built (slice R1)

Where the code departs from the above or RFC 0015, or settles what they left open:

- **Metrics need a collector.** The RFC names the metrics and nowhere to record them. `LiveRelay` has a `metrics` member,
  `MetricsCollector.noop` by default, and the runtimes given a relay record into it, so the counts of one relay are in
  one place. `InMemoryLiveRelay(settings, metrics)` takes one.
- **`TenantId` has no codec** on main, though the RFC says it has. `RelayBody`'s own codec writes it as a string, so no
  new public given is added.
- **Run-scoped subscriptions take no frames.** `AgentRun.subscribe` and an `Observer` follow a run of their own runtime,
  which no other runtime may publish for while it holds the thread, so they do not join the relay. A plain listener given
  to `RunHandle.subscribe` follows the thread, and joins it like `GraphRuntime.subscribe`.
- **Frames are sent from a thread of the publisher's**, started while frames wait, so a relay slower than its contract
  holds up that thread only. A run, a commit and the hub never call `publish`.
- **A runtime's own frames are dropped as they arrive**, before they take a place in the subscription's queue, by the
  `origin` the plain envelope names. A sealed relay opens the envelope before the runtime sees it, so this holds for R2.
- **A subscription holds at most `outboundFrames` frames**, queued and waiting for their place together; more are
  dropped as `inbox_full`. A frame whose place has not come after `maxAge` is refused as `stale`: one whose durable
  event never comes, a forged one, must not hold its place for good. The time the listener takes does not age it: its
  durable event may be waiting behind a slow listener, and refusing it for that lost real text without a gap. A call
  only pauses the age, never restarts it, or forged frames could fill the queue and stay for good. The bound is in
  frames, not bytes: a frame of one event can be `maxEventBytes`, so a subscription can hold `outboundFrames` times that
  at worst.
- **Events there was no room for are told of at the end of their run.** A frame dropped as `inbox_full` may be the
  run's last, with none after it whose gap would count it. So the receiver notes how far the events of such a frame
  went, if it is one it could have shown (its thread, tenant, age, claim and events), and a `LiveGap` for what no
  later frame told of comes before the run's terminal event. That event does not wait for a last frame that was dropped
  so.
- **What a subscription remembers is bounded.** The claims whose terminal event it delivered are kept for twice
  `maxAge`, and let go only as a later run ends, whose claim then refuses their frames as `superseded`. Of claims' frame
  counts it keeps at most 64, the highest tokens let go first, as only a forged frame has a claim far above the thread's.
- **An empty `last` frame is sent only for a run that sent live events.** A subscription holds a terminal event only for
  a claim it has frames of, so a run that sent none has nobody waiting. It goes where the claim's newest frame went, so
  it never passes frames still waiting for their place.
- **A frame that cannot be read, or is another thread's, is `seal`**, as the RFC says for one that cannot be opened. So
  is one whose events name another claim or thread than its body, and one nested deeper than a run sends (512 levels
  in an event's payload), which is refused before it is read. An event too deep is not sent (`too_large`).
- **A nested subscription is told of a relayed child.** A relayed `agent.task_started` is followed, for a subscription
  made with `nested = true`, by `Nested(child, LiveGap(0))`, the marker for a child whose live events this subscription
  cannot receive.
- **`RelayFrame.of(body)`** builds the unsealed frame of a body, its route from the body's thread: what a transport's own
  tests and `LiveRelayContract` need, beside the RFC's `apply`.
- **The publisher's metrics are recorded by a thread of its own**, started whenever something is noted and none is
  running: on each send, and by the sender as it takes and sends each frame. A run, a commit, the hub and the sender
  only note what happened: a collector is the application's code, and the runtime asks the publisher to send holding a
  thread's commit lock, or its lock on the runs it holds, so a slow collector called there would stall commits or
  every admission. One recorder runs at a time and reads the outbox's depth as it records it, so the gauge never goes
  back to an older depth, and the depth is still seen while a sender is stuck in `publish`. The receiving side records
  on the relay's thread and on the subscription's dispatcher, outside their locks. With `MetricsCollector.noop`, the
  default, nothing is noted and no recorder starts.
- **`RelaySettings.of`** (RFC decision 6) is built, beside the throwing `apply` and setters.
- **`RelaySettings` has no `queueGuard` or `silenceWarn`.** RFC 0015 was accepted with both as settings of
  `PostgresLiveRelay` (its sections 2 and 8), so R3 adds them there. Decision 5 and the API sketch above still show them
  together.
- **`InMemoryLiveRelay`** delivers on one virtual thread that lives only while frames wait, so an unclosed relay holds
  no thread.

## As built (slice R2)

- **The place is `relay`**, in the scope of the thread: `PayloadCipher.ofThread` puts the thread id under the tag and in
  the subkey already, so the place does not name it again. Nothing the store seals has that place, so neither a stored
  value nor a frame passes for the other.
- **`EncryptingLiveRelay` counts what it refuses**, as `seal`, and drops it before the runtime sees it. The runtime's own
  `seal` count is then of frames that opened and still could not be read.
- **A frame that cannot be sealed is dropped as `seal_failed`**, a reason of its own: `keys` has no key for the tenant,
  or threw. It is never sent in plain. Its events are counted before the frame's own are sealed, so the count is exact,
  and a subscriber is told of them as a `LiveGap` by the next frame that is sent.
- **A frame that cannot be sealed, and one that cannot be opened, are logged as warnings**, each kind once an hour at
  most and otherwise at DEBUG: a key missing everywhere would otherwise show only in the metrics, which are off by
  default, while anyone who can write to the channel could fill the log, or use up a warning given only once.
- **Any key the source can read with opens a frame**, a retired or another tenant's too, as for the store:
  `EncryptionKeySource.key` does not say whose a key is. So "a forged frame is refused" holds against whoever has none of
  them. The guide says what to do once a key has leaked.
- **The inner relay counts a sealed frame it drops as one event**, as it cannot see how many it holds. The subscriber's
  `LiveGap` is exact, once a later frame of the run arrives.
- **The depth of a frame is checked before it is opened too**, so that with plaintext reads on a frame nested without end
  is refused as `seal`, as R1 refuses it, and never overflows the relay's thread.
- **`EncryptionSettings.plaintextReads` takes frames in plain too**, for a deployment that switches sealing on one
  instance at a time. Off by default. While it is on, whoever can write to the channel can forge a frame.

## As built (slice R3)

- **`PostgresLiveRelay.open(jdbcUrl, user, password, protection, config, settings, postgres, metrics)`** takes the
  database as `PostgresCheckpointer.open` does; RFC 0015's sketch took a config alone, which holds no URL. The config
  gives the schema, which names the channel, and the timeouts.
- **It connects on first use, not in `open`**: a publish or a subscription starts the listener, a publish the sender. A
  database that is down when a process starts costs live detail and not the start.
- **`queueGuard` and `silenceWarn` are `PostgresRelaySettings`**, as the RFC decided.
- **The listener is the store's**, moved out of `ChangeNotifier` as `ChannelListener`; the two have a connection each.
  `RelaySubscriptions`, who is given which frame, moved out of `InMemoryLiveRelay` in the same way.
- **Parts are ASCII**, every other character escaped, so 7000 characters are 7000 bytes whatever the database's encoding.
- **What incomplete frames take is bounded**, as anyone may send parts: eight of the longest frame, the oldest let go
  first.
- **A `NOTIFY` that hangs is given up after `callTimeout`**: its connection is aborted, the frame counted as
  `send_failed`, and another connection tried after a backoff from 100 ms.
- **What waits is sent in one transaction**, of at most 256 parts, not each part in its own: a transaction that notifies
  waits for the lock that a checkpoint's commit holds while it is flushed, so on a slow disk a part a transaction lost
  frames (RFC 0015, section 8). A batch that fails is lost whole, and each of its frames counted.
- **A frame that finds no connection is dropped at once** and not kept for the next one: a live event is worth little
  late, and the queue would hold the newer ones back.
- **`llm4s.relay.silent` counts each warning.** Its clock starts with the first frame sent while the relay listens, and
  starts again with each of its own frames that comes back. Hearing others does not count: they may be on a path that
  works.

## As built (slice R4)

- **No new entry point.** `AguiRun.follow` hears the relay of its agent's runtime, if it has one (RFC 0015, decision 7).
  Without one it pages the queue as before.
- **The queue still says when a run is over.** The subscription brings the thread's events, live ones in their place, and
  `RunSubmitter.await` tells of the entry's close. The follow mode of AG-UI slice U4 then reads the closing, and takes
  over from where a subscription failed, fell behind or went silent, so a broken relay ends a stream as no relay does.
- **Only the entry's runs are shown.** A thread's subscription has every run's events; one of a run that is none of the
  entry's attempts sends nothing.
- **A late delta can split a message** when a state view is on, as RFC 0015 found: a second message, behind the state,
  with no text lost. Documented, and tested with a relay that holds the frames back until after the commit.
- **The next attempt of an entry voids what the last one wrote.** It is another run over the same checkpoint, so it does
  the same task again: the mapper kept attempts by task alone, which would have joined the two texts into one message,
  or dropped the second as an older attempt's. It now says `llm4s.attempt_discarded` and counts afresh.
- **The example service** has `llm4s.deploy-service.relay`: `off` by default, `sealed` or `plaintext`. Its workers'
  agents stream only with it on. A store that is neither `postgres` nor `memory` is refused with it, as its instances
  would get nothing. `PostgresLiveRelay.open(settings, protection, metrics)` takes the store's own settings for it.
- **`llm4s.relay.outbound.frames` has a `queue`** (review of R3): the runtime's outbox and the PostgreSQL relay's own
  queue wrote one gauge between them, so it read 0 while frames waited behind a `NOTIFY` that hung.
- **A PostgreSQL relay whose sending thread died starts another** (review of R3), which goes on with what waits: a fatal
  error, from a frame too deep to be written for one, had ended the sending for good.

## Prior art

- **LangGraph Platform** streams a background run's output to any server replica through Redis pub/sub, with the
  run's events also kept for `stream_mode` resumption (its deployment docs require Redis beside Postgres). llm4s
  differs by storing nothing and adding no service.
- **PostgreSQL `LISTEN`/`NOTIFY` as a wake-up** (Graphile Worker): most systems send a hint and read rows, as
  `ChangeNotifier` does. Sending data is less common because of the 8000-byte limit and the shared queue, which
  decisions 5 and 3 handle.
- **Phoenix PubSub** relays broadcast messages between nodes without storing them, best effort, the model chosen here.

These were read from their public documentation, not their code; claims about them are unverified beyond that.

## Breaking changes

None. `GraphRuntime` gains a last, defaulted constructor parameter and a Java-friendly overload; the relay types are
new `@Experimental` types in the frozen `llm4s-agent`, made under the RFC of open question 5. With `LiveRelay.none`,
behaviour is unchanged. The documented meaning of `LiveGap` gains the relayed case (events missed on another runtime),
and the guide states the weaker upper bound for relayed events. The PostgreSQL module is Beta and gains new types
only; no schema step, no config key. (The unpublished example service has one, `llm4s.deploy-service.relay`.)
