---
layout: page
title: Cohere
description: "Configure the Cohere chat provider in LLM4S: the OpenAI-compatibility API, API key shared with the reranker, and what it supports."
search_title: "Cohere chat provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 12
type: reference
module: llm4s-openai-compatible
---

# Cohere
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Cohere chat ships in `llm4s-openai-compatible` and calls Cohere's
[OpenAI-compatibility API](https://docs.cohere.com/docs/compatibility-api)
(`https://api.cohere.ai/compatibility/v1`) rather than its native v2 `/v2/chat`:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

## Setup

1. **Get API key** from [dashboard.cohere.com](https://dashboard.cohere.com/api-keys)
2. **Export the key** - bound to `llm4s.credentials.cohere.apiKey`, which the Cohere reranker in
   `llm4s-rag` shares, so one variable serves both. (Cohere's Python SDK prefers `CO_API_KEY`;
   llm4s reads `COHERE_API_KEY` only, the name it has always used.)

```bash
export COHERE_API_KEY=your-key
```

## Configuration

```hocon
llm4s {
  defaultProvider = "cohere-main"
  providers {
    cohere-main {
      provider = "cohere"
      model = "command-a-03-2025"
      # apiKey defaults to COHERE_API_KEY
      # baseUrl defaults to https://api.cohere.ai/compatibility/v1
    }
  }
}
```

A `baseUrl` naming Cohere's native API root
(`https://api.cohere.com`, with or without `/v1` or `/v2`), is mapped to
`<root>/compatibility/v1` and logged; a proxy root is treated the same way. A `baseUrl` already
ending in `/compatibility/v1` is used as it is.

## What it supports

Chat, **streaming** (text, tool calls and token usage), **tool calling**, structured output and
exchange logging. System messages are sent under the `developer` role, and a JSON schema as
`{"type": "json_object", "schema": ...}`, as Cohere's compatibility API documents.
`CompletionOptions.reasoning` is not sent. Cohere's reranker (`llm4s-rag`) is separate and
unchanged.

## Available Models

`command-a-03-2025` and the other Command models your key can use; see
[Cohere's model list](https://docs.cohere.com/docs/models).
