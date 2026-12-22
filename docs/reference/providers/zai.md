---
layout: page
title: Z.ai
description: "Configure the Z.ai provider in LLM4S: GLM models, API key, how reasoning effort maps onto each GLM model, and structured output."
search_title: "Z.ai GLM provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 10
type: reference
module: llm4s-openai-compatible
---

# Z.ai
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Z.ai (GLM models) ships in `llm4s-openai-compatible`, as [DeepSeek](deepseek) and [OpenRouter](openrouter) do.

See the
[installation guide](../../getting-started/installation#for-deepseek-zai-openrouter-mistral-cohere-and-any-openai-compatible-endpoint).

## Configuration

```hocon
llm4s {
  providers {
    zai-main {
      provider = "zai"
      model = "GLM-4.7"
      # apiKey defaults to ZAI_API_KEY
      # baseUrl defaults to https://api.z.ai/api/paas/v4
    }
  }
}
```

The key comes from `ZAI_API_KEY`, bound to `llm4s.credentials.zai.apiKey`.

## Reasoning

Z.ai maps it onto what the configured GLM model documents. Thinking is on by default, and
`reasoning_effort` defaults to `max` on the models that accept it. The mapping only ever rises with
the effort, and `High` sends `max`, Z.ai's maximum and its default, so no level reasons more than
`High`:

| Model | `Thinking.Off` | `Minimal`, `Low` | `Medium` | `High`, `XHigh`, `Max` |
|---|---|---|---|---|
| GLM-5.4, GLM-5.3, GLM-5.3-Flash, GLM-5.3-FlashX | `reasoning_effort: low` | `low` | `high` | `max` |
| GLM-5.2 | `reasoning_effort: none` | `low` | `medium` | `max` |
| GLM-5.1, GLM-5, GLM-4.7, GLM-4.6, GLM-4.5 (and variants) | `thinking.type: disabled` | not sent | not sent | not sent |
| any other model | not sent | not sent | not sent | not sent |

GLM-5.4 and GLM-5.3 always think and reject `thinking.type: disabled`, so `Thinking.Off` gets the lowest effort
it accepts, as Z.ai advises; it still produces, and bills, thinking tokens, which the completion reports
as an `Adjusted` adjustment naming the model. `Thinking.Off` wins over a `reasoning` also set. `Minimal`
and `XHigh` have no Z.ai level of their own and are reported as adjusted. GLM-5.4 and GLM-5.3 accept only `low`, `high` and `max`. GLM-5.2
accepts `none`, `low`, `medium`, `high` and `max`, but Z.ai currently runs `low` and `medium` as
`high` on it; llm4s still sends the level requested. The GLM-4.x and earlier GLM-5 models document
no `reasoning_effort`, so a level set for one is reported `Dropped`. With `reasoning` unset, neither field is sent. A GLM thinking
model's `reasoning_content` is returned on the message and sent back (see [Thinking in conversation history](thinking-history)).

## Structured output

Z.ai documents only `text` and `json_object` for `response_format`, and its models answer a `json_schema`
request in prose. So `ResponseFormat.JsonSchema` goes to Z.ai as `json_object`, with the schema added to the
system message (a new first message if the conversation has none), the route Z.ai's structured-output guide
documents. The completion reports it as an `Adjusted` adjustment: the schema is an instruction to the model,
and nothing on Z.ai's side enforces it.
