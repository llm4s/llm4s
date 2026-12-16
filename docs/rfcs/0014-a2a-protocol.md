---
layout: page
title: "RFC 0014: A2A protocol support"
description: "llm4s-agent-a2a, a new Experimental module that serves an llm4s agent over the A2A (Agent2Agent) 1.0 JSON-RPC binding."
parent: RFCs
grand_parent: Reference
nav_exclude: true
type: project
module: llm4s-agent-a2a
since: 1.2.0
cites_issues: all
---

# RFC 0014: A2A protocol support

- **Status:** Proposed (implemented in the proposing pull request)
- **Author(s):** kannupriyakalra
- **Tracking issue:** [#2450](https://github.com/llm4s/llm4s/issues/2450)
- **Pull request:** [#3554](https://github.com/llm4s/llm4s/pull/3554); the design is
  [`docs/superpowers/specs/2026-12-05-a2a-protocol-design.md`][design]

## Summary

Any [A2A](https://a2a-protocol.org) client (another agent, an orchestrator, the A2A inspector) calls an llm4s agent
over the protocol: it reads the agent card, sends messages, streams the answer, answers the agent's approvals and
questions, and cancels a running task. The [design] settles the mapping and slices the work (A1 to A5). This RFC
decides the one thing the RFC process asks for: **a module's tier**. `llm4s-agent-a2a` is a new module at the
Experimental tier.

It adds nothing to a Frozen module, defines no SPI (nothing in it is meant to be implemented by users) and changes
no persisted format: the tasks it remembers live in memory.

## Motivation

A2A is how agents built on different frameworks call one another; LangGraph Platform serves it per assistant, and
llm4s has nothing ([Agent platform parity](../reference/agent-platform-parity), *Deferred*). The protocol changed
every method name and enum value between 0.3 and 1.0, so the code that speaks it must be able to move in a minor
release, which a Frozen module cannot.

## Detailed design

- **Placement**: `modules/agent-a2a`, artifact `llm4s-agent-a2a`, package `org.llm4s.agent.a2a`. It depends on
  `llm4s-agent` (compile) and nothing else; ujson arrives through it. No HTTP library: a server passes a request body
  to `A2aServer.handle` and writes the `A2aReply` back (a JSON body, or SSE frames).
- **Tier**: Experimental. Every top-level type is `@Experimental`: `A2aServer`, `A2aReply`, `A2aScope`, `A2aOptions`,
  `A2aAgentCard`, `A2aSkill`, `A2aProvider`, `A2aSse`. The A2A wire model is `private[a2a]` in this slice; the client
  slice (A3) proposes making it public, in this module and at this tier.
- **Uses only `llm4s-agent`'s public API**: `Agent.start`, `stream`, `startResume`, `streamResume`, `abandon`,
  `AgentRun.cancel` and `await`, the live `AgentEvents`. No `private[llm4s]` member, so no change to `llm4s-agent`
  can break the module without breaking its own users too.
- **Growth-prone types** (`A2aOptions`, `A2aAgentCard`, `A2aSkill`, `A2aProvider`) are `final case class X private`
  with a companion `apply` and `with*` setters.
- **Promotion** to Beta is a later RFC, once the adapter has served a real A2A client through a release and the
  client side (A3) has settled the wire model.

## Alternatives

- **A package in `llm4s-agent`**: ties the frozen module's releases to the protocol's.
- **Only in the HTTP server project**: every llm4s server would repeat the mapping, and the client side (A3), which
  the agent runtime itself uses, has no home there.
- **The issue's name, `llm4s-a2a`**: every module over the agent runtime is `llm4s-agent-*`.

## Compatibility

A new module; no existing artifact changes. As an Experimental module it may change in a minor release with a
CHANGELOG line and a migration note.

[design]: https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-12-05-a2a-protocol-design.md
