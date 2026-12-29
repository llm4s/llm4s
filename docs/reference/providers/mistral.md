---
layout: page
title: Mistral
description: "Configure the Mistral provider in LLM4S: API key, named section, embeddings, Magistral thinking and what the Mistral dialect supports."
search_title: "Mistral provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 11
type: reference
module: llm4s-openai-compatible
---

# Mistral
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Mistral ships in `llm4s-openai-compatible`: Mistral's API is
the OpenAI `/v1/chat/completions` format, so it runs on the shared client with a small dialect.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

## Setup

1. **Get API key** from [console.mistral.ai](https://console.mistral.ai/api-keys)
2. **Export the key** - `llm4s-openai-compatible` binds it to `llm4s.credentials.mistral.apiKey`:

```bash
export MISTRAL_API_KEY=your-key
```

## Configuration

```hocon
llm4s {
  defaultProvider = "mistral-main"
  providers {
    mistral-main {
      provider = "mistral"
      model = "mistral-large-latest"
      # apiKey defaults to MISTRAL_API_KEY
      # baseUrl defaults to https://api.mistral.ai - the API root; requests go to
      # <baseUrl>/v1/chat/completions, and a baseUrl already ending in /v1 is used as it is
    }
  }
}
```

## What it supports

Chat, **streaming** (text, tool calls and token usage), **tool calling**, structured output
(`ResponseFormat.Json` and `ResponseFormat.JsonSchema`), model listing and exchange logging.

- **Tool-call ids.** Mistral accepts only nine-letter-or-digit ids. Its own pass through; any
  other id in the conversation (from another provider, say) is mapped to a stable nine-character
  one, the same for the call and its answer.
- **Reasoning models** (Magistral) return their reasoning as `Completion.thinking`, and stream it
  as thinking deltas.
- `CompletionOptions.reasoning` is not sent: only some Mistral models accept `reasoning_effort`.

## Embeddings

The same module and the same key embed text, through Mistral's `/v1/embeddings`:

```bash
export EMBEDDING_MODEL=mistral/mistral-embed
export MISTRAL_API_KEY=your-key
```

| Model | For | Vector size |
|---|---|---|
| `mistral-embed` | text | 1024 |
| `codestral-embed` | code | 1536 |

- Texts are sent in calls of at most 64 texts and 32,000 characters, one after the other, because Mistral refuses a
  call that is too large. A longer text goes alone. The first call that fails fails the request.
- A query and a document are embedded alike, so a request's `purpose` is not sent.
- `codestral-embed` can also return vectors of another size. The provider does not ask for one, so you get its default.
- `MISTRAL_EMBEDDING_BASE_URL` (`llm4s.embeddings.mistral.baseUrl`) sends embeddings to another address. It is read as
  the `baseUrl` of a chat section is, with or without `/v1` at the end.

How to use embeddings is in the [Embeddings guide](../../guide/embeddings).
