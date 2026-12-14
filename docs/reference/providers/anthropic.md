---
layout: page
title: Anthropic
description: "Configure the Anthropic Claude provider in LLM4S: API key, named section, models, thinking and sampling, prompt caching and web search."
search_title: "Anthropic Claude provider reference (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 2
type: reference
module: llm4s-anthropic
---

# Anthropic
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Anthropic support is the `llm4s-anthropic` artifact, next to `llm4s-core`; adding it registers the
provider:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-anthropic" % llm4sVersion
```

See the [installation guide](../../getting-started/installation#for-anthropic).

## Setup

1. **Get an API key** from [console.anthropic.com](https://console.anthropic.com/account/keys)
2. **Add a named section** to `application.conf` and select it as the default (below).
3. **Export the key** - `llm4s-anthropic` binds it to `llm4s.credentials.anthropic.apiKey`:

```bash
export ANTHROPIC_API_KEY=sk-ant-...
```

## Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "anthropic-main"
  providers {
    anthropic-main {
      provider = "anthropic"
      model    = "claude-opus-5-5"
      # apiKey = ${?ANTHROPIC_TEAM_API_KEY}   # optional; default: ANTHROPIC_API_KEY
      # baseUrl = "https://my-proxy.example.com"  # optional; default https://api.anthropic.com
      # headers { "X-Gateway-Route" = "eu-1" }    # optional; sent on every request (not x-api-key or Authorization)
    }
  }
}
```

## Available Models

Claude models such as `claude-opus-5-5`, `claude-sonnet-5-5` and `claude-haiku-5-5`; see
[Anthropic's model list](https://docs.anthropic.com/en/docs/about-claude/models). The context window of each comes from
the [model registry](../../reference/model-metadata).

## Costs

See [Anthropic's pricing](https://www.anthropic.com/pricing).

## Sampling parameters, thinking and output length

Claude Opus 4.7 and later, and every Claude 5 model (Sonnet 5 and 5.5, Haiku 5.5, Opus 5 and 5.5, the Fable and Mythos
models), changed what a request may carry. LLM4S follows the rules for you and reports what it changed on
`Completion.adjustments`:

| You set | Opus 4.6, Sonnet 4.6, Haiku 4.5 and earlier | Opus 4.7 and later, every Claude 5 model |
|---------|---------------------------------------------|------------------------------------------|
| nothing (`CompletionOptions()`) | no sampling parameter, no `thinking` | the same: the model's defaults apply |
| `withTemperature(t)` | `temperature: t` | not sent (the API answers any value but the default with a 400), reported `Dropped(Temperature, ...)` |
| `withTopP(p)` | not sent by this client, reported `Dropped(TopP, ...)` | the same |
| `withPresencePenalty(p)`, `withFrequencyPenalty(p)` | not sent: the Messages API has no penalty parameter. Reported `Dropped(PresencePenalty, ...)` and `Dropped(FrequencyPenalty, ...)` | the same |
| `withReasoning(level)` | `thinking: enabled` with the level's `budget_tokens` | `thinking: adaptive` and `output_config.effort: level` (a budget is a 400), reported `Adjusted(Reasoning, ...)` |
| `withThinking(Thinking.budget(n))` | `budget_tokens: n` | `thinking: adaptive`, reported `Adjusted(Thinking, ...)` |
| `withThinking(Thinking.Adaptive).withReasoning(level)` | adaptive at that effort, where the model takes it (4.6) | `thinking: adaptive` and `output_config.effort: level`, nothing to report |
| `withThinking(Thinking.Off)` | `thinking: disabled` | `disabled` where the model takes it; Sonnet 5.5, Opus 5.5, Fable and Mythos cannot turn thinking off, so nothing is sent and it is reported `Adjusted(Thinking, "Off", ...)` |

Which models these are comes from the [model registry](../../reference/model-metadata) (`supports_sampling_params`,
`supports_budget_thinking`), and from the model's name for an id the registry does not know, such as a new dated
snapshot: an unknown newer Claude is treated as one that rejects the parameters, because leaving one out only means
the model's default applies. `llm4s-bedrock` applies the sampling rule to Claude on Bedrock (`anthropic.claude-...`,
with or without a `us.`, `eu.`, `apac.` or `global.` prefix), and the generic `openai-compatible` client leaves out a
sampling parameter for a model the registry marks.

- **Effort is the control on a Claude 5 model.** Sonnet 5.5 always thinks, at effort `high` unless you say otherwise.
  For a chat reply or a tool-calling agent that is often more than the task needs: set
  `CompletionOptions().withReasoning(ReasoningEffort.Low)` (or `Medium`) for the model call, as
  [Cost controls](../../guide/cost-controls#thinking-and-reasoning-effort) describes.
- **The output limit follows the model when you set no `maxTokens`.** The API requires `max_tokens`, so the client
  sends a default: on a streamed call the model's maximum output tokens, from the
  [model registry](../../reference/model-metadata) (128,000 for the current models); on a non-streamed call the same
  capped at 16,000, because nothing of a non-streamed reply arrives until all of it is generated and the request
  has 10 minutes by default; and 8,192 for a model the registry does not know. An explicit `withMaxTokens(n)` is
  always sent as given. (Until 0.7.0 the default was 2048 for every model.)
- **Thinking is spent from the same allowance as the answer.** A long answer, or a hard question at a high effort,
  can use all of `max_tokens` before any text is written: the completion then has
  `finishReason == FinishReason.Length` and little or no content, and an agent turn ends `AgentStatus.Truncated`,
  with an empty partial answer when there was no text at all. Stream such calls, raise `maxTokens` (with a
  `timeouts.request` to match on a non-streamed call), or lower the effort.

## Tips

- Supports prompt caching for repeated queries: `CompletionOptions().withPromptCache(PromptCache.default)` sends
  `cache_control` breakpoints ([provider-side prompt caching](../../guide/cost-controls#provider-side-prompt-caching))

## Web search

Set `webSearch = true` in an `anthropic` section and every request carries Anthropic's server-side web search
tool (`web_search_20250305`). The model then decides per request whether to search, and the sources its answer
cites arrive on `Completion.citations` (see [Citations and grounding sources](citations)):

```hocon
llm4s.providers.claude-search {
  provider  = "anthropic"
  model     = "claude-sonnet-5-5"
  webSearch = true
}
```

It is off by default. Anthropic bills each search on top of tokens, and an organization administrator has to
allow web search in the Console first. The tool is sent beside your own tools; Anthropic runs the search itself,
so it never reaches a `ToolRegistry` and the completion's `toolCalls` do not include it.
