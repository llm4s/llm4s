---
layout: page
title: OpenAI-compatible endpoints
description: "Use any OpenAI chat-completions endpoint with LLM4S: Groq, Together, Fireworks, NIM, vLLM, LM Studio, llama.cpp, gateways, with no code."
search_title: "OpenAI-compatible endpoints in LLM4S: recipes"
parent: Providers
grand_parent: Reference
nav_order: 15
type: reference
module: llm4s-openai-compatible
---

# OpenAI-compatible endpoints
{: .no_toc }

How named sections, credentials and the default provider work is in the [Providers guide](../../guide/providers); what each provider supports is in the [compatibility matrix](../compatibility-matrix).

1. TOC
{:toc}

Any server that speaks the OpenAI `/chat/completions` API works with
`provider = "openai-compatible"` - hosted APIs such as Groq, Together, Fireworks, xAI or NVIDIA
NIM, local servers such as vLLM, LM Studio or llama.cpp, or an internal gateway. It needs no code
and no module of its own, only `llm4s-openai-compatible` (see the [installation guide](../../getting-started/installation#for-deepseek-zai-openrouter-mistral-cohere-and-any-openai-compatible-endpoint)):

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

Each named section is one endpoint, so several can sit side by side. The
[recipes](#hosted-apis) below are sections you can paste into your `application.conf` under
`llm4s.providers`.

## Configuration keys

| Key | Required | Meaning |
|-----|----------|---------|
| `baseUrl` | yes | Requests go to `<baseUrl>/chat/completions`, and model listing to `<baseUrl>/models`. A trailing `/` is dropped |
| `model` | yes | Sent as-is in every request |
| `apiKey` | no | Sent as `Authorization: Bearer <key>`; with none, no `Authorization` header is sent. A key to a plain-`http` `baseUrl` that is not loopback is sent, with a warning logged |
| `contextWindow` | no | The model's context window; overrides the model registry. With none, the registry's window for `model` when it has one of at least 8192 (see [where the context window comes from](#where-the-context-window-comes-from)), else 8192, which is deliberately small |
| `reserveCompletion` | no | Tokens held back for the reply. Default 2048, or a quarter of a smaller window |
| `registryProvider` | no | The [model registry](../../reference/model-metadata) provider whose entry for `model` gives the context window when `contextWindow` is not set: `groq`, `together_ai`, `fireworks_ai`, `xai`, `perplexity`, ... Inferred from the `baseUrl` host for those five hosted APIs; naming one here switches the inference off |
| `headers` | no | Extra headers sent on every request; values are redacted when the config is printed. A server's error that repeats a value is masked only for a [credential-named header](../security#what-llm4s-redacts), such as `X-Proxy-Token`. An `Authorization` header (any case) together with an `apiKey` fails the config |
| `streamUsage` | no | Whether a streaming request asks for token usage with `stream_options.include_usage`. Default `true`; set `false` for an endpoint that rejects the field (see [streamed token usage](#what-the-generic-path-does-and-does-not-do)) |

`baseUrl` is everything before `/chat/completions` in the vendor's endpoint URL. For most vendors
that is the host plus `/v1`, but some add a prefix - Groq's is `/openai/v1`, Fireworks'
`/inference/v1` - and Perplexity's Sonar API has no `/v1` at all.



## Where the context window comes from

The generic provider cannot ask an arbitrary endpoint how large the model's window is, so it takes it from
the first of these that has an answer:

1. the section's `contextWindow`;
2. the [model registry](../../reference/model-metadata)'s entry for `model` under the `registryProvider` the section names;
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


## Selecting it, and environment variables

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

## What the generic path does, and does not do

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
`timeouts.stream` on the section to change them ([Timeouts](../../getting-started/configuration#timeouts)).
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
[Adding a provider](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#adding-a-provider) for the descriptor.

## Hosted APIs

The values below were checked against each vendor's API documentation in September 2026 (links
under [Provider docs](#provider-docs)). Model catalogues change often: if a model is retired,
pick a current one from the vendor's list and keep the rest of the section.

### Groq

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
  which earlier versions of the providers guide used, was shut down for free and developer tiers on
  16 August 2026.
- `gpt-oss-120b` is a reasoning model. Groq returns its reasoning in a `reasoning` field, which
  is not read, and the effort cannot be set.
- Groq does not support `logprobs`, `logit_bias`, `messages[].name` or `n` > 1; the generic path
  sends none of them. A `temperature` of 0 is converted to 1e-8.

### Together AI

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

### Fireworks AI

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

### xAI (Grok)

xAI has a provider of its own, [`provider = "xai"`](xai), which reads Grok's reasoning and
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

### NVIDIA NIM (hosted)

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

### Perplexity

For Perplexity's search-grounded answers use the [`perplexity` provider](perplexity): its Agent API speaks the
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

### OrcaRouter

[OrcaRouter](https://www.orcarouter.ai) is an OpenAI-compatible gateway in front of several
vendors' models:

```hocon
orcarouter-main {
  provider = "openai-compatible"
  baseUrl = "https://api.orcarouter.ai/v1"
  model = "openai/gpt-5.6-luna"
  apiKey = ${?ORCAROUTER_API_KEY}   # keys start with sk-orca-
}
```

- OrcaRouter documents no environment variable name; `ORCAROUTER_API_KEY` is only this page's
  choice. It publishes no per-model context window either: set `contextWindow` to the
  upstream model's.
- Model ids are provider-prefixed (`openai/`, `anthropic/`, `google/`, ...). OrcaRouter
  accepts a reasoning effort as a model-name suffix (`-minimal`, `-low`, `-medium`, `-high`,
  `-max`), and since `model` is sent as-is, that is the one way to choose an effort through the
  generic path. The `reasoning_content` it passes through is not read.

### UberLLM

[UberLLM](https://uberllm.dev) is an OpenAI-compatible gateway in front of several vendors'
models:

```hocon
uberllm-main {
  provider = "openai-compatible"
  baseUrl = "https://api.uberllm.dev/v1"
  model = "openai/gpt-5.6-luna"
  apiKey = ${?UBERLLM_API_KEY}   # keys start with ull_
  contextWindow = 922000         # the model's context_length in GET /v1/models
}
```

- Keep `contextWindow`: `api.uberllm.dev` is not one of the hosts the model registry provider is
  inferred from, so without it the provider would use 8192. `GET /v1/models` lists every model
  id with its `context_length`; set the one of the model you pick.
- UberLLM documents no environment variable name; `UBERLLM_API_KEY` is only this page's choice.
- Model ids are provider-prefixed (`openai/`, `anthropic/`, `deepseek/`, `z-ai/`, ...), as in that
  list. A reasoning model's reasoning output is not read, and the effort cannot be set.
- UberLLM puts a `usage` object on the last chunk of a stream, so streamed token usage is
  reported.

### Hopscotch

[Hopscotch](https://hopscotchlabs.ai) is an OpenAI-compatible gateway in front of several
vendors' models:

```hocon
hopscotch-main {
  provider = "openai-compatible"
  baseUrl = "https://api.hopscotchlabs.ai/v1"
  model = "z-ai/glm-5.3"
  apiKey = ${?HOPSCOTCH_API_KEY}   # keys at https://platform.hopscotchlabs.ai/keys
  contextWindow = 1000000          # uniblock.context_window_tokens in GET /v1/models
}
```

- Keep `contextWindow`: `api.hopscotchlabs.ai` is not one of the hosts the model registry provider
  is inferred from, so without it the provider would use `8192`. `GET /v1/models` requires the API
  key and lists each model's `uniblock.context_window_tokens`.
- `HOPSCOTCH_API_KEY` is only this page's choice of environment variable name; Hopscotch
  authenticates requests with `Authorization: Bearer`.
- Model ids must be provider-pinned (`provider/model`, e.g. `z-ai/glm-5.3`,
  `google-aistudio/gemini-4-neon`, `anthropic/claude-sonnet-5-5`); a bare id returns
  `400 model_id_not_pinned`.
- Hopscotch has no embeddings endpoint (`POST /v1/embeddings` returns `404`), so configure another
  provider for embeddings.
- The generic `openai-compatible` client sends `max_tokens` (not `max_completion_tokens`) when
  `maxTokens` is set, and omits `temperature` unless explicitly configured (useful for models
  such as Claude 5.5 that reject a custom `temperature`, and GLM-5.3 / Kimi models that expect
  `max_tokens`).

## Local servers

A local server usually takes no API key: leave `apiKey` out and no `Authorization` header is
sent. Set it only if you started the server with one. Set `contextWindow` to the context the
server was started with, which may be smaller than the model's maximum.

### vLLM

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

### LM Studio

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

### llama.cpp (`llama-server`)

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

### NVIDIA NIM (self-hosted)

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

### Ollama (`/v1`)

[`llm4s-ollama`](ollama) (`provider = "ollama"`) is the first-class route to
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

## An internal gateway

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

## Config policy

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

## Troubleshooting OpenAI-compatible endpoints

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

## Provider docs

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
- Hopscotch: [integrations overview](https://docs.hopscotchlabs.ai/integrations/overview)
- vLLM: [OpenAI-compatible server](https://docs.vllm.ai/en/latest/serving/online_serving/openai_compatible_server/),
  [`vllm serve`](https://docs.vllm.ai/en/latest/cli/serve/),
  [tool calling](https://docs.vllm.ai/en/latest/features/tool_calling/)
- LM Studio: [OpenAI compatibility](https://lmstudio.ai/docs/developer/openai-compat),
  [authentication](https://lmstudio.ai/docs/developer/core/authentication)
- llama.cpp: [`llama-server` README](https://github.com/ggml-org/llama.cpp/blob/master/tools/server/README.md)
- Ollama: [OpenAI compatibility](https://docs.ollama.com/api/openai-compatibility)
