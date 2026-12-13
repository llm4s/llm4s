---
layout: page
title: Migrations
description: "Which LLM4S upgrade page do I need? Find the release you are on, then read its page and every later release's, grouped by what you use."
search_title: "Migrate between LLM4S versions: upgrade guides"
nav_order: 11
has_children: true
---

# Which page do I need?
{: .no_toc }

Find the release you are upgrading from, then read its page and every page above it in the table, oldest first. Each
page holds the notes for one release, grouped by what you use: providers, agents, RAG, configuration, tools and MCP,
Java, and observability.
{: .fs-6 .fw-300 }

| You are on | Read | What changed |
|---|---|---|
| 1.1.x | [1.1 → 1.2](1-1-to-1-2) | Unreleased: guardrails refuse more (tool results in JSON, fenced judge prompts, strict grounding) |
| 1.0.x | [1.0 → 1.1](1-0-to-1-1), and [1.0 → 1.1: RAG and memory](1-0-to-1-1-rag-and-memory) | No `@Stable` API breaks in 1.x: behaviour changes, deprecations, and changes to Beta and Experimental modules; `openai` sections move to the Responses API |
| 0.7.0 | [0.7.0 → 1.0.0](0-7-0-to-1-0), then the 1.0 → 1.1 pages | The stability release: an error's `provider` is a `ProviderId`, a cut-off `withOutput` answer ends `Truncated`, Anthropic's `max_tokens` default follows the model |
| 0.6.0 | [0.6.0 → 0.7.0](0-6-0-to-0-7-0), with its [providers and configuration](0-6-0-to-0-7-0-providers-and-config) and [agents, tools and RAG](0-6-0-to-0-7-0-agents-tools-rag) pages, then every page above | The baseline release: one retry rule and typed errors, typed finish reasons, `Thinking`, `ModelName`/`ProviderId` newtypes, final provider clients, the tiered `llm4s-agent`, permission-only RAG with a `SearchIndex` |
| 0.5.1 | [0.5.1 → 0.6.0](0-5-1-to-0-6-0), then every page above | Growth-safe types, `Secret` credentials, content-free tracing, provider modules no longer brought by the Java API |
| 0.5.0 | [0.5.0 → 0.5.1](0-5-0-to-0-5-1), then every page above | Multimodal content parts; harness middleware placement |
| 0.4.1 | [0.4.1 → 0.5.0](0-4-1-to-0-5-0), then every page above | The modularisation release: `llm4s-core` splits into per-concern artifacts, the agent runtime is rewritten, API keys are read from each vendor's variable. Its detail is on five pages: [agents](0-4-1-to-0-5-0-agents), [providers](0-4-1-to-0-5-0-providers), [configuration](0-4-1-to-0-5-0-configuration), [modules](0-4-1-to-0-5-0-modules) and [API cleanup](0-4-1-to-0-5-0-api-cleanup) |
| 0.2.x to 0.4.0 | [0.2 → 0.4.1](0-2-to-0-4-1), then every page above | Artifact coordinates, `MessageRole`, the error hierarchy and configuration |
| 0.2.9 | [v0.2.9 → v0.3.0](v0.2.9-to-v0.3.0) as well | Replace exception-throwing APIs with type-safe `Result[T]` |

On any 0.x release, [Migrating from 0.x to 1.0](0x-to-1x) is the path to 1.0.0 in one page: the one-line Scalafix
command and which notes apply to your release.

The [Migration Guide](../reference/migration) is an index of every note by release. A link to one of its notes, from
the CHANGELOG, an issue or the Scaladoc, still lands there and links to the note's page.
