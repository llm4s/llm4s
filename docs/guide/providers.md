---
layout: page
title: Providers
description: "Which LLM providers LLM4S supports, including OpenAI, Anthropic, Azure, Gemini and Ollama, how to select one and configure its API key and models."
search_title: "LLM providers for Scala: OpenAI, Anthropic, Gemini, Ollama"
parent: Core
nav_order: 102
grand_parent: User Guide
cites_closed_issues: [1023, 1133, 1215, 2274, 2900]
---

# Providers Guide
{: .no_toc }

LLM4S supports multiple LLM providers out of the box. Choose your provider, configure it, and start building.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Supported Providers

LLM4S supports these LLM providers, plus any endpoint that speaks the OpenAI chat-completions API. What each one
supports with LLM4S - chat, streaming, tool calling, embeddings, API key or workload identity, live smoke suites - is in
the [compatibility matrix](../reference/compatibility-matrix), generated from the provider modules' code and checked in
CI, so this table does not repeat it:

| Provider | `provider` id | Type | Models | Setup |
|----------|---------------|------|--------|-------|
| **OpenAI** | `openai` | Cloud | GPT and o-series models | Medium |
| **Anthropic** | `anthropic` | Cloud | Claude models | Medium |
| **Google Gemini** | `gemini` | Cloud | Gemini models, with a free tier | Medium |
| **Google Vertex AI** | `vertexai` | Cloud Enterprise | Gemini models in your own GCP project | Medium |
| **Azure OpenAI** | `azure` | Cloud Enterprise | OpenAI models in your Azure deployment | Hard |
| **DeepSeek** | `deepseek` | Cloud | DeepSeek models | Easy |
| **OpenRouter** | `openrouter` | Cloud gateway | Many vendors' models behind one key | Easy |
| **Z.ai** | `zai` | Cloud | GLM models | Easy |
| **OpenAI-compatible** | `openai-compatible` | Cloud or local | Groq, Together, Fireworks, NVIDIA NIM, OrcaRouter, UberLLM; vLLM, LM Studio, llama.cpp - config only ([recipes](#openai-compatible-endpoints)) | Easy |
| **Mistral** | `mistral` | Cloud | Mistral and Magistral models | Easy |
| **Cohere** | `cohere` | Cloud | Command models | Easy |
| **xAI** | `xai` | Cloud | Grok models | Easy |
| **Ollama** | `ollama` | Local | Open models on your machine, no API key | Easy |
| **Jlama** | `jlama` | In-process | A small open model run inside your JVM: no API key, no server (`llm4s-jlama`, Experimental) | Easy |
| **IBM watsonx.ai** | `watsonx` | Cloud Enterprise | Granite, Llama and Mistral models under IBM governance | Medium |
| **Perplexity** | `perplexity` | Cloud | Agent API: web-search answers with citations, from Perplexity's and other vendors' models (`llm4s-perplexity`) | Easy |
| **Amazon Bedrock** | `bedrock` | Cloud Enterprise | Models on AWS, through the Converse API (`llm4s-bedrock`); see [Amazon Bedrock](#amazon-bedrock) | Medium |
| **Requesty** | `requesty` | Cloud gateway | Many vendors' models behind one key | Easy |

Missing a vendor? See [Writing a Provider](writing-a-provider) to publish your own provider module.

---

## Provider Selection

### How It Works

Each provider you use is a **named section** under `llm4s.providers` in your own
`application.conf`. `llm4s.defaultProvider` names the default section, which
`Llm4sConfig.defaultProvider()` loads; `Llm4sConfig.provider(ProviderName("<name>"))` loads any section by name.
A section's API key comes from its own `apiKey` when it sets one, and otherwise from its
vendor's shared key, `llm4s.credentials.<provider>.apiKey`, which each provider module binds to
the vendor's conventional variable (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, ...). So with the
variable exported, a section needs only `provider` and `model`. The library reads no `LLM_MODEL`.
See [API keys](../getting-started/configuration#api-keys) for the full table and for a
second account.

```hocon
# src/main/resources/application.conf
llm4s {
  defaultProvider = "openai-main"          # the default: the name of a section below
  providers {
    openai-main {                     # key from OPENAI_API_KEY
      provider = "openai"
      model    = "gpt-5.6-luna"
    }

    claude {                          # key from ANTHROPIC_API_KEY
      provider = "anthropic"
      model    = "claude-sonnet-5-5"
    }
  }
}
```

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.types.ProviderModelTypes.ProviderName

val default = Llm4sConfig.defaultProvider()   // openai-main
val claude  = Llm4sConfig.provider(ProviderName("claude"))  // any section, by name
```

Only the section being loaded is validated, so a section with no key available - or whose
provider module is not on the classpath - fails only when it is loaded: with the file above and
just `OPENAI_API_KEY` set, `defaultProvider()` succeeds and `provider("claude")` fails with an
error naming `ANTHROPIC_API_KEY` and `claude`'s `apiKey`. See
[Named provider sections](../getting-started/configuration#named-provider-sections) and
[Switching providers](../getting-started/configuration#switching-providers) for the full story.

### Available Models

A section's `model` is the vendor's own model id, passed through as it is. Which ids each vendor serves changes
faster than this guide, so follow the vendor's model list (linked in each section below). The
[model registry](../reference/model-metadata) - the LiteLLM metadata bundled with `llm4s-core` - gives the context
window, prices and capabilities of the models it knows.

---

## OpenAI

OpenAI support - chat, embeddings, and the Azure OpenAI and Requesty providers that share its
client - is the `llm4s-openai` artifact, next to `llm4s-core`; adding it registers the providers:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai" % llm4sVersion
```

See the [installation guide](../getting-started/installation#for-openai-azure-openai-and-requesty).

### Setup

1. **Get an API key** from [platform.openai.com/api-keys](https://platform.openai.com/api-keys)
2. **Add a named section** to `application.conf` and select it as the default (below).
3. **Export the key** - `llm4s-openai` binds it to `llm4s.credentials.openai.apiKey`, which the
   section uses:

```bash
export OPENAI_API_KEY=sk-proj-...
```

### Configuration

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

### Which API a section uses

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
([Model Metadata](../reference/model-metadata#embedded-overrides)). On 2026-11-26 every OpenAI chat model in the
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
a [model registry of your own](../reference/model-metadata#endpoints-and-the-openai-api) whose entry for the model lists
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
([Spring Boot](spring-boot)).

Not covered: Azure OpenAI and Requesty stay on Chat Completions, and OpenAI's hosted tools (web search, file
search, code interpreter, computer use) are not available through this client on either API.

### Available Models

General models such as `gpt-4o`, `gpt-4o-mini` and `gpt-4.1`, and reasoning models: the gpt-5 family (`gpt-5`,
`gpt-5-mini`, `gpt-5.1`, ...) and the o-series (`o3`, `o4-mini`). See
[OpenAI's model list](https://platform.openai.com/docs/models).

### Reasoning models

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

### Reasoning with tools

On the Responses API a reasoning model is sent the effort you asked for, tools or not: an agent's tool calls are
made with the model reasoning.

On Chat Completions the GPT 5.6, 6 and 6.1 models (`gpt-5.6-luna`, `gpt-5.6-terra`, `gpt-6-luna`, `gpt-6.1-terra`)
call functions only with `reasoning_effort: none`. OpenAI answers any other request with tools, one that leaves the
field out included, with a 400 that names the Responses API (requests sent on 2026-11-25). So a section on Chat
Completions (`api = "chat-completions"`, or a `baseUrl` that is not OpenAI's) sends a request with tools to one of
these models `none` whatever `reasoning` or `thinking` asked, and the `Completion` reports what was overridden as a
`RequestAdjustment.Adjusted` (`Reasoning`, and `Thinking` unless it was `Off`). Without tools the effort is sent as
asked.

### Reasoning kept across a thread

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

### What differs on the Responses API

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

### Streaming and token usage

`streamComplete` streams on both APIs, and a streamed `Completion` carries `usage` and `estimatedCost` like a
non-streamed one. On the Responses API text arrives as content deltas, a reasoning summary as thinking deltas, and
each fragment of a tool call's arguments carries its call's id. On Chat Completions streaming requests set
`stream_options.include_usage`, so OpenAI reports token usage on a final chunk with no choices, which produces no
`StreamedChunk`.

### Costs

See [OpenAI Pricing](https://openai.com/pricing). A `Completion`'s `estimatedCost` comes from the
[model registry](../reference/model-metadata)'s prices; `ServiceTier.Flex` halves the price for work that can wait
([service tiers](cost-controls#service-tiers)).

---

## Anthropic

Anthropic support is the `llm4s-anthropic` artifact, next to `llm4s-core`; adding it registers the
provider:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-anthropic" % llm4sVersion
```

See the [installation guide](../getting-started/installation#for-anthropic).

### Setup

1. **Get an API key** from [console.anthropic.com](https://console.anthropic.com/account/keys)
2. **Add a named section** to `application.conf` and select it as the default (below).
3. **Export the key** - `llm4s-anthropic` binds it to `llm4s.credentials.anthropic.apiKey`:

```bash
export ANTHROPIC_API_KEY=sk-ant-...
```

### Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "anthropic-main"
  providers {
    anthropic-main {
      provider = "anthropic"
      model    = "claude-opus-4-6"
      # apiKey = ${?ANTHROPIC_TEAM_API_KEY}   # optional; default: ANTHROPIC_API_KEY
      # baseUrl = "https://my-proxy.example.com"  # optional; default https://api.anthropic.com
      # headers { "X-Gateway-Route" = "eu-1" }    # optional; sent on every request (not x-api-key or Authorization)
    }
  }
}
```

### Available Models

Claude models such as `claude-opus-4-6`, `claude-sonnet-5-5` and `claude-haiku-4-5`; see
[Anthropic's model list](https://docs.anthropic.com/en/docs/about-claude/models). The context window of each comes from
the [model registry](../reference/model-metadata).

### Costs

See [Anthropic's pricing](https://www.anthropic.com/pricing).

### Sampling parameters, thinking and output length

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

Which models these are comes from the [model registry](../reference/model-metadata) (`supports_sampling_params`,
`supports_budget_thinking`), and from the model's name for an id the registry does not know, such as a new dated
snapshot: an unknown newer Claude is treated as one that rejects the parameters, because leaving one out only means
the model's default applies. `llm4s-bedrock` applies the sampling rule to Claude on Bedrock (`anthropic.claude-...`,
with or without a `us.`, `eu.`, `apac.` or `global.` prefix), and the generic `openai-compatible` client leaves out a
sampling parameter for a model the registry marks.

- **Effort is the control on a Claude 5 model.** Sonnet 5.5 always thinks, at effort `high` unless you say otherwise.
  For a chat reply or a tool-calling agent that is often more than the task needs: set
  `CompletionOptions().withReasoning(ReasoningEffort.Low)` (or `Medium`) for the model call, as
  [Cost controls](cost-controls#thinking-and-reasoning-effort) describes.
- **The output limit follows the model when you set no `maxTokens`.** The API requires `max_tokens`, so the client
  sends a default: on a streamed call the model's maximum output tokens, from the
  [model registry](../reference/model-metadata) (128,000 for the current models); on a non-streamed call the same
  capped at 16,000, because nothing of a non-streamed reply arrives until all of it is generated and the request
  has 10 minutes by default; and 8,192 for a model the registry does not know. An explicit `withMaxTokens(n)` is
  always sent as given. (Until 0.7.0 the default was 2048 for every model.)
- **Thinking is spent from the same allowance as the answer.** A long answer, or a hard question at a high effort,
  can use all of `max_tokens` before any text is written: the completion then has
  `finishReason == FinishReason.Length` and little or no content, and an agent turn ends `AgentStatus.Truncated`,
  with an empty partial answer when there was no text at all. Stream such calls, raise `maxTokens` (with a
  `timeouts.request` to match on a non-streamed call), or lower the effort.

### Tips

- Supports prompt caching for repeated queries: `CompletionOptions().withPromptCache(PromptCache.default)` sends
  `cache_control` breakpoints ([provider-side prompt caching](cost-controls#provider-side-prompt-caching))

### Web search

Set `webSearch = true` in an `anthropic` section and every request carries Anthropic's server-side web search
tool (`web_search_20250305`). The model then decides per request whether to search, and the sources its answer
cites arrive on `Completion.citations` (see [Citations and grounding sources](#citations-and-grounding-sources)):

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

---

## Google Gemini

Gemini (and Vertex AI) support is the `llm4s-gemini` artifact, next to `llm4s-core`; adding it
registers both providers:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-gemini" % llm4sVersion
```

See the [installation guide](../getting-started/installation#for-gemini-and-vertex-ai).

### Setup

1. **Get an API key** from [aistudio.google.com/apikey](https://aistudio.google.com/apikey)
   - Free tier available (60 requests per minute)
2. **Add a named section** to `application.conf` and select it as the default (below).
3. **Export the key** - `llm4s-gemini` binds `GOOGLE_API_KEY` and `GEMINI_API_KEY` to
   `llm4s.credentials.gemini.apiKey`, preferring `GOOGLE_API_KEY` when both are set, as Google's
   SDKs do. A `provider = "google"` section uses the same key.

```bash
export GEMINI_API_KEY=your-api-key
```

### Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "gemini-main"
  providers {
    gemini-main {
      provider = "gemini"            # "google" is accepted as an alias
      model    = "gemini-3.8-flash"
      # apiKey = ${?GEMINI_TEAM_API_KEY}   # optional; default: GOOGLE_API_KEY or GEMINI_API_KEY
      # baseUrl = "..."              # optional; default https://generativelanguage.googleapis.com/v1beta
    }
  }
}
```

### Available Models

Gemini models such as `gemini-3.8-flash`, `gemini-3.5-flash-lite` and the Gemini 4 models (`gemini-4-hydrogen`); see
[Google's model list](https://ai.google.dev/gemini-api/docs/models).

### Costs

Google offers a free tier with rate limits, and paid usage per token; see
[Gemini API pricing](https://ai.google.dev/gemini-api/docs/pricing).

### Thinking

`CompletionOptions.thinking` and `reasoning` go in `generationConfig.thinkingConfig`, for `gemini` and `vertexai`
alike, by model generation ([Cost controls](cost-controls#thinking-and-reasoning-effort)):

| Model | `thinking` | `reasoning` |
|---|---|---|
| Gemini 2.5 Pro | `thinkingBudget`: `Off` → 128 (it cannot turn thinking off; reported), `Adaptive` → -1, `Budget(n)` fitted to 128-32,768 | dropped: no level |
| Gemini 2.5 Flash, Flash-Lite | `thinkingBudget`: `Off` → 0, `Adaptive` → -1, `Budget(n)` fitted to 1-24,576 (Flash-Lite 512-24,576) | dropped: no level |
| Gemini 3 and later | `Off` → the lowest `thinkingLevel` (reported), `Adaptive` not needed, `Budget` dropped | `thinkingLevel`, from the levels the model accepts in Google's tables (`gemini-3-pro` only `LOW` and `HIGH`, `MINIMAL` on most Flash models, `XHIGH` on Gemini 4 Hydrogen and Neon; a model not listed gets `LOW` and `HIGH`); another level is sent as the nearest (reported) |
| Gemini 2.0 and earlier, image, audio and speech models | dropped | dropped |

A request never carries both `thinkingBudget` and `thinkingLevel`, which Gemini rejects. Whatever was not sent as
asked is on `Completion.adjustments`.

`presencePenalty` and `frequencyPenalty` are not sent, by `gemini` or `vertexai`: which Gemini models accept them is
not in the model registry. Each one you set is reported `Dropped` on `Completion.adjustments`.

---

### Google Search grounding

Set `googleSearch = true` in a `gemini` or `vertexai` section and every request carries Gemini's Google
Search tool (`google_search`; `googleSearch` on Vertex AI). The model then decides per request whether to
search, and the sources behind a grounded answer arrive on `Completion.citations` (see
[Citations and grounding sources](#citations-and-grounding-sources)):

```hocon
llm4s.providers.gemini-search {
  provider     = "gemini"
  model        = "gemini-3.8-flash"
  googleSearch = true
}
```

It is off by default. Google bills grounded requests separately, and the citation URLs it returns are
`vertexaisearch.cloud.google.com` redirects, not the pages themselves. The tool is sent beside any function
declarations; a model that does not support search together with function calling rejects that request.

## Google Vertex AI

Vertex AI serves the same Gemini models from a GCP project, authenticated with OAuth2 rather
than an API key. It ships in `llm4s-gemini` beside the Gemini API provider, so the dependency
above registers both.

### Setup

1. **Pick a GCP project** with the Vertex AI API enabled, and a region that serves your model.
2. **Authenticate** with Application Default Credentials (`gcloud auth application-default login`),
   or point `apiKey` at a service-account or `authorized_user` JSON file. A configured `apiKey` file is
   always used, whatever the environment holds. Without one, credentials come from an access token in
   `GOOGLE_ACCESS_TOKEN` (read again every five minutes; for CI and tests), then
   `GOOGLE_APPLICATION_CREDENTIALS`, then gcloud's `application_default_credentials.json`, then the
   GCE metadata server. The file is located as Google's client libraries do: in `$CLOUDSDK_CONFIG`
   when that is set (any OS), else `%APPDATA%\gcloud` on Windows, else `~/.config/gcloud`. An
   `authorized_user` file's `quota_project_id` is sent as `x-goog-user-project`. A token Vertex AI refuses
   with a 401 is dropped and the call retried once with a fresh one.

### Configuration

```hocon
llm4s {
  defaultProvider = "vertex-main"
  providers {
    vertex-main {
      provider = "vertexai"          # "vertex" is accepted as an alias
      model    = "gemini-3.8-flash"
      project  = ${?VERTEXAI_PROJECT}
      location = "europe-west4"      # optional
      apiKey   = ${?GOOGLE_APPLICATION_CREDENTIALS}  # optional: path to a credential file
    }
  }
}
```

| Key | Required | Meaning |
|-----|----------|---------|
| `project` | yes | The GCP project ID that owns your Vertex AI resources |
| `location` | no | The GCP region; requests go to `https://<location>-aiplatform.googleapis.com/v1`, or `https://aiplatform.googleapis.com/v1` for `global`. Default `us-central1` |
| `apiKey` | no | A path to a service-account credential file - not an API key |
| `baseUrl` | no | Replaces the regional endpoint, for a Private Service Connect endpoint, a proxy or a test server: everything before `/projects/...`, such as `https://vertex.example.internal/v1`. It receives the OAuth2 token, so it must be `https` (plain `http` only to a loopback host) |

Because Vertex AI has no API key, it has no shared `llm4s.credentials` key: nothing is bound for
it, and `GOOGLE_API_KEY` / `GEMINI_API_KEY` apply to the Gemini API provider only.

`project` and `location` are Vertex AI's own keys ([provider-specific keys](#provider-specific-keys)).
Before [#1215](https://github.com/llm4s/llm4s/issues/1215) Vertex read the project from `endpoint`
and the region from `organization`. Those names are no longer read: `endpoint` is an unknown key,
logged with a warning and ignored, so a section that still sets it instead of `project` fails to
load, and a section that sets `organization` and no `location` fails, naming the fix. See the [migration note](../reference/migration#vertex-ai-no-longer-reads-endpoint-and-organization).

---

## Provider-specific keys

Every named section shares the built-in fields - `provider`, `model`, `baseUrl`, `apiKey` and
`headers` - and a provider may declare keys of its own. `headers` are sent by the
openai-compatible providers, Anthropic and Perplexity; the other providers, Gemini and Vertex AI
among them, ignore the key. Each provider's section of this guide lists its own keys:

| Provider | Its own keys |
|---|---|
| OpenAI, Requesty, OpenRouter | `organization`; OpenAI also `api`, `reasoningSummary`, `keepReasoning` ([which API a section uses](#which-api-a-section-uses)) |
| Azure OpenAI | `endpoint` (required), `apiVersion`, `authentication`, `clientId` |
| Vertex AI | `project` (required), `location` |
| Generic `openai-compatible` | `contextWindow`, `reserveCompletion`, `registryProvider`, `streamUsage` |
| Perplexity | `webSearch`, `contextWindow`, `reserveCompletion` |
| IBM watsonx.ai | `projectId` or `spaceId` (one required), `apiVersion`, `iamUrl` |
| Amazon Bedrock | `region` (required), `profile`, `accessKeyId`, `secretAccessKey`, `sessionToken` |
| Jlama | `modelDir`, `threads` |

A required one that is missing fails the config with its name, the section and what it means; a
key that is neither built-in nor declared by the section's provider is ignored with a warning
naming it, so a misspelt key - or `organization` in an Anthropic section - shows up in the log
rather than silently doing nothing. `organization`, `endpoint`, `apiVersion`, `contextWindow` and
`reserveCompletion` were built-in fields that every section carried until
[#1133](https://github.com/llm4s/llm4s/issues/1133); the HOCON for the providers that use them is
unchanged.

---

## IBM watsonx.ai

> **Beta, never run against the live service.** `llm4s-watsonx` calls the watsonx.ai chat API
> (`/ml/v1/text/chat` and `/ml/v1/text/chat_stream`), which replaces the "Infer text" endpoints IBM
> [deprecated in February 2026](https://www.ibm.com/docs/en/software-hub/5.3.x?topic=new-watsonxai).
> There is no watsonx account to test with, so nothing here has been checked against the real service. The
> request and response shapes are the ones IBM's public pages report, cross-checked against IBM's own
> open-source clients (the Node.js SDK and IBM's LangChain integration; the pinned sources are listed in
> `WatsonXClient`'s Scaladoc): the token-limit field, the encoding of tool-call arguments, the finish reasons
> and the stream's usage chunk are all shown there. IBM's
> [tool-calling guide](https://www.ibm.com/docs/SSYOK8/wsj/analyze-data/fm-api-chat-tools.html) shows the
> same tool request (`tool_choice_option: "auto"`) and tool-call reply, and a test pins its example. `WatsonXChatOverHttpSpec` runs the client through the real HTTP stack against
> a local server: tool calls whole and streamed, structured messages with no role-marker prompt, and the error
> mapping and redaction for a wrong key. That proves IBM's clients send these shapes, not that the
> service accepts them today. The module is Beta and its API is not frozen. The `@Cloud` suite
> `WatsonXAssumptionProbeSpec` (modules/it) checks each of those details against a real account and prints
> which held; it had not been run as of 2026-11-24, so `llm4s-watsonx` ships unverified against the live service.
> Until it has been run, treat tool calling and streaming as unconfirmed.

IBM's enterprise AI platform, serving Granite, Llama and Mistral models. It lives in its own module,
`llm4s-watsonx`; adding the dependency registers the `watsonx` provider.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-watsonx" % llm4sVersion
```

```hocon
llm4s.providers.watsonx-main {
  provider  = "watsonx"
  model     = "ibm/granite-4-h-small"          # any chat model your watsonx.ai region serves
  projectId = ${?WATSONX_PROJECT_ID}          # or spaceId for a deployment space
  # baseUrl = "https://eu-de.ml.cloud.ibm.com" # default https://us-south.ml.cloud.ibm.com
  # apiVersion = "2026-09-25"                  # the `version` query parameter; default as shown
}
```

`WATSONX_API_KEY` supplies the IBM Cloud API key, which the client exchanges for an IAM bearer token
and refreshes before it expires. The conversation goes as structured `messages` with roles
(`system`, `user`, `assistant`, `tool`), so user content is data and cannot forge a turn.

| Key | Required | Meaning |
|---|---|---|
| `model` | yes | A watsonx.ai model id, `<vendor>/<model>`, such as `ibm/granite-4-h-small` or `openai/gpt-oss-120b`. Which models a region serves, and which of them call tools, is in IBM's watsonx.ai documentation and changes over time; the module checks no list |
| `apiKey` | no | An IBM Cloud API key; default `llm4s.credentials.watsonx.apiKey`, which `WATSONX_API_KEY` binds. A section with neither fails to load, naming both |
| `projectId` | one of the two | The watsonx.ai project inference runs in, and is billed to |
| `spaceId` | one of the two | A deployment space, used instead of a project. Setting both, or neither, fails the config |
| `baseUrl` | no | The region's endpoint; default `https://us-south.ml.cloud.ibm.com` (Dallas). Another region is another host, such as `https://eu-de.ml.cloud.ibm.com`; the project or space must be in that region |
| `apiVersion` | no | The `version` query parameter every request carries; default `2026-09-25` |
| `iamUrl` | no | The IAM token endpoint; default `https://iam.cloud.ibm.com/identity/token` |
| `timeouts` | no | `timeouts { request = 2m, stream = 10m }`, the defaults when the block is absent ([Timeouts](../getting-started/configuration#timeouts)) |

**Not supported:**

- **Embeddings.** `llm4s-watsonx` registers a chat provider only.
- **Images by URL and documents.** A user message may carry text and inline images (sent as `data:` URLs); a
  `MediaSource.Url` image or any document part is refused before the IAM exchange, so nothing is sent.
- **Service tiers** have no counterpart and are reported as dropped on `Completion.adjustments`, as are the
  reasoning and thinking settings the list below says are not sent.

Behaviour to know about:

- **Tools.** `CompletionOptions.tools` are sent as `tools` with `tool_choice_option: "auto"`, a reply's
  `tool_calls` (whole, or streamed as `delta` pieces) become `ToolCall`s, and a tool result goes back as a
  `tool` message with its `tool_call_id`. Streamed calls are reported once, whole, after the last delta.
  Whether a model supports tools depends on the model; a model that does not is answered by the service,
  and that error is returned as the HTTP status maps it. A call the service sends without an `id` is
  given a generated one.
- **Sampling options.** `temperature`, `maxTokens` (as `max_tokens`), `topP` (as `top_p`), `presencePenalty`
  and `frequencyPenalty` (as `presence_penalty` and `frequency_penalty`) are sent only when set; unset, the
  model's own defaults apply. The service checks their range.
- **Structured output.** `responseFormat` goes as `response_format`: `ResponseFormat.Json` as
  `{"type": "json_object"}`, and `ResponseFormat.JsonSchema(schema, name, strict)` as
  `{"type": "json_schema", "json_schema": {"name": ..., "schema": ..., "strict": ...}}`, the shapes IBM's
  Python SDK and LangChain integration send (IBM's Node.js SDK names only `json_object`). JSON mode needs
  the prompt to ask for JSON too; the client adds no instruction. Whether a model honours either format
  depends on the model. Like the rest of this section, both are unconfirmed until the probe suite runs.
- **Reasoning.** `CompletionOptions.reasoning` goes as `reasoning_effort` (`Low`, `Medium` and `High` as
  `low`, `medium` and `high`) to OpenAI's gpt-oss models (`openai/gpt-oss-120b`, `openai/gpt-oss-20b` and
  their variants), the models IBM's own clients send it to; `Minimal` goes as `low`, and `XHigh` and `Max` as `high`.
  The chat API has no value that turns reasoning off, so `Thinking.Off` goes as `low`. Any other model
  is sent nothing for `reasoning`: IBM's Model Gateway rejects the field for models without it, and whether the chat
  API does is unconfirmed. Each of these, and a thinking setting the chat API has no counterpart for, is reported on
  `Completion.adjustments` (`Adjusted`, `NotNeeded` or `Dropped`) and logged once per model and option.
  `include_reasoning` is not sent; the service defaults it to true.
- **Thinking.** A reply's `reasoning_content` (or `reasoning`) is read as thinking from any model:
  `Completion.thinking` on `complete`, and `StreamedChunk.thinkingDelta` on a stream, with the whole
  text on the final completion. It is not sent back on later turns. The chat API reports no reasoning
  token count, so `TokenUsage.thinkingTokens` stays empty (IBM's recorded replies suggest the
  reasoning is counted in `completion_tokens`). `Thinking.Adaptive` and `Thinking.Budget` have no counterpart and are ignored. Granite models that put their
  reasoning inside the content between tags (`<think>...</think>`) are not split: that text stays in
  `content`. The field names come from IBM's SDKs and from replies IBM's Java SDK recorded from
  `openai/gpt-oss-120b`; like the rest of this section, they are unconfirmed until the probe suite runs.
- **Abnormal endings.** A stream that ends without a `finish_reason`, or whose `finish_reason` is
  `error`, `cancelled` or `time_limit`, returns `Left(ServiceError)` naming the reason, not the
  partial text (chunks already passed to `onChunk` were delivered). `stop`, `length`, `tool_calls`
  and unknown reasons are normal stops. `complete` applies the same rule to `choices[0].finish_reason`.
- **Stream error events.** An `event: error` frame ends the stream with the error IBM sends in its `data:`
  line: its `status_code` picks the error as an HTTP status would (`AuthenticationError` for 401 and 403,
  `RateLimitError` for 429, `ValidationError` for 400, `ServiceError` otherwise, and `ServiceError(502)`
  without one), and the message is IBM's error `code` and `message`, with the API key and bearer token removed.
- **API version.** Every request carries `version=<apiVersion>`. The default, `2026-09-25`, is the date
  IBM's Python SDK (`ibm-watsonx-ai` 1.8.0) sends; set `apiVersion` in the section to pin another.
- **URLs and ids.** `baseUrl` and `iamUrl` must be `https` (plain `http` only for `localhost`,
  `127.0.0.1` and `::1`), because the IAM request carries the API key. The API key is trimmed. Set
  `projectId` or `spaceId`, not both.
- **Environment variables.** Only `WATSONX_API_KEY` is bound automatically. `WATSONX_PROJECT_ID` and
  the other variables in the example are just `${?VAR}` substitutions you write in your own config.

---

## Perplexity

> **Beta, never run against the live service** ([1.0 scope](../reference/v1-scope)). The request and reply shapes
> are those of Perplexity's Agent API reference (read 2026-11-05) and are pinned by the module's unit tests, which
> need no account; the `@Cloud` suite named at the end of this section has not been run. The module's API is
> `@Experimental`.

`llm4s-perplexity` calls Perplexity's [Agent API](https://docs.perplexity.ai/docs/agent-api/quickstart)
(`POST https://api.perplexity.ai/v1/agent`), which replaced Sonar Chat Completions: Perplexity
[ended Sonar's support](https://docs.perplexity.ai/docs/agent-api/migrate-from-sonar/overview) on 27 September
2026. The Agent API speaks the OpenAI Responses format, so it has its own client rather than the generic
`openai-compatible` one. Adding the dependency registers the `perplexity` provider.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-perplexity" % llm4sVersion
```

```hocon
llm4s.providers.perplexity-main {
  provider = "perplexity"
  model    = "perplexity/sonar"     # any Agent API model: perplexity/sonar, openai/gpt-5.6-sol, anthropic/claude-sonnet-5-5, ...
  # apiKey defaults to PERPLEXITY_API_KEY (llm4s.credentials.perplexity.apiKey)
  # webSearch = false               # default true
}
```

| Key | Required | Meaning |
|-----|----------|---------|
| `model` | yes | An Agent API model id, `provider/model` ([the list](https://docs.perplexity.ai/docs/agent-api/models)) |
| `apiKey` | no | Default `PERPLEXITY_API_KEY` |
| `webSearch` | no | Offer the model Perplexity's `web_search` tool on every request; default `true`. Each search is billed |
| `contextWindow` | no | The model's window in tokens; default the model registry's entry for the model's vendor, else 128000 |
| `reserveCompletion` | no | Tokens held back for the reply; default 4096 |

- **Citations.** `Completion.citations` holds the `url_citation` annotations on the answer, then each web
  search result (its URL, title and snippet as `citedText`). The answer's `[web:N]` markers point at those
  results. Both `complete` and a stream carry them.
- **Usage and cost.** Cached and reasoning tokens are read from the usage details, and the cost Perplexity
  reports for the request (`usage.cost.total_cost`, USD, searches included) is `Completion.estimatedCost`.
- **Tools.** Your tools are sent as `function` tools beside `web_search`, and a reply's `function_call` items
  become `ToolCall`s. A call's `thought_signature`, which some models attach, is kept and sent back with it.
- **Request mapping.** System messages become `instructions`. `ReasoningEffort` is sent as `reasoning.effort`
  (`None` as `minimal`). A `ResponseFormat.JsonSchema` is sent as `response_format`; plain
  `ResponseFormat.Json` is refused, since the Agent API takes only a schema. An `anthropic/` model with no
  `maxTokens` is sent `reserveCompletion` as `max_output_tokens`, which the Agent API requires for those models.
  Penalties have no counterpart: they are not sent, and are reported `Dropped` on `Completion.adjustments`. Only
  text content is sent.
- **Not supported yet:** effort levels (`effort`), profiles, model fallback chains, the other built-in tools
  (`fetch_url`, `finance_search`, ...), background runs and `previous_response_id`.
- No live call was made while writing this module. The `@Cloud` suite `PerplexitySmokeSpec` runs it against
  the service with `PERPLEXITY_API_KEY`.

## Amazon Bedrock

> **Beta** ([1.0 scope](../reference/v1-scope)).

Models hosted on AWS (Anthropic Claude, Meta Llama, Mistral, Amazon Nova and Titan, and others), through
Bedrock's Converse and ConverseStream APIs. It lives in its own module, `llm4s-bedrock`, built on the AWS SDK for
Java v2 `bedrockruntime` artifact; adding the dependency registers the `bedrock` provider. It is a chat provider
only: the module has no embedding provider.

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-bedrock" % llm4sVersion
```

```hocon
llm4s.providers.claude-bedrock {
  provider = "bedrock"
  model    = "us.anthropic.claude-sonnet-5-5"   # an inference profile; or a bare model id, anthropic....
  region   = ${?AWS_REGION}                     # required, never defaulted
}
```

**Credentials.** Bedrock has no API key: it authenticates with AWS credentials, so there is no
`llm4s.credentials.bedrock` block and no `apiKey`. The section's explicit `accessKeyId` and `secretAccessKey` are
used when it sets them; otherwise its `profile`; otherwise the AWS SDK's default credential chain. These sources
work, in the chain's order: the `aws.accessKeyId` system properties and the `AWS_ACCESS_KEY_ID` /
`AWS_SECRET_ACCESS_KEY` / `AWS_SESSION_TOKEN` variables; web identity (EKS IRSA: `AWS_WEB_IDENTITY_TOKEN_FILE` and
`AWS_ROLE_ARN`); a profile in `~/.aws/config` and `~/.aws/credentials`, including `role_arn` (assume-role),
`credential_process` and SSO (`sso_session`, `sso_start_url`) profiles; an ECS task role; an EC2 instance profile.
`llm4s-bedrock` brings the SDK's `sts`, `sso` and `ssooidc` modules for web identity, assume-role and SSO; without
them the SDK skips those sources silently.

| Key | Required | Meaning |
|---|---|---|
| `model` | yes | A Bedrock model id, or a regional inference profile id (`us.`, `eu.`, `apac.` or `global.` before the model id) |
| `region` | yes | The AWS region that hosts the model, e.g. `us-east-1`. Bind it with `${?AWS_REGION}`; a section without it is refused |
| `profile` | no | A shared-config profile to authenticate with (`${?AWS_PROFILE}`) |
| `accessKeyId`, `secretAccessKey` | no | Explicit static credentials (`${?AWS_ACCESS_KEY_ID}`, `${?AWS_SECRET_ACCESS_KEY}`). Set both or neither, and not together with `profile` |
| `sessionToken` | no | The session token of temporary credentials (`${?AWS_SESSION_TOKEN}`); needs the two keys above |
| `baseUrl` | no | An endpoint override: a VPC endpoint, or a test server |
| `timeouts` | no | `timeouts { request = 3m, stream = 15m }`. `request` is the SDK's API-call timeout for `Converse`; `stream` is a deadline on the whole `ConverseStream` call. Without the block the SDK keeps its default for requests and a stream has no limit. Either expiry is a `TimeoutError` ([Timeouts](../getting-started/configuration#timeouts)) |

No environment variable is read by the module itself: the `AWS_*` names above are the conventional ones, bound in
the section with `${?...}`, or found by the AWS SDK's default chain.

**Model ids** are Bedrock's, not the vendor's: `anthropic.claude-sonnet-5-5`, or its US inference profile
`us.anthropic.claude-sonnet-5-5`, not the Anthropic API's `claude-sonnet-5-5`. Which Regions serve a model, and
whether it takes the bare model id or only an inference profile (Claude Sonnet 5.5 takes only a profile), is on the
model's page in the [Bedrock model cards](https://docs.aws.amazon.com/bedrock/latest/userguide/model-cards.html);
a model's Legacy and end-of-life dates are in the
[model lifecycle](https://docs.aws.amazon.com/bedrock/latest/userguide/model-lifecycle.html) pages. (Model ids
checked 2026-11-24.)
The context window and the completion reserve come from the [model registry](../reference/model-metadata), for a
bare id and for an inference profile alike.

Behaviour to know about:

- **Penalties are not sent.** Converse's `inferenceConfig` has no penalty parameter, so a `presencePenalty` or
  `frequencyPenalty` you set is reported `Dropped` on `Completion.adjustments`.
- **Streaming and tools.** `complete` uses Converse and `streamComplete` ConverseStream, both with tool calling.
  `onChunk` runs on the calling thread, in order; interrupting that thread cancels the request and returns
  `Left(CancelledError)`.
- **Structured output is not enforced.** `CompletionOptions.responseFormat` goes as an instruction at the end of
  the system prompt, reported `Adjusted` on `Completion.adjustments`
  ([Structured Output](structured-output#8-what-each-provider-does-with-the-schema)).
- **Sampling on Claude.** A `topP` set beside a `temperature` is not sent to a Claude model, which refuses the
  pair, and is reported `Dropped`, as `llm4s-anthropic` does.
- **Tool history without tools.** A call that sends no tools over a conversation with tool calls (a summary, a
  judge) sends those calls and their results as text: Converse refuses tool blocks without a `toolConfig`.
- **Reasoning.** On a Claude model that thinks (Claude 3.7 Sonnet and later), `thinking` and `reasoning` are sent
  in `additionalModelRequestFields` by `llm4s-anthropic`'s rules: a budget fitted below `maxTokens` (set for you
  when you set none), or adaptive thinking with `output_config.effort` on the models that take only that, and no
  `temperature` or `topP` in a request that thinks. On any other model they are not sent and are reported
  dropped ([Cost Controls](cost-controls)). Reasoning blocks a model returns are kept, and signed and
  redacted ones go back unchanged on the next turn ([Thinking in conversation history](#thinking-in-conversation-history)).
- **Prompt caching and service tiers** are sent, as `cachePoint` blocks and `serviceTier`
  ([Cost Controls](cost-controls)).
- **Images and documents** go inline or as an `s3://` URL ([Multimodal content](multimodal)).
- **Errors.** `ThrottlingException` becomes a `RateLimitError`, `ServiceQuotaExceededException` a `ServiceError`
  that is not retried, `ResourceNotFoundException` and an invalid model id a `ModelNotFoundError`,
  `ValidationException` a `ValidationError`, `AccessDeniedException` (and any 401 or 403) an
  `AuthenticationError`, a timeout (`ModelTimeoutException` included) a `TimeoutError`. Each carries the request id.
- **Tests.** `sbt bedrock/test` runs the unit tests with no AWS account. The `@Cloud` suite `BedrockSmokeSpec`
  runs the client against the service and needs AWS credentials.

## Azure OpenAI

Azure OpenAI ships in `llm4s-openai` with OpenAI itself; see
[OpenAI](#openai) above. It runs on OpenAI's Java SDK (`com.openai:openai-java`), which covers
Azure too: requests go to `<endpoint>/openai/deployments/<deployment>/chat/completions` with an
`api-key` header and the `api-version` query parameter. `apiVersion` accepts the wire form
(`2024-10-21`) or the constant name (`V2024_10_21`); an endpoint ending in `/openai/v1` uses
Azure's unified v1 API.

### Setup

1. **Create resource** in [Azure Portal](https://portal.azure.com)
2. **Deploy model** (e.g., gpt-4o) to get deployment name
3. **Get credentials** from Azure Portal → Keys & Endpoint
4. **Add a named section** to `application.conf` (below) and export the key, which
   `llm4s-openai` binds to `llm4s.credentials.azure.apiKey` under the openai SDK's name, and the
   endpoint the section binds:

```bash
export AZURE_OPENAI_API_KEY=your-azure-key
export AZURE_API_BASE=https://your-resource.openai.azure.com
```

### Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "azure-main"
  providers {
    azure-main {
      provider   = "azure"
      model      = "gpt-4o"                  # your deployment name
      endpoint   = ${?AZURE_API_BASE}        # required: your resource's endpoint
      # apiKey   = ${?AZURE_TEAM_API_KEY}    # optional; default: AZURE_OPENAI_API_KEY
      apiVersion = "2024-10-21"              # optional; default V2025_01_01_PREVIEW
    }
  }
}
```

| Key | Required | Meaning |
|-----|----------|---------|
| `model` | yes | The deployment name you chose when deploying the model |
| `endpoint` | yes | The Azure OpenAI resource endpoint |
| `apiKey` | no | The resource key; default `AZURE_OPENAI_API_KEY` |
| `apiVersion` | no | Azure API version, wire form or constant name |
| `authentication` | no | `api-key` (default) or `entra-id`: keyless [Microsoft Entra ID](#azure-openai-with-microsoft-entra-id) |
| `clientId` | no | With `entra-id`, the client id of a user-assigned managed identity |

### Available Models

The models of your Azure OpenAI resource, each deployed under a deployment name, which is what a section's `model`
names (see below).

### Reasoning deployments

`reasoning_effort` works as for [OpenAI](#reasoning-models), with one difference: the model
llm4s sees is the **deployment name**, which need not name the model behind it. So:

- a deployment named after a model the registry knows (`o4-mini`, `gpt-5-mini`, `gpt-4o`) is
  treated as that model, and one named after an Azure fine-tuned model
  (`o4-mini-2025-04-16.ft-...`) as its base model;
- any other deployment (`prod-reasoner`, or a fine-tune deployed under a name of your own) gets `reasoning_effort` whenever you ask for a
  reasoning effort, since asking is the only sign it is a reasoning model. The request then
  also follows the reasoning-model rules: `max_completion_tokens`, and no sampling parameters.
  Asking for reasoning on such a deployment that is not a reasoning model gets an error from
  Azure; leave `reasoning` and `thinking` unset for it.

### Streamed token usage

Streamed completions report token usage when `apiVersion` is `2024-09-01-preview` or later
(including the default `2025-01-01-preview`, the GA `2024-10-21` and the unified v1 API): only
those versions accept `stream_options`, so it is not sent for older ones, such as
`2024-02-15-preview`, and their streams report no usage.

### Costs

Billed by Azure for the resource; see
[Azure OpenAI pricing](https://azure.microsoft.com/en-us/pricing/details/cognitive-services/openai-service/).

---

## DeepSeek

DeepSeek ships in `llm4s-openai-compatible`, with Z.ai,
OpenRouter and the generic [OpenAI-compatible](#openai-compatible-endpoints) provider; adding it
registers them:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

See the
[installation guide](../getting-started/installation#for-deepseek-zai-openrouter-mistral-cohere-and-any-openai-compatible-endpoint).

### Setup

1. **Get API key** from [platform.deepseek.com](https://platform.deepseek.com/api_keys)
2. **Export the key** - `llm4s-openai-compatible` binds it to `llm4s.credentials.deepseek.apiKey`:

```bash
export DEEPSEEK_API_KEY=sk-...
```

### Configuration

In `application.conf`:

```hocon
llm4s {
  defaultProvider = "deepseek-main"
  providers {
    deepseek-main {
      provider = "deepseek"
      model = "deepseek-chat"
      # apiKey defaults to DEEPSEEK_API_KEY
      # baseUrl defaults to https://api.deepseek.com
    }
  }
}
```

### Available Models

- **Chat:** `deepseek-chat` (best for general use)
- **Reasoning:** `deepseek-reasoner` (extended thinking). Its chain of thought
  (`reasoning_content`) is returned on the message as `AssistantMessage.thinking` (and so
  `Completion.thinking`), streamed as thinking deltas, and sent back as `reasoning_content` in later
  requests, which DeepSeek's thinking mode requires once tools are involved
  (see [Thinking in conversation history](#thinking-in-conversation-history)).

### Costs

See [DeepSeek's pricing](https://api-docs.deepseek.com/quick_start/pricing).

---

## OpenRouter and Z.ai

Both ship in `llm4s-openai-compatible`, as DeepSeek does.

```hocon
llm4s {
  providers {
    openrouter-main {
      provider = "openrouter"
      model = "anthropic/claude-sonnet-5.5"
      # apiKey defaults to OPENROUTER_API_KEY
      # baseUrl defaults to https://openrouter.ai/api/v1
    }

    zai-main {
      provider = "zai"
      model = "GLM-4.7"
      # apiKey defaults to ZAI_API_KEY
      # baseUrl defaults to https://api.z.ai/api/paas/v4
    }
  }
}
```

Both sections are shown together for brevity. Only the section you load is validated, so only
its key - `OPENROUTER_API_KEY` or `ZAI_API_KEY` - needs to be set.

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

Z.ai maps it onto what the configured GLM model documents. Thinking is on by default, and
`reasoning_effort` defaults to `max` on the models that accept it. The mapping only ever rises with
the effort, and `High` sends `max`, Z.ai's maximum and its default, so no level reasons more than
`High`:

| Model | `Thinking.Off` | `Minimal`, `Low` | `Medium` | `High`, `XHigh`, `Max` |
|---|---|---|---|---|
| GLM-5.3, GLM-5.3-Flash, GLM-5.3-FlashX | `reasoning_effort: low` | `low` | `high` | `max` |
| GLM-5.2 | `reasoning_effort: none` | `low` | `medium` | `max` |
| GLM-5.1, GLM-5, GLM-4.7, GLM-4.6, GLM-4.5 (and variants) | `thinking.type: disabled` | not sent | not sent | not sent |
| any other model | not sent | not sent | not sent | not sent |

GLM-5.3 always thinks and rejects `thinking.type: disabled`, so `Thinking.Off` gets the lowest effort
it accepts, as Z.ai advises; it still produces, and bills, thinking tokens, which the completion reports
as an `Adjusted` adjustment naming the model. `Thinking.Off` wins over a `reasoning` also set. `Minimal`
and `XHigh` have no Z.ai level of their own and are reported as adjusted. GLM-5.3 accepts only `low`, `high` and `max`. GLM-5.2
accepts `none`, `low`, `medium`, `high` and `max`, but Z.ai currently runs `low` and `medium` as
`high` on it; llm4s still sends the level requested. The GLM-4.x and earlier GLM-5 models document
no `reasoning_effort`, so a level set for one is reported `Dropped`. With `reasoning` unset, neither field is sent. A GLM thinking
model's `reasoning_content` on Z.ai, and a model's `reasoning` and `reasoning_details` on OpenRouter,
are returned on the message and sent back (see [Thinking in conversation history](#thinking-in-conversation-history)).

Z.ai documents only `text` and `json_object` for `response_format`, and its models answer a `json_schema`
request in prose. So `ResponseFormat.JsonSchema` goes to Z.ai as `json_object`, with the schema added to the
system message (a new first message if the conversation has none), the route Z.ai's structured-output guide
documents. The completion reports it as an `Adjusted` adjustment: the schema is an instruction to the model,
and nothing on Z.ai's side enforces it.

---

## OpenAI-compatible endpoints

Any server that speaks the OpenAI `/chat/completions` API works with
`provider = "openai-compatible"` - hosted APIs such as Groq, Together, Fireworks, xAI or NVIDIA
NIM, local servers such as vLLM, LM Studio or llama.cpp, or an internal gateway. It needs no code
and no module of its own, only `llm4s-openai-compatible` (see the [installation guide](../getting-started/installation#for-deepseek-zai-openrouter-mistral-cohere-and-any-openai-compatible-endpoint)):

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

Each named section is one endpoint, so several can sit side by side. The
[recipes](#hosted-apis) below are sections you can paste into your `application.conf` under
`llm4s.providers`.

### Configuration keys

| Key | Required | Meaning |
|-----|----------|---------|
| `baseUrl` | yes | Requests go to `<baseUrl>/chat/completions`, and model listing to `<baseUrl>/models`. A trailing `/` is dropped |
| `model` | yes | Sent as-is in every request |
| `apiKey` | no | Sent as `Authorization: Bearer <key>`; with none, no `Authorization` header is sent. A key to a plain-`http` `baseUrl` that is not loopback is sent, with a warning logged |
| `contextWindow` | no | The model's context window; overrides the model registry. With none, the registry's window for `model` when it has one of at least 8192 (see [where the context window comes from](#where-the-context-window-comes-from)), else 8192, which is deliberately small |
| `reserveCompletion` | no | Tokens held back for the reply. Default 2048, or a quarter of a smaller window |
| `registryProvider` | no | The [model registry](../reference/model-metadata) provider whose entry for `model` gives the context window when `contextWindow` is not set: `groq`, `together_ai`, `fireworks_ai`, `xai`, `perplexity`, ... Inferred from the `baseUrl` host for those five hosted APIs; naming one here switches the inference off |
| `headers` | no | Extra headers sent on every request; values are redacted when the config is printed. An `Authorization` header (any case) together with an `apiKey` fails the config |
| `streamUsage` | no | Whether a streaming request asks for token usage with `stream_options.include_usage`. Default `true`; set `false` for an endpoint that rejects the field (see [streamed token usage](#what-the-generic-path-does-and-does-not-do)) |

`baseUrl` is everything before `/chat/completions` in the vendor's endpoint URL. For most vendors
that is the host plus `/v1`, but some add a prefix - Groq's is `/openai/v1`, Fireworks'
`/inference/v1` - and Perplexity's Sonar API has no `/v1` at all.



### Where the context window comes from

The generic provider cannot ask an arbitrary endpoint how large the model's window is, so it takes it from
the first of these that has an answer:

1. the section's `contextWindow`;
2. the [model registry](../reference/model-metadata)'s entry for `model` under the `registryProvider` the section names;
3. when the section names none, the registry's entry under the provider inferred from the `baseUrl` host, for
   exactly these hosts: `api.groq.com` (`groq`), `api.together.xyz` and `api.together.ai` (`together_ai`),
   `api.fireworks.ai` (`fireworks_ai`), `api.x.ai` (`xai`) and `api.perplexity.ai` (`perplexity`);
4. 8192.

```hocon
internal-gateway {
  provider = "openai-compatible"
  baseUrl = "https://llm-gateway.internal.example/v1"   # not a known host, so name the registry provider
  model = "openai/gpt-oss-120b"
  registryProvider = "groq"                             # the window comes from groq/openai/gpt-oss-120b
}
```

- **An explicit `registryProvider` is an instruction, not a hint.** It switches the host inference off, so a
  `registryProvider = "perplexity"` on a Groq URL looks in Perplexity's entries only.
- **The lookup is strict.** Only the named provider's own entry for exactly that model id counts. A partial
  name does not match, and neither does another provider's entry for the same name, so a model the registry
  does not list under that provider gets the default, never a neighbour's window.
- **The host is matched exactly, never by substring.** `https://api.groq.com.evil.example/v1`,
  `https://api.groq.com@evil.example/v1` and `https://evil.example/api.groq.com` all get no registry window.
  NVIDIA NIM is not in the table because the registry's `nvidia_nim` entries carry no window;
  `registryProvider = "nvidia_nim"` is still accepted.
- **The registry can only enlarge the window.** A registry window below 8192 is ignored and the default used:
  many entries, most of Fireworks' and Perplexity's older ones among them, carry a 4096 placeholder for input,
  output and total alike (`fireworks_ai/.../minimax-m1-80k` is one), which would cut an 80k-context model's prompt
  budget in half and reject a `reserveCompletion` that fits 8192. A model whose window really is smaller sets
  `contextWindow`. The skipped entry is logged like a miss.
- **Only the window is taken.** `reserveCompletion` keeps its own rule, a quarter of the window up to 2048,
  because a registry entry's output limit can be as large as the whole window.
- **The registry does not know every model.** It does not list the NVIDIA NIM recipe's model, so that recipe
  keeps its `contextWindow`. A miss under an explicit `registryProvider` is logged as a warning, and under an
  inferred one at info; a hit is logged at info with the entry it used.


### Selecting it, and environment variables

`Llm4sConfig` resolves providers from named sections only, and reads no `LLM_MODEL`. The generic
provider has no vendor, so - unlike `openai` or `anthropic` - it has no shared
`llm4s.credentials` key and no variable is bound for it. Every value lives in the named section,
and you bind environment variables to it with HOCON substitutions, under names you choose. The recipes use each vendor's own documented variable name, such as
`GROQ_API_KEY`:

```hocon
llm4s {
  defaultProvider = "groq-main"
  defaultProvider = ${?LLM4S_PROVIDER}
  providers {
    # the default named provider; LLM4S_PROVIDER overrides it when set

    groq-main {
      provider = "openai-compatible"
      baseUrl = "https://api.groq.com/openai/v1"
      model = "openai/gpt-oss-120b"
      model = ${?GROQ_MODEL}          # optional override
      apiKey = ${?GROQ_API_KEY}
    }
  }
}
```

`${?VAR}` leaves the key unset when the variable is missing. For `apiKey` that is not an error
when the config loads, because the key is optional: the request goes out without an
`Authorization` header and fails with a 401 (see [Troubleshooting](#troubleshooting-openai-compatible-endpoints)).

For an endpoint chosen entirely from the environment, the conventional names are
`OPENAI_COMPATIBLE_BASE_URL` (required: the generic provider has no default endpoint) and
`OPENAI_COMPATIBLE_API_KEY` (optional), which `OpenAICompatibleConfigKeys` names:

```hocon
llm4s.defaultProvider = "compatible-env"
llm4s.providers {
  compatible-env {
    provider = "openai-compatible"
    baseUrl = ${?OPENAI_COMPATIBLE_BASE_URL}
    model = ${?OPENAI_COMPATIBLE_MODEL}
    apiKey = ${?OPENAI_COMPATIBLE_API_KEY}
  }
}
```

With `OPENAI_COMPATIBLE_BASE_URL` or the model variable unset, that section fails to load, so
keep it in the `application.conf` of deployments that set them.

The `LLM_MODEL=openai-compatible/<model>` shorthand is read, as `LLM_MODEL=deepseek/<model>` and
the other providers' are, by the tools that read `LLM_MODEL` themselves: the chat-tui sample,
which then takes the endpoint from `OPENAI_COMPATIBLE_BASE_URL` and the key from
`OPENAI_COMPATIBLE_API_KEY`, and the config-policy env check, which checks
`OPENAI_COMPATIBLE_BASE_URL` rather than `OPENAI_BASE_URL` as the endpoint. Only the first `/`
separates the provider, so `LLM_MODEL=openai-compatible/openai/gpt-oss-120b` names Groq's
`openai/gpt-oss-120b`.

Then load it by name, or as the default:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.config.ProviderConfig
import org.llm4s.types.Result
import org.llm4s.types.ProviderModelTypes.ProviderName

val groq: Result[ProviderConfig]  = Llm4sConfig.provider(ProviderName("groq-main"))
val dflt: Result[ProviderConfig]  = Llm4sConfig.defaultProvider()
```

### What the generic path does, and does not do

It sends the plain chat-completions format and reads the plain reply: text, **streaming**,
**tool calling** (streamed and not), `response_format` for JSON output, and token usage. Every
request carries `temperature`, `top_p`, `max_tokens`, `presence_penalty` and `frequency_penalty` only
when you set them, so an unset one is the endpoint's own default. It never sends `stop` or
`tool_choice`. Whether a feature works also depends on the endpoint and the
model: tool calling on a local server usually needs a server flag, as the recipes note.

**Streamed token usage.** A streaming request asks for usage with
`"stream_options": {"include_usage": true}`, which is how OpenAI - and servers that follow it,
such as vLLM, Ollama's `/v1` and Perplexity's Orchestrator - are told to report it; usage is read from
whichever event carries it, including a final event with empty `choices`. An endpoint that
rejects unknown fields may refuse the request with a 400 or 422 naming `stream_options`. Turn it
off with `streamUsage = false` in the section (it takes `true` or `false`, and HOCON's
`yes`/`no`/`on`/`off`; anything else is a config error naming the key and section):

```hocon
strict-gateway {
  provider = "openai-compatible"
  baseUrl = "https://llm.example/v1"
  model = "my-model"
  streamUsage = false
}
```

or, building the config in code, with
`OpenAICompatibleConfig.fromValues(..., streamUsage = false)`.

A non-streaming request fails with a timeout after **two minutes** without a response, and a
streaming one after five minutes without one. Those are the defaults: set `timeouts.request` and
`timeouts.stream` on the section to change them ([Timeouts](../getting-started/configuration#timeouts)).
A slow local model answering a long prompt can take longer than two minutes: raise `timeouts.request`, or
stream it.

What it does **not** do:

- **No reasoning configuration.** `CompletionOptions.reasoning` is ignored; no
  `reasoning_effort` or similar field is sent, so a reasoning model runs at its vendor's default.
- **No reasoning text.** A reply's `reasoning_content` or `reasoning` field is not read, so
  `Completion.thinking` is empty. Reasoning tokens are reported when the server sends OpenAI's
  `usage.completion_tokens_details.reasoning_tokens`: they are `TokenUsage.thinkingTokens`, taken out
  of `completionTokens`, which never includes them.
- **No provider-specific fields.** Anything outside the standard reply - citations, search
  results, annotations - is dropped; `Completion` has no field for it.
- **Text only.** Messages are sent as text.
- **No cost estimate** unless the model name is one llm4s's model registry knows.

A provider that needs any of these gets its own **dialect in `llm4s-openai-compatible`**: an
`OpenAICompatibleDialect` for how it departs from the standard format (reasoning parameters,
where its thinking is, extra response decoding) and a `ProviderDescriptor` to register it, as
DeepSeek, Z.ai, OpenRouter, Mistral and Cohere have.
[Adding an OpenAI-compatible provider](https://github.com/llm4s/llm4s/blob/main/CONTRIBUTING.md#adding-an-openai-compatible-provider-a-dialect)
in the contributing guide walks through the hooks, a worked example, registration, the tests to
write and the docs to update; see also
[Adding a provider](../reference/migration#adding-a-provider) for the descriptor.

### Hosted APIs

The values below were checked against each vendor's API documentation in September 2026 (links
under [Provider docs](#provider-docs)). Model catalogues change often: if a model is retired,
pick a current one from the vendor's list and keep the rest of the section.

#### Groq

```hocon
groq-main {
  provider = "openai-compatible"
  baseUrl = "https://api.groq.com/openai/v1"
  model = "openai/gpt-oss-120b"
  apiKey = ${?GROQ_API_KEY}
  reserveCompletion = 8192
}
```

- The context window, 131072 for this model, comes from the model registry, because `api.groq.com` is
  a known host. Set `contextWindow` to override it, or for a model the registry does not list.
- Model ids are Groq's own, including the `openai/` prefix here. `llama-3.3-70b-versatile`,
  which earlier versions of this guide used, was shut down for free and developer tiers on
  16 August 2026.
- `gpt-oss-120b` is a reasoning model. Groq returns its reasoning in a `reasoning` field, which
  is not read, and the effort cannot be set.
- Groq does not support `logprobs`, `logit_bias`, `messages[].name` or `n` > 1; the generic path
  sends none of them. A `temperature` of 0 is converted to 1e-8.

#### Together AI

```hocon
together-main {
  provider = "openai-compatible"
  baseUrl = "https://api.together.ai/v1"
  model = "meta-llama/Llama-3.3-70B-Instruct-Turbo"
  apiKey = ${?TOGETHER_API_KEY}
}
```

- The context window, 131072 for this model, comes from the model registry. Set `contextWindow` for a model the
  registry lists with no input limit (some Together entries have none), or the provider uses 8192.
- Model ids are the `<organisation>/<model>` API strings from Together's serverless model list.
- For a reasoning model on Together, the same reasoning limits apply as for Groq above.

#### Fireworks AI

```hocon
fireworks-main {
  provider = "openai-compatible"
  baseUrl = "https://api.fireworks.ai/inference/v1"
  model = "accounts/fireworks/models/gpt-oss-120b"
  apiKey = ${?FIREWORKS_API_KEY}
}
```

- The context window, 131072 for this model, comes from the model registry. Set `contextWindow` to
  override it, or for a model the registry does not list.
- Model ids are full paths, `accounts/fireworks/models/<name>`. Not every model in the catalogue
  is available serverless: check its model page before using it with a plain API key.
- If the prompt plus `max_tokens` exceeds the model's window, Fireworks lowers `max_tokens`
  rather than failing (its default `context_length_exceeded_behavior` is `truncate`).
- Fireworks sends usage on the last chunk of a stream, so streamed token usage is reported.
  `reasoning_content` is not read.

#### xAI (Grok)

xAI has a provider of its own, [`provider = "xai"`](#xai-grok), which reads Grok's reasoning and
sends `CompletionOptions.reasoning`; prefer it. The generic path still works, for chat, streaming
and tools only:

```hocon
xai-generic {
  provider = "openai-compatible"
  baseUrl = "https://api.x.ai/v1"
  model = "grok-4.7"
  apiKey = ${?XAI_API_KEY}
}
```

- The context window, 500000 for `grok-4.7`, comes from the model registry. Set `contextWindow` for a Grok
  model the registry does not list yet, or the provider uses 8192.
- On this path Grok's reasoning output is not read and the effort cannot be set, and xAI rejects
  `presencePenalty` and `frequencyPenalty` on reasoning models: leave them at 0.

#### NVIDIA NIM (hosted)

```hocon
nim-cloud {
  provider = "openai-compatible"
  baseUrl = "https://integrate.api.nvidia.com/v1"
  model = "meta/llama-3.3-70b-instruct"
  apiKey = ${?NVIDIA_API_KEY}
  contextWindow = 128000
}
```

- Keep `contextWindow`: the model registry has no usable chat entry for NVIDIA NIM, and
  `integrate.api.nvidia.com` is not one of the hosts the registry provider is inferred from.
- Model ids are `<publisher>/<model>`, as in NVIDIA's API catalogue. For a NIM you run
  yourself, see [NVIDIA NIM (self-hosted)](#nvidia-nim-self-hosted).

#### Perplexity

For Perplexity's search-grounded answers use the [`perplexity` provider](#perplexity): its Agent API speaks the
OpenAI Responses format, which this provider does not. Sonar Chat Completions, which this provider could reach,
lost Perplexity's support on 27 September 2026.

Perplexity's **Orchestrator API** (formerly the Router API) speaks Chat Completions and serves open-weight
models, without the Agent API's web search. It is in private preview (access by request to Perplexity), and
publishes no context windows, so set `contextWindow` for the model you pick:

```hocon
perplexity-orchestrator {
  provider = "openai-compatible"
  baseUrl = "https://api.perplexity.ai/orchestrator/v1"   # the old /router/v1 still works
  model = "perplexity/kimi-k3"
  apiKey = ${?PERPLEXITY_API_KEY}
}
```

The Orchestrator reports token usage on a stream only when asked with `stream_options`, which the generic
provider sends, so streamed completions carry usage.

#### OrcaRouter

[OrcaRouter](https://www.orcarouter.ai) is an OpenAI-compatible gateway in front of several
vendors' models:

```hocon
orcarouter-main {
  provider = "openai-compatible"
  baseUrl = "https://api.orcarouter.ai/v1"
  model = "openai/gpt-4o-mini"
  apiKey = ${?ORCAROUTER_API_KEY}   # keys start with sk-orca-
}
```

- OrcaRouter documents no environment variable name; `ORCAROUTER_API_KEY` is only this guide's
  choice. It publishes no per-model context window either: set `contextWindow` to the
  upstream model's.
- Model ids are provider-prefixed (`openai/`, `anthropic/`, `google/`, ...). OrcaRouter
  accepts a reasoning effort as a model-name suffix (`-minimal`, `-low`, `-medium`, `-high`,
  `-max`), and since `model` is sent as-is, that is the one way to choose an effort through the
  generic path. The `reasoning_content` it passes through is not read.

#### UberLLM

[UberLLM](https://uberllm.dev) is an OpenAI-compatible gateway in front of several vendors'
models:

```hocon
uberllm-main {
  provider = "openai-compatible"
  baseUrl = "https://api.uberllm.dev/v1"
  model = "openai/gpt-4o-mini"
  apiKey = ${?UBERLLM_API_KEY}   # keys start with ull_
  contextWindow = 128000         # the model's context_length in GET /v1/models
}
```

- Keep `contextWindow`: `api.uberllm.dev` is not one of the hosts the model registry provider is
  inferred from, so without it the provider would use 8192. `GET /v1/models` lists every model
  id with its `context_length`; set the one of the model you pick.
- UberLLM documents no environment variable name; `UBERLLM_API_KEY` is only this guide's choice.
- Model ids are provider-prefixed (`openai/`, `anthropic/`, `deepseek/`, `z-ai/`, ...), as in that
  list. A reasoning model's reasoning output is not read, and the effort cannot be set.
- UberLLM puts a `usage` object on the last chunk of a stream, so streamed token usage is
  reported.

### Local servers

A local server usually takes no API key: leave `apiKey` out and no `Authorization` header is
sent. Set it only if you started the server with one. Set `contextWindow` to the context the
server was started with, which may be smaller than the model's maximum.

#### vLLM

```bash
vllm serve NousResearch/Meta-Llama-3-8B-Instruct --dtype auto
```

```hocon
local-vllm {
  provider = "openai-compatible"
  baseUrl = "http://localhost:8000/v1"
  model = "NousResearch/Meta-Llama-3-8B-Instruct"   # --served-model-name, if you set one
  # apiKey = ${?VLLM_API_KEY}                        # only if started with --api-key
}
```

- The served model name defaults to the `--model` argument.
- Tool calling needs `--enable-auto-tool-choice` and a `--tool-call-parser` for the model's
  family; without them the model never calls a tool.

#### LM Studio

Start the server from LM Studio's Developer page (default port 1234), then:

```hocon
lmstudio {
  provider = "openai-compatible"
  baseUrl = "http://localhost:1234/v1"
  model = "<the model identifier LM Studio shows>"
  # apiKey = ${?LM_API_TOKEN}   # only with "Require Authentication" on (LM Studio 0.4.0+)
}
```

- Use the identifier LM Studio shows for the loaded model, or list them with
  `Llm4sConfig.listModels(ProviderName("lmstudio"))`.

#### llama.cpp (`llama-server`)

```bash
llama-server -hf <user>/<model>:<tag> --alias local-model -c 16384 --port 8080
```

```hocon
llama-cpp {
  provider = "openai-compatible"
  baseUrl = "http://localhost:8080/v1"
  model = "local-model"          # the --alias
  contextWindow = 16384          # the -c / --ctx-size the server was started with
  # apiKey = ${?LLAMA_API_KEY}   # only if started with --api-key
}
```

- `llama-server` listens on `127.0.0.1`, on port 9931 by default in current builds; the command
  above pins 8080 with `--port`. Without `--alias` the model id is the model file's path; `--alias`
  gives it a stable name.
- Tool calling uses the Jinja chat template (`--jinja`, on by default), and some models need a
  `--chat-template-file` override to get a tool-capable template.

#### NVIDIA NIM (self-hosted)

```hocon
nim-local {
  provider = "openai-compatible"
  baseUrl = "http://localhost:8000/v1"
  model = "meta/llama-3.1-8b-instruct"   # the id GET /v1/models reports
  # no apiKey: NVIDIA's examples for a running NIM send none
}
```

- `NGC_API_KEY` is for pulling the container and model, not for requests: do not put it in
  `apiKey`.
- The model id is the `id` from `GET /v1/models`; for a model-free NIM it is
  `NIM_SERVED_MODEL_NAME`.

#### Ollama (`/v1`)

[`llm4s-ollama`](#ollama-local-models) (`provider = "ollama"`) is the first-class route to
Ollama: it uses Ollama's native `/api/chat` API, supports **tool calling** (tools are sent, tool
calls are read - whole or streamed - and tool results go back as `role: tool`) and also provides
Ollama embeddings. Tool calling needs a model whose Ollama page lists the **tools** capability: for any
other model Ollama answers HTTP 400 (`... does not support tools`), which the client reports as an
`Invalid tools: Ollama model '<model>' does not support tool calling ...` validation error rather than
sending the request again without the tools. Use the generic provider on Ollama's OpenAI-compatible `/v1` endpoint instead
when Ollama is behind a gateway that exposes only the OpenAI API, or when you prefer that wire format:

```hocon
ollama-openai {
  provider = "openai-compatible"
  baseUrl = "http://localhost:11434/v1"
  model = "gpt-oss:20b"
  # no apiKey: local Ollama needs none
}
```

- The OpenAI API cannot set Ollama's context size. To change it, create a model from a
  `Modelfile` with `PARAMETER num_ctx <size>`, use that model's name, and set `contextWindow` to
  the same size.
- Ollama's cloud API works the same way, with `baseUrl = "https://ollama.com/v1"` and
  `apiKey = ${?OLLAMA_API_KEY}`.
- A reasoning model's thinking is not read on this route.

### An internal gateway

A gateway that authenticates with its own header rather than a bearer token takes it in
`headers`:

```hocon
internal-gateway {
  provider = "openai-compatible"
  baseUrl = "https://llm-gateway.internal.example/v1"
  model = "gpt-5.6-luna"
  headers {
    X-Team = "search"
    X-Gateway-Token = ${?GATEWAY_TOKEN}
  }
}
```

### Config policy

If you gate configs with `llm4s-config-policy`, its `dev` preset allows `openai-compatible` and
its `prod` preset does not: since the provider can point anywhere, a production config naming it
fails with `[allowedProviders] Provider 'openai-compatible' is not allowed` until you allow it.
Allow it explicitly, and pin the models and the endpoint:

```scala
import org.llm4s.configpolicy.{ CatalogEnvironment, ConfigPolicy }

val policy = ConfigPolicy.prodSafeDefaults
  .withAllowedProviders("openai", "anthropic", "bedrock", "azure", "gemini", "deepseek", "openai-compatible")
  // the preset's own patterns, plus the endpoint's model
  .withAllowedModelPatterns((ConfigPolicy.prodModelPatterns :+ "^openai-compatible/openai/gpt-oss-120b$")*)
  .withRequiredBaseUrlPattern(
    CatalogEnvironment.Prod,
    "openai-compatible",
    "https://api\\.groq\\.com/openai/v1"
  )
  .withMaxContextWindow(CatalogEnvironment.Prod, "openai-compatible", 131072)
```

- `withAllowedProviders` and `withAllowedModelPatterns` **replace** the preset's lists; repeat
  the entries you want to keep. `ConfigPolicy.prodModelPatterns` is the preset's model list: each provider's
  current model generations (`ConfigPolicy.ModelFamilies`: GPT-5 and GPT-6, Claude 5 and later with Opus and
  Sonnet from 4.6 and Haiku 4.5, the same Claude families on Bedrock, Gemini 3, DeepSeek's two models, any Azure
  deployment), so a new release in a current generation passes and a retired generation such as `gpt-4o` does not
  (see `modules/config-policy/README.md`).
- The `prod` preset also requires every section whose provider needs a key to set its own
  `apiKey` (rule `ownApiKey`, `withOwnApiKeyRequired`). The generic provider's `apiKey` is
  optional, so it is not checked; the rule is about sections that would otherwise inherit a
  vendor's shared key.
- Model patterns match `<provider>/<model>`, so a Groq model is
  `openai-compatible/openai/gpt-oss-120b`. Model and base-URL patterns are regular expressions
  that must match the **whole** value, so `^` and `$` are optional: `openai/gpt-4o` allows
  neither `openai/gpt-4o-mini` nor a dated snapshot such as `openai/gpt-4o-2024-08-06` (write
  `openai/gpt-4o(-.*)?` for those). End a base-URL pin that allows paths with `/.*`, never a
  bare `.*`: `https://api\.groq\.com.*` also accepts `https://api.groq.com.evil.example/v1`.
- `withRequiredBaseUrlPattern(env, provider, pattern)` pins one provider's endpoint and
  **replaces** the environment-wide pin for that provider. The environment-wide form,
  `withRequiredBaseUrlPattern(env, pattern)`, is checked against every provider without a pin of
  its own, not only `openai-compatible`; if you use it, name every endpoint in it (for example
  `https://(api\.openai\.com|api\.groq\.com/openai)/v1`).
- Context caps work the same way. The `prod` preset caps each of its providers at the largest window among its
  current models in the bundled model metadata (openai and azure 1050000, anthropic and bedrock 1000000, gemini
  1048576, deepseek 163840) and
  any other provider, `openai-compatible` included, at an environment-wide 1048576; `dev` caps
  everything at 1048576. So Groq, Together or Fireworks at 131072 and xAI at 500000 pass as they
  are. Set a per-provider cap with `withMaxContextWindow(env, provider, max)`, as above, to hold a
  provider tighter, or to allow a model above 1048576. A section over its cap fails with
  `contextWindow ... exceeds <max>`. A window taken from the model registry counts too: a Groq
  section that sets no `contextWindow` resolves to 131072 and is checked at that.
- Provider names in a per-provider pin or cap are canonicalised like provider ids (`google` is
  `gemini`). One that names no registered provider and is not in `allowedProviders` is an
  `[unknownProvider]` violation, so a typo cannot leave a provider unpinned.

See `modules/config-policy/README.md` for the rest of the module.

### Troubleshooting OpenAI-compatible endpoints

**404 on every request - wrong `baseUrl`.** The client appends `/chat/completions` to `baseUrl`
and nothing else, so `baseUrl` must stop exactly where the vendor's path to
`/chat/completions` begins. Missing `/v1` (`http://localhost:8000` for vLLM) and a doubled one
(`.../v1/v1/chat/completions`, from a `baseUrl` of `.../v1/chat/completions` or with `/v1` added
twice) both return 404. Vendor paths differ: `/openai/v1` for Groq, `/inference/v1` for
Fireworks, no `/v1` at all for Perplexity Sonar. Model listing (`<baseUrl>/models`) fails the
same way, which makes it a quick check.

**401 or 403 - authentication.** Surfaced as an `AuthenticationError`. Usually the key is not
reaching the request: `apiKey = ${?GROQ_API_KEY}` with the variable unset leaves `apiKey` out,
and the request goes without an `Authorization` header. Check the variable is exported in the
process that runs your app. Otherwise the key belongs to another vendor or project, or - for
NVIDIA - is the `NGC_API_KEY` used for pulling containers. For a local server started with
`--api-key`, set the same key as `apiKey`.

**Model not found.** Vendors answer an unknown model with a 404 or a 400. Model ids must match
exactly, prefix included (`openai/gpt-oss-120b` on Groq, `accounts/fireworks/models/...` on
Fireworks), and hosted catalogues retire models regularly. List what the endpoint serves, with
the section's key and headers:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.types.ProviderModelTypes.ProviderName

Llm4sConfig.listModels(ProviderName("groq-main"))   // GET <baseUrl>/models
```

**No API key for a local server.** Leave `apiKey` out - do not set a placeholder. OpenAI's SDKs
require some key, which is why vendor examples show `api_key="ollama"` or `"not-used"`; llm4s
does not, and without one it sends no `Authorization` header at all. A 401 from a local server
means it was started with a key (`--api-key` for vLLM and `llama-server`, "Require
Authentication" in LM Studio), and `apiKey` must then match it.

**Missing `baseUrl`.** A section without one fails to load with
`baseUrl: set it in application.conf under llm4s.providers.<name>.baseUrl (e.g. http://localhost:8000/v1; to
read it from OPENAI_COMPATIBLE_BASE_URL, add baseUrl = ${?OPENAI_COMPATIBLE_BASE_URL} to the section)`.
`Llm4sConfig` reads no variable for it by itself: set `baseUrl` in the section, from a variable
if you like - `baseUrl = ${?OPENAI_COMPATIBLE_BASE_URL}` binds the conventional one. If the
section binds a variable and still fails this way, the variable is not set in the process that
runs your app.

**Streaming fails with a 400 or 422 naming `stream_options`, while `complete` works.** The
endpoint rejects fields it does not know. Set `streamUsage = false` in the section (see
[streamed token usage](#what-the-generic-path-does-and-does-not-do)); the stream then carries
usage only if the server sends it unasked.

**Replies cut short, or context errors.** Without a `contextWindow`, the generic provider uses the model
registry's window when it knows the model (see
[where the context window comes from](#where-the-context-window-comes-from)), and otherwise 8192. Set it to the
model's real window, or the server's configured context for a local server.

### Provider docs

The sources for the values above:

- Groq: [OpenAI compatibility](https://console.groq.com/docs/openai),
  [models](https://console.groq.com/docs/models),
  [deprecations](https://console.groq.com/docs/deprecations),
  [reasoning](https://console.groq.com/docs/reasoning)
- Together AI: [OpenAI compatibility](https://docs.together.ai/docs/openai-api-compatibility),
  [serverless models](https://docs.together.ai/docs/serverless-models)
- Fireworks AI: [OpenAI compatibility](https://docs.fireworks.ai/tools-sdks/openai-compatibility),
  [quickstart](https://docs.fireworks.ai/getting-started/quickstart),
  [gpt-oss-120b](https://fireworks.ai/models/fireworks/gpt-oss-120b)
- xAI: [quickstart](https://docs.x.ai/developers/quickstart),
  [Chat Completions (legacy)](https://docs.x.ai/developers/model-capabilities/legacy/chat-completions),
  [models](https://docs.x.ai/developers/models),
  [reasoning](https://docs.x.ai/developers/model-capabilities/text/reasoning)
- NVIDIA NIM: [hosted LLM APIs](https://docs.api.nvidia.com/nim/reference/llm-apis),
  [Llama 3.3 70B Instruct](https://docs.api.nvidia.com/nim/reference/meta-llama-3_3-70b-instruct),
  [self-hosted quickstart](https://docs.nvidia.com/nim/large-language-models/latest/get-started/quickstart.html),
  [self-hosted API reference](https://docs.nvidia.com/nim/large-language-models/latest/reference/api-reference.html)
- Perplexity: [migrating from Sonar](https://docs.perplexity.ai/docs/agent-api/migrate-from-sonar/overview),
  [Orchestrator API](https://docs.perplexity.ai/docs/router/quickstart),
  [Orchestrator models](https://docs.perplexity.ai/docs/router/models)
- OrcaRouter: [quickstart](https://docs.orcarouter.ai/getting-started/quickstart),
  [reasoning](https://docs.orcarouter.ai/advanced/reasoning)
- UberLLM: [quickstart](https://uberllm.dev/docs/quickstart),
  [authentication](https://uberllm.dev/docs/authentication),
  [models and routing](https://uberllm.dev/docs/models-and-routing),
  [streaming](https://uberllm.dev/docs/streaming)
- vLLM: [OpenAI-compatible server](https://docs.vllm.ai/en/latest/serving/online_serving/openai_compatible_server/),
  [`vllm serve`](https://docs.vllm.ai/en/latest/cli/serve/),
  [tool calling](https://docs.vllm.ai/en/latest/features/tool_calling/)
- LM Studio: [OpenAI compatibility](https://lmstudio.ai/docs/developer/openai-compat),
  [authentication](https://lmstudio.ai/docs/developer/core/authentication)
- llama.cpp: [`llama-server` README](https://github.com/ggml-org/llama.cpp/blob/master/tools/server/README.md)
- Ollama: [OpenAI compatibility](https://docs.ollama.com/api/openai-compatibility)

---

## Mistral

Mistral ships in `llm4s-openai-compatible`: Mistral's API is
the OpenAI `/v1/chat/completions` format, so it runs on the shared client with a small dialect.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

### Setup

1. **Get API key** from [console.mistral.ai](https://console.mistral.ai/api-keys)
2. **Export the key** - `llm4s-openai-compatible` binds it to `llm4s.credentials.mistral.apiKey`:

```bash
export MISTRAL_API_KEY=your-key
```

### Configuration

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

### What it supports

Chat, **streaming** (text, tool calls and token usage), **tool calling**, structured output
(`ResponseFormat.Json` and `ResponseFormat.JsonSchema`), model listing and exchange logging.

- **Tool-call ids.** Mistral accepts only nine-letter-or-digit ids. Its own pass through; any
  other id in the conversation (from another provider, say) is mapped to a stable nine-character
  one, the same for the call and its answer.
- **Reasoning models** (Magistral) return their reasoning as `Completion.thinking`, and stream it
  as thinking deltas.
- `CompletionOptions.reasoning` is not sent: only some Mistral models accept `reasoning_effort`.

---

## Cohere

Cohere chat ships in `llm4s-openai-compatible` and calls Cohere's
[OpenAI-compatibility API](https://docs.cohere.com/docs/compatibility-api)
(`https://api.cohere.ai/compatibility/v1`) rather than its native v2 `/v2/chat`:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

### Setup

1. **Get API key** from [dashboard.cohere.com](https://dashboard.cohere.com/api-keys)
2. **Export the key** - bound to `llm4s.credentials.cohere.apiKey`, which the Cohere reranker in
   `llm4s-rag` shares, so one variable serves both. (Cohere's Python SDK prefers `CO_API_KEY`;
   llm4s reads `COHERE_API_KEY` only, the name it has always used.)

```bash
export COHERE_API_KEY=your-key
```

### Configuration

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

### What it supports

Chat, **streaming** (text, tool calls and token usage), **tool calling**, structured output and
exchange logging. System messages are sent under the `developer` role, and a JSON schema as
`{"type": "json_object", "schema": ...}`, as Cohere's compatibility API documents.
`CompletionOptions.reasoning` is not sent. Cohere's reranker (`llm4s-rag`) is separate and
unchanged.

### Available Models

`command-a-03-2025` and the other Command models your key can use; see
[Cohere's model list](https://docs.cohere.com/docs/models).

---

## xAI (Grok)

xAI's Grok models, through xAI's OpenAI-compatible Chat Completions API
(`https://api.x.ai/v1/chat/completions`). The provider ships in `llm4s-openai-compatible` as a
dialect on the shared client ([#1023](https://github.com/llm4s/llm4s/issues/1023)), and is Beta:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

### Setup

1. **Get API key** from [console.x.ai](https://console.x.ai)
2. **Export the key** - `llm4s-openai-compatible` binds it to `llm4s.credentials.xai.apiKey`:

```bash
export XAI_API_KEY=xai-...
```

### Configuration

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

### What it supports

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

### Available Models

`grok-4.7` and the other models your key can use; see [xAI's model list](https://docs.x.ai/developers/models).

---

## Ollama (Local Models)

Ollama support - chat and embeddings - is the `llm4s-ollama` artifact, next to `llm4s-core`:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-ollama" % llm4sVersion
```

See the [installation guide](../getting-started/installation#for-ollama-local-models).

### Setup

1. **Install Ollama** from [ollama.ai](https://ollama.ai)
2. **Pull a model:**

```bash
ollama pull mistral        # Downloads model
ollama serve               # Runs on http://localhost:11434
```

3. **Add a named section** to `application.conf` and select it as the default. No API key is
   needed, and `baseUrl` defaults to `http://localhost:11434`, where `ollama serve` listens.

### Configuration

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

### Structured output

`llm4s-ollama` honours `CompletionOptions.responseFormat` (and so `completeStructured`) through
the `format` field of `/api/chat`, for streaming and non-streaming calls alike:
`ResponseFormat.Json` sends `"format": "json"`, and `ResponseFormat.JsonSchema` sends the schema
object, which needs Ollama 0.5 or later. `JsonSchema.name` and `strict` have no Ollama equivalent
and are ignored. With no `responseFormat`, no `format` field is sent.

### Thinking (`think`)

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

### Available Models

Any model in the [Ollama library](https://ollama.com/library) you have pulled, such as `llama3`, `llama3.1` or
`mistral` for chat and `nomic-embed-text` for embeddings: `ollama pull llama3` first, and `ollama list` shows what is
installed. Nothing leaves the machine, and there is no per-token cost.

---

## Jlama (in-process)

`llm4s-jlama` (Experimental) runs a small model inside your own JVM with [Jlama](https://github.com/tjake/Jlama), a
pure-Java inference engine: no API key, no server to install. It is for learning, offline tests and demos; for real
workloads use [Ollama](#ollama-local-models) or a cloud provider.
[First answer, no key, no server](../getting-started/local-jlama) is the walk-through.

```hocon
llm4s.providers.local {
  provider = "jlama"
  model    = "tjake/Llama-3.2-1B-Instruct-JQ4"   # a Hugging Face model id, owner/name
}
```

| Key | Required | Meaning |
|---|---|---|
| `model` | yes | A Hugging Face model id Jlama can load, `owner/name`; the `tjake/*-Jlama-*` and `*-JQ4` models are pre-quantised for it |
| `modelDir` | no | Where models are downloaded to and loaded from; default `~/.cache/llm4s/jlama` |
| `threads` | no | How many threads Jlama computes with; default the physical core count. Jlama's pool is JVM-wide, so the first model loaded sets it |

- **JVM flags.** Jlama uses the JDK's incubating Vector API: run the JVM with
  `--add-modules=jdk.incubator.vector --enable-preview` (in sbt, `run / fork := true` and
  `run / javaOptions ++= Seq(...)`). Without them Jlama logs a warning and runs much slower.
- **First call.** The model is downloaded on the first call, not when the client is built, then loaded from
  `modelDir` on every later run; one model stays in memory per client until `close()`.
- **Supported:** `complete` and `streamComplete`, text only. **Not supported:** tool calling (a request with tools
  is refused), images and other media parts, and `responseFormat`, which is not read.

---

## Thinking in conversation history

A model's reasoning is returned on the message it produced, as `AssistantMessage.thinking` - a
sequence of `ThinkingBlock`s - and `Completion.thinking` is that message's thinking text. Because it
lives on the message, it stays in the conversation (and in an agent's thread) like the content and
tool calls do, and each client sends it back where its provider takes it:

| Provider | Read from | Sent back as |
|---|---|---|
| Anthropic | `thinking` blocks (each with its `signature`) and `redacted_thinking` | the same blocks, unchanged and first in the assistant turn |
| Bedrock (Converse) | `reasoningContent` (text with `signature`, or `redactedContent`) | the same blocks, unchanged and first in the assistant turn |
| Ollama | `message.thinking` | `thinking` on the assistant message |
| DeepSeek, Z.ai | `reasoning_content` | `reasoning_content` |
| OpenRouter | `reasoning` / `thinking`, and `reasoning_details` | `reasoning`, and `reasoning_details` unchanged (same items, order and fields) |
| Mistral (Magistral) | thinking chunks in `content` | a thinking chunk before the text chunk |
| Gemini API, Vertex AI | a `thoughtSignature` on a part: the `functionCall` part, or the last text part (and thought summaries, `thought: true`, as text) | the signature, on the same part ([below](#gemini-and-vertex-ai-thought-signatures)) |
| OpenAI, Azure, Cohere, generic `openai-compatible` | - | not sent: the API has no field for it |
| IBM watsonx.ai | `reasoning_content` (or `reasoning`) | not sent: the chat API's assistant message has no field for it |

Anthropic and Bedrock require the signed blocks back when a thinking model's turn ends in tool
calls, and reject a thinking block without a signature, so unsigned thinking - from another
provider earlier in the conversation, or set by hand with `withThinking(text)` - is left out of
their requests. The Anthropic client sends tool calls and their results as `tool_use` and
`tool_result` blocks for the same reason: the thinking has to sit in the turn that made the calls.
Both clients send a call only when its result is in the run of tool messages straight after it, as
those APIs require; a result anywhere else (after a user message, say) goes as
`[Tool result for <id>]: ...` text, and its call is left out.

OpenRouter returns `reasoning_details` when the underlying model's reasoning is signed, summarised
or encrypted (Claude, Gemini, OpenAI reasoning models), and
[requires the whole sequence back unchanged](https://openrouter.ai/docs/guides/best-practices/reasoning-tokens#preserving-reasoning)
when a conversation continues after tool calls. Each item is kept, with every field, as a
`ThinkingBlock.Opaque("openrouter", json)` block after the reasoning text - streamed items are
joined by `index` first - and only the OpenRouter client sends them back; every other client ignores
opaque blocks that are not its own.

### Gemini and Vertex AI thought signatures

A thinking Gemini model attaches an opaque, base64 `thoughtSignature` to a part of its turn and expects it
back on the same part. Google's
[Vertex AI guide](https://cloud.google.com/vertex-ai/generative-ai/docs/thought-signatures) states the rules
these clients follow:

- A response with `functionCall` parts needs its signature back: Gemini 3 models answer HTTP 400 when a
  required signature is missing. With parallel calls only the first `functionCall` part carries one; across
  sequential steps each step's first call does. The part goes back "exactly as it was returned".
- A response without function calls may carry a signature on its last part (streaming can deliver it on a part
  with empty text). Sending it back is recommended, and leaving it out is not an error.
- A part with a signature is never merged with one without.

Each signature is kept as a sealed `ThinkingBlock.Opaque` block of the client's provider id (`gemini` or
`vertexai`) and goes back only to the provider and model that produced it. Unlike Anthropic's prefix rule,
the binding is to that origin alone: Google asks for signatures to be preserved when history is modified or
trimmed, and Gemini 3 answers HTTP 400 when the current turn's function-call signature is missing, so
pruning or compressing earlier turns leaves them in place. What unseals one is a change of provider or
model, or an edit to the message that carries it. A function call's signature is stored against the tool
call's id with the `functionCall` payload exactly as Gemini returned it, and the part is replayed verbatim
(its optional `id` kept, `args` present or absent as received); a populated `functionCall.id` becomes the
tool call's own id and the matching `functionResponse` echoes it. A text part's signature records its
character offset in the message content, and the content is split there when the turn is sent, so a signed
part is never merged with an unsigned one (if the content no longer fits, the text signature is left out).
Parts are rebuilt as text first, then function calls, as these clients have always sent them.

Google's documentation does not say whether a signature from the Gemini API validates on Vertex AI, so the two
clients are separate signing authorities: a conversation moved from one to the other keeps its text and
drops the signatures, never sending a foreign one. A signature on an image part, or on a thought-summary
part, is not kept, since these clients neither request nor send those parts.

Signed, redacted and opaque thinking is *sealed*: it is valid only in the conversation it was produced in.
[Anthropic](https://platform.claude.com/docs/en/build-with-claude/preserved-thinking) validates a
thinking block against everything sent before it - the top-level system prompt, the tools and every
earlier message - and rejects it (400) once any of those changes; a block must also come back
unchanged, beside the content and tool calls it came with. Bedrock documents its reasoning signature
as a hash of all the messages in the conversation. llm4s enforces both halves with two rules
(`hasSealedThinking` reports which state a message is in):

- **The message itself.** `withContent` and `withToolCalls`, given a changed value, *unseal* the
  thinking: they drop redacted and opaque blocks and signatures and keep the reasoning text. An agent's
  `afterAgent` answer rewrite and a tool-call edit go through those setters, and so do the
  Anthropic and Bedrock clients when they leave out an unpaired call.
- **Everything before it.** When Anthropic, Bedrock or OpenRouter returns sealed thinking, the client records a
  fingerprint of the request on the message (`AssistantMessage.thinkingBinding`): every system
  message, the tools, the response format and every earlier message in order, system messages in
  their positions (OpenRouter sends them inline, so moving one changes what came before), as sent.
  When the message is
  sent again, the client replays its sealed thinking only if the conversation before it still has
  that fingerprint, and sends it unsealed otherwise. The check runs at the point of sending, so it
  covers every rewrite of the history - `ContextPruning` and the agent's context-window middleware,
  `TokenWindow` trimming, the context compressors (`DeterministicCompressor`, `LLMCompressor`,
  `HistoryCompressor`, `ToolOutputCompressor`, `ContextManager`), a handoff's view of the thread,
  memory or RAG context inserted before existing turns, a changed system prompt or tool set, or a
  hand edit - without any of them having to know about thinking.
- **Who produced it.** The fingerprint also covers the provider id and model that produced the
  thinking, and the client checks it against the provider and model it is about to call. A
  signature or reasoning item belongs to its producer, so a conversation produced by one client
  and continued with another - Bedrock then Anthropic, or one OpenRouter model then another - is
  sent unsealed, never with a foreign signature. Every client binds to the provider and model it is
  configured with, never the model a response reports: Anthropic and Bedrock may report an alias's
  resolved snapshot, and a router such as `openrouter/auto` (or OpenRouter's model fallbacks)
  reports the model it chose for that request. The provider that resolved the alias or chose the
  route is the one the thinking goes back to, and OpenRouter
  [requires](https://openrouter.ai/docs/guides/best-practices/reasoning-tokens#preserving-reasoning-blocks)
  the complete `reasoning_details` sequence on a tool-call continuation, so routed turns keep it.
  Changing the configured model unseals every earlier turn. The endpoint is not part of it: a proxy or regional endpoint in
  front of the same provider changes nothing the provider checks.

### Moving between Anthropic and Bedrock

A conversation that moves between the Anthropic API and Bedrock (a failover, say) has its signed thinking
unsealed: the text is kept, the signatures and redacted blocks are dropped, and nothing is rejected. Anthropic
[documents](https://platform.claude.com/docs/en/build-with-claude/thinking#thinking-encryption) that signature
values are compatible across platforms (the Claude API, Amazon Bedrock and Google Cloud), but that is only one
of the conditions for a replayed block to be accepted. The API also checks the model that produced it
(each model reads its own thinking blocks and those of a fixed set of other models) and that everything sent
before it is unchanged, and rejects the request with a 400 or drops the block when either fails. The two
clients name the same model differently (`claude-sonnet-4-5-20250929` against
`anthropic.claude-sonnet-4-5-20250929-v1:0`) and serialise the system prompt and tools through different
APIs, so this library cannot show that the prefix a block was signed over is the prefix the other platform
sees. Losing the reasoning context on a failover is safe; a rejected request is not, so each remains its own
signing authority. Treating them as one would need a mapping between the two model ids and a live check that
a signature survives the move.

### Limits that remain

- **OpenRouter routers and fallbacks.** OpenRouter's documentation says dynamic routers (`openrouter/auto`,
  `openrouter/free`) omit the reasoning field, so there is nothing to replay for them, and that the
  `reasoning_details` sequence must match the original output with nothing rearranged or modified. It does
  not say what happens to the details when a fallback sends the request to a different model, so they are
  sent back unchanged, as its documentation asks.
- **Editing a tool call on a turn that is still in progress** (a human-in-the-loop edit) unseals that turn's
  thinking, because the signature covers the tool call. Anthropic's manual extended thinking requires the
  final assistant turn of a thinking-enabled request to begin with a thinking block, so such a request can be
  rejected; adaptive thinking drops that requirement. Gemini 3 answers 400 for a missing function-call
  signature in the current turn.

Earlier turns whose history is unchanged keep their sealed thinking: Anthropic recommends passing
all thinking blocks back, keeps them in context on newer models, and accepts any unbroken run of the
original blocks. A change unseals every turn after it and none before it, so the replayed blocks never
have a gap. Unsealed thinking keeps its text, which Anthropic and Bedrock leave out and other
providers still receive. Sealed thinking with no binding - built by hand with `withThinking` - is
not replayed. To keep signed thinking, append to the conversation and leave what is already there as
it is. Thinking also counts toward token estimates (`ConversationTokenCounter`), since most providers
resend it.

```scala
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, ToolCall, ToolMessage }
import org.llm4s.types.Result

def toolTurn(
  client: LLMClient,
  conversation: Conversation,
  options: CompletionOptions,
  runTools: Seq[ToolCall] => Seq[ToolMessage]          // your tool execution
): Result[Completion] =
  for {
    first <- client.complete(conversation, options)   // a tool-call turn, with thinking
    results = runTools(first.message.toolCalls)
    next    = conversation.addMessage(first.message).addMessages(results) // keeps the thinking
    answer <- client.complete(next, options)           // the provider gets it back
  } yield answer
```

---

## Citations and grounding sources

A model that searches the web by itself reports the sources behind its answer. llm4s returns them on
`Completion.citations`, a `Seq[Citation]` that is empty for every completion that has none:

```scala
import org.llm4s.llmconnect.model.Completion

def sources(completion: Completion): Seq[String] =
  completion.citations.map(c => s"${c.title.getOrElse(c.url)} <${c.url}>")
```

A `Citation` has a `url`, always, and these fields, each `None` when the provider did not send it:

| Field | Meaning |
|---|---|
| `title` | the source's title |
| `citedText` | a passage of the source that came with the citation (OpenRouter's `content`); it describes the source, not the answer |
| `startIndex`, `endIndex` | where the inline citation sits, as the provider reports it: positions in `Completion.content`. OpenAI documents them as the first and last character "of the URL citation in the message"; no provider documents them as the span of prose the source supports |

Take the two indices as the location of the citation, not of the supported claim, and check the
provider's convention before cutting `content` with them (whether `end_index` is inclusive is the
provider's call). `hasSpan` says whether both are present.

| Provider | Citations |
|---|---|
| OpenAI (search models for Chat Completions), Azure, Requesty | Read from the message's `url_citation` annotations (`url`, `title`, `start_index`, `end_index`). Search models (`gpt-5-search-api`; the `*-search-preview` models were retired on 2026-07-23) return them with no request option; Azure and Requesty return them only if the deployment does. |
| OpenRouter (`:online` models, or the web plugin) | The same annotations, plus `content` as `citedText`. |
| DeepSeek, Z.ai, Mistral, Cohere, a generic `openai-compatible` endpoint | Read if the reply carries standard `url_citation` annotations; none of them is documented to. |
| Gemini, Vertex AI | With `googleSearch = true` in the section (see [Google Search grounding](#google-search-grounding)): one citation per source in the candidate's `groundingMetadata.groundingChunks` - `url` and `title`, and for a Vertex AI Search / RAG source (`retrievedContext`) its text as `citedText`. No indices: Gemini's `groundingSupports` are UTF-8 byte offsets of the supported text, not where a citation sits. Without the setting, empty. Read from `complete` and from a stream. |
| Anthropic | With `webSearch = true` in the section (see [Web search](#web-search)): one citation per source a text block cites - for a `web_search_result_location` its `url`, `title` and `cited_text`, for a `search_result_location` its `source` as `url`. Document citations (`char_location`, `page_location`, `content_block_location`) name a document, not a URL, and are skipped. No indices: Anthropic attaches a citation to a text block, not to a position in it. Read from `complete` and from a stream (`citations_delta`). |
| Perplexity | The `url_citation` annotations on the answer, then each `web_search` result (`url`, `title`, the `snippet` as `citedText`) not already cited; see [Perplexity](#perplexity). Read from `complete` and from a stream. |
| Ollama, Bedrock, watsonx | Empty. |

Things to know:

- **Streaming.** For OpenAI and OpenRouter, a completion assembled from streamed chunks has no citations:
  neither documents where a stream carries them, so streamed chunks are not read. Gemini and Vertex AI send
  `groundingMetadata` in a streamed chunk (usually the last), and the streamed completion carries it. Anthropic
  streams each citation as a `citations_delta`, and the streamed completion carries them. (A model that does not
  stream natively is answered with one ordinary call, and that completion keeps its citations.)
- **A citation never fails a reply.** One without a `url` is dropped, a field of the wrong type is read as
  absent, and the answer is returned either way. The OpenAI client treats an `annotations` list the SDK
  cannot parse at all as no citations; the OpenAI-compatible client keeps the entries it can read.
- The shapes come from the OpenAI Java SDK's `url_citation` types and OpenRouter's documentation. No live
  provider was called while writing this.

---

## Enterprise authentication

Many organisations forbid long-lived API keys for cloud models and require the platform's own
identity instead: a managed identity, a workload identity or an IAM role. Each of the three clouds
works that way in llm4s, with no key in `application.conf`.

| Cloud | Provider | How it authenticates without a key |
|---|---|---|
| Microsoft Azure | `azure` (`llm4s-openai` + `llm4s-azure-identity`) | `authentication = "entra-id"`: Microsoft Entra ID tokens from `DefaultAzureCredential` |
| AWS | `bedrock` (`llm4s-bedrock`) | The AWS default credentials chain: environment, `~/.aws` profile, an instance, task or IRSA role |
| Google Cloud | `vertexai` (`llm4s-gemini`) | Application Default Credentials: `GOOGLE_APPLICATION_CREDENTIALS`, gcloud's login, the metadata server |

### Azure OpenAI with Microsoft Entra ID

Azure Policy can disable key ("local") authentication on an Azure OpenAI resource. Such a
resource takes Microsoft Entra ID tokens instead, and so does llm4s
([#2274](https://github.com/llm4s/llm4s/issues/2274)). Add `llm4s-azure-identity` beside
`llm4s-openai`:

```scala
// build.sbt - same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-azure-identity" % llm4sVersion
```

and set `authentication = "entra-id"` in the section, with no `apiKey`:

```hocon
llm4s.defaultProvider = "azure-prod"
llm4s.providers {
  azure-prod {
    provider       = "azure"
    endpoint       = "https://my-resource.openai.azure.com"
    model          = "gpt-4o"              # the deployment name
    authentication = "entra-id"
    # clientId     = ${?AZURE_CLIENT_ID}   # a user-assigned managed identity
  }
}
```

The token comes from Azure's `DefaultAzureCredential`, which tries, in turn, environment
credentials (`AZURE_TENANT_ID`, `AZURE_CLIENT_ID` and a secret or certificate), workload identity
on AKS, a managed identity, and a developer's `az login`. It is requested for the
`https://cognitiveservices.azure.com/.default` scope, cached, and fetched again five minutes before
it expires, so no request carries an expired token; one the service rejects with a 401 is
dropped, and the next request fetches a new one. The identity needs the **Cognitive Services
OpenAI User** role on the resource.

Such a section takes no API key: setting `apiKey` as well is an error, and the shared
`AZURE_OPENAI_API_KEY` is not used. Without `llm4s-azure-identity` on the classpath, loading the
section fails with a configuration error naming it. `llm4s-azure-identity` brings Azure's
`azure-identity` (with `azure-core`, MSAL4J, Netty and Reactor), which is why it is a module of its
own: `llm4s-openai` alone puts no Azure SDK on your classpath.

In code, any `AccessTokenProvider` authenticates a config - its one method, `current()`, returns the bearer token
as a `Secret`, so your own is a lambda such as `() => readToken().map(Secret.token)` - and `AzureEntraId` makes
one from Azure's `DefaultAzureCredential` or from any other `TokenCredential`:

```scala
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.auth.azure.AzureEntraId
import org.llm4s.llmconnect.config.AzureConfig
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }

def azureClient(using ModelRegistryService) =
  val tokens = AzureEntraId.defaultCredential() // or AzureEntraId.tokenProvider(anyTokenCredential)
  LLMConnect.getClient(AzureConfig.keyless(BaseUrl("https://my-resource.openai.azure.com"), ModelName("gpt-5.6-terra"), tokens))
```

Embeddings take the same tokens: `OpenAIEmbeddingProvider.fromConfig(config, tokens)`, with the
resource's v1 API as the base URL (`https://my-resource.openai.azure.com/openai/v1`) and the
embedding deployment's name as the model. From Java, `Llm4s.azureOpenAi().entraId()` (or
`.entraId(clientId)`, or `.tokenProvider(tokens)`) replaces `.apiKey(...)`. With the Spring Boot
starter, the properties are the section's keys: `llm4s.providers.azure-prod.authentication=entra-id`
and `llm4s.providers.azure-prod.client-id=...`.

### AWS Bedrock with IAM roles

A `bedrock` section that sets no `accessKeyId` uses the AWS SDK's default credentials chain: the
`AWS_*` environment variables, a `profile` in `~/.aws`, and the role of the EC2 instance, ECS task
or EKS service account (IRSA) the application runs as. See the
[installation guide](../getting-started/installation#for-aws-bedrock).

### Vertex AI with Application Default Credentials

A `vertexai` section with no `apiKey` uses `GOOGLE_ACCESS_TOKEN` when it is set, else Application Default
Credentials: `GOOGLE_APPLICATION_CREDENTIALS`, then gcloud's `application_default_credentials.json`, then the
metadata server of the GCE, GKE or Cloud Run workload. See [Google Vertex AI](#google-vertex-ai).

---

## API Key Management

### Security Best Practices

**Never commit API keys!**

1. **Keep keys in environment variables.** The vendor's own variable is enough - each provider
   module binds it to the vendor's shared key:

```hocon
openai-main { provider = "openai", model = "gpt-5.6-terra" }
```

```bash
export OPENAI_API_KEY=sk-...
export ANTHROPIC_API_KEY=sk-ant-...
```

   For a second account, or in production where each section should say which account it bills,
   bind the section's own key: `apiKey = ${?OPENAI_BATCH_API_KEY}`. The config-policy `prod`
   preset flags sections without one. llm4s logs at INFO which path each key came from, never
   the value.

2. **Use .env file** (add to `.gitignore`):

```bash
# .env (NOT committed to git)
OPENAI_API_KEY=sk-...
ANTHROPIC_API_KEY=sk-ant-...
```

3. **Use CI/CD secrets:**

```yaml
# GitHub Actions
- uses: actions/setup-java@v3
  env:
    OPENAI_API_KEY: ${{ secrets.OPENAI_API_KEY }}
```

4. **Rotate keys regularly** on provider dashboards

### Using Keys Safely in Code

**Good:**

```scala
import org.llm4s.config.Llm4sConfig

// Keys come from the vendor's variable or the section's own ${?VAR} binding - never hardcoded
val providerConfig = Llm4sConfig.defaultProvider()
```

**Bad:**

```scala
// ❌ Never do this!
val key = "sk-proj-abc123..."  // Hardcoded
sys.env.get("OPENAI_API_KEY")  // Outside config boundary
```

---

## Base URL Customization

### When to Use Custom Base URLs

- **Reverse proxy** or load balancer
- **VPC endpoint** for security
- **Azure OpenAI** or self-hosted setup
- **Provider migration** (e.g., from OpenAI to similar API)

### Setting Custom URLs

A base URL is the `baseUrl` key of the named section (`endpoint` for Azure OpenAI). No
`<PROVIDER>_BASE_URL` variable is read by itself; bind one if you want the environment to
override the URL:

```hocon
llm4s {
  defaultProvider = "openai-main"
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-terra"
      baseUrl  = "https://proxy.example.com/openai"
      baseUrl  = ${?OPENAI_BASE_URL}   # optional: overrides the line above when set
    }
  }
}
```

In HOCON the later line wins, and `${?VAR}` with the variable unset leaves the earlier value in
place. Defaults when `baseUrl` is omitted:

| Provider | Default `baseUrl` |
|----------|-------------------|
| `openai` | `https://api.openai.com/v1` |
| `anthropic` | `https://api.anthropic.com` |
| `gemini` | `https://generativelanguage.googleapis.com/v1beta` |
| `deepseek` | `https://api.deepseek.com` |
| `mistral` | `https://api.mistral.ai` |
| `cohere` | `https://api.cohere.ai/compatibility/v1` (a native root is mapped to `<root>/compatibility/v1`) |
| `openrouter` | `https://openrouter.ai/api/v1` |
| `zai` | `https://api.z.ai/api/paas/v4` |
| `requesty` | `https://router.requesty.ai/v1` |
| `xai` | `https://api.x.ai/v1` |
| `perplexity` | `https://api.perplexity.ai` |
| `watsonx` | `https://us-south.ml.cloud.ibm.com` |
| `ollama` | `http://localhost:11434` |
| `openai-compatible` | none - required |

Azure OpenAI takes its resource's `endpoint`, Vertex AI an endpoint for its `location`, and Bedrock one for its
`region`; Jlama runs in the JVM and has no URL.

---

## Choosing a provider

What each provider supports with LLM4S - chat, streaming, tool calling, vision, embeddings, workload identity - is in
the [compatibility matrix](../reference/compatibility-matrix), generated from the provider modules' code. Some
starting points:

- **No key, nothing leaves the machine** → [Ollama](#ollama-local-models), or [Jlama](#jlama-in-process) inside the JVM
- **A free tier to start with** → [Gemini](#google-gemini)
- **Your cloud account's governance and billing** → [Azure OpenAI](#azure-openai), [Vertex AI](#google-vertex-ai),
  [Bedrock](#aws-bedrock-with-iam-roles) or [watsonx.ai](#ibm-watsonxai)
- **Many vendors' models behind one key** → [OpenRouter](#openrouter-and-zai) or Requesty
- **Web-search answers with citations** → [Perplexity](#perplexity)
- **Groq, Together, Fireworks, NVIDIA NIM, or a local vLLM, LM Studio or llama.cpp server** → the generic
  [OpenAI-compatible](#openai-compatible-endpoints) provider

---

## Multiple Providers in One App

Configure one named section per provider, then load the default or any section by name:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.ProviderName

// conversation: the Conversation to send
for {
  registry <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  primaryConfig  <- Llm4sConfig.defaultProvider()      // llm4s.defaultProvider
  fallbackConfig <- Llm4sConfig.provider(ProviderName("claude"))     // llm4s.providers.claude
  primary  <- LLMConnect.getClient(primaryConfig)
  fallback <- LLMConnect.getClient(fallbackConfig)
} yield primary.complete(conversation).orElse(fallback.complete(conversation))
```

Each section is validated when it is loaded, so here both must have a key available;
a problem in either surfaces as the `Left` of this `for`. See
[Switching providers](../getting-started/configuration#switching-providers).

This enables:
- **Fallback logic** - Use OpenAI, fall back to Anthropic
- **A/B testing** - Compare provider outputs
- **Cost optimization** - Use cheapest available provider

---

## Troubleshooting

### "Invalid API Key"

```bash
# Verify the vendor's variable is set
echo $OPENAI_API_KEY
# ...and that the section sets no apiKey of its own, which would win over it.
# The INFO log line "llm4s.providers.<name>: API key from <path>" says which was used.

# Check key format (starts with correct prefix)
# OpenAI: sk-proj-* or sk-*
# Anthropic: sk-ant-*
# Gemini: Should be long alphanumeric
```

### "Connection refused"

For local providers (Ollama):

```bash
# Check if Ollama is running
curl http://localhost:11434/api/tags

# Start Ollama
ollama serve
```

### "Model not found"

Check the `model` key of the section you selected, and that its `provider` is the one serving
that model (`model = "gpt-5.6-terra"` under `provider = "openai"`; no `openai/` prefix):

```bash
# Check available models
# OpenAI: https://platform.openai.com/docs/models
# Anthropic: https://docs.anthropic.com/claude/reference/models
```

### "Rate limit exceeded"

Use provider-specific strategies:
- OpenAI: Wait before retrying, use batching API
- Gemini: Upgrade from free tier
- Ollama: Increase system resources or use GPU

