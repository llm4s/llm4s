---
layout: page
title: xAI (Grok)
description: "Configure the xAI provider in LLM4S: Grok models, API key, named section, reasoning and what the xAI dialect supports."
search_title: "xAI Grok provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 13
cites_closed_issues: [1023]
type: reference
module: llm4s-openai-compatible
---

# xAI (Grok)
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

xAI's Grok models, through xAI's OpenAI-compatible Chat Completions API
(`https://api.x.ai/v1/chat/completions`). The provider ships in `llm4s-openai-compatible` as a
dialect on the shared client ([#1023](https://github.com/llm4s/llm4s/issues/1023)), and is Beta:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

## Setup

1. **Get API key** from [console.x.ai](https://console.x.ai)
2. **Export the key** - `llm4s-openai-compatible` binds it to `llm4s.credentials.xai.apiKey`:

```bash
export XAI_API_KEY=xai-...
```

## Configuration

```hocon
llm4s {
  defaultProvider = "xai-main"
  providers {
    xai-main {
      provider = "xai"
      model = "grok-4.7"
      # apiKey defaults to XAI_API_KEY
      # baseUrl defaults to https://api.x.ai/v1
    }
  }
}
```

The context window comes from the model registry when it lists the model, and otherwise from
xAI's published windows: 500k for `grok-4.5` to `grok-4.7`, 1M for `grok-4.3` and `grok-4.20`,
256k for the other Grok 4 models and 131072 for older ones.

## What it supports

Chat, **streaming** (text, tool calls and token usage), **tool calling**, images in user messages,
structured output, model listing (`/v1/models`) and exchange logging.

- **Reasoning output.** A reply's `reasoning_content`, where the model returns it (Grok 3 mini
  does), is `Completion.thinking`, and streams as thinking deltas. Grok 4.5 and later keep their
  reasoning encrypted and return it only on xAI's Responses API, so on Chat Completions they
  return none. Earlier turns' thinking is not sent back: Chat Completions has no field for it.
- **Reasoning tokens** are `TokenUsage.thinkingTokens`, from
  `usage.completion_tokens_details.reasoning_tokens`. xAI counts them outside `completion_tokens`
  and inside `total_tokens`.
- **Reasoning effort.** `CompletionOptions.reasoning` is sent as `reasoning_effort` where the model
  takes it, a level the model lacks as the nearest it has (reported as adjusted). xAI's reasoning models
  cannot stop reasoning, so `Thinking.Off` sends the lowest level, reported as adjusted:

| Model | `Thinking.Off` | `Minimal`, `Low` | `Medium` | `High` | `XHigh`, `Max` |
|---|---|---|---|---|---|
| `grok-4.6`, `grok-4.7` (and their `-latest` aliases) | `low` | `low` | `medium` | `high` | `xhigh` |
| `grok-4.5` (and its `-latest` alias) | `low` | `low` | `medium` | `high` | `high` |
| `grok-3-mini` (and variants) | `low` | `low` | `high` | `high` | `high` |
| any other model | not sent | not sent | not sent | not sent | not sent |

  `high` is the default on Grok 4.5 and later. `grok-4` rejects the parameter, and on
  `grok-4.20-multi-agent` it sets the number of agents, so neither is sent it. With `reasoning` and
  `thinking` unset nothing is sent.
- **Penalties.** xAI rejects `presence_penalty`, `frequency_penalty` and `stop` on reasoning models.
  llm4s never sends `stop`; a non-zero `presencePenalty` or `frequencyPenalty` is left out of a
  request to a reasoning model (logged once), and sent as given to a `-non-reasoning` model.
- xAI calls Chat Completions its **legacy** endpoint; new features ship on its Responses API, which
  this provider does not speak.

## Available Models

`grok-4.7` and the other models your key can use; see [xAI's model list](https://docs.x.ai/developers/models).
