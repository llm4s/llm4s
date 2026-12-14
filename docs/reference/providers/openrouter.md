---
layout: page
title: OpenRouter
description: "Configure the OpenRouter provider in LLM4S: one key for many vendors' models, and how reasoning maps onto Claude and OpenAI models."
search_title: "OpenRouter provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 9
type: reference
module: llm4s-openai-compatible
---

# OpenRouter
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

OpenRouter ships in `llm4s-openai-compatible`, as [DeepSeek](deepseek) and [Z.ai](zai) do: many vendors' models
behind one key.

See the
[installation guide](../../getting-started/installation#for-deepseek-zai-openrouter-mistral-cohere-and-any-openai-compatible-endpoint).

## Configuration

```hocon
llm4s {
  providers {
    openrouter-main {
      provider = "openrouter"
      model = "anthropic/claude-sonnet-5.5"
      # apiKey defaults to OPENROUTER_API_KEY
      # baseUrl defaults to https://openrouter.ai/api/v1
    }
  }
}
```

The key comes from `OPENROUTER_API_KEY`, bound to `llm4s.credentials.openrouter.apiKey`.

## Reasoning

OpenRouter maps `CompletionOptions.reasoning` onto the underlying model: a thinking budget for
Claude models, `reasoning_effort` for OpenAI o-series models, nothing for the rest. For a Claude model,
`Thinking.Budget(n)` is the budget, and `Thinking.Off` sends no thinking block; any other `thinking` is reported
as dropped. A budget, a `reasoning` level's included, is at least 1024 and below `maxTokens` when you set it.
With `maxTokens` unset no `max_tokens` is sent, and the budget is fitted below the model's maximum output
tokens when the model registry states them. For a model it states none for, which is most of OpenRouter's Claude
ids today, the budget is kept below 32,000, the smallest maximum output of a Claude model that thinks, and a
budget cut that way is reported `Adjusted` on `Completion.adjustments`:

| `reasoning`, `maxTokens` unset | Model in the registry (128,000 output) | Model not in the registry |
|---|---|---|
| `Minimal` | 1,024 | 1,024 |
| `Low` | 2,048 | 2,048 |
| `Medium` | 8,192 | 8,192 |
| `High` | 32,768 | 31,999 |
| `XHigh` | 49,152 | 31,999 |
| `Max` | 65,536 | 31,999 |

Set `maxTokens` above the budget you want to lift the 31,999.

A model's `reasoning` and `reasoning_details` are returned on the message and sent back (see
[Thinking in conversation history](thinking-history)).
