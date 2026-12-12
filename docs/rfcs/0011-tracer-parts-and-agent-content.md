---
layout: page
title: "RFC 0011: What a tracer wraps, and whose content an event carries"
search_title: "RFC 0011: tracer parts and whose content an event carries"
description: "Tracing.parts and TraceEvent.agentContent: additive 1.x changes that route an agent's model call to each tracing backend, and what waits for 2.0."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
type: project
since: 1.1.0
---

# RFC 0011: What a tracer wraps, and whose content an event carries

- **Status:** Proposed; the pull request that proposes it also implements it, for review as one change
- **Author(s):** llm4s maintainers
- **Tracking issue:** [#3459](https://github.com/llm4s/llm4s/issues/3459)
- **Pull request:** [#3465](https://github.com/llm4s/llm4s/pull/3465), which follows [#3461](https://github.com/llm4s/llm4s/pull/3461)

## Summary

Two additive members on `@Stable` types of `llm4s-core`, and the routing they make possible:

- `Tracing.parts`: a tracer that wraps other tracers says which. Default `Nil`.
- `TraceEvent.agentContent`: an event says that the message content it carries is an agent run's. Default `false`;
  `CompletionReceived` and `ToolExecuted` carry it as a field.

With both, the completion of an agent's model call is delivered to each tracing backend as that backend needs it:
placed under the run's span and without its usage where the agent's tracer reaches the backend, unplaced and with its
usage where it does not, and with its content withheld in both places unless the backend captures content. Nothing
`@Stable` is renamed, removed or given an abstract member. What a clean design would change in the contract is listed
under [Left for 2.0](#left-for-20).

## Motivation

An agent built with `withTracing(a)` emits a `chat` span for each model call, with the call's usage. If its client is a
`TracingLLMClient` traced to some tracer `c`, the client also emits a `CompletionReceived` for the same call, which
carries the content and, again, the usage. [#3438](https://github.com/llm4s/llm4s/issues/3438) made the call count
once per backend: each part of `c` that `a` reaches gets the completion without its usage, and every other part gets
it with its usage. Three things were left open ([#3459](https://github.com/llm4s/llm4s/issues/3459)):

1. **An application's own wrapper is opaque.** "Reaches" was worked out by matching on core's own wrapper classes.
   A class such as `final class Tagged(underlying: Tracing) extends Tracing` hides what it wraps, so an agent traced
   to `Tagged(langfuse)` with a client traced to `langfuse` counted every call twice in Langfuse.
2. **Placement doubled as the content rule.** Langfuse withheld content with `event.span.isDefined && !captureContent`:
   a placed event was taken to be an agent's content. So a part of `c` that `a` does not reach had to be handed the
   completion placed under a `chat` span it never receives. Unplaced, the same event exported the reply and the
   request's messages with `captureContent = false`; #3454 tried it and reverted it.
3. **A step that never commits.** Its completion is released under the run's span on every part of `c`, including
   parts that never receive that span.

## Detailed design

### 1. `Tracing.parts`

```scala
trait Tracing extends AutoCloseable {
  def traceEvent(event: TraceEvent): Result[Unit]
  def capturesContent: Boolean = false

  /** The tracers this one hands its events to, when it is a wrapper. `Nil` for a backend. */
  def parts: Seq[Tracing] = Nil
  // ...
}
```

The tracers `TracingComposer.combine`, `filter` and `transform` return declare theirs, as does the scrubbing wrapper
`Tracing.fromSettings` puts round a third-party backend. An application's wrapper adds one line:

```scala
final class Tagged(underlying: Tracing) extends Tracing {
  def traceEvent(event: TraceEvent): Result[Unit] = underlying.traceEvent(tag(event))
  override def parts: Seq[Tracing]                = Seq(underlying)
}
```

A tracer reaches another when it is that tracer (`eq`) or, through any depth of `parts`, wraps it. A tracer that lists
itself among its own parts is not followed round the loop.

**The name.** `parts` is the word the documentation of `TracingComposer.combine` and of content capture already uses
("one part of a `TracingComposer.combine` is enough"). `underlying` and `wrapped` read as one tracer, and a composed
tracer has several; `delegates` suggests the wrapper does nothing itself, which is untrue of a filter or a transform.

**Stability.** A plain member of the `@Stable` trait, not `@Experimental`: applications override it, and an override
of a member that a minor release could remove would be a worse promise than the member itself.

### 2. `TraceEvent.agentContent`

```scala
sealed trait TraceEvent {
  def span: Option[TraceSpan] = None

  /** Whether the message content this event carries is an agent run's. */
  def agentContent: Boolean = false
}

TraceEvent.CompletionReceived(..., span: Option[TraceSpan] = None, agentContent: Boolean = false)
TraceEvent.ToolExecuted(..., span: Option[TraceSpan] = None, agentContent: Boolean = false)

completion.withAgentContent(true)
tool.withAgentContent(true)
```

Both events are growth-prone data types (RFC 0002): a private constructor, a companion `apply` with defaults, `with*`
setters. The field is added last, as that recipe prescribes, and each event's 1.0 `apply` stays as a forwarding
overload. `TracingLLMClient` sets it on the completion of a call made inside a `TraceScope`; the agent's tool loop
sets it on the `ToolExecuted` it traces for a tool call's content.

A backend that records content only on request reads the marker instead of the placement. Langfuse's rule becomes:

```scala
private def withheld(event: TraceEvent): Boolean =
  (event.agentContent || event.span.isDefined) && !captureContent
```

The placement half stays in 1.x, so that an event some other emitter places without setting the marker is withheld
exactly as it was. The OpenTelemetry, file and console backends gate all content on `captureContent` alone and need
no change.

**Wire format.** `agentContent` is not written by `toJson`. It tells a backend how to treat the event it is handed;
it is not a fact about the call. `TraceEventWireFormatSpec` pins the JSON of both events, written against the code
before the field was added. The trace collector builds its spans from named fields and stores nothing new.

### 3. Routing an agent step's events

`TracingLLMClient` sends the events of an agent's model step through one router, for a committed step, an uncommitted
one and a failed call alike. For each part of the client's tracer:

| The part | Committed step's completion | Uncommitted step's completion, failed call's error |
|---|---|---|
| Reached by the agent's tracer | Under the `chat` span, without usage | Under the run's span, with usage |
| Not reached | Unplaced, with usage | Unplaced, with usage |

Core's own wrappers are walked one part at a time, each applying its own step (filter, transform, scrub) on the way,
as [#3461](https://github.com/llm4s/llm4s/pull/3461) arranged.

### The mixed case: an application's wrapper with some parts reached

An application's wrapper has `traceEvent` and nothing else: llm4s can hand it one event, which goes to all of its
parts. `parts` says what is behind it, not how to address one of them. So for a client tracer `W` with declared parts:

| The agent's tracer reaches | `W` is handed a committed completion |
|---|---|
| every part of `W` (or is `W`, or wraps it) | Placed, without usage |
| no part of `W`, or `W` declares none | Unplaced, with usage |
| some parts of `W` | Placed, with usage: **counted twice on the reached parts** |

The mixed case has no right answer for one event. It errs towards counting twice, for three reasons:

- A dropped usage cannot be recovered or noticed. The unreached part has no other record of the call, so its totals
  would be low with nothing to show it. A double count is visible: the reached part holds the same completion id on
  the `chat` span and on the completion.
- Over-reporting cost is the safe direction for a budget or an alert.
- It is what 1.0 handed every wrapper it could not see into. A wrapper that starts declaring `parts` never gets a
  worse result than before in this case, and a better one in the other two.

The event stays placed in the mixed case for the same reason: the reached part shows it in the run's trace, as in
1.0, and the marker keeps its content withheld on the unreached part. The way out of the mixed case is in the
application's hands: compose the parts with `TracingComposer.combine`, which llm4s can address one at a time.

### Left for 2.0

- **Declaring what a tracer wraps becomes mandatory.** `Nil` is wrong for every existing wrapper that does not
  override `parts`, and nothing tells its author. In 2.0 a wrapping tracer extends a wrapper base type, or
  implements an abstract member, and a tracer that forwards without declaring does not compile.
- **Per-part delivery through an application's wrapper**, which removes the mixed case: the wrapper base type exposes
  the step that today only core's wrappers have (`relay`).
- **Backend identity that survives wrapping.** Tracers are compared by `eq`, so two instances of one backend
  (`Tracing.fromSettings` called twice) are two backends. A backend-declared identity would fix that.
- **Placement means only placement.** Langfuse drops the `span.isDefined` half of its rule, and an emitter that places
  an event has to mark its content if it wants it withheld.
- **A tracer that records and forwards.** `parts` cannot say "and I am a backend too". Such a tracer should leave
  `parts` at `Nil` in 1.x.

## Alternatives

- **Do nothing in 1.x.** The double count behind an application's wrapper and the orphaned completions stay until 2.0.
  Rejected by the maintainers: both have additive fixes.
- **Carry the marker on the delivery, not the event** (`traceEvent(event, policy)`). `traceEvent(TraceEvent)` is the
  one abstract method of `Tracing`; a second entry point would be skipped by every existing wrapper, which would then
  forward the content without the policy. Rejected.
- **Carry the marker in `TraceSpan`.** The event that needs it is the unplaced one, which has no `TraceSpan`. Rejected.
- **A marker interface for wrappers** (`trait WrappingTracing extends Tracing`). It is a new top-level `@Stable` type
  to do what one concrete member does, and 2.0 would replace it with the base type above. Rejected for 1.x.
- **Drop the usage in the mixed case.** See above. Rejected.
- **Unplace the event in the mixed case.** The unreached part would be right and the reached part would lose the
  content from the run's trace and still count twice: two defects on a part that had one. Rejected.
- **Write `agent_content` into `toJson`.** It would change the JSON of every agent completion for readers that have
  no use for it. Rejected; it can be added later without a break.

## Compatibility impact

- **Modules and tiers:** `llm4s-core` (Frozen): `Tracing`, `TraceEvent`, `TraceEvent.CompletionReceived`,
  `TraceEvent.ToolExecuted`. `llm4s-agent` (Frozen): no API change. `llm4s-observability` (Beta): `LangfuseTracing`'s
  behaviour only.
- **Binary:** `sbt core/mimaReportBinaryIssues` and `agent/mimaReportBinaryIssues` pass against 1.0.0 with no filter.
  The new members are concrete; each event keeps its 1.0 `apply`.
- **Source:** code that builds or reads these events by field compiles unchanged. A positional pattern on
  `CompletionReceived` or `ToolExecuted` gains one argument, as RFC 0002 says a growth-prone type's may; the
  `Llm4sMigrateFrom_1_0` Scalafix rule adds the `_`. No release has shipped the 16- and 7-argument forms that `span`
  made, so a 1.0 user sees one change.
- **Behaviour:** a part of the client's tracer that the agent's tracer does not reach gets a model step's completion
  unplaced instead of under a span it never received, and a failed call's error likewise. An application's wrapper
  that declares no parts is such a part. Langfuse withholds nothing less than before.
- **Wire formats:** unchanged.

## Migration

A tracer of your own that wraps another declares it:

```scala
// before
final class Tagged(underlying: Tracing) extends Tracing {
  def traceEvent(event: TraceEvent): Result[Unit] = underlying.traceEvent(tag(event))
}

// after
final class Tagged(underlying: Tracing) extends Tracing {
  def traceEvent(event: TraceEvent): Result[Unit] = underlying.traceEvent(tag(event))
  override def parts: Seq[Tracing]                = Seq(underlying)
}
```

A backend of your own that withholds content reads `event.agentContent`, not `event.span.isDefined`. The note is in
the [migration guide](../reference/migration#what-a-tracer-wraps-and-whose-content-an-event-carries-3459).

## Open questions

- Whether 2.0 compares backends by a declared identity or keeps `eq`. The maintainers decide, with the 2.0 tracing
  contract.
- Whether `agentContent` should become a wider content policy (for example "never record") in 2.0. Nothing in 1.x
  needs more than the one bit.
