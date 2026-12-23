---
layout: page
title: RFCs
description: "How to propose a change to the LLM4S public API with an RFC: when one is needed, the process, and the list of RFCs with their status."
parent: Reference
nav_order: 7
has_children: true
permalink: /rfcs/
type: project
---

# RFCs: proposing a change to the public API

1.0.0 is released: a breaking change to a Frozen module needs a deprecation cycle and a major release
([Compatibility and Deprecation Policy](../reference/compatibility-policy)). Before 1.0, APIs were still being fixed
and improved: a break shipped with a migration note, and an RFC was optional.
An RFC is where a change is proposed, in the open, before it is built: one Markdown file in this directory,
reviewed as a pull request. The process is deliberately small. [GOVERNANCE.md](https://github.com/llm4s/llm4s/blob/main/GOVERNANCE.md)
already says who decides; this page says where the proposal lives and what it covers.

## When an RFC is required

For:

- Any change to the public API of a **Frozen** module ([API Stability](../reference/api-stability)): a new, changed
  or removed public type or member, whether or not MiMa would flag it.
- A module's **tier**: making a module Frozen, Beta or Experimental, or moving it between tiers.
- A new **SPI**, something users or other modules implement, that is `@Stable`: part of a Frozen module's promised
  API (`ProviderDescriptor` and `TracingBackend` are the existing ones). Making an `@Experimental` SPI `@Stable`
  later needs one too.
- A change to a **published wire format**: a checkpoint or session format, a persisted schema, a config key that
  existing `application.conf` files use.

## When it is not

- A change to a Beta or Experimental API that moves no tier. Write one anyway for a change that is large or
  contested, or that sets a pattern later changes will follow; RFC 0008 and RFC 0009, written before 1.0, are examples.
- Bug fixes that keep the documented behaviour, and documentation.
- Internals: anything `private`, `private[llm4s]` or in a non-public package.
- **Beta** and **Experimental** APIs. Their changes need only a migration note in the CHANGELOG. Write an RFC anyway
  if the change is large or contested; nothing forbids one.
- A new SPI introduced as `@Experimental`. It needs what any Experimental API needs, and a merged design record
  (under `docs/design/` or `docs/superpowers/specs/`) that the pull request links, because implementers outside the
  repository will build on it.
- A purely additive change that follows a pattern an accepted RFC already settled, for example a new field on a
  growth-prone data type added as [RFC 0002](#index) prescribes. Say which RFC it follows in the pull request.
- A new **version** of a checkpoint format or store schema that reads everything earlier versions wrote and is
  rolled out as [Upgrades](../guide/agents/multiple-machines#upgrades) already documents (a full stop: every
  instance stopped before the new release starts). It needs a *Breaking changes* line in the CHANGELOG and a
  migration note saying the release changes the format. The RFC is for changing that upgrade rule, or for a version
  that can no longer read an older one.

When in doubt, ask on the issue; a maintainer says whether an RFC is needed.

## How it works

1. **Proposed.** Copy [0000-template.md](0000-template) to `NNNN-short-title.md` with the next free number, fill it
   in, add a row to the index below, and open a pull request labelled `rfc`. Link the issue it answers, if any.
2. **Final comment period.** When the discussion has settled, a maintainer announces a final comment period of
   **7 days** on the pull request (and on Discord), so that anyone who has not read it yet can still object.
3. **Accepted** or **Rejected.** After the period, the maintainers decide as [GOVERNANCE.md](https://github.com/llm4s/llm4s/blob/main/GOVERNANCE.md)
   describes (lazy consensus, or a maintainer majority when contested) and the pull request is merged with the
   status set either way. A rejected RFC is kept, with the reason: it records what was considered.
4. **Implemented.** The implementing pull request links the RFC and sets its status, with the version it shipped in.

An accepted RFC can be amended by a later pull request; a change of direction is a new RFC that supersedes it.

## Index

| RFC | Title | Status | Tracking |
|---|---|---|---|
| [0001](0001-agent-baseline) | When `llm4s-agent` gets its MiMa baseline | Rejected: it takes the baseline with the other frozen modules | [#1281](https://github.com/llm4s/llm4s/issues/1281), [#1266](https://github.com/llm4s/llm4s/issues/1266) |
| 0002 | Growth-prone data types: `final case class X private`, companion `apply`, `with*` setters, no public `copy` | Accepted (recorded retroactively) | [#1133](https://github.com/llm4s/llm4s/issues/1133) pass 5; [policy](../reference/compatibility-policy#changing-a-frozen-api-without-breaking-it) |
| 0003 | Times in the public API: `FiniteDuration` for a duration, `Instant` for a point in time | Accepted (recorded retroactively) | [#1133](https://github.com/llm4s/llm4s/issues/1133) passes 6 and 7 |
| 0004 | A frozen module's public signatures expose no third-party type and no wildcard-importable implicit | Accepted (recorded retroactively) | [#1133](https://github.com/llm4s/llm4s/issues/1133) pass 8; enforced by `stabilityTierCheck` ([#2357](https://github.com/llm4s/llm4s/issues/2357)) |
| 0005 | Providers are `ProviderDescriptor`s discovered through `META-INF/services`; core ships none | Accepted (recorded retroactively) | [#1131](https://github.com/llm4s/llm4s/issues/1131), [#1132](https://github.com/llm4s/llm4s/issues/1132); [guide](../guide/writing-a-provider) |
| 0006 | Tracing backends are `TracingBackend`s selected by `TracingMode.Named`; core reads no backend's keys | Accepted (recorded retroactively) | [#1233](https://github.com/llm4s/llm4s/issues/1233), [#1133](https://github.com/llm4s/llm4s/issues/1133) |
| 0007 | Typed agent runtime: one execution model for the agent harness | Implemented (0.5.0 to 0.6.0; recorded retroactively) | [#1266](https://github.com/llm4s/llm4s/issues/1266); [design](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime-design.md) |
| [0008](0008-generation-controls) | Generation controls and reported adjustments: `thinking`, `promptCache`, `Completion.adjustments` | Implemented (0.7.0; follow-ups open) | [#2115](https://github.com/llm4s/llm4s/issues/2115); PRs [#2532](https://github.com/llm4s/llm4s/pull/2532), [#2617](https://github.com/llm4s/llm4s/pull/2617), [#2666](https://github.com/llm4s/llm4s/pull/2666), [#2706](https://github.com/llm4s/llm4s/pull/2706), [#2699](https://github.com/llm4s/llm4s/pull/2699), [#2710](https://github.com/llm4s/llm4s/pull/2710) |
| [0009](0009-model-call-contract) | The model call contract: a `FinishReason` on every `Completion`, stream endings, tool-call arguments | Implemented (0.7.0) | [#2613](https://github.com/llm4s/llm4s/issues/2613); PRs [#2681](https://github.com/llm4s/llm4s/pull/2681), [#2688](https://github.com/llm4s/llm4s/pull/2688), [#2700](https://github.com/llm4s/llm4s/pull/2700), [#2691](https://github.com/llm4s/llm4s/pull/2691), [#2702](https://github.com/llm4s/llm4s/pull/2702), [#2687](https://github.com/llm4s/llm4s/pull/2687) |
| [0010](0010-audio-and-large-media) | Audio content and media over 5 MiB: `ContentPart.Audio` in a 1.x minor release; large media by reference | Accepted (amended 2026-12-06: audio in 1.x) | [#3154](https://github.com/llm4s/llm4s/issues/3154) |
| [0011](0011-tracer-parts-and-agent-content) | What a tracer wraps, and whose content an event carries: `Tracing.parts`, `TraceEvent.agentContent` | Implemented in 1.1.0 | [#3459](https://github.com/llm4s/llm4s/issues/3459) |
| [0012](0012-agui-protocol) | AG-UI protocol support: `Agent.pending`, `Suspension.taskCalls` and an `Agent.stream` overload in the frozen `llm4s-agent`, all `@Experimental`; the new Experimental module `llm4s-agent-agui` | Accepted; partly in 1.1.0 | [#2451](https://github.com/llm4s/llm4s/issues/2451); design [#3449](https://github.com/llm4s/llm4s/pull/3449) |
| [0013](0013-llm4s-eval) | `llm4s-eval`: a new Experimental module, the `Scorer` and `Target` SPI, and run-record format 1; `org.llm4s.eval.dataset` moves in at Beta | Accepted; partly in 1.1.0 | [#3431](https://github.com/llm4s/llm4s/issues/3431); design [#3445](https://github.com/llm4s/llm4s/pull/3445) |
| [0014](0014-a2a-protocol) | A2A protocol support: the new Experimental module `llm4s-agent-a2a`, an agent served over A2A 1.0's JSON-RPC binding | Proposed (implemented in the proposing pull request) | [#2450](https://github.com/llm4s/llm4s/issues/2450); PR [#3554](https://github.com/llm4s/llm4s/pull/3554) |
| [0015](0015-live-event-relay) | A relay for live events across instances: the `LiveRelay` SPI, a `relay` parameter on `GraphRuntime` and a `ReadWriter` for `LiveEvent` in the frozen `llm4s-agent`, all `@Experimental` | Accepted; partly implemented for 1.2.0 | [#3458](https://github.com/llm4s/llm4s/issues/3458); design [#3534](https://github.com/llm4s/llm4s/pull/3534) |
| [0016](0016-tool-question-answer-schema) | An answer schema on `ToolQuestion`, sent as AG-UI's `responseSchema`; the pending question stores it rendered | Proposed; implemented for 1.2.0 | [#3456](https://github.com/llm4s/llm4s/issues/3456) |
| [0017](0017-agui-client-tools) | Client tools: `Agent.withClientTools`, `AgentBuilder.withClientToolSupport` and `Suspension.clientCalls` in the frozen `llm4s-agent`, all `@Experimental`, for AG-UI frontend tools that suspend | Proposed; implemented for 1.2.0 | [#3457](https://github.com/llm4s/llm4s/issues/3457); design [#3536](https://github.com/llm4s/llm4s/pull/3536) |
| [0018](0018-http-redirects-and-pinned-addresses) | A per-request redirect policy and a vetted address to connect to on `HttpRequest` in the frozen `llm4s-core`, with a `supports` check for clients that cannot honour them | Final comment period (ends 2026-12-30) | [#3712](https://github.com/llm4s/llm4s/issues/3712) |

Rows 0002 to 0006 were decided before this process existed. They are listed so that the log is complete from the
start; each links to where the decision was made and has no file of its own. Write one only if the decision is
revisited.

## Design documents

The documents in [`docs/design/`](https://github.com/llm4s/llm4s/tree/main/docs/design) describe how features were
built (the agent framework phases, the typed agent runtime and its stage slices). They are not RFCs and are not
rewritten as RFCs. A design that changes a Frozen API still needs an RFC for that change, which can be short and link
the design document for the detail.
