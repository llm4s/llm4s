---
layout: page
title: Migrations
description: "Which LLM4S upgrade page do I need? Find the release you are on, then read its page and every later release's, grouped by what you use."
search_title: "Migrate between LLM4S versions: upgrade guides"
nav_order: 16
has_children: true
type: upgrade
# The upgrade pages between 0.x releases, removed: the API was not stable before 1.0.
redirect_from:
  - /migrations/0-2-to-0-4-1
  - /migrations/0-2-to-0-4-1.html
  - /migrations/0-4-1-to-0-5-0
  - /migrations/0-4-1-to-0-5-0.html
  - /migrations/0-4-1-to-0-5-0-agents
  - /migrations/0-4-1-to-0-5-0-agents.html
  - /migrations/0-4-1-to-0-5-0-api-cleanup
  - /migrations/0-4-1-to-0-5-0-api-cleanup.html
  - /migrations/0-4-1-to-0-5-0-configuration
  - /migrations/0-4-1-to-0-5-0-configuration.html
  - /migrations/0-4-1-to-0-5-0-modules
  - /migrations/0-4-1-to-0-5-0-modules.html
  - /migrations/0-4-1-to-0-5-0-providers
  - /migrations/0-4-1-to-0-5-0-providers.html
  - /migrations/0-5-0-to-0-5-1
  - /migrations/0-5-0-to-0-5-1.html
  - /migrations/0-5-1-to-0-6-0
  - /migrations/0-5-1-to-0-6-0.html
  - /migrations/0-6-0-to-0-7-0
  - /migrations/0-6-0-to-0-7-0.html
  - /migrations/0-6-0-to-0-7-0-agents-tools-rag
  - /migrations/0-6-0-to-0-7-0-agents-tools-rag.html
  - /migrations/0-6-0-to-0-7-0-providers-and-config
  - /migrations/0-6-0-to-0-7-0-providers-and-config.html
  - /migrations/v0.2.9-to-v0.3.0
  - /migrations/v0.2.9-to-v0.3.0.html
---

# Which page do I need?
{: .no_toc }

Find the release you are upgrading from, then read its page and every page above it in the table, oldest first. Each
page holds the notes for one release, grouped by what you use: providers, agents, RAG, configuration, tools and MCP,
Java, and observability.
{: .fs-6 .fw-300 }

| You are on | Read | What changed |
|---|---|---|
| 1.1.x | [1.1 → 1.2](1-1-to-1-2) | 1.2 is not released yet: the notes for what has merged since 1.1.0, none so far |
| 1.0.x | [1.0 → 1.1](1-0-to-1-1), and [1.0 → 1.1: RAG and memory](1-0-to-1-1-rag-and-memory) | No `@Stable` API breaks in 1.x: behaviour changes, deprecations, and changes to Beta and Experimental modules; `openai` sections move to the Responses API |
| 0.7.0 | [0.7.0 → 1.0.0](0-7-0-to-1-0), then the pages above | The stability release: an error's `provider` is a `ProviderId`, a cut-off `withOutput` answer ends `Truncated`, Anthropic's `max_tokens` default follows the model |
| 0.6.x or earlier | [Migrating from 0.x to 1.0](0x-to-1x), then every page above | The API was not stable before 1.0: one Scalafix rule per starting release, and no page per 0.x release |

On any 0.x release, [Migrating from 0.x to 1.0](0x-to-1x) is the path to 1.0.0 in one page, with the one-line
Scalafix command for your release.

The [Migration Guide](../reference/migration) is an index of every note by release. A link to one of its notes, from
the CHANGELOG, an issue or the Scaladoc, still lands there and links to the note's page.
