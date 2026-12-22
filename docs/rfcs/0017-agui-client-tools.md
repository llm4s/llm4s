---
layout: page
title: "RFC 0017: Client tools in llm4s-agent"
description: "Agent.withClientTools, AgentBuilder.withClientToolSupport and Suspension.clientCalls in the frozen llm4s-agent, for AG-UI frontend tools that suspend."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
type: project
module: llm4s-agent
---

# RFC 0017: Client tools in `llm4s-agent`

- **Status:** Proposed; slices C1 to C3 implemented for 1.2.0
- **Author(s):** @Somay-kousis
- **Tracking issue:** [#3457](https://github.com/llm4s/llm4s/issues/3457)
- **Pull request:** [#4009](https://github.com/llm4s/llm4s/pull/4009); the design is [#3536](https://github.com/llm4s/llm4s/pull/3536),
  [`docs/superpowers/specs/2026-12-03-agui-client-tools-design.md`][design]

## Summary

A front end that declares tools in AG-UI's `RunAgentInput.tools` (a CopilotKit `useCopilotAction`, an
`@ag-ui/client` tool) should let an llm4s agent's model call them. The call suspends the run, the client runs the tool,
and its result resumes the call through `Agent.resume`, the path a server tool's question already takes. The [design]
(#3536, merged) settles the behaviour and slices the work C0 to C3. This RFC is slice C0, the design's open question 1:
the change to the public API of the Frozen `llm4s-agent` that the slices need. It proposes, all `@Experimental`:

1. `Agent.withClientTools(tools)`: the same agent, offering a request's client tools on each run it starts or resumes;
2. `AgentBuilder.withClientToolSupport()`: an agent that can offer client tools at all;
3. a new `Suspension.clientCalls` field (`Suspension` is already `@Experimental`);
4. two new types, `ClientToolSpec` and `ClientToolResult`;
5. the twelve name lookups in the tool loop that must also see a run's client tools.

No `@Stable` type gains a member that names an `@Experimental` one. The design put the tools on `RunConfig`, a `@Stable`
type; that fails `stabilityTierCheck` (section "Where the tools ride", which gives each candidate's result).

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
// llm4s-agent, org.llm4s.agent.graph.tool (new, @Experimental, growth-prone: RFC 0002)
final case class ClientToolSpec private (name: String, description: String, parameters: ujson.Obj)
object ClientToolSpec:
  /** A ValidationError for a name outside [a-zA-Z0-9_-]{1,64} or a schema whose root is not type: object;
   *  an empty `parameters` is read as {"type": "object"}. */
  def of(name: String, description: String, parameters: ujson.Obj): Result[ClientToolSpec]

// llm4s-agent, org.llm4s.agent.graph.tool (new, @Experimental, growth-prone: RFC 0002)
final case class ClientToolResult private (content: ToolContent, error: Option[String] = None) derives ReadWriter
object ClientToolResult:
  def apply(content: ToolContent, error: Option[String] = None): ClientToolResult
  // with withContent(ToolContent), withError(String), withError(Option[String])

// llm4s-agent, org.llm4s.agent.Agent (@Stable): a new name, so MiMa still checks every @Stable member
@Experimental def withClientTools(tools: Vector[ClientToolSpec]): Agent

// llm4s-agent, org.llm4s.agent.AgentBuilder (@Stable)
@Experimental def withClientToolSupport(): AgentBuilder

// llm4s-agent, org.llm4s.agent.Suspension (@Experimental, growth-prone): a seventh field
clientCalls: Vector[(InterruptId, ToolQuestionRequest)]
  def withClientCalls(value: Vector[(InterruptId, ToolQuestionRequest)]): Suspension
// apply gains `clientCalls = Vector.empty`; the six-parameter apply stays as a forwarding overload, as U0 kept
// the five-parameter one (AgentResult.scala:146-154)
```

`ClientToolResult` keeps the default of `error` in its constructor because its `ReadWriter` is derived: the reader
fills a missing key from it (CLAUDE.md, growth-prone types).

Why each is needed:

- **`ClientToolSpec`** is what a run offers: name, description and schema, all the model needs. It is a type of
  its own, not an `AgentTool`, because a client tool has no `execute` a caller could supply: the loop builds the
  stand-in that asks. Only `of` builds one, so no unchecked name reaches the model; it has no `with*` setters, which
  would have to check again and return a `Result`.
- **`Agent.withClientTools`** gives a request's tools to the runs it starts and resumes:
  `agent.withClientTools(specs).streamResume(...)`. It returns a new `Agent` that shares the compiled graph, the
  runtime and everything else with the original, so it costs no `build()`. The tools belong to the request, as the
  design has them on `RunConfig`: a `recover` or a worker's retry made through an `Agent` without them has none.
  A delegated child never sees them: its run is started by the delegation middleware with a fresh `RunConfig`
  (`delegation/DelegationMiddleware.scala:212-221`), and C1 gives the internal carrier (below) none for it.
- **`AgentBuilder.withClientToolSupport()`** declares one more resume node, `<agent>/ask-client`, shared by every
  client call. The graph's shape then never depends on what a client sends, so a thread suspended under one tool list
  resumes under another, and an agent built without it has exactly today's `GraphShape`. A client tool name cannot
  produce `ask-client`'s id: `ask/<tool>` ids contain a slash, and a tool name cannot (`graph/tool/ToolSet.scala:77`).
  It also makes the feature opt-in per agent. (The design called it `AgentBuilder.withClientTools()`; renamed so it
  is not confused with `Agent.withClientTools(tools)`.)
- **`Suspension.clientCalls`** lists the pending calls at `ask-client` nodes, kept out of `questions` as delegated
  calls already are (`graph/toolloop/ToolLoop.scala:635-636`). A caller tells a client call from a server tool's
  question without parsing question JSON, and `llm4s-agent-agui` sends client calls only from it, after every server
  middleware has decided on them ([design], decision 5).
- **`ClientToolResult`** is the answer: `Agent.resume(threadId, Map(id -> writeJs(result)))`, from AG-UI or any
  caller. Its `error` follows AG-UI's `tool` message, whose `error` is "present alongside content rather than instead
  of it" (generated schema).

**Internal carrier (C1, not public).** The loop's nodes read a run through `RunContext`
(`graph/RunConfig.scala:266-267`, `@Experimental`, with `private[agent]` fields already). C1 adds one more `private[agent]` field for the run's client
tools, set from a `private[agent]` parameter of the runtime's start and resume paths that `Agent` passes; none is set
for a delegated child's run.

### 2. Where the tools ride: the candidates, prototyped

Each candidate was built on a scratch copy of 717cba7ab with a stub `ClientToolSpec`, and run through
`sbt stabilityTierCheck`, `agent/compile` and `agent/mimaReportBinaryIssues` (baseline `llm4s-agent` 1.0.0, no filter).
`stabilityTierCheck` fails a public member of a `@Stable` type whose signature names an `@Experimental` type,
constructor parameters included (#1818; `project/StabilityTiers.scala:20-28`, fixture `:806-826`).

| Candidate | `stabilityTierCheck` | compile | MiMa vs 1.0.0 |
|---|---|---|---|
| **A** (proposed): `ClientToolSpec` `@Experimental`; `Agent.withClientTools` `@Experimental`; one more defaulted parameter of `Agent`'s `private[agent]` constructor; `RunConfig` unchanged | passes | passes | passes |
| **B**: `ClientToolSpec` `@Stable`; `RunConfig.clientTools` as an eleventh field, the ten-parameter `apply` kept as a forwarding overload, `@Experimental` setter | passes | passes | passes |
| **C** (the design): `ClientToolSpec` `@Experimental`; `RunConfig.clientTools` as in B | fails: the `clientTools` field and the `apply` parameter (`RunConfig.scala:114` and `:190` in the scratch copy, not on main) name `@Experimental ClientToolSpec` | passes | passes |

A passes because `Agent` is a plain class with a `private[agent]` constructor, whose parameters are not members
(`project/StabilityTiers.scala:211-218`), and its new method is `@Experimental`. The design's
`@Experimental`-annotated constructor parameter on `RunConfig` and a `private[llm4s]` field both fail the same check
(reproduced on a scratch copy before this RFC was opened): the scan reads a case class's whole header.

**Recommended: A.** The whole feature stays `@Experimental` and can be changed or deleted in a minor release, as
the design intended, and no `@Stable` type changes. Its costs: a second, per-request `Agent` value, and the internal
carrier above, which B would not need (B's field reaches every node through `RunContext.config` already).

**Rejected:**

- **B, `ClientToolSpec` `@Stable`.** It passes, but it promises for all of 1.x a type shaped by a protocol that
  tagged six releases in three weeks ([RFC 0012](0012-agui-protocol), Motivation), before C2 and C3 have shown that its
  three fields are the right ones. `RunConfig.clientTools` would be a `@Stable` accessor for the life of 1.x even if
  the feature were withdrawn, and `RunConfig` would grow from 10 to 11 fields, with the `PositionalPatternsGainFields`
  entries that brings (0.5.1's map from its literal `8 -> 10`, `:159`, to its `toCurrent` part at 8; 0.6.0's at 10;
  `arity10` at 10).
- **C, the design's form.** Fails `stabilityTierCheck`, as above.
- **An exemption in `StabilityTiers` for this field.** The check has no exemption list for #1818 (only
  `ThirdPartyAllowed`, `:331`, and `GrowthExempted`, `:470`, for other rules). Adding one to let a `@Stable` type name
  an `@Experimental` one would weaken the promise #1818 enforces for every later case. Not prototyped; if the
  maintainers prefer B's shape without promising `ClientToolSpec`, this is the question to answer (open question 6).
- **`@Experimental` overloads of `run`, `start`, `stream`, `resume` taking `clientTools`.** MiMa skips an
  `@Experimental` method together with every overload of its name (`AgentBuilder.scala:126-131`, #2835), so an
  overload of `run` would stop MiMa checking the `@Stable` `run`. New names for each entry point would avoid that, at
  the cost of a dozen methods where A adds one.
- **An `@Experimental` holder type passed as `RunConfig`'s field.** Any holder named in `RunConfig`'s header fails
  as C does unless the holder is `@Stable`, which is B with an extra type.

### 3. What the loop does with them

- **Admission.** A run with client tools fails before its first model call with a `ValidationError` when no agent of
  the family is built `withClientToolSupport()`, when a client tool's name equals any name an agent of the family
  offers (its tools, its middleware's tools, its `handoff_to_*` stand-ins), when two client tools share a name (client
  tools never pass through `ToolSet.of`, which refuses duplicates today), or when a schema has a keyword the agent's
  `ToolArgumentValidator` does not support, as `ToolSet.of` refuses one today (`graph/tool/ToolSet.scala:86-92`).
- **Offering.** Each model call of an agent built `withClientToolSupport()` offers the run's client tools after the
  agent's own (`ModelRequest(view, nodes.offered, system)`, `graph/toolloop/ToolLoop.scala:2053`). After a handoff to
  an agent built without it they are not offered, and a call to one there is `Unknown tool`.
- **Execution.** A call to a client tool resolves to an internal stand-in (`private[agent]`) whose `execute` returns
  `ToolOutcome.Ask` with `{"clientTool": "<name>"}`. Arguments are checked against the client's schema first, and
  `wrapToolCall` middleware runs around it, so an `ApprovalMiddleware` can hold a client call. The question goes to
  `ask-client`.
- **Answer.** `ask-client` rebuilds the stand-in from the stored call's name alone, so the resuming request need not
  repeat the tool. `content` becomes the call's result; with `error`, a `ToolOutcome.Error` carrying the error, then
  the content's text. The answer passes through `wrapToolCall` (`timed`, `graph/toolloop/ToolLoop.scala:2555-2565`)
  like any resumed call's.
- **No client tools** (a `recover` through an `Agent` without them, a worker's retry, a queued run): a client call the model made before a crash
  resolves to nothing and is recorded as `Unknown tool`, which the model reads. Queued runs have no client tools
  ([design], Non-goals).

### 4. The twelve lookup sites

Every name lookup in the loop is a `get(name)` on an agent's build-time `ToolSet` (`Prepared.tools`,
`graph/toolloop/ToolLoop.scala:894`, `:1011`, `:1647`). C1 routes the ones that need it through one resolver: the
agent's tools, then the run's client tools. Rechecked on 717cba7ab against the design's lines of 2026-12-03. Every
site moved, by different amounts: #3468 (skip or edit a task a breakpoint holds, 2026-12-03) and #3523 (compensating
tool actions, 2026-12-12) both changed `ToolLoop.scala` since. None was removed; #3523 added site 12.

| # | Site | Where (design's line) | With client tools |
|---|---|---|---|
| 1 | A handoff stand-in clashing with a tool (`handoffNamesFree`) | `ToolLoop.scala:951` (`:941`) | Runs at `build()`, before any client tool is known, so it stays as it is; the run's check is the admission check of section 3 |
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
| 12 | The tool a compensation undoes (`toolOf`, read by `Agent.scala:399-400`) | `:544-545` (new, #3523) | No change needed: client tools declare no compensation, so no journal record names one |

C1 also has to teach four places about the new node, which are not name lookups and which the design did not list:
the `AgentNode.Tool` breakpoint continuations (`:1585-1586`, so a breakpoint after a tool holds an answered client
call too), the set of question nodes `questions` reads (`:1595`, which must leave `ask-client` out), one
`b.implement` for `ask-client` beside the per-tool ones (`:1706-1713`), and `AgentRun.status`, which builds every
`Suspension` (`AgentRun.scala:350-358`). The tools offered per model call (`:2053`) are section 3's.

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
- **Client tools on `RunConfig`**: candidates B and C of section 2. Rejected there.
- **Client tools on `AgentBuilder`.** They change per request; an agent is built once. `Agent.withClientTools`
  keeps the build and swaps only the request's tools. Rejected.
- **Do nothing.** AG-UI front ends keep losing their declared tools silently.

## Compatibility impact

- **Modules and tiers:** `llm4s-agent` (Frozen): `Agent` (`@Stable`) and `AgentBuilder` (`@Stable`) each gain one
  `@Experimental` method; `Suspension` (`@Experimental`) gains a field; two new `@Experimental` types. `RunConfig` does
  not change. `llm4s-agent-agui` (Experimental): slice C2. `llm4s-core`: no change.
- **Binary:** `agent/mimaReportBinaryIssues` passes against 1.0.0 with no filter for candidate A's shape (section 2:
  `Agent`'s constructor with one more defaulted parameter, `Agent.withClientTools`, `ClientToolSpec`). Both new
  methods are new names, so MiMa's skipping of `@Experimental` methods with every overload of a name
  (`AgentBuilder.scala:126-131`) hides no `@Stable` member. `Suspension` and the new types are `@Experimental`, which
  MiMa skips. `AgentBuilder`'s constructor is `private` and gains a plain parameter, as it has for other settings.
  The prototype did not include `Suspension.clientCalls`, `ClientToolResult` or `withClientToolSupport`; C1 runs MiMa
  on all of it.
- **Tiers:** `stabilityTierCheck` passes for candidate A (section 2). No `@Stable` member names an `@Experimental`
  type: `withClientTools` is itself `@Experimental`, and `Agent`'s constructor parameters are not members.
- **Source:** additive for every call. A positional pattern on `Suspension` stops compiling, which the `@Experimental`
  tier allows with a migration note (RFC 0002's pattern for growth-prone types, as U0 did for `taskCalls`).
  `PositionalPatternsGainFields`
  (`modules/scalafix-rules/rules/src/main/scala/org/llm4s/scalafix/PositionalPatternsGainFields.scala`) moves
  `Suspension` from 6 to 7 in `current` (`:68`), so `arity10`'s entry (`:250`, 5) widens a 1.0 pattern to 7. A pattern
  written against 1.1.0, whose `Suspension` already had 6 fields, matches no map: there is no 1.1 map and no
  `Llm4sMigrateFrom_1_1`. C1 adds an `arity11` map with `Suspension -> 6` and runs it from `Llm4sMigrateFrom_1_0`
  beside `arity10`, as `since05` runs `arity` and `arity06` together (`:323`); a pattern has 5 fields or 6, never both,
  so the two maps never both match. `RunConfig` needs no entry, since it does not change.
- **Behaviour:** none for existing code. An agent built without `withClientToolSupport()` has an unchanged
  `GraphShape`, and a run with no client tools resolves every name exactly as today.
- **Wire formats:** no schema changes. A client call's checkpoint holds a `ToolQuestionRequest` as any asking tool's
  does (`graph/toolloop/ToolLoop.scala:171-180`), at a new node id, with `{"clientTool": "<name>"}` as its question; the
  answer is `ClientToolResult`'s JSON, `{"content": <ToolContent>, "error": "..."}`, pinned by a test in C1. Durable
  events gain no content: `ToolExecuted` carries the client tool's name, a `[a-zA-Z0-9_-]{1,64}` identifier. Client
  descriptions and schemas are never stored.

## Migration

None for code that does not match `Suspension` by position. C1 adds a `changelog.d/agent-runtime/3457.md` fragment,
the `PositionalPatternsGainFields` entries above, and a note on the next release's migration page:

```scala
// before (1.1.0)
case Suspension(approvals, questions, middleware, breakpoints, delegated, taskCalls) => ...
// after (the Scalafix rule adds the `_`); better, read the fields by name
case Suspension(approvals, questions, middleware, breakpoints, delegated, taskCalls, _) => ...
```

C2 then uses the new field in `llm4s-agent-agui`: `AguiResumes.answering`
(`modules/agent-agui/src/main/scala/org/llm4s/agent/agui/AguiResumes.scala:32-37`) and `AguiResumes.answers`
(`:40-45`) both list a `Suspension`'s interrupts field by field, and each must take `clientCalls` too.

## Open questions

The [design]'s open questions are recorded for the maintainers; none has been answered on #3457 or #3536. This RFC
answers question 1 by existing. Questions 2 to 5 are about `llm4s-agent-agui` (Experimental) and are decided in C2's
review; they are repeated here so that one place lists them.

1. Is this RFC the right scope, accepted before C1 merges, or is the meta-tool alternative preferred?
2. Off by default: an agent offers client tools only when built `withClientToolSupport()`, and `AguiRun` passes them
   only when `AguiOptions.clientTools` allows (`ClientToolPolicy.none` by default)?
3. A new user message on a thread whose client calls are unanswered: `Decline` (error results, the resumed turn, the
   message not taken, `CUSTOM` `llm4s.message_not_taken`) by default, `Refuse` as a setting? A client that ignores
   `CUSTOM` events loses the user's message without a word.
4. Schema keywords the validator cannot check (`oneOf`, `$ref`, `allOf`, `const`, `format`, an object-valued
   `additionalProperties`): refused by default, with a lenient policy that leaves them unchecked?
5. Two llm4s turns in one AG-UI run (results, then a new message): not now?

Raised by this RFC:

6. The tools ride on a per-request `Agent` (candidate A), not on `RunConfig`. If `RunConfig` is preferred, it takes
   either a `@Stable` `ClientToolSpec` (candidate B) or a new exemption in `stabilityTierCheck`: which?
7. Admission refuses a run with client tools when no agent of the family is built `withClientToolSupport()`, rather
   than ignoring them: a server that sets them by mistake learns at once, at the cost of a failed run.

[design]: https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-12-03-agui-client-tools-design.md
