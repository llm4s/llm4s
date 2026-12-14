---
layout: page
title: "RFC 0017: Client tools in llm4s-agent"
description: "RunConfig.clientTools, AgentBuilder.withClientTools and Suspension.clientCalls in the frozen llm4s-agent, for AG-UI frontend tools that suspend."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
type: project
module: llm4s-agent
---

# RFC 0017: Client tools in `llm4s-agent`

- **Status:** Proposed
- **Author(s):** @Somay-kousis
- **Tracking issue:** [#3457](https://github.com/llm4s/llm4s/issues/3457)
- **Pull request:** this one; the design is [#3536](https://github.com/llm4s/llm4s/pull/3536),
  [`docs/superpowers/specs/2026-12-03-agui-client-tools-design.md`][design]

## Summary

A front end that declares tools in AG-UI's `RunAgentInput.tools` (a CopilotKit `useCopilotAction`, an
`@ag-ui/client` tool) should let an llm4s agent's model call them. The call suspends the run, the client runs the tool,
and its result resumes the call through `Agent.resume`, the path a server tool's question already takes. The [design]
(#3536, merged) settles the behaviour and slices the work C0 to C3. This RFC is slice C0, the design's open question 1:
the change to the public API of the Frozen `llm4s-agent` that the slices need. It proposes:

1. a new `RunConfig.clientTools` field on a `@Stable` growth-prone type, with an `@Experimental` setter;
2. `AgentBuilder.withClientTools()`, `@Experimental`;
3. a new `Suspension.clientCalls` field (`Suspension` is already `@Experimental`);
4. two new `@Experimental` types, `ClientToolSpec` and `ClientToolResult`;
5. the eleven name lookups in the tool loop that must also see a run's client tools.

Everything AG-UI-specific (the policy, the limits, decoding `tools` and `tool` messages, the events) is in
`llm4s-agent-agui`, Experimental, and needs no RFC ([design], Placement). Line numbers below are from `main` at
717cba7ab; paths are under `modules/agent/src/main/scala/org/llm4s/agent` unless named otherwise.

## Motivation

Tools are compiled into an agent's graph at `build()`. Each tool that can ask gets its own resume node,
`<agent>/ask/<tool>` (`graph/toolloop/ToolLoop.scala:1081-1084`, implemented at `:1706-1713`), and a call to a name
outside the build-time set is an error the model reads: `Unknown tool '<name>'` (`:1673-1674`, `:2621-2622`).
`ModelRequest.withTools` (`graph/middleware/AgentMiddleware.scala:126`) can change what one model call offers, but a
call to a tool added there still fails at execution. So a tool the client names per run cannot be offered, called or
resumed today without a public change to the runtime.

[RFC 0012](0012-agui-protocol) ignores `RunAgentInput.tools` and counts it (`llm4s.agui.ignored{field="tools"}`,
`modules/agent-agui/src/main/scala/org/llm4s/agent/agui/AguiInput.scala:70`). The maintainers asked on #3449 for the
"suspend-as-client-tool follow-up". If nothing changes, an AG-UI front end built on CopilotKit actions cannot use an
llm4s agent for anything but chat and server tools.

## Detailed design

### 1. The public additions

```scala
// llm4s-agent, org.llm4s.agent.graph.tool (new, @Experimental, growth-prone)
final case class ClientToolSpec private (name: String, description: String, parameters: ujson.Obj)
object ClientToolSpec:
  /** A ValidationError for a name outside [a-zA-Z0-9_-]{1,64} or a schema whose root is not type: object;
   *  an empty `parameters` is read as {"type": "object"}. */
  def of(name: String, description: String, parameters: ujson.Obj): Result[ClientToolSpec]

// llm4s-agent, org.llm4s.agent.graph.tool (new, @Experimental, growth-prone)
final case class ClientToolResult private (content: ToolContent, error: Option[String]) // ReadWriter in the companion
object ClientToolResult:
  def apply(content: ToolContent, error: Option[String] = None): ClientToolResult
  // with withContent(ToolContent), withError(String), withError(Option[String])

// llm4s-agent, org.llm4s.agent.graph.RunConfig (@Stable, growth-prone): an eleventh field
final case class RunConfig private (/* the ten fields of 1.0.0 */, clientTools: Vector[ClientToolSpec])
  @Experimental def withClientTools(tools: Vector[ClientToolSpec]): RunConfig
object RunConfig:
  def apply(/* the ten parameters, with their defaults */, clientTools: Vector[ClientToolSpec] = Vector.empty): RunConfig
  def apply(/* the ten parameters, no defaults */): RunConfig   // the 1.0.0 signature, forwarding

// llm4s-agent, org.llm4s.agent.AgentBuilder (@Stable)
@Experimental def withClientTools(): AgentBuilder

// llm4s-agent, org.llm4s.agent.Suspension (@Experimental, growth-prone): a seventh field
clientCalls: Vector[(InterruptId, ToolQuestionRequest)]
  def withClientCalls(value: Vector[(InterruptId, ToolQuestionRequest)]): Suspension
// apply gains `clientCalls = Vector.empty`; the six-parameter apply stays as a forwarding overload, as U0 kept
// the five-parameter one (AgentResult.scala:146-154)
```

Why each is needed:

- **`ClientToolSpec`** is what a run offers: name, description and schema, all the model needs. It is a type of
  its own, not an `AgentTool`, because a client tool has no `execute` a caller could supply: the loop builds the
  stand-in that asks. Only `of` builds one, so no unchecked name reaches the model; it has no `with*` setters, which
  would have to check again and return a `Result`.
- **`RunConfig.clientTools`** carries a run's tools. They belong to the run, like its budgets and breakpoints:
  a resume or a recover brings its own, as `interruptBefore` does (`graph/RunConfig.scala:94-99`). A delegated child's
  `RunConfig` is built fresh (`delegation/DelegationMiddleware.scala:212-221`), so a subagent never sees them.
- **`AgentBuilder.withClientTools()`** declares one more resume node, `<agent>/ask-client`, shared by every client
  call. The graph's shape then never depends on what a client sends, so a thread suspended under one tool list
  resumes under another, and an agent not built with it has exactly today's `GraphShape`. A client tool name cannot
  produce `ask-client`'s id: `ask/<tool>` ids contain a slash, and a tool name cannot
  (`graph/tool/ToolSet.scala:77`). It also makes the feature opt-in per agent.
- **`Suspension.clientCalls`** lists the pending calls at `ask-client` nodes, kept out of `questions` as delegated
  calls already are (`graph/toolloop/ToolLoop.scala:635-636`). A caller tells a client call from a server tool's
  question without parsing question JSON, and `llm4s-agent-agui` sends client calls only from it, after every server
  middleware has decided on them ([design], decision 5).
- **`ClientToolResult`** is the answer: `Agent.resume(threadId, Map(id -> writeJs(result)))`, from AG-UI or any
  caller. Its `error` follows AG-UI's `tool` message, whose `error` is "present alongside content rather than instead
  of it" (generated schema).

### 2. What the loop does with them

- **Admission.** A run whose `clientTools` is not empty fails before its first model call with a `ValidationError`
  when no agent of the family is built `withClientTools()`, when a client tool's name equals any name an agent of the
  family offers (its tools, its middleware's tools, its `handoff_to_*` stand-ins), or when a schema has a keyword the
  agent's `ToolArgumentValidator` does not support, as `ToolSet.of` refuses one today
  (`graph/tool/ToolSet.scala:86-92`).
- **Offering.** Each model call of an agent built `withClientTools()` offers the run's client tools after the agent's
  own (`ModelRequest(view, nodes.offered, system)`, `graph/toolloop/ToolLoop.scala:2053`). After a handoff to an agent
  built without it they are not offered, and a call to one there is `Unknown tool`.
- **Execution.** A call to a client tool resolves to an internal stand-in (`private[agent]`) whose `execute` returns
  `ToolOutcome.Ask` with `{"clientTool": "<name>"}`. Arguments are checked against the client's schema first, and
  `wrapToolCall` middleware runs around it, so an `ApprovalMiddleware` can hold a client call. The question goes to
  `ask-client`.
- **Answer.** `ask-client` rebuilds the stand-in from the stored call's name alone, so the resuming run need not list
  the tool. `content` becomes the call's result; with `error`, a `ToolOutcome.Error` carrying the error, then the
  content's text. The answer passes through `wrapToolCall` (`timed`, `graph/toolloop/ToolLoop.scala:2555-2565`) like
  any resumed call's.
- **No client tools in the config** (a `recover`, a worker's retry, a queued run): a client call the model made before
  a crash resolves to nothing and is recorded as `Unknown tool`, which the model reads. Queued runs have no client
  tools ([design], Non-goals).

### 3. The eleven lookup sites

Every name lookup in the loop is `tools.get(name)` on the agent's build-time `ToolSet` (`Prepared.tools`,
`graph/toolloop/ToolLoop.scala:894`, `:1011`, `:1647`). C1 routes each through one resolver: the agent's tools, then
the run's client tools. Rechecked on 717cba7ab; every one moved since the design's 2026-12-03 check, none was
removed, and none was added.

| # | Site | Where (design's line) | With client tools |
|---|---|---|---|
| 1 | A handoff stand-in clashing with a tool (`handoffNamesFree`) | `ToolLoop.scala:951` (`:941`) | Runs at `build()`, before any client tool is known, so it stays as it is; the run's check is the admission check of section 2 |
| 2 | `call-tool`, `Unknown tool` otherwise | `:1673-1674` (`:1622-1624`) | Resolves a client call to its stand-in |
| 3 | What a batch may write (`batchWrites`) | `:1722` (`:1671`) | A client tool writes nothing |
| 4 | A mixed handoff batch's recorded errors | `:1843` (`:1792`) | Recorded as for any tool |
| 5 | A recorded result (`record`) | `:2458` (`:2407`) | As for any tool |
| 6 | The name `ToolExecuted` carries (`executed`) | `:2548` (`:2497`) | The client tool's name, not `<unknown>` (`:783`) |
| 7 | A re-run after approval or a middleware question (`rerun`) | `:2621-2622` (`:2570-2571`) | Resolves, so an approved client call reaches `ask-client` |
| 8 | Lock scheduling (`schedule`) | `:2775` (`:2724`) | No locks |
| 9 | Lock scheduling, calls that declare locks | `:2779` (`:2728`) | No locks |
| 10 | Edited arguments within the scheduled locks (`locksCovered`) | `:2790` (`:2739`) | No locks, always covered |
| 11 | The resume node for an `Ask` (`askRefs.get`) | `:3102` (`:3047`) | `ask-client` for a client call |

C1 also has to teach four places about the new node, which are not name lookups and which the design did not list:
the `AgentNode.Tool` breakpoint continuations (`:1585-1586`, so a breakpoint after a tool holds an answered client
call too), the set of question nodes `questions` reads (`:1595`, which must leave `ask-client` out), one
`b.implement` for `ask-client` beside the per-tool ones (`:1706-1713`), and `AgentRun.status`, which builds every
`Suspension` (`AgentRun.scala:350-358`). The tools offered per model call (`:2053`) are section 2's.

## Alternatives

- **No runtime change, so no RFC: one static `client_tool(name, arguments)` meta-tool**, its description rewritten
  per model call by a middleware, every client call nested inside it. This fits today's API. Rejected: tool-calling
  models handle one generic tool with nested arguments worse than named tools, and the AG-UI mapper would have to
  unwrap every call ([design], decision 1).
- **Rebuild the agent per request with the client's tools as `AgentTool.Asking` tools.** No new public API either,
  but a graph is compiled per request and a resume node made per tool name, so a client that renames or drops a tool
  cannot resume its own pending call: the node is gone from the shape. Rejected.
- **Offer the tools through `ModelRequest.withTools` only.** Execution still answers `Unknown tool`. Rejected.
- **Client tools in `questions`, told apart by their question JSON.** No new `Suspension` field, but every caller
  would parse question JSON to know what the client must run. Rejected.
- **Client tools on `AgentBuilder` instead of `RunConfig`.** They change per request; an agent is built once.
  Rejected.
- **Do nothing.** AG-UI front ends keep losing their declared tools silently.

## Compatibility impact

- **Modules and tiers:** `llm4s-agent` (Frozen): `RunConfig` (`@Stable`) gains a field and an `@Experimental` setter;
  `AgentBuilder` (`@Stable`) gains an `@Experimental` method; `Suspension` (`@Experimental`) gains a field; two
  new `@Experimental` types. `llm4s-agent-agui` (Experimental): slice C2. `llm4s-core`: no change.
- **Binary:** `agent/mimaReportBinaryIssues` should pass against 1.0.0 with no filter. `RunConfig` gains its field
  as CLAUDE.md's rule for growth-prone types says: the constructor and `copy` are private, the ten-parameter `apply`
  is kept as an overload without defaults that forwards, which is how `ModelMetadata` gained `supportedEndpoints` in
  1.1.0 (`modules/core/src/main/scala/org/llm4s/model/ModelMetadata.scala:141-142`). `withClientTools` is a new name on
  both `RunConfig` and `AgentBuilder`, so MiMa's skipping of `@Experimental` methods with every overload of a name
  (`AgentBuilder.scala:126-131`) hides no `@Stable` member. Not yet run: C1 is not built.
- **The field's own tier.** The new getter `RunConfig.clientTools` returns an `@Experimental` type from a `@Stable`
  one, as `AgentStatus.Suspended` (an `@Experimental` case of the `@Stable` `AgentStatus`) returns `Suspension`
  (`AgentResult.scala:44-45`, `:97`). The design put `@Experimental` on the constructor parameter; no type in the
  repository does that, and whether a parameter annotation reaches the accessor MiMa reads is unverified. This RFC
  follows `RunConfig`'s own precedent instead: `interruptBefore` and `childRetention` are plain fields with
  `@Experimental` setters (`graph/RunConfig.scala:123-129`, `:160-163`). `ClientToolSpec` being `@Experimental`
  is what lets the field's contents change in a minor release.
- **Source:** additive for calls. `RunConfig()`, named arguments and a full positional ten-argument call all still
  compile (Scala discards an overload that needs defaults when another applies). A positional pattern on `RunConfig`
  or `Suspension` stops compiling. For `RunConfig` that is outside the source promise since 1.1.0, "a positional
  pattern on a growth-safe class" (`docs/reference/compatibility-policy.md:93-99`), which answers the design's question
  of whether a `@Stable` growth-prone type may gain a field this way. `PositionalPatternsGainFields`
  (`modules/scalafix-rules/rules/src/main/scala/org/llm4s/scalafix/PositionalPatternsGainFields.scala`) rewrites both:
  `RunConfig` joins `current` at 11, leaves 0.5.1's literal map (`:159`, `8 -> 10`) for its `toCurrent` part at 8,
  and joins `arity10` at 10; `Suspension` goes from 6 to 7 in `current` (`:68`).
- **Behaviour:** none for existing code. An agent not built `withClientTools()` has an unchanged `GraphShape`, and a
  run with no client tools resolves every name exactly as today.
- **Wire formats:** no schema changes. A client call's checkpoint holds a `ToolQuestionRequest` as any asking tool's
  does (`graph/toolloop/ToolLoop.scala:171-180`), at a new node id, with `{"clientTool": "<name>"}` as its question; the
  answer is `ClientToolResult`'s JSON, `{"content": <ToolContent>, "error": "..."}`, pinned by a test in C1. Durable
  events gain no content: `ToolExecuted` carries the client tool's name, a `[a-zA-Z0-9_-]{1,64}` identifier. Client
  descriptions and schemas are never stored.

## Migration

None for code that does not match `RunConfig` or `Suspension` by position. C1 adds a `changelog.d/agent-runtime/3457.md`
fragment, the `PositionalPatternsGainFields` entries above, and a note on the next release's migration page:

```scala
// before
case RunConfig(runId, tenant, principal, budgets, metadata, before, after, retention, children, trace) => ...
// after (Llm4sMigrateFrom_1_0 adds the `_`); better, read the fields by name
case RunConfig(runId, tenant, principal, budgets, metadata, before, after, retention, children, trace, _) => ...
```

## Open questions

The [design]'s open questions are recorded for the maintainers; none has been answered on #3457 or #3536. This RFC
answers question 1 by existing. Questions 2 to 5 are about `llm4s-agent-agui` (Experimental) and are decided in C2's
review; they are repeated here so that one place lists them.

1. Is this RFC the right scope, accepted before C1 merges, or is the meta-tool alternative preferred?
2. Off by default: an agent offers client tools only when built `withClientTools()`, and `AguiRun` passes them only
   when `AguiOptions.clientTools` allows (`ClientToolPolicy.none` by default)?
3. A new user message on a thread whose client calls are unanswered: `Decline` (error results, the resumed turn, the
   message not taken, `CUSTOM` `llm4s.message_not_taken`) by default, `Refuse` as a setting? A client that ignores
   `CUSTOM` events loses the user's message without a word.
4. Schema keywords the validator cannot check (`oneOf`, `$ref`, `allOf`, `const`, `format`, an object-valued
   `additionalProperties`): refused by default, with a lenient policy that leaves them unchecked?
5. Two llm4s turns in one AG-UI run (results, then a new message): not now?

Raised by this RFC:

6. `RunConfig.clientTools` as a plain field with an `@Experimental` setter (the `interruptBefore` precedent), rather
   than the design's annotated constructor parameter?
7. Admission refuses a run with client tools when no agent of the family is built `withClientTools()`, rather than
   ignoring them: a server that sets them by mistake learns at once, at the cost of a failed run.

[design]: https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-12-03-agui-client-tools-design.md
