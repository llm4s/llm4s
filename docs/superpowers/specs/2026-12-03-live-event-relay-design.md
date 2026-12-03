# Live events across instances: a relay SPI beside the checkpointer, sliced

Issue #3458. Follows from the AG-UI design (`2026-12-01-agui-protocol-design.md`, settled point 1) and RFC 0012
(`docs/rfcs/0012-agui-protocol.md`), which settled in-process runs only; the maintainer asked on #3449 for "a
cross-instance relay of live events" to be its own issue. Nothing here is built yet: this document settles the issue's
open points (ordering, the cost of a notify per delta, encryption on the wire) and slices the work.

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
   thread hash it does not follow, before opening them. The cost is fan-out: N instances each receive all frames.
4. **A subscriber that joins mid-run gets a `LiveGap`.** A late local `subscribe` misses earlier live events silently
   (`streaming.md`, "`stream*` vs `subscribe`"). A relayed run numbers its frames, so the receiver knows how many it
   missed. Recommended: report them as `LiveGap(n)`, as the issue's tests ask, and say in the guide that this is
   stricter than the local case.
5. **The RFC.** `LiveRelay` is a new SPI and changes `GraphRuntime`'s constructor in the frozen `llm4s-agent`; both
   require an RFC (`docs/rfcs/README.md:25-29`, "When an RFC is required"), `@Experimental` included. Recommended:
   one short RFC, accepted before slice R1 merges, as RFC 0012 was for the AG-UI module.

## Intent

A subscriber on one instance sees the text, reasoning and tool calls of a run that executes on another instance over
the same store, as a subscriber in the run's own process does, without any of that content being stored.

### Goals

1. A `GraphRuntime.subscribe` on a runtime with a relay receives another runtime's live events for the thread, as
   `StreamEvent.Live`, placed after the durable events committed before each was sent.
2. Live events stay never stored by llm4s. What PostgreSQL holds in transit is ciphertext unless the deployment names
   `Plaintext` (open question 2).
3. Lost frames are reported as `LiveGap(n)` with an exact count where the receiver can know it; a relay that is down
   costs live detail, never a durable event, a run or a commit.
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
- A forged or replayed frame shown to a subscriber as the run's own output.

## What exists today (checked against the code, 2026-12-03)

Paths are under `modules/agent/src/main/scala/org/llm4s/agent` unless named otherwise.

- **Live events are offered in process only.** A node's `progress` calls `hub.live(threadId, ...)`
  (`graph/GraphRuntime.scala:4128-4129`), and `EventHub.live` offers the event to the thread's dispatchers in that
  runtime, under `hubLock`, only while the run still holds its claim (`graph/EventHub.scala:535-539`). Nothing else
  receives it.
- **`LiveEvent`** (`graph/RunEvent.scala:426-435`): `threadId`, `runId`, `token: FencingToken`, `taskId`, `nodeId`,
  `name`, `version`, `payload`. The agent's live events (`events/AgentEvents.scala:18-34`) are `ModelCallStarted`
  (no content), `TextDelta`, `ThinkingDelta`, `ToolCallStarted`, `ToolCallResult` (content).
- **Each dispatcher filters live events by claim**: `offerLive` drops an event of an older claim than the run it
  observes (`superseded(token)`, `EventHub.scala:695`, `:933-946`), and queues one only while two live slots are
  free, else counts it for the next `LiveGap`.
- **The hub knows how far each thread has been handed over**: `handed`, the highest `seq` per thread a run holds
  (`EventHub.scala:276-280`). A run's claim commit is handed over before any of its live events is sent.
- **Durable events already cross runtimes** through the subscription's store watch (`WatchPolicy`,
  `graph/WatchPolicy.scala:38`; `Checkpointer.awaitEventsAfter`, `graph/Checkpointer.scala:348`). Live ones never do
  (`docs/guide/agents/streaming.md`, "Subscriptions across runtimes" and Limits).
- **PostgreSQL already uses `LISTEN`/`NOTIFY`**, as a hint only: `ChangeNotifier`
  (`modules/agent-checkpoint-postgres/.../ChangeNotifier.scala:20-37`) holds one dedicated connection per store,
  channel `llm4s_checkpoint_<schema>` (`:221-223`), payload a 64-bit hash of the thread id (`:229`), sent by
  `SELECT pg_notify(?, ?)` (`:264`) inside the commit's transaction (`PostgresCheckpointer.scala:306`, `:821-822`).
  Design record 4.51 sets the rules: a notification carries nothing of the thread, a missed one changes only when a
  waiter reads, the payload stays under `NOTIFY`'s 8000 bytes.
- **Sealing**: `PayloadCipher` (`encryption/PayloadCipher.scala:22-30`, `private[encryption]`) is AES-256-GCM bound to a
  `place`, keyed per thread through `EncryptionKeySource` (`ofThread`, `:119`). `EncryptingRunQueue`
  (`encryption/EncryptingRunQueue.scala:5-42`) is the precedent for sealing another SPI beside the checkpointer: inputs
  sealed under the tenant's key, ids and the tenant left in plain.
- **The example service follows a queued run from the store**, not from a subscription: `RunSubmitter.follow`
  (`service/RunSubmitter.scala:174`) pages `eventsAfter`, and `AgentRoutes` writes them as SSE
  (`modules/deploy-service/.../AgentRoutes.scala:138-149`).
- **Ordering across runtimes** is only by durable `seq`; live events have none (`streaming.md`, "Ordering across
  runtimes"; `GraphRuntime.scala:234-246`).
- `Agent.StreamCapacity` is 1024 (`Agent.scala:862`); an agent's runtime is set with `AgentBuilder.withRuntime`
  (`AgentBuilder.scala:324`).

## Placement

| What | Where |
|---|---|
| `LiveRelay` SPI, `RelayFrame`, `LiveRelay.none`, `InMemoryLiveRelay`, the `GraphRuntime` parameter, `EventHub` changes | `llm4s-agent`, `org.llm4s.agent.graph`, all `@Experimental` (RFC, open question 5) |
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
relayed frames into its subscriptions to the thread.

**Reasoning.** Durable events cross runtimes because the store holds them. Live events must not be stored, so their
transport is not part of the store's contract, and a store wrapper (`EncryptingCheckpointer`, `MeteredCheckpointer`)
should not have to forward it. A separate SPI is also opt-in per runtime: a batch worker that nobody watches need not
publish.

**Rejected.** *A `Checkpointer` method* (as `awaitEventsAfter` is): every store and wrapper would carry a transport
for data it must never store. *A relay table with a short TTL*: stores content, which the content rule forbids
(`streaming.md`, "Durable vs live"). *No relay* (open question 1): queued runs stay without text.

### 2. Frames: batched, numbered, placed by `afterSeq`

**Decision.** The publishing runtime batches each run's live events into frames. A `RelayFrame` carries, in plain:
the thread hash (as `ChangeNotifier.payload`), the tenant id, the run's `FencingToken`, an `origin` (the runtime's
random id), `relaySeq` (1, 2, ... per run claim), `afterSeq` (the hub's `handed` mark for the thread when the
frame's first event was sent) and `dropped` (events the publisher lost since the previous frame). Its `body` holds the
events and the thread id, sealed or not (decision 4). A frame is sent when it reaches `RelaySettings.maxFrameBytes`
(4 KiB by default) or `flushEvery` (50 ms) after its first event, whichever is first.

On receipt, the runtime drops a frame whose `origin` is its own (it delivered those events locally), whose thread it
does not follow, or whose `relaySeq` is not above the last one seen for that claim (a replay). It opens the rest and
gives each event to the thread's dispatchers, where a dispatcher holds it until it has delivered the durable events
up to `afterSeq`, then offers it through `offerLive` with the frame's token, so the claim filter applies unchanged.

**Reasoning.** A live event is sent after the durable events its run committed before it, and local subscribers see
it there. `afterSeq` keeps that placement across runtimes without giving live events a `seq`: the other runtime's
commits arrive through the watch, possibly after the frame, and the hold waits for them. The token filter needs the
run's claim commit delivered first, which `afterSeq` also ensures. Batching turns one notification per token into at
most twenty per second per streaming run.

**Rejected.** *A `seq` on live events*: they are not in the log, and two runtimes would race for numbers. *Deliver on
arrival*: a delta could come before the `RunStarted` of its own run. *One notification per event*: a 50
token-per-second answer is 50 database commits per second per run.

### 3. Gaps, backpressure and failure

**Decision.**

- **Publisher.** `publish` never blocks a run: frames go to a bounded outbound queue (`RelaySettings.outboundFrames`,
  1024) drained by one thread per relay. A frame that does not fit is dropped and its events counted in the next
  frame's `dropped`. A failed send drops the frame the same way. The run never sees either.
- **Receiver gaps.** A jump in `relaySeq` for a claim, or a `dropped` above zero, is a `LiveGap(n)` with the exact
  count where both are known (events in the missing frames are counted from the next frame's `dropped` only when the
  publisher knew them; otherwise frames, not events). A subscriber's first frame for a claim with `relaySeq > 1` is a
  `LiveGap` (open question 4).
- **Hold bound.** A held event waits at most `RelaySettings.holdFor` (2 seconds, above the 250 ms default poll) for
  its `afterSeq`. Past that, or beyond the dispatcher's live capacity, it is dropped and counted in the next `LiveGap`.
- **Trailing loss.** Frames lost after the last one received, at the end of a run, cannot be counted: the run's
  terminal durable event ends a run-scoped subscription first. The final answer is in the `AgentResult` and the
  closing checkpoint; the guide says so.
- **Relay down.** Subscriptions keep their durable events from the watch. When the relay's listener reconnects, the
  next frame of each run shows the jump. Nothing falls back to polling for content, since nothing is stored.
- **`Disconnected(lastSeq, Lagging)`.** Unchanged: resubscribe from `lastSeq` for durable events; live events lost
  meanwhile are a gap.

**Reasoning.** Locally, a slow listener loses live detail, never the turn (`streaming.md`, "Falling behind"). The
relay keeps that rule at every hop. Counting from `relaySeq` and `dropped` gives exact numbers in the common cases at
the cost of two integers per frame.

**Rejected.** *Blocking the publisher*: a slow database would slow every run on the instance. *A gap marker of
unknown size (`LiveGap(0)`) on every listener reconnect*: `0` already means a nested child's events were unreachable
(`RunEvent.scala:395-401`), and the next frame gives the real count.

### 4. Content on the wire: tenancy, sealing, retention

**Decision.**

- **Tenancy.** A frame names its run's tenant. A runtime gives relayed events only to dispatchers of that thread,
  each already checked against the thread's tenant at subscribe and screened on every durable event
  (`GraphRuntime.scala:385-398`). A frame whose tenant differs from the thread's, as the subscription last confirmed
  it, is dropped and counted (`llm4s.relay.rejected{reason="tenant"}`).
- **Sealing.** `EncryptingLiveRelay(inner, keys, settings)` seals each frame's `body` with `PayloadCipher`, under the
  tenant's key, bound to the place `relay / tenant / thread / token / relaySeq`, and opens it on receipt. A frame that
  does not open is dropped and counted (`reason="seal"`): forged and altered frames never reach a listener, and a
  replayed one is caught by `relaySeq` (decision 2). The plain header carries ids and counts only, as
  `EncryptingRunQueue` leaves ids and the tenant in plain.
- **PostgreSQL.** `PostgresLiveRelay` takes `RelayProtection.Sealed(keys, settings)` or `Plaintext`, no default (open
  question 2). `Sealed` wraps the relay in `EncryptingLiveRelay`, so `PayloadCipher` stays `private[encryption]`. With `Plaintext`, content passes through PostgreSQL's notification queue and, with statement logging
  on, its server log; the guide says so.
- **Retention.** llm4s keeps nothing: the outbound queue and the receiver's hold are memory, bounded above.
  PostgreSQL keeps a notification in its queue until every listener has read it, typically milliseconds; with
  `Sealed`, that is ciphertext.

**Reasoning.** On PostgreSQL, the channel is not access-controlled: any connected role can listen and notify. Sealing
covers both reading and forging with the key source operators already run for the store, and the thread id stays out
of the plain header as design 4.51 keeps it out of the checkpointer's payload. In process, `InMemoryLiveRelay` has no
wire and needs no sealing.

**Rejected.** *Content in a frame that only names the run, read back from the store*: there is nothing stored to read.
*TLS alone*: protects the connection, not the channel, which every role on the database shares.

### 5. PostgreSQL: one channel, its own connections, a queue guard

**Decision.** `PostgresLiveRelay` uses the channel `llm4s_live_<schema>` (hashed past 63 bytes, as `channelFor` does)
and two dedicated connections, neither from the checkpointer's pool: one `LISTEN`s, opened with the first relayed
subscription and kept until `close`, reconnecting with backoff as `ChangeNotifier` does; one sends, in autocommit.
A frame is a JSON envelope; a frame over 7000 bytes after sealing and encoding is split into numbered parts sent in
order and joined on receipt (a lost part drops the frame, counted). A single event over `maxEventBytes` (256 KiB) is
not sent and is counted in `dropped`. Before each batch of sends, at most once a second, the sender reads
`pg_notification_queue_usage()`; above `RelaySettings.queueGuard` (0.25) it drops frames, counted, until usage falls.

**Reasoning.** PostgreSQL's notification queue is shared by the whole database, and the checkpointer's own `NOTIFY`
runs inside each commit (`PostgresCheckpointer.scala:306`). A queue filled by relay traffic would make commits fail,
which the anti-goals forbid; the guard keeps the relay well below that. Separate connections keep a burst of frames
from delaying commit hints or holding a pooled connection. One channel follows design 4.51 (open question 3). The
envelope stays under the 8000-byte payload limit with room for the header.

**Rejected.** *Reusing `ChangeNotifier`'s connection*: its notifications are hints, read by waiters that must never
wait on data; mixing frames in makes a slow frame handler delay commit hints. *A channel per thread*: design 4.51's
reasons. *Dropping every event over 8000 bytes*: tool results are often larger, and a client would lose them all.

### 6. What AG-UI does with it

**Decision.** Nothing changes in `AguiMapper`: a relayed event is a `StreamEvent.Live`, and a gap a `LiveGap`, which
map to the content events and `CUSTOM` `llm4s.live_gap` as today (AG-UI design, decision 2). The in-process mode
stays the default (settled point 1). The queued follow mode of slice U4 subscribes through `GraphRuntime.subscribe`
on a runtime with a relay, with the scope's `RunConfig`, and so streams text, reasoning and tool calls; without a
relay it stays at durable fidelity. The closing `MESSAGES_SNAPSHOT` still repairs whatever a gap lost.

**Reasoning.** The mapper was designed over `StreamEvent`, not over where an event came from. Keeping the default
means a deployment with no relay behaves exactly as RFC 0012 accepted.

**Rejected.** *Making relayed follow the AG-UI default*: it would make the protocol's quality depend on an optional
transport.

### 7. Metrics

`llm4s.relay.published`, `llm4s.relay.received`, `llm4s.relay.dropped` (`reason`: `outbound_full`, `send_failed`,
`too_large`, `queue_guard`, `hold_expired`), `llm4s.relay.rejected` (`reason`: `tenant`, `seal`, `replay`), and a
gauge of the outbound queue's depth. No thread, run or tenant id as a label (Stage 5 rule 10).

## Public API

All `@Experimental`.

```scala
// llm4s-agent, org.llm4s.agent.graph
trait LiveRelay:
  def publish(frame: RelayFrame): Unit                                  // never blocks; drops and counts instead
  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription]
  def close(): Unit
object LiveRelay:
  val none: LiveRelay

trait RelaySubscription:
  def cancel(): Unit

// growth-prone; body: the events and the thread id, or a sealed envelope (EncryptingLiveRelay)
final case class RelayFrame private (threadHash: String, tenantId: Option[TenantId], token: FencingToken,
  origin: String, relaySeq: Long, afterSeq: Long, dropped: Int, body: ujson.Value)

final case class RelaySettings private (maxFrameBytes: Int, flushEvery: FiniteDuration, outboundFrames: Int,
  holdFor: FiniteDuration, maxEventBytes: Int, queueGuard: Double)          // growth-prone

final class InMemoryLiveRelay() extends LiveRelay                    // several runtimes in one process; tests

// a new GraphRuntime constructor parameter, last, defaulted, with a Java-friendly overload
final class GraphRuntime(checkpointer: Checkpointer, clock: Clock, claims: ClaimPolicy, watch: WatchPolicy,
                         relay: LiveRelay = LiveRelay.none, relaySettings: RelaySettings = RelaySettings.default)

// llm4s-agent, org.llm4s.agent.encryption
final class EncryptingLiveRelay private (inner: LiveRelay, keys: EncryptionKeySource, settings: EncryptionSettings)
    extends LiveRelay

// llm4s-agent-checkpoint-postgres
enum RelayProtection:
  case Sealed(keys: EncryptionKeySource, settings: EncryptionSettings)
  case Plaintext
object PostgresLiveRelay:
  def open(config: PostgresCheckpointerConfig, protection: RelayProtection): Result[LiveRelay]
```

## Slice plan

Each slice is one PR. R1 needs R0; R2 and R3 need R1; R4 needs R3.

| Slice | Delivers | Tested by |
|---|---|---|
| **R0** RFC | The RFC (open question 5): the SPI, the `GraphRuntime` parameter, `StreamEvent` docs for relayed gaps. | Review only. |
| **R1** SPI and in-memory | `LiveRelay`, `RelayFrame`, `RelaySettings`, `InMemoryLiveRelay`; publishing from `EventHub.live`; receipt, `afterSeq` hold, origin and replay drops, gap counting; `LiveRelayContract` in the testkit; guide sections; metrics; a `changelog.d` fragment. | Two runtimes over one `InMemoryCheckpointer` and one relay: a run on one, a subscriber on the other gets its `TextDelta`s, each after the durable events committed before it; a subscriber that joins mid-run gets `LiveGap(n)` with the right `n`; a dropped frame (a relay double that loses one) gives the exact gap; a frame from a superseded claim is dropped; a replayed frame is dropped; the publisher's own frames are not delivered twice; a full outbound queue drops and counts, and the run's result is unchanged; a held event past `holdFor` is a gap; another tenant's thread receives nothing; `LiveRelay.none` changes nothing (the existing streaming suites pass unchanged). |
| **R2** sealing | `EncryptingLiveRelay`, bound to its place; rotation through `KeyRotation` as for the run queue. | Round trip; a frame altered in body or header refused (`seal`); a frame moved to another thread, run or `relaySeq` refused; an unknown key counted, not thrown into the run; `KeyRotationContract`-style rotation. |
| **R3** PostgreSQL | `PostgresLiveRelay`, `RelayProtection`, parts, the queue guard, reconnect. | Unit: envelope and parts round trip, a lost part, an oversize event, guard on and off (a fake usage reader). `modules/it` (`@Docker`): two runtimes over one database, text deltas cross; a killed listener backend reconnects and the next frame reports the gap; `Plaintext` and `Sealed`; a raw `LISTEN` session on the channel sees no plaintext with `Sealed`; a forged `pg_notify` is refused; with the guard forced low, checkpoint commits keep succeeding. |
| **R4** service and AG-UI | `modules/deploy-service` wires a relay into worker and route runtimes and follows a queued run by subscription; the AG-UI follow mode uses it (AG-UI slice U4); guide updates. | A route test: a queued run on one worker, SSE on another instance carries text before the run ends; the AG-UI follow mode emits `TEXT_MESSAGE_*` for a queued run, `llm4s.live_gap` on a gap, and a closing `MESSAGES_SNAPSHOT` with the full text. |

## Prior art

- **LangGraph Platform** streams a background run's output to any server replica through Redis pub/sub, with the
  run's events also kept for `stream_mode` resumption (its deployment docs require Redis beside Postgres). llm4s
  differs by storing nothing and adding no service.
- **PostgreSQL `LISTEN`/`NOTIFY` as a wake-up** (Graphile Worker): most systems send a hint and read rows, as
  `ChangeNotifier` does. Sending data is less common because of the 8000-byte limit and the shared queue, which
  decisions 5 and 3 handle.
- **Phoenix PubSub** relays broadcast messages between nodes without storing them, best effort, which is the
  delivery model chosen here.

These were read from their public documentation, not their code; claims about them are unverified beyond that.

## Breaking changes

None. `GraphRuntime` gains a last, defaulted constructor parameter and a Java-friendly overload; `LiveRelay`,
`RelayFrame`, `RelaySettings`, `InMemoryLiveRelay` and `EncryptingLiveRelay` are new `@Experimental` types in the
frozen `llm4s-agent`, made under the RFC of open question 5. With `LiveRelay.none`, behaviour is unchanged. The
documented meaning of `LiveGap` gains the relayed case (a count of events missed on another runtime). The PostgreSQL
module is Beta and gains new types only; no schema step, no config key.
