---
layout: page
title: "RFC 0012: AG-UI protocol support"
description: "Agent.pending, PendingTurn and a stream overload on the frozen Agent, all @Experimental, and llm4s-agent-agui, a new Experimental module for AG-UI."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
---

# RFC 0012: AG-UI protocol support

- **Status:** Proposed; to be accepted before slice U0 merges
- **Author(s):** @Somay-kousis, at the maintainers' request on #3449
- **Tracking issue:** [#2451](https://github.com/llm4s/llm4s/issues/2451)
- **Pull request:** [#3466](https://github.com/llm4s/llm4s/pull/3466); the design is [#3449](https://github.com/llm4s/llm4s/pull/3449)
  (`docs/superpowers/specs/2026-12-01-agui-protocol-design.md`)

## Summary

A front end that speaks [AG-UI](https://docs.ag-ui.com) (CopilotKit, or any `@ag-ui/client`) drives an llm4s agent
with no llm4s-specific client code. The design on [#3449](https://github.com/llm4s/llm4s/pull/3449) settles the event
mapping, interrupts, state and input, and splits the work into slices U0 to U4. This RFC decides only what the RFC
process asks for, which the review of #3449 named:

1. **A change to a Frozen module's public API**: three `@Experimental` additions to `llm4s-agent` (slice U0).
2. **A module's tier**: a new module, `llm4s-agent-agui`, at the Experimental tier (slice U1).

It also covers a third trigger the review did not name: `AguiStateView`, a trait applications implement, is a new SPI.

## Motivation

The mapping has to answer a resume and a reloaded client from what the thread holds, not from the run that suspended.
Today nothing public reads a suspended thread's pending interrupts: `Agent.delegatedPending` is `private`
(`Agent.scala:368`), and `GraphRuntime.suspendedResult` is `private[agent]` (`GraphRuntime.scala:925`). A module in
`org.llm4s.agent.agui` could reach the second, but MiMa does not guard it, so any internal change would break the
module silently. And `Agent.stream` with a `UserMessage` passes no `history` (`Agent.scala:398-402`), so a new thread
cannot be seeded from a client's earlier messages with content parts kept.

AG-UI itself moves fast: its repository tagged six releases between 2026-11-12 and 2026-12-01. A frozen module cannot
follow it.

## Detailed design

### 1. Three `@Experimental` additions to `Agent` (slice U0)

```scala
// on Agent: None when the thread is not suspended; another tenant's thread is TenantMismatch
@Experimental def pending(threadId: ThreadId, config: RunConfig = RunConfig()): Result[Option[PendingTurn]]

// on Agent: the UserMessage turn, with a history for a new thread (a ValidationError on an existing one,
// as for the String overload)
@Experimental def stream(threadId: ThreadId, message: UserMessage, config: RunConfig, history: Seq[Message],
                         nested: Boolean)(listener: StreamEvent => Unit): Result[AgentRun]

// org.llm4s.agent; growth-prone (RFC 0002): private constructor, companion apply, with* setters
@Experimental final case class PendingTurn private (suspension: Suspension, taskCalls: Map[InterruptId, ToolCallId])
```

`pending` reads the thread's `Suspension` along the path `delegatedPending` already takes. `taskCalls` maps the first
segment of each delegated composite id to the root thread's `task` call it goes through. `Suspension` does not keep
that id, and for a nested interrupt (`p~c~g`) `ChildRef.toolCallId` names the child's own `task` call instead
(design, "What exists today"). The AG-UI mapping needs it to send only the result of a resumed call.

All three stay `@Experimental` until a later RFC promotes them. The design's decisions 4 and 7 say how they are used.

### 2. `llm4s-agent-agui`, Experimental (slice U1)

- **Package** `org.llm4s.agent.agui`, as `llm4s-agent-memory` ships `org.llm4s.agent.harness.memory`.
- **Dependencies**: `llm4s-agent` only. No HTTP library and no AG-UI SDK. The module writes `AguiEvent`s and SSE
  frames to a callback, and a server passes them to its own response.
- **Tier**: Experimental, with every top-level type `@Experimental`. The module follows the AG-UI protocol in minor
  releases, each change with a CHANGELOG line and a migration note.
- **What it names on the wire**: AG-UI's own event shapes, plus the `CUSTOM` event names (`llm4s.live_gap`,
  `llm4s.attempt_discarded`, `llm4s.handed_off`), the `RUN_ERROR` codes (`llm4s:*`) and the `metadata.llm4s` fields
  the design lists. They belong to the module's Experimental API, not to a persisted format: the mapper stores
  nothing.
- **Coupling**: the module calls `AgentRun`'s `private[llm4s]` `cancelAndAwaitEnd` and `awaitEnded` to free a thread
  when the client goes away. Both modules build together, so a change to either fails to compile here when both
  come from one release (the BOM pins them); a mismatched pair could fail at runtime.

### 3. `AguiStateView`, an Experimental SPI

```scala
trait AguiStateView:
  def view(checkpoint: Checkpoint): Result[Option[ujson.Value]]
object AguiStateView:
  val none: AguiStateView                    // the default: no state is shown
  def keys(ids: String*): AguiStateView
```

An application implements it to choose which part of a thread's state a front end may see. It is passed as a value,
not discovered through `META-INF/services`. It is `@Experimental` with the module, so a member may be added in a minor
release. Proposed here, beyond what the tier requires: until it is promoted, a new member gets a default.

## Alternatives

- **The protocol inside `llm4s-agent`**: ties the frozen module's releases to AG-UI's. Rejected.
- **Only in the HTTP server project**: every llm4s server would repeat the mapping, and the server project would have
  to track `llm4s-agent`'s types. Rejected.
- **Read the suspension through `GraphRuntime.suspendedResult`**: reachable from `org.llm4s.agent.agui`, but not guarded
  by MiMa. Rejected for a public, tested read.
- **Return `Suspension` from `pending`**: it cannot name the root `task` call of a nested delegated interrupt. Rejected.
- **Add `history` to the existing `UserMessage` overload of `stream`**: `@Experimental` allows it, but it breaks every
  caller's source for something only seeding needs. Rejected for an additive overload.
- **Depend on an HTTP library or the AG-UI Java SDK**: every server would carry it. Rejected.

## Compatibility impact

- **Modules and tiers:** `llm4s-agent` (Frozen): `Agent` gains `pending` and a `stream` overload, and there is a new
  type `PendingTurn`, all `@Experimental`. `llm4s-agent-agui`: new, Experimental. `llm4s-core`: no change.
- **Binary:** `agent/mimaReportBinaryIssues` should pass against 1.0.0 with no filter. An `@Experimental` type is
  skipped with its companion. An `@Experimental def` is skipped together with every overload of its name
  ([API Stability](../reference/api-stability)); `pending` is a new name, and both existing `stream` overloads are
  already `@Experimental` (`Agent.scala:398`, `:417`), so no `@Stable` member loses its check. Not yet run: U0 is not
  built.
- **Source:** additive. The new `stream` overload has no defaults (only the `String` overload has them, which Scala
  requires), and its five parameters keep it apart from the four-parameter `UserMessage` overload.
- **Behaviour:** none for existing code.
- **Wire formats:** none. No durable event gains content, and no checkpoint, event log or config key changes.

## Migration

None. U0 adds a `changelog.d/agent-runtime/2451.md` fragment; U1 adds the module's own fragment and a migration note,
as the "Adding a module" checklist asks.

## Open questions

- Whether `taskCalls` belongs on `Suspension` (also `@Experimental` and growth-prone) rather than on `PendingTurn`. The
  maintainers decide when either is promoted.
- AG-UI follow-ups, each its own issue: an answer schema on `ToolQuestion`
  ([#3456](https://github.com/llm4s/llm4s/issues/3456)), frontend tools as suspending tools
  ([#3457](https://github.com/llm4s/llm4s/issues/3457)), and a cross-instance relay of live events
  ([#3458](https://github.com/llm4s/llm4s/issues/3458)).
- Where the AG-UI sources disagree (the design's P1 to P5), slice U1 checks again against the release then current.
