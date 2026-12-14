---
layout: page
title: OpenAI
description: "Configure the OpenAI provider in LLM4S: API key, named section, Chat Completions or Responses API, reasoning models, streaming usage and costs."
search_title: "OpenAI provider reference for Scala (LLM4S)"
parent: Providers
grand_parent: Reference
nav_order: 1
cites_closed_issues: [2900]
type: reference
module: llm4s-openai
---

# OpenAI
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

OpenAI support - chat, embeddings, and the Azure OpenAI and Requesty providers that share its
client - is the `llm4s-openai` artifact, next to `llm4s-core`; adding it registers the providers:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai" % llm4sVersion
```

See the [installation guide](../../getting-started/installation#for-openai-azure-openai-and-requesty).

## Setup

1. **Get an API key** from [platform.openai.com/api-keys](https://platform.openai.com/api-keys)
2. **Add a named section** to `application.conf` and select it as the default (below).
3. **Export the key** - `llm4s-openai` binds it to `llm4s.credentials.openai.apiKey`, which the
   section uses:

```bash
export OPENAI_API_KEY=sk-proj-...
```

## Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "openai-main"
  providers {
    openai-main {
      provider     = "openai"
      model        = "gpt-5.6-terra"
      # apiKey     = ${?OPENAI_BATCH_API_KEY}  # optional; default: OPENAI_API_KEY
      organization = ${?OPENAI_ORGANIZATION}   # optional, for multi-workspace accounts
      # baseUrl    = "https://my-proxy.example.com/v1"  # optional; default https://api.openai.com/v1
    }
  }
}
```

Without an `apiKey` line the section uses `OPENAI_API_KEY`. Set `apiKey` for a second account
or a variable name of your own; it wins over the shared key. `OPENAI_ORGANIZATION` is read only
because the section binds it.

## Which API a section uses

OpenAI serves chat on two HTTP APIs: Chat Completions (`/v1/chat/completions`) and the Responses API
(`/v1/responses`). Only the Responses API lets a current model reason while it calls tools, and only it can carry the
model's reasoning from one turn of a thread to the next. So an `openai` section that points at OpenAI itself uses
the Responses API for the models the model registry lists for it, and for a model the registry does not know;
everything else stays on Chat Completions, as in 1.0.x
([#2900](https://github.com/llm4s/llm4s/issues/2900)).

The client decides once, when it is built, and logs the choice and the reason at INFO, for example
`OpenAI client for model gpt-4-turbo uses chat-completions: the model registry does not list gpt-4-turbo for
/v1/responses; set api = responses to use it there`. The first rule that matches wins:

| # | When | API |
|---|---|---|
| 1 | Azure OpenAI (`provider = "azure"`) | Chat Completions |
| 2 | The section sets `api` (or the `OpenAIConfig` was built with `withApi`) | As set |
| 3 | The provider is not `openai` (Requesty), or an `OpenAIConfig` built in code belongs to another provider (one pointed at OpenRouter) | Chat Completions |
| 4 | The model registry marks the model `mode: responses`, a model OpenAI serves only there (the pro, codex and deep-research models: `o1-pro`, `o3-pro`, `gpt-5-pro`, `gpt-5.5-pro`, `gpt-5-codex`, `gpt-5.3-codex`, `o3-deep-research`, `o4-mini-deep-research`, ...) | Responses, wherever `baseUrl` points, even a gateway or proxy, and with an `openai/` prefix |
| 5 | `baseUrl` is not OpenAI's own `https://api.openai.com` (a proxy, a gateway, a mock server, or a regional host such as `eu.api.openai.com`) | Chat Completions |
| 6 | The model registry knows the model and does not list `/v1/responses` for it | Chat Completions |
| 7 | Otherwise: the registry lists `/v1/responses` for the model, or does not know it | Responses |

On `https://api.openai.com/v1`, with `api` unset, that means:

- **Responses:** `gpt-4o` and `gpt-4o-mini` (and the snapshots `gpt-4o-2024-08-06`, `gpt-4o-2024-11-20`,
  `gpt-4o-mini-2024-07-18`), `gpt-4.1`, most of the gpt-5 and later models (`gpt-5`, `gpt-5-mini`, `gpt-5.1`,
  `gpt-5.6-luna`, `gpt-5.6-terra`, `gpt-6-astra`, `gpt-6-luna`, `gpt-6.1-sol`, `gpt-6.1-terra`, ...) and `o3`: the
  models the registry lists for `/v1/responses`; and a model id the registry does not know, such as a model newer
  than the bundled data.
- **Chat Completions:** the models the registry knows and does not list there: `gpt-4-turbo`, `gpt-4`,
  `gpt-3.5-turbo`, `o1`, `o3-mini`, `o4-mini`, `gpt-4o-2024-05-13`, the dated audio-preview snapshots
  (`gpt-4o-audio-preview-2024-12-17`, `gpt-4o-audio-preview-2025-06-03`, `gpt-4o-mini-audio-preview-2024-12-17`),
  the `gpt-audio` family, the search models (`gpt-4o-search-preview`, `gpt-5-search-api`, ...), `gpt-5.5-cyber`,
  `gpt-5.5-cyber-preview` and `gpt-6-rosalind`.
- **A fine-tune** with an `ft:` entry in the registry for its base follows that entry; one with no `ft:` entry
  follows its base model. The bundled `ft:` entries (`ft:gpt-4o-mini-2024-07-18`, `ft:gpt-4.1-2025-04-14`,
  `ft:o4-mini-2025-04-16`, ...) list no endpoints, so `ft:gpt-4o-mini-2024-07-18:my-org::abc123` stays on Chat
  Completions although `gpt-4o-mini-2024-07-18` itself uses Responses. A fine-tune of a base the registry does not
  know is unknown, and uses Responses.

The INFO line logged when a client is built says which API that section chose, and why.

The bundled LiteLLM data is wrong about some of these, so llm4s corrects it with patch entries
([Model Metadata](../../reference/model-metadata#embedded-overrides)). On 2026-11-26 every OpenAI chat model in the
registry was sent one request on `/v1/responses`: `gpt-4o`, `gpt-4o-mini` and their three snapshots answered,
though LiteLLM lists no endpoints for them, so a patch lists `/v1/responses`; the `gpt-audio` models were refused
("not supported with the Responses API") though LiteLLM lists it, so a patch removes it, as it does for
`gpt-audio-mini-2025-10-06`, which could not be called but is the same family. The search models and `gpt-audio-1.5`
were refused too, and the registry already does not list them. `o1`, `o3-mini`, `o4-mini`, `gpt-4-turbo`,
`gpt-4`, `gpt-3.5-turbo` and `gpt-4o-2024-05-13` could not be called with that account: they stay on Chat
Completions because the data does not list them, unverified.

A model id the registry does not hold is treated as unknown and uses the Responses API on api.openai.com: an undated
alias of a preview model (`gpt-4o-audio-preview`; only its dated snapshots are in the registry), or a snapshot newer
than the bundled data. If such a model is served on Chat Completions only, set `api = "chat-completions"` on its
section, or add it to a model registry of your own.

To move a model that stays on Chat Completions to the Responses API, set `api = "responses"` on its section, or use
a [model registry of your own](../../reference/model-metadata#endpoints-and-the-openai-api) whose entry for the model lists
`/v1/responses` in `supported_endpoints` (it replaces the bundled catalogue, so it must hold every model you use).
To keep 1.0.x behaviour for every model, set `api = "chat-completions"`: the request is then what 1.0.x sent.

Another base URL (rule 5) keeps a model on Chat Completions, with one exception: a responses-only model (rule 4)
uses the Responses API behind a gateway or proxy too, with or without an `openai/` prefix, because OpenAI's Chat
Completions cannot serve it. A gateway that bridges Chat Completions for such a model needs
`api = "chat-completions"` on the section.

Routing follows the model data, so a later refresh of the bundled data may move more models between the APIs; the
release notes will say so.

The section keys that choose the API and the reasoning settings, all optional:

```hocon
llm4s {
  providers {
    openai-reasoning {
      provider         = "openai"
      model            = "gpt-5.6-terra"
      api              = "responses"  # optional: responses or chat-completions; unset, the client chooses
      reasoningSummary = "concise"    # optional: auto, concise or detailed; Responses API only
      keepReasoning    = false        # optional, default true; Responses API only
    }
  }
}
```

- `api`: exactly `responses` or `chat-completions`; any other value fails the section's load, naming both. With
  `api` set the request goes where it was told, and an error OpenAI returns for that model is reported as it is.
- `reasoningSummary`: asks a reasoning model for a summary of its reasoning, returned as `Completion.thinking`
  (streamed as thinking deltas). Unset, none is asked for: OpenAI answers a summary request from an organisation it
  has not verified with a 400, so llm4s does not ask by default.
- `keepReasoning`: whether a thread keeps the model's reasoning across requests
  ([below](#reasoning-kept-across-a-thread)): `true` or `false`.

In code, the same settings are `OpenAIConfig.withApi(OpenAIApi.Responses)` (or `OpenAIApi.ChatCompletions`),
`withReasoningSummary(OpenAIReasoningSummary.Concise)` and `withKeepReasoning(false)`. The Java builder
(`Llm4s.openAi()`) has `api("chat-completions")`, `reasoningSummary("concise")` and `keepReasoning(false)`, the
Kotlin DSL's `openAi { }` block the properties `api`, `reasoningSummary` and `keepReasoning`, and the Spring Boot
starter the properties `llm4s.api`, `llm4s.reasoning-summary` and `llm4s.keep-reasoning`
([Spring Boot](../../guide/spring-boot)).

Not covered: Azure OpenAI and Requesty stay on Chat Completions, and OpenAI's hosted tools (web search, file
search, code interpreter, computer use) are not available through this client on either API.

## Available Models

The current models are the gpt-6 family (`gpt-6-luna`, `gpt-6.1-terra`, `gpt-6.2-sol`, ...) and the gpt-5.6 models
(`gpt-5.6-luna`, `gpt-5.6-terra`, `gpt-5.6-sol`), all of them reasoning models. See
[OpenAI's model list](https://platform.openai.com/docs/models).

## Reasoning models

`CompletionOptions.reasoning` is sent as `reasoning_effort` to OpenAI's reasoning models:

```scala
import org.llm4s.llmconnect.model.{ CompletionOptions, ReasoningEffort }

// client: LLMClient, conversation: Conversation
client.complete(conversation, CompletionOptions().withReasoning(ReasoningEffort.High))
```

| `ReasoningEffort` | `reasoning_effort` |
|---|---|
| `Minimal` / `Low` / `Medium` / `High` / `XHigh` / `Max` | `minimal` / `low` / `medium` / `high` / `xhigh` / `max`, or the nearest level the model accepts |
| not set (`reasoning` is `None`) | not sent: the model's own default applies |

Which models are reasoning models comes from the model registry's `supports_reasoning` flag
(the same metadata llm4s uses for context windows and costs), so the o-series and the gpt-5
family get it, and `gpt-4o`, `gpt-4.1` and older models never do: OpenAI rejects the parameter
for them, so for those models `reasoning` is ignored, as `CompletionOptions` documents. A model
newer than the bundled metadata is recognised by its name (`o<n>...`, `gpt-5` onwards,
`gpt-oss`). For Requesty, a routed id such as `openai/o4-mini` resolves the same way; a
non-OpenAI model behind Requesty is not sent `reasoning_effort`. A fine-tuned model is judged by
the model it was trained from: `ft:o4-mini-2025-04-16:my-org:my-suffix:abc123` is treated as
`o4-mini`, and a fine-tune of `gpt-4o-mini` as `gpt-4o-mini`.

Requests to a reasoning model also follow OpenAI's rules for them: on Chat Completions `maxTokens` is sent as
`max_completion_tokens` (which counts reasoning tokens too) rather than `max_tokens` (on the Responses API it is
always `max_output_tokens`), and
`temperature`, `topP`, `presencePenalty` and `frequencyPenalty` are not sent, since those models
reject non-default values. (`gpt-oss` models keep their sampling parameters.)

On the Responses API the same effort is sent as `reasoning.effort`.

The reasoning tokens a response reports (`completion_tokens_details.reasoning_tokens` on Chat Completions,
`output_tokens_details.reasoning_tokens` on the Responses API) are returned as `TokenUsage.thinkingTokens`, for
streamed and non-streamed calls. OpenAI counts them inside the output tokens; llm4s takes them out, because
`completionTokens` never includes `thinkingTokens` (`totalTokens` is kept as reported, and `totalOutputTokens` is the
two added together). Chat Completions does not return the reasoning text itself, so there `Completion.thinking` stays
empty; on the Responses API it holds the reasoning summary when the section sets `reasoningSummary`.

## Reasoning with tools

On the Responses API a reasoning model is sent the effort you asked for, tools or not: an agent's tool calls are
made with the model reasoning.

On Chat Completions the GPT 5.6, 6 and 6.1 models (`gpt-5.6-luna`, `gpt-5.6-terra`, `gpt-6-luna`, `gpt-6.1-terra`)
call functions only with `reasoning_effort: none`. OpenAI answers any other request with tools, one that leaves the
field out included, with a 400 that names the Responses API (requests sent on 2026-11-25). So a section on Chat
Completions (`api = "chat-completions"`, or a `baseUrl` that is not OpenAI's) sends a request with tools to one of
these models `none` whatever `reasoning` or `thinking` asked, and the `Completion` reports what was overridden as a
`RequestAdjustment.Adjusted` (`Reasoning`, and `Thinking` unless it was `Off`). Without tools the effort is sent as
asked.

## Reasoning kept across a thread

On the Responses API llm4s keeps a reasoning model's reasoning on the thread, so the next request of a tool loop
picks up where the model left off. Every request is sent with `store: false` and the whole conversation; OpenAI
keeps nothing between requests. Instead:

- A request to a reasoning model asks for the encrypted reasoning (`include: ["reasoning.encrypted_content"]`).
- Each reasoning item of the reply is stored on the assistant message as an opaque thinking block (`ThinkingBlock.Opaque`,
  provider `openai`): the item as OpenAI returned it, encrypted, which llm4s cannot read. Its summary text, if one
  was asked for, is a `ThinkingBlock.Text` beside it.
- Later requests send each stored item back before the tool call it preceded. They are sent only to the same
  provider and model, and only while the message is unchanged: a message whose content or tool calls you edit, or a
  thread continued on another model, is sent without them.

So a stored thread, and an agent's checkpoints, grow by one encrypted item per reasoning turn. Set
`keepReasoning = false` to turn this off: the request does not ask for the encrypted reasoning, a reply's reasoning
items are not stored (a summary still is), and reasoning stored earlier is not sent back.

OpenAI can refuse a stored item, for example after the thread moves to another API key or organisation, or when
the model alias now points at another snapshot. When OpenAI answers the request with an error for it, the error
carries OpenAI's message followed by what happened and the two ways on: set `keepReasoning = false` on the section (or `withKeepReasoning(false)`
on the `OpenAIConfig`), or continue the thread from an edited turn. llm4s does not retry without the reasoning on its
own.

The stored reasoning travels on llm4s's Scala message types. The message views of the Java facade (and so of the
Kotlin API, which wraps it) and of Spring AI do not carry it, so a conversation rebuilt through them is sent without
it.

On `gpt-5.6-luna` on the Responses API, a tool loop's final reply after a tool result was sometimes empty, equally
often with the reasoning sent back and with `keepReasoning = false` (measured on 2026-11-26). That compares sending
the reasoning back with not sending it, both on the Responses API: it is the model's behaviour there, not a
consequence of keeping reasoning, and says nothing about how 1.0.x on Chat Completions behaved.

## What differs on the Responses API

- `presencePenalty` and `frequencyPenalty` are not sent (the Responses API has neither) and are reported as
  `RequestAdjustment.Dropped` on the `Completion`.
- A `maxTokens` below 16 is sent as 16, the least OpenAI accepts there, and reported as `RequestAdjustment.Adjusted`.
- `Completion.id`, and the `id` of each streamed chunk, is the response id (`resp_...`), not a `chatcmpl-...` id.
- A reply that fails with an error code is reported by what the code means: `rate_limit_exceeded` as a
  `RateLimitError`; a code that says the request can never succeed (`invalid_prompt`, `data_residency_mismatch`, the
  image codes such as `invalid_image_url` or `failed_to_download_image`) as a `ValidationError`, which is not retried;
  a policy refusal (`image_content_policy_violation`, `bio_policy`, `misalignment_policy_violation`) as a
  `ContentFilteredError`; any other code (`server_error`, `vector_store_timeout`) as a `ServiceError` 502.
- The exchange log records the Responses API's request and reply bodies; its format does not change.

## Streaming and token usage

`streamComplete` streams on both APIs, and a streamed `Completion` carries `usage` and `estimatedCost` like a
non-streamed one. On the Responses API text arrives as content deltas, a reasoning summary as thinking deltas, and
each fragment of a tool call's arguments carries its call's id. On Chat Completions streaming requests set
`stream_options.include_usage`, so OpenAI reports token usage on a final chunk with no choices, which produces no
`StreamedChunk`.

## Requesty

Requesty, a gateway serving many vendors' models behind one key, shares this module and its client: provider id
`requesty`, default `baseUrl` `https://router.requesty.ai/v1`, and its key from `REQUESTY_API_KEY`, which
`llm4s-openai` binds to `llm4s.credentials.requesty.apiKey`. Its one key of its own is
`organization`, and it always uses Chat Completions ([which API a section uses](#which-api-a-section-uses)).
Model ids are Requesty's routed ids, such as `openai/gpt-5.6-terra`.

```hocon
llm4s.providers.requesty-main {
  provider = "requesty"
  model    = "openai/gpt-5.6-terra"
  # apiKey defaults to REQUESTY_API_KEY; baseUrl defaults to https://router.requesty.ai/v1
}
```

## Costs

See [OpenAI Pricing](https://openai.com/pricing). A `Completion`'s `estimatedCost` comes from the
[model registry](../../reference/model-metadata)'s prices; `ServiceTier.Flex` halves the price for work that can wait
([service tiers](../../guide/cost-controls#service-tiers)).
