---
layout: page
title: Ollama
description: "Configure the Ollama provider in LLM4S: local open models with no API key, named section, structured output, think and embeddings."
search_title: "Ollama local models provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 16
type: reference
module: llm4s-ollama
---

# Ollama
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Ollama support - chat and embeddings - is the `llm4s-ollama` artifact, next to `llm4s-core`:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-ollama" % llm4sVersion
```

See the [installation guide](../../getting-started/installation#for-ollama-local-models).

## Setup

1. **Install Ollama** from [ollama.ai](https://ollama.ai)
2. **Pull a model:**

```bash
ollama pull mistral        # Downloads model
ollama serve               # Runs on http://localhost:11434
```

3. **Add a named section** to `application.conf` and select it as the default. No API key is
   needed, and `baseUrl` defaults to `http://localhost:11434`, where `ollama serve` listens.

## Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "ollama-local"
  providers {
    ollama-local {
      provider = "ollama"
      model    = "mistral"
      # baseUrl = "http://gpu-box:11434"  # optional: the default is http://localhost:11434
      # baseUrl = ${?OLLAMA_BASE_URL}       # optional: let OLLAMA_BASE_URL override the default
    }
  }
}
```

`CompletionOptions.presencePenalty` and `frequencyPenalty` are sent as `options.presence_penalty` and
`options.frequency_penalty`, when set.

## Structured output

`llm4s-ollama` honours `CompletionOptions.responseFormat` (and so `completeStructured`) through
the `format` field of `/api/chat`, for streaming and non-streaming calls alike:
`ResponseFormat.Json` sends `"format": "json"`, and `ResponseFormat.JsonSchema` sends the schema
object, which needs Ollama 0.5 or later. `JsonSchema.name` and `strict` have no Ollama equivalent
and are ignored. With no `responseFormat`, no `format` field is sent.

## Thinking (`think`)

`CompletionOptions.thinking` and `reasoning` are sent as `/api/chat`'s `think` field, which takes `true`, `false`, or
a level the model defines ([Ollama: thinking](https://docs.ollama.com/capabilities/thinking)). The client asks
`/api/show` once, on the first request that sets either, for the values the model takes (`thinking.values`), and
keeps the answer. On a server that lists none, a model whose `capabilities` lack `thinking` is sent no `think`, and
otherwise the model name decides: gpt-oss takes `low`, `medium` and `high`, every other model `true` and `false`.

- `reasoning` → the nearest level the model takes, or `true` on a model that takes only on and off (reported).
- `Thinking.Off` → `false`, or the lowest level on a model that cannot turn thinking off (reported).
- `Thinking.Adaptive` → `true`; a model that takes only levels keeps its default (`NotNeeded`).
- `Thinking.budget(n)` → `true` (reported), or dropped on a model that takes only levels: `think` has no budget.
- A model whose only value is `false` does not think: a request to think is reported `Dropped`.

The reply's `message.thinking` is the completion's thinking.

## Available Models

Any model in the [Ollama library](https://ollama.com/library) you have pulled, such as `llama3`, `llama3.1` or
`mistral` for chat and `nomic-embed-text` for embeddings: `ollama pull llama3` first, and `ollama list` shows what is
installed. Nothing leaves the machine, and there is no per-token cost.
