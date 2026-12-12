---
layout: page
title: "0.4.1 to 0.5.0 in detail: providers"
description: "The per-change notes for 0.5.0 providers: the provider SPI, discovery on the classpath and each provider's own module."
search_title: "LLM4S 0.5.0 provider migration notes"
parent: Migrations
nav_order: 62
cites_issues: all
type: upgrade
---

# 0.4.1 to 0.5.0 in detail: providers
{: .no_toc }

The per-change detail behind [Upgrading from 0.4.1 to 0.5.0](0-4-1-to-0-5-0), for providers. Start from that page: it
is grouped by what you use and links here.
{: .fs-6 .fw-300 }

## On this page
{: .no_toc .text-delta }

- [Providers](#group-providers)
  - [Slice 5 follow-ups: `llm4s-openai-compatible`](#slice-5-follow-ups-llm4s-openai-compatible)
  - [Slice 5: Mistral, Cohere and Voyage leave core; core ships no provider](#slice-5-mistral-cohere-and-voyage-leave-core-core-ships-no-provider)
  - [Slice 5: `llm4s-openai-compatible`](#slice-5-llm4s-openai-compatible)
  - [Slice 5: `llm4s-openai` moves to `openai-java`](#slice-5-llm4s-openai-moves-to-openai-java)
  - [Slice 5: `llm4s-openai`](#slice-5-llm4s-openai)
  - [Slice 5: `llm4s-anthropic`](#slice-5-llm4s-anthropic)
  - [Slice 5: `llm4s-gemini`](#slice-5-llm4s-gemini)
  - [Slice 4 (close-out): the last closed provider list, and `fromValues` stops throwing](#slice-4-close-out-the-last-closed-provider-list-and-fromvalues-stops-throwing)
  - [Slice 5: `llm4s-ollama`](#slice-5-llm4s-ollama)
  - [Slice 4 (PR 3): providers are discovered on the classpath](#slice-4-pr-3-providers-are-discovered-on-the-classpath)
  - [Slice 4 (PR 2): the provider registration SPI](#slice-4-pr-2-the-provider-registration-spi)
  - [Slice 4 (PR 1): `ProviderKind` becomes `ProviderId`, `ProviderConfig` opens up](#slice-4-pr-1-providerkind-becomes-providerid-providerconfig-opens-up)

## Providers {#group-providers}

### Slice 5 follow-ups: `llm4s-openai-compatible` {#slice-5-follow-ups-llm4s-openai-compatible}

Fixes to the shared OpenAI-compatible client after its carve
([#1132](https://github.com/llm4s/llm4s/issues/1132)). Nothing here needs a code change unless
you depend on the old behaviour.

#### `complete` times out after two minutes {#complete-times-out-after-two-minutes}

`OpenAICompatibleClient.complete` - DeepSeek, Z.ai, OpenRouter, Mistral, Cohere and the generic
`openai-compatible` provider - sent its request with no timeout, so an endpoint that never
answered hung the caller. It now fails after two minutes (`OpenAICompatibleClient.RequestTimeout`),
the value the old Mistral and Cohere clients used; streaming keeps five minutes. Neither is
configurable yet ([#712](https://github.com/llm4s/llm4s/issues/712)): a slow local model with a
long prompt should stream.

#### Streaming requests send `stream_options` {#streaming-requests-send-stream_options}

A streaming request from the generic provider and DeepSeek now carries
`"stream_options": {"include_usage": true}`, so servers that follow OpenAI - vLLM, Ollama's
`/v1`, Perplexity's Router - report token usage on streams. Z.ai, OpenRouter, Mistral and Cohere
do not send it. An endpoint that rejects unknown fields fails the stream with a 400 or 422; build
its config with `OpenAICompatibleConfig.fromValues(..., streamUsage = false)`. A dialect you wrote
yourself inherits `streamUsageOption = true`; override it to `false` if the provider rejects the
field.

#### Requesty configs report `requesty` {#requesty-configs-report-requesty}

A config loaded from a `provider = "requesty"` section reported `providerId` = `openai`, because
`OpenAIConfig` inferred its id from the base URL. `OpenAIConfig` now carries the id its descriptor
sets, in a new trailing field `explicitProviderId: Option[ProviderId] = None`
(`OpenAIConfig.fromValues` has a matching defaulted `providerId` parameter), so it reports
`requesty`; `provider = "openrouter"` sets `openrouter` the same way, so an OpenRouter section
with a proxy `baseUrl` still reaches OpenRouter. With `None` - a config built by hand, or
`provider = "openai"` - the id is inferred from the base URL as before.

What you may notice:

- **`llm4s-config-policy`** sees `requesty`: an `allowedProviders` list must name `requesty`
  rather than rely on `openai`, and model patterns match `requesty/<model>`.
- `LLMConnect.getClient(config)` on a Requesty config now dispatches to the `requesty`
  descriptor, which needs `llm4s-openai` - as the `openai` one did.
- `OpenAIConfig.toString` shows `providerId`; a pattern match destructuring all six fields must
  add a seventh.

#### `OPENAI_COMPATIBLE_BASE_URL` and `OPENAI_COMPATIBLE_API_KEY` {#openai_compatible_base_url-and-openai_compatible_api_key}

These are now the conventional variables for a generic endpoint, named by
`OpenAICompatibleConfigKeys`. `Llm4sConfig` does not read them - the generic provider has no vendor
and so no shared credentials key, and nothing reads `LLM_MODEL` - so bind them in a section (`baseUrl = ${?OPENAI_COMPATIBLE_BASE_URL}`). The
chat-tui sample accepts `LLM_MODEL=openai-compatible/<model>` with them, and the config-policy
env check reads `OPENAI_COMPATIBLE_BASE_URL` as that provider's endpoint instead of
`OPENAI_BASE_URL`.

### Slice 5: Mistral, Cohere and Voyage leave core; core ships no provider {#slice-5-mistral-cohere-and-voyage-leave-core-core-ships-no-provider}

The last provider clients leave `llm4s-core` ([#1132](https://github.com/llm4s/llm4s/issues/1132)).
This is in 0.5.0; `0.4.1` and earlier ship Mistral, Cohere and Voyage inside
`llm4s-core`.

| Provider | Now in | Add |
|---|---|---|
| Mistral (`provider = "mistral"`) | `llm4s-openai-compatible`, as a dialect | `"org.llm4s" %% "llm4s-openai-compatible"` |
| Cohere (`provider = "cohere"`) | `llm4s-openai-compatible`, as a dialect | `"org.llm4s" %% "llm4s-openai-compatible"` |
| Voyage AI embeddings (`EMBEDDING_MODEL=voyage/...`) | `llm4s-voyage` (`modules/providers/voyage`) | `"org.llm4s" %% "llm4s-voyage"` |

Package names are unchanged, and so are the names and constructors of `MistralClient`,
`MistralProvider`, `MistralConfig`, `CohereClient`, `CohereProvider`, `CohereConfig` and
`VoyageAIEmbeddingProvider`, so imports compile as before once the dependency is added. No
environment variable or config key changed its name; `llm4s.embeddings.voyage` moved to
`llm4s-voyage`'s `reference.conf`, so it exists exactly when the module is on the classpath.

#### Mistral and Cohere stream now {#mistral-and-cohere-stream-now}

Both are [OpenAI-compatible](#slice-5-llm4s-openai-compatible), so they are small dialects on
the shared `OpenAICompatibleClient` rather than clients of their own. Both gain **streaming**
(`streamComplete` returned "not supported" - [#925](https://github.com/llm4s/llm4s/issues/925)),
streamed tool calls and token usage, **tool calling** and structured output; their descriptors no
longer declare `streaming = false`.

- **Mistral** posts to `<baseUrl>/v1/chat/completions` as before (`baseUrl` is the API root,
  `https://api.mistral.ai`); a `baseUrl` already ending in `/v1` is no longer doubled. Tool-call ids
  are sent in the nine-character form Mistral insists on; a reasoning model's thinking is returned
  as `Completion.thinking`.
- **Cohere** now calls Cohere's
  [OpenAI-compatibility API](https://docs.cohere.com/docs/compatibility-api) instead of the native
  `/v2/chat`. `CohereConfig.DEFAULT_BASE_URL` is now `https://api.cohere.ai/compatibility/v1` (it
  was `https://api.cohere.com`). **A configured `baseUrl` keeps working:** one that does not end in
  `/compatibility/v1` is taken to be a Cohere API root, as it was, and gets `/compatibility/v1`
  appended (after a trailing `/v1` or `/v2` is dropped); `CohereConfig.fromValues` stores and logs
  the mapped URL, so `endpointUrl` and policy checks see where requests really go. A proxy that
  forwarded only `/v2/chat` must now forward `/compatibility/v1/chat/completions`. System messages
  go under the `developer` role and a JSON schema as `{"type": "json_object", "schema": ...}`, as
  Cohere documents.

Behaviour changes for both, now that they share the client DeepSeek, Z.ai and OpenRouter use:

1. **Reply text is not trimmed** (the old clients trimmed it).
2. **A reply with no text is an empty completion**, not a `ValidationError` - with tool calling,
   a reply may carry only tool calls.
3. **A missing `id` or `created` is left `""` / `0`** rather than a random UUID / the current time
   (Mistral), and Cohere's `created` now comes from the reply.
4. **A `ToolMessage` is sent** rather than refused (Mistral) or silently dropped (Cohere).
5. `CompletionOptions.reasoning` is still not sent to either: Mistral's `reasoning_effort` and
   Cohere's accept only some models or values.

The shared client itself changed for every provider on it: **streamed completions now report
token usage** and a cost estimate (they always came back with `usage = None`), and an empty
conversation fails with a `ValidationError` before any request is sent.

#### Core ships no provider {#core-ships-no-provider}

With those three gone, `llm4s-core` holds no provider client, and the list that existed only
because it did is removed:

- **`BuiltinProviders` and `BuiltinProviderModule`** (`org.llm4s.llmconnect.provider`) are
  deleted, with core's `META-INF/services/org.llm4s.llmconnect.spi.Llm4sProviderModule` entry.
- **`ProviderRegistry.builtin` is deleted.** It would now be empty. Where discovery cannot run - a
  fat jar whose services files were overwritten - name the provider modules you ship:

  ```scala
  given ProviderRegistry =
    ProviderRegistry.ofModules(new Llm4sOpenAIModule, new Llm4sOpenAICompatibleModule, new Llm4sVoyageModule)
  ```

`ProviderRegistry.default` (discovery) is unchanged, and so is every call site that relies on it.
Core's `llmconnect/provider` package now holds only provider-neutral helpers: `CostEstimator`,
`EmbeddingProvider`, `HttpErrorMapper`, `MetricsRecording`, `ProviderExchangeRecorder` and
`ProviderResultOps`.

#### Source breaks {#source-breaks-5}

1. **`BuiltinProviders`, `BuiltinProviderModule` and `ProviderRegistry.builtin` are removed** -
   see above.
2. **`ProviderModelListers.Mistral` is now `MistralModelLister`** (`org.llm4s.config`, in
   `llm4s-openai-compatible`); `MistralProvider.modelLister` returns it.
3. **`ConfigKeys.MISTRAL_API_KEY` and `MISTRAL_BASE_URL` are now on `OpenAICompatibleConfigKeys`**,
   and **`ConfigKeys.VOYAGE_API_KEY`, `VOYAGE_EMBEDDING_BASE_URL` and `VOYAGE_EMBEDDING_MODEL` on
   `VoyageConfigKeys`** (`llm4s-voyage`), both in `org.llm4s.config`. The strings are unchanged.
4. **`CohereConfig.DEFAULT_BASE_URL` changed value** - see above.
5. **`OpenAICompatibleDialect` gained four members** - `sendEmptyAssistantTurns`,
   `encodeToolCallId`, `systemRole` and `encodeResponseFormat` - each defaulting to the standard
   format, so an existing dialect compiles and behaves as before.

### Slice 5: `llm4s-openai-compatible` {#slice-5-llm4s-openai-compatible}

The fifth provider module of slice 5 ([#1132](https://github.com/llm4s/llm4s/issues/1132)),
carrying DeepSeek (`provider = "deepseek"`), Z.ai (`"zai"`), OpenRouter (`"openrouter"`) and a
new generic provider, `"openai-compatible"`, for any other endpoint that speaks the OpenAI
`/chat/completions` API. It is in the build but not yet in a release; `0.4.1` and earlier still
ship DeepSeek, Z.ai and OpenRouter inside `llm4s-core`, and have no generic provider.

Unlike the earlier carves this is a **consolidation, not a pure move**. DeepSeek, Z.ai and
OpenRouter each had their own ~400-line copy of the same SDK-free client; they are now thin
subclasses of one `OpenAICompatibleClient`, each with a small `OpenAICompatibleDialect` for what
genuinely differs (headers, content encoding, reasoning parameters, thinking extraction,
tool-call parsing). The module depends on nothing but `llm4s-core`.

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % version
```

#### What moved {#what-moved}

| Code | Now in |
|---|---|
| `DeepSeekClient`, `DeepSeekProvider`, `ZaiClient`, `ZaiProvider`, `OpenRouterClient`, `OpenRouterProvider` (`org.llm4s.llmconnect.provider`) | `llm4s-openai-compatible` |
| `DeepSeekConfig`, `ZaiConfig`, `OpenAIConfig` (`org.llm4s.llmconnect.config`) | `llm4s-openai-compatible` |
| `ProviderModelListers.DeepSeek` / `.OpenRouter` → `DeepSeekModelLister` / `OpenRouterModelLister` (`org.llm4s.config`) | `llm4s-openai-compatible` |
| `DefaultConfig.DEFAULT_DEEPSEEK_BASE_URL` → `DeepSeekConfig.DEFAULT_BASE_URL` | `llm4s-openai-compatible` |
| `DefaultConfig.DEFAULT_OPENROUTER_BASE_URL` → `OpenRouterProvider.DEFAULT_BASE_URL` | `llm4s-openai-compatible` |
| `ConfigKeys.DEEPSEEK_API_KEY`, `DEEPSEEK_BASE_URL`, `OPENROUTER_BASE_URL` → `OpenAICompatibleConfigKeys` (`org.llm4s.config`) | `llm4s-openai-compatible` |
| the commented `deepseek-main`, `zai-main` and `openrouter-main` examples in `reference.conf` | `llm4s-openai-compatible`'s `reference.conf` |

New: `OpenAICompatibleClient`, `OpenAICompatibleDialect`, `OpenAICompatibleConfig`,
`OpenAICompatibleProvider`, `OpenAICompatibleModelLister`, `Llm4sOpenAICompatibleModule`.

Package names are unchanged, and so are the public shapes of the three clients - their
constructors and companion `apply` overloads - their descriptors and their configs, so
`new DeepSeekClient(config)` or `OpenRouterClient(config, metrics)` compile as before once the
dependency is added.

**`llm4s-openai` users:** `OpenAIConfig` moved here, and `llm4s-openai` now depends on
`llm4s-openai-compatible` to get it. That module brings no SDK, and nothing changes in your build.

#### The generic `openai-compatible` provider {#the-generic-openai-compatible-provider}

```hocon
llm4s.providers {
  local-vllm {
    provider = "openai-compatible"
    baseUrl = "http://localhost:8000/v1"   # required
    model = "Qwen/Qwen2.5-7B-Instruct"     # required
    # apiKey = ...                        # optional; no Authorization header without one
    # contextWindow = 32768               # optional; default 8192
    # reserveCompletion = 4096            # optional; default 2048
    # headers { X-Team = "search" }       # optional
  }
}
```

To support it, a named provider section may now carry `contextWindow`, `reserveCompletion` and a
`headers` object, which `NamedProviderConfig` exposes. Providers other than `openai-compatible`
ignore them. See [OpenAI-compatible endpoints](../guide/providers#openai-compatible-endpoints).

#### Registration is the dependency {#registration-is-the-dependency}

`llm4s-openai-compatible` declares `Llm4sOpenAICompatibleModule` in its `META-INF/services`, so
`ProviderRegistry.default` finds it. Without the dependency, `provider = "deepseek"`, `"zai"` and
`"openrouter"` fail with the registry's error, which names the providers that are registered.
`ProviderRegistry.builtin` no longer includes them; where discovery cannot run:

```scala
given ProviderRegistry = ProviderRegistry.ofModules(new Llm4sOpenAICompatibleModule) // `builtin` was removed later in slice 5
```

#### Behaviour changes {#behaviour-changes-1}

The three copies had drifted apart; the shared client does each thing one way:

1. **DeepSeek returns thinking.** `deepseek-reasoner`'s `reasoning_content` is now
   `Completion.thinking` and is streamed as thinking deltas; the old client dropped it. Its
   `completion_tokens_details.reasoning_tokens` is `TokenUsage.thinkingTokens`.
2. **The stream body is closed on every failure.** Z.ai and OpenRouter left it open on an error
   status.
3. **Every call records exactly one provider exchange**, including a request that cannot be sent
   (DeepSeek and Z.ai recorded none for a non-streaming one; OpenRouter recorded failures twice).
4. **OpenRouter sends assistant content as a string.** The old client passed an `Option` through
   ujson's implicit conversion, so `"hi"` went out as `["hi"]` and no content as `[]`; it is now
   `"hi"`, `""` or `null`.
5. **Z.ai reads usage given as an array**, which its client meant to support but never matched.
6. **Streamed tool calls keep all their arguments.** A tool call streamed across several deltas
   lost every fragment after the first in all three clients: continuations carry only an `index`,
   the missing id was defaulted to `""`, and `StreamingAccumulator` skips a chunk with no id. The
   shared client now maps each index to its call's id for the life of the stream, and a streamed
   `Completion` reports its tool calls in `toolCalls`, as a non-streaming one does.
7. **A reply's `message.text` (`contentOpt` until #2809) is `None` when the reply has no text** for all three (it was
   `Some("")` for DeepSeek and Z.ai); `Completion.content` is `""` either way.
8. **Replies are read leniently where the copies threw**: a missing `id`, `created` or `model`
   defaults, a streamed event with no `choices` is skipped, and a malformed non-streaming reply is
   a `Left` for all three (Z.ai could throw). OpenRouter keeps its strict tool-call parsing;
   DeepSeek and Z.ai keep their lenient one.

#### Source breaks {#source-breaks-6}

1. **`ProviderModelListers.DeepSeek` and `.OpenRouter` are now `DeepSeekModelLister` and
   `OpenRouterModelLister`**, in the same package. The descriptors' `modelLister` returns them.
2. **`DefaultConfig.DEFAULT_DEEPSEEK_BASE_URL` and `DEFAULT_OPENROUTER_BASE_URL` are now
   `DeepSeekConfig.DEFAULT_BASE_URL` and `OpenRouterProvider.DEFAULT_BASE_URL`.** The values are
   unchanged.
3. **`ConfigKeys.DEEPSEEK_API_KEY`, `DEEPSEEK_BASE_URL` and `OPENROUTER_BASE_URL` are now on
   `OpenAICompatibleConfigKeys`**, in the same package. The strings are unchanged.
4. **`ProviderRegistry.builtin` no longer includes `deepseek`, `zai` or `openrouter`** - see above.
5. **`NamedProviderConfig` and `RawNamedProviderSection` gained three trailing fields** with
   defaults (`contextWindow`, `reserveCompletion`, `headers`), so construction by name or by
   position is unaffected; a pattern match that destructures all seven fields must add three.
   `NamedProviderConfig.toString` now redacts the API key and header values.
6. **`ProviderModelListers.openAICompatible` gained two defaulted parameters**, `extraHeaders`
   and `apiKeyRequired`; existing calls compile unchanged. It no longer special-cases OpenRouter,
   whose lister passes its headers explicitly.

7. **`OpenRouterToolCallDeserializer` is removed** from `org.llm4s.llmconnect.serialization`. No
   client used it after the consolidation. The "double-nested" array it parsed was an artefact
   of the old `OpenRouterClient`, not OpenRouter's format; use `StandardToolCallDeserializer`
   (which stays), as `OpenRouterClient` now does.
8. **`StreamingResponseHandler` is removed**, with `BaseStreamingResponseHandler`,
   `OpenAIStreamingHandler`, `AnthropicStreamingHandler` and `StreamingResponseHandler.forProvider`
   (`org.llm4s.llmconnect.streaming`). No client streamed through them - each parses its own
   stream and accumulates with `StreamingAccumulator`, which stays - and `forProvider` was called
   only from tests. To assemble streamed chunks yourself, feed them to a `StreamingAccumulator`.

#### What did *not* change {#what-did-not-change}

Every configuration key and environment variable for DeepSeek, Z.ai and OpenRouter: their
`provider` ids, `apiKey`, `baseUrl` and `organization`, and their default base URLs.

### Slice 5: `llm4s-openai` moves to `openai-java` {#slice-5-llm4s-openai-moves-to-openai-java}

`llm4s-openai`'s `OpenAIClient` - behind `provider = "openai"`, `"azure"` and `"requesty"` - now
runs on OpenAI's official Java SDK, `com.openai:openai-java`, instead of Microsoft's
`com.azure:azure-ai-openai`. Microsoft has
[deprecated that SDK](https://learn.microsoft.com/en-us/java/api/overview/azure/ai-openai-readme?view=azure-java-preview)
(its last release, 1.0.0-beta.16, was on 2025-03-26) and points to `openai-java`, which also
covers Azure OpenAI ([#1132](https://github.com/llm4s/llm4s/issues/1132)).

**Most users change nothing.** `OpenAIClient`'s constructors and `apply` overloads,
`OpenAIProvider`, `AzureProvider`, `RequestyProvider`, `OpenAIConfig` and `AzureConfig`, every
configuration key and every environment variable are unchanged. Your dependency tree changes:
`llm4s-openai` now brings OkHttp, Jackson (2.x) and the Kotlin standard library rather than the
Azure core libraries. `openai-java` checks its Jackson version when a client is built and fails
on a Jackson it cannot use (a different major version, anything before 2.13.4, or 2.18.1); if
your application pins Jackson, keep it on a compatible 2.x.

#### How Azure is configured {#how-azure-is-configured}

As before: `endpoint` is the resource endpoint (`https://<resource>.openai.azure.com`), `model`
is the deployment name, `apiKey` is sent as the `api-key` header, and `apiVersion` as the
`api-version` query parameter, so a request goes to
`<endpoint>/openai/deployments/<deployment>/chat/completions?api-version=<version>`. The client
tells the SDK this is Azure rather than letting it guess from the host name, so an endpoint on
your own domain (API Management, a private endpoint) keeps working. Two things are new:

- **`apiVersion` takes either form.** The wire form (`2024-10-21`, `2025-01-01-preview`), which
  the docs have always shown, now works; before, only the Azure SDK's constant names
  (`V2024_10_21`, `V2025_01_01_PREVIEW` - the form of `AzureConfig.DEFAULT_API_VERSION`) did.
  Both still work.
- **An endpoint ending in `/openai/v1`** uses Azure's unified v1 API: the deployment goes in the
  request body and `api-version` is sent only if you set one other than the default.

#### Source break: `AzureToolHelper` is now `OpenAIToolHelper` {#source-break-azuretoolhelper-is-now-openaitoolhelper}

`AzureToolHelper` took and returned Azure SDK types, so it could not survive the SDK. It is
replaced, in the same package (`org.llm4s.toolapi`) and module, by `OpenAIToolHelper` over
`openai-java`'s types (`com.openai.models.chat.completions`):

| Before (`AzureToolHelper`) | Now (`OpenAIToolHelper`) |
|---|---|
| `addToolsToOptions(registry, options: ChatCompletionsOptions): ChatCompletionsOptions` | `addToolsToParams(registry, builder: ChatCompletionCreateParams.Builder): ChatCompletionCreateParams.Builder` |
| `convertToolRegistryToAzureTools(registry): java.util.List[ChatCompletionsToolDefinition]` | `convertToolRegistryToOpenAITools(registry): java.util.List[ChatCompletionTool]` |

```scala
import org.llm4s.toolapi.{ OpenAIToolHelper, ToolRegistry }
import com.openai.models.chat.completions.ChatCompletionCreateParams

val params = OpenAIToolHelper
  .addToolsToParams(new ToolRegistry(tools), ChatCompletionCreateParams.builder().model("gpt-4o"))
```

If you called the Azure SDK yourself alongside llm4s, add `com.azure:azure-ai-openai` to your
own build: `llm4s-openai` no longer brings it.

After 0.5.1 `OpenAIToolHelper` is internal too: see [`OpenAIToolHelper` is internal](0-5-1-to-0-6-0#openaitoolhelper-is-internal-2360).

#### Behaviour changes {#behaviour-changes-2}

1. **Streamed tool calls keep their arguments.** A streamed tool call arrives split across
   deltas, and only the first carries the call's `id`; the Azure SDK path keyed calls by `id`, so
   every later fragment - usually all of the arguments - was lost. Continuations are now matched
   by `index`, fragments are concatenated verbatim, and a streamed `Completion` reports its tool
   calls in `toolCalls` as a non-streaming one does.
2. **`OpenAIConfig.organization` is sent** as the `OpenAI-Organization` header. The Azure SDK
   ignored it.
3. **HTTP errors map by status code**: 401 and 403 to `AuthenticationError`, 429 to
   `RateLimitError`, 400 to `ValidationError`, anything else to `ServiceError`, each naming the
   provider. Before, they were classified by searching the exception message, and most became
   `UnknownError`.
4. **Streamed token usage** is read from whichever chunk carries it, including a usage-only final
   chunk, not only from the chunk with the finish reason.
5. **`close()` releases the SDK's HTTP client** (connections and threads); before it released
   nothing.
6. **Azure and Requesty are labelled as themselves.** Their errors (`AuthenticationError.provider`
   and the error context), metrics and provider-exchange log now say `azure` and `requesty`;
   every one said `openai` before. Requesty takes its label from its descriptor. A Requesty
   config loaded from a `provider = "requesty"` section also reports `providerId` = `requesty`
   since a later fix (see [above](#requesty-configs-report-requesty)); only an `OpenAIConfig`
   you build by hand with Requesty's base URL still infers `openai` from it - pass
   `providerId = Some(ProviderId("requesty"))` to `OpenAIConfig.fromValues` for that.
7. **Several streamed tool calls come back in the order the stream named them**, in
   `Completion.toolCalls` and on the message. `llm4s-core`'s `StreamingAccumulator` kept them in
   an unordered map, so they could come back in hash order; this applies to every client that
   streams through it.

### Slice 5: `llm4s-openai` {#slice-5-llm4s-openai}

The fourth provider module of slice 5 ([#1132](https://github.com/llm4s/llm4s/issues/1132)),
carrying the three providers that share `OpenAIClient` - OpenAI (`provider = "openai"`), Azure
OpenAI (`"azure"`) and Requesty (`"requesty"`) - and the OpenAI embedding provider
(`EMBEDDING_MODEL=openai/<model>`). It is in the build but not yet in a release; `0.4.1` and
earlier still ship them inside `llm4s-core`.

With it goes the Azure OpenAI SDK (`com.azure:azure-ai-openai`), which `OpenAIClient` is built
on: `llm4s-core` no longer depends on it, and with the Anthropic SDK already gone, core now
depends on no vendor SDK at all.

OpenRouter, DeepSeek and Z.ai are **not** in this module. They speak the OpenAI wire format but
each has its own client with no SDK, so bundling them here would make their users download the
Azure SDK for nothing. They went on to `llm4s-openai-compatible` - see
[above](#slice-5-llm4s-openai-compatible).

#### What moved {#what-moved-1}

| Code | Now in |
|---|---|
| `OpenAIClient`, `OpenAIProvider`, `AzureProvider`, `RequestyProvider`, `OpenAIEmbeddingProvider` (`org.llm4s.llmconnect.provider`) | `llm4s-openai` |
| `AzureConfig` (`org.llm4s.llmconnect.config`) | `llm4s-openai` |
| `AzureToolHelper` (`org.llm4s.toolapi`) | `llm4s-openai` |
| `ProviderModelListers.OpenAI` / `.Requesty` → `OpenAIModelLister` / `RequestyModelLister` (`org.llm4s.config`) | `llm4s-openai` |
| `DefaultConfig.DEFAULT_OPENAI_BASE_URL` → `OpenAIProvider.DEFAULT_BASE_URL` | `llm4s-openai` |
| `DefaultConfig.DEFAULT_REQUESTY_BASE_URL` → `RequestyProvider.DEFAULT_BASE_URL` | `llm4s-openai` |
| `DefaultConfig.DEFAULT_AZURE_V2025_01_01_PREVIEW` → `AzureConfig.DEFAULT_API_VERSION` | `llm4s-openai` |
| `ConfigKeys.OPENAI_*`, `REQUESTY_BASE_URL`, `AZURE_*`, `OPENAI_EMBEDDING_*` → `OpenAIConfigKeys` (`org.llm4s.config`) | `llm4s-openai` |
| the commented `openai-main`, `requesty-main` and `azure-main` examples, and the `llm4s.embeddings.openai` block, in `reference.conf` | `llm4s-openai`'s `reference.conf` |

Package names are unchanged, so `import org.llm4s.llmconnect.provider.OpenAIClient` keeps
working once the dependency is added:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-openai" % version
```

#### What stayed in core {#what-stayed-in-core}

- **`OpenAIConfig`**, because OpenRouter builds one too: `OpenRouterProvider` and
  `OpenRouterClient` take an `OpenAIConfig`, and its `providerId` answers `openrouter` for an
  OpenRouter base URL. It moved when OpenRouter did, to `llm4s-openai-compatible`, which
  `llm4s-openai` now depends on.
- **`OpenAIStreamingHandler`** (since removed with `StreamingResponseHandler`; see
  [`llm4s-openai-compatible`](#slice-5-llm4s-openai-compatible)), the SSE parser behind
  `StreamingResponseHandler.forProvider("openai" | "azure" | "openrouter")`, which OpenRouter's
  path shares. `OpenAIClient` streams through the Azure SDK.
- **`ConfigKeys.OPENROUTER_BASE_URL`**, still naming `OPENAI_BASE_URL` (since moved to
  `OpenAICompatibleConfigKeys`).
- Strings that do not reach a client: `ToolRegistry.getOpenAITools` and
  `getToolDefinitionsSafe("openai")`, the `openai/...` model-registry data, the `sk-` secret
  pattern, config-policy allow-lists.

#### Registration is the dependency {#registration-is-the-dependency-1}

`llm4s-openai` declares `Llm4sOpenAIModule` in its `META-INF/services`, so
`ProviderRegistry.default` finds it and `provider = "openai"`, `"azure"` and `"requesty"`, and
`EMBEDDING_MODEL=openai/<model>`, resolve as before. Without the dependency they fail with the
registry's error, which says the provider is not registered and names the providers that are.

`ProviderRegistry.builtin` no longer includes them. If you used `builtin` to avoid classpath
discovery (a shaded fat jar, typically), add the module explicitly:

```scala
given ProviderRegistry = ProviderRegistry.ofModules(new Llm4sOpenAIModule) // `builtin` was removed later in slice 5
```

**`llm4s-rag` users:** `RAGConfig.default` embeds with `openai/text-embedding-3-small`. A
pipeline built from the default therefore needs `llm4s-openai` too; otherwise name the provider
you ship with `.withEmbeddings("voyage", ...)` (or `"ollama"` with `llm4s-ollama`).
`llm4s-rag` does not depend on `llm4s-openai` itself, so it does not bring the Azure SDK.

#### Source breaks {#source-breaks-7}

1. **`ToolRegistry.addToAzureOptions(options)` is removed.** Its signature exposed the Azure SDK
   type `ChatCompletionsOptions` from core's `ToolRegistry`, so core could not drop the SDK while
   it existed. Call `AzureToolHelper.addToolsToOptions(registry, options)` instead - same
   package (`org.llm4s.toolapi`), now in `llm4s-openai`, with the same result.
2. **`ProviderModelListers.OpenAI` and `.Requesty` are now `OpenAIModelLister` and
   `RequestyModelLister`**, in the same package (`org.llm4s.config`). The descriptors'
   `modelLister` returns them, so code that reached a lister through the descriptor is
   unaffected.
3. **Three defaults moved off `DefaultConfig`**: `DEFAULT_OPENAI_BASE_URL` is now
   `OpenAIProvider.DEFAULT_BASE_URL`, `DEFAULT_REQUESTY_BASE_URL` is now
   `RequestyProvider.DEFAULT_BASE_URL`, and `DEFAULT_AZURE_V2025_01_01_PREVIEW` is now
   `AzureConfig.DEFAULT_API_VERSION`. The values are unchanged. The base URLs live on the
   descriptors rather than on `OpenAIConfig` because `OpenAIConfig` stays in core.
4. **`ConfigKeys.OPENAI_API_KEY`, `OPENAI_BASE_URL`, `OPENAI_ORG`, `REQUESTY_BASE_URL`,
   `AZURE_API_BASE`, `AZURE_API_KEY`, `AZURE_API_VERSION`, `OPENAI_EMBEDDING_BASE_URL` and
   `OPENAI_EMBEDDING_MODEL` are now on `OpenAIConfigKeys`**, in the same package, as
   `ConfigKeys.ANTHROPIC_*` became `AnthropicConfigKeys`. The strings are unchanged.
5. **`ProviderRegistry.builtin` no longer includes `openai`, `azure` or `requesty`, nor the
   `openai` embedding provider** - see above.

#### What did *not* change {#what-did-not-change-1}

Every configuration key and environment variable: `llm4s.providers.<name>` with
`provider = "openai"`, `"azure"` or `"requesty"` and their `apiKey`, `baseUrl`, `organization`,
`endpoint` and `apiVersion`; `llm4s.embeddings.openai.*`, `OPENAI_EMBEDDING_BASE_URL` and
`OPENAI_EMBEDDING_MODEL`; and `llm4s.openai.apiKey` as the key OpenAI embeddings share with chat.
(A later change dropped that `llm4s.openai.apiKey` fallback: the key is
`llm4s.embeddings.openai.apiKey` alone - see
[From `LLM_MODEL` to named provider sections](0-4-1-to-0-5-0-configuration#from-llm_model-to-named-provider-sections).)

### Slice 5: `llm4s-anthropic` {#slice-5-llm4s-anthropic}

The third provider module of slice 5 ([#1132](https://github.com/llm4s/llm4s/issues/1132)),
carrying the Anthropic Claude chat provider (`provider = "anthropic"`). It is in the build but
not yet in a release; `0.4.1` and earlier still ship it inside `llm4s-core`.

With it goes the Anthropic Java SDK (`com.anthropic:anthropic-java`): `llm4s-core` no longer
depends on it, so an application that does not use Anthropic no longer carries it. It was also
declared, unused, by `llm4s-workspace-client`, and has been removed from there too.

#### What moved {#what-moved-2}

| Code | Now in |
|---|---|
| `AnthropicClient`, `AnthropicProvider` (`org.llm4s.llmconnect.provider`) | `llm4s-anthropic` |
| `AnthropicConfig` (`org.llm4s.llmconnect.config`) | `llm4s-anthropic` |
| `ProviderModelListers.Anthropic` → `AnthropicModelLister` (`org.llm4s.config`) | `llm4s-anthropic` |
| `DefaultConfig.DEFAULT_ANTHROPIC_BASE_URL` → `AnthropicConfig.DEFAULT_BASE_URL` | `llm4s-anthropic` |
| `ConfigKeys.ANTHROPIC_API_KEY`, `ConfigKeys.ANTHROPIC_BASE_URL` → `AnthropicConfigKeys` (`org.llm4s.config`) | `llm4s-anthropic` |
| the commented `anthropic-main` example in `reference.conf` | `llm4s-anthropic`'s `reference.conf` |

Package names are unchanged, so `import org.llm4s.llmconnect.config.AnthropicConfig` keeps
working once the dependency is added:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-anthropic" % version
```

#### Registration is the dependency {#registration-is-the-dependency-2}

`llm4s-anthropic` declares `Llm4sAnthropicModule` in its `META-INF/services`, so
`ProviderRegistry.default` finds it and `provider = "anthropic"` resolves as before. Without the
dependency it fails with the registry's error, which says the provider is not registered and
names the providers that are.

`ProviderRegistry.builtin` no longer includes Anthropic. If you used `builtin` to avoid
classpath discovery (a shaded fat jar, typically), add the module explicitly:

```scala
given ProviderRegistry = ProviderRegistry.ofModules(new Llm4sAnthropicModule) // `builtin` was removed later in slice 5
```

#### Source breaks {#source-breaks-8}

Three names could not keep their fully-qualified path, because they were members of objects
that stay in core:

1. **`ProviderModelListers.Anthropic` is now `AnthropicModelLister`**, in the same package
   (`org.llm4s.config`). `AnthropicProvider.modelLister` returns it, so code that reached the
   lister through the descriptor is unaffected.
2. **`DefaultConfig.DEFAULT_ANTHROPIC_BASE_URL` is now `AnthropicConfig.DEFAULT_BASE_URL`**, the
   same place `GeminiConfig`, `DeepSeekConfig` and `MistralConfig` keep theirs. The value is
   unchanged.
3. **`ConfigKeys.ANTHROPIC_API_KEY` and `ConfigKeys.ANTHROPIC_BASE_URL` are now
   `AnthropicConfigKeys.ANTHROPIC_API_KEY` and `AnthropicConfigKeys.ANTHROPIC_BASE_URL`**, in the
   same package, as `ConfigKeys.OLLAMA_*` became `OllamaConfigKeys`. The strings are unchanged.

#### What did *not* change {#what-did-not-change-2}

Every configuration key and environment variable: `llm4s.providers.<name>` with
`provider = "anthropic"`, `apiKey` and the optional `baseUrl`.

What names Anthropic without depending on its client stays in core and answers the same with or
without `llm4s-anthropic`: `ToolRegistry.getToolDefinitionsSafe("anthropic")`, the
`anthropic/...` entries in the embedded model registry data, the `sk-ant-` secret pattern,
config-policy allow-lists, and `AnthropicStreamingHandler` - the SDK-free SSE parser behind
`StreamingResponseHandler.forProvider("anthropic")`, which `AnthropicClient` does not use.

### Slice 5: `llm4s-gemini` {#slice-5-llm4s-gemini}

The second provider module of slice 5 ([#1132](https://github.com/llm4s/llm4s/issues/1132)),
carrying both of Google's chat providers: the Gemini API (`provider = "gemini"`, alias
`"google"`) and Vertex AI (`provider = "vertexai"`, alias `"vertex"`). It is in the build but
not yet in a release; `0.4.1` and earlier still ship both inside `llm4s-core`.

#### Why Vertex AI is in the same module {#why-vertex-ai-is-in-the-same-module}

`VertexAIClient` only calls Google's `publishers/google` models - Gemini - using the same JSON
request and response format as `GeminiClient`. The two differ in endpoint (Vertex is scoped to
a GCP project and region on `aiplatform.googleapis.com`) and in authentication (Vertex uses
OAuth2, implemented by `VertexAIAuthProvider` without a Google SDK), not in dependencies. So
bundling them costs a Gemini-API user nothing, while splitting Vertex AI out later would be a
breaking move for its users; bundling now is the direction that stays safe.

#### What moved {#what-moved-3}

| Code | Now in |
|---|---|
| `GeminiClient`, `GeminiProvider` (`org.llm4s.llmconnect.provider`) | `llm4s-gemini` |
| `VertexAIClient`, `VertexAIProvider`, `VertexAIAuthProvider` (`org.llm4s.llmconnect.provider`) | `llm4s-gemini` |
| `GeminiConfig`, `VertexAIConfig` (`org.llm4s.llmconnect.config`) | `llm4s-gemini` |
| `ProviderModelListers.Gemini` → `GeminiModelLister` (`org.llm4s.config`) | `llm4s-gemini` |
| `DefaultConfig.DEFAULT_GEMINI_BASE_URL` → `GeminiConfig.DEFAULT_BASE_URL` | `llm4s-gemini` |
| `DefaultConfig.DEFAULT_VERTEXAI_LOCATION` → `VertexAIConfig.DEFAULT_LOCATION` (already existed) | `llm4s-gemini` |
| the commented `gemini-main` example in `reference.conf` | `llm4s-gemini`'s `reference.conf`, with a `vertexai-main` example beside it |

Package names are unchanged, so `import org.llm4s.llmconnect.config.GeminiConfig` keeps
working once the dependency is added:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-gemini" % version
```

#### Registration is the dependency {#registration-is-the-dependency-3}

`llm4s-gemini` declares `Llm4sGeminiModule` in its `META-INF/services`, so
`ProviderRegistry.default` finds it and `provider = "gemini"`, `"google"`, `"vertexai"` and
`"vertex"` resolve as before. Without the dependency they fail with the registry's error, which
says the provider is not registered and names the providers that are.

`ProviderRegistry.builtin` no longer includes Gemini or Vertex AI. If you used `builtin` to
avoid classpath discovery (a shaded fat jar, typically), add the module explicitly:

```scala
given ProviderRegistry = ProviderRegistry.ofModules(new Llm4sGeminiModule) // `builtin` was removed later in slice 5
```

#### Source breaks {#source-breaks-9}

Three names could not keep their fully-qualified path, because they were members of objects
that stay in core:

1. **`ProviderModelListers.Gemini` is now `GeminiModelLister`**, in the same package
   (`org.llm4s.config`). `GeminiProvider.modelLister` returns it, so code that reached the
   lister through the descriptor is unaffected.
2. **`DefaultConfig.DEFAULT_GEMINI_BASE_URL` is now `GeminiConfig.DEFAULT_BASE_URL`**, the
   same place `DeepSeekConfig`, `CohereConfig` and `MistralConfig` keep theirs. The value is
   unchanged.
3. **`DefaultConfig.DEFAULT_VERTEXAI_LOCATION` is removed**; use
   `VertexAIConfig.DEFAULT_LOCATION`, which already held the same `"us-central1"`.

#### What did *not* change {#what-did-not-change-3}

Every configuration key and environment variable: `llm4s.providers.<name>` with
`provider = "gemini"` or `"vertexai"`, the Vertex AI reading of `endpoint` (GCP project id),
`organization` (region) and `apiKey` (credential file path), and `GOOGLE_APPLICATION_CREDENTIALS`
for Vertex AI authentication. (`endpoint` and `organization` have since become Vertex AI's
`project` and `location`; see
[the note above](0-4-1-to-0-5-0-configuration#vertex-ai-endpoint-becomes-project-organization-becomes-location).)

Strings that name Gemini without depending on its client stay in core and answer the same with
or without `llm4s-gemini`: `ToolRegistry.getToolDefinitionsSafe("gemini")`, the `gemini/...`
entries in the embedded model registry data, and config-policy allow-lists.

### Slice 4 (close-out): the last closed provider list, and `fromValues` stops throwing {#slice-4-close-out-the-last-closed-provider-list-and-fromvalues-stops-throwing}

The last items deferred from slice 4 ([#1131](https://github.com/llm4s/llm4s/issues/1131)).
Both are source breaks, taken now because the API is not yet frozen; neither has a
deprecated shim, following the precedent of `ProviderKind` in PR 1. It is in the build but not
yet in a release, so nothing here affects `0.4.1` or earlier.

#### `org.llm4s.rag.EmbeddingProvider` is gone {#orgllm4sragembeddingprovider-is-gone}

`llm4s-rag` kept its own closed list of embedding providers - `EmbeddingProvider.OpenAI`,
`Voyage` and `Ollama` - duplicating what the `ProviderRegistry` has known since PR 4. It was
wrong in both directions: an embedding provider from its own module could not be named through
it, and it named `ollama` whether or not `llm4s-ollama` was on the classpath. It also shared its
simple name with `org.llm4s.llmconnect.provider.EmbeddingProvider`, the embedding client trait.

`RAGConfig` now names the provider by id, the same id as in `EMBEDDING_MODEL=<id>/<model>`, and
`RAG.build` resolves it through the registry:

```scala
// Before
import org.llm4s.rag.{ EmbeddingProvider, RAG }

RAG.builder()
  .withEmbeddings(EmbeddingProvider.OpenAI, "text-embedding-3-large")

EmbeddingProvider.fromString(name).toRight(...)   // to turn a configured name into one

// After
import org.llm4s.rag.RAG

RAG.builder()
  .withEmbeddings("openai", "text-embedding-3-large")

RAG.builder().withEmbeddings(name)                 // any registered id or alias; no conversion
```

`build` on a `RAGConfig` is an extension from `RAG.RAGConfigOps`, so the call site needs
`import org.llm4s.rag.RAG.RAGConfigOps` and a `ModelRegistryService` given (for example from
`Llm4sConfig.modelRegistryService()`); it takes only a `using` clause, so it is `.build`, not `.build()`.

`RAGConfig.embeddingProvider` is a `ProviderId`, so `config.embeddingProvider.name` becomes
`config.embeddingProvider.asString`. `RAG.build` and `RAGConfig#build` take an implicit
`ProviderRegistry`, resolved to `ProviderRegistry.default` when none is in scope, so existing
call sites compile unchanged and an application with its own registry reaches the providers in
it. `EmbeddingProvider.values` has no replacement in `llm4s-rag`: the providers are
`summon[ProviderRegistry].embeddingIds`.

#### Behaviour changes {#behaviour-changes-3}

- An id that is not registered fails `RAG.build` with the registry's own "Embedding provider
  '...' is not registered" error, naming the ids that are - where `fromString` returned `None`
  and every caller wrote its own message. The resolver is asked for the provider's canonical id,
  so an alias such as `voyageai` arrives as `voyage`.
- **The model default moved from `llm4s-rag` into the provider.** `RAG` used to pick a model
  per provider from its own table, and ignore the model in the `EmbeddingProviderConfig` the
  resolver returned. `RAGConfig()` still defaults to `openai` / `text-embedding-3-small`, but
  `withEmbeddings(provider)` without a model now clears any model set earlier and uses, in
  order: the resolved config's model, then the provider's `configSpec.defaultModel`. With
  `Llm4sConfig.embeddings()` as the resolver, that is the model you configured. A provider with
  neither fails the build naming the provider, rather than guessing.
- Dimensions come from the provider's `dimensionsOf(model)` when not set explicitly, rather than
  from a second table in `llm4s-rag`. A model its provider does not declare keeps the old
  fallback of 1536.

#### `fromValues` returns `Result` {#fromvalues-returns-result}

Every `ProviderConfig` subtype's `fromValues` factory - `OpenAIConfig`, `AzureConfig`,
`AnthropicConfig`, `ZaiConfig`, `GeminiConfig`, `DeepSeekConfig`, `CohereConfig`,
`MistralConfig`, `VertexAIConfig` and `OllamaConfig` - validated its arguments with
`require(...)`, so a blank API key threw `IllegalArgumentException` out of a library whose rule
is that errors are values. They now return `Result[XConfig]`, and a blank credential or endpoint
is a `ConfigurationError` carrying the same message as before (`"OpenAI apiKey must be
non-empty"`) with the field in `missingKeys`.

```scala
// Before
val config: OpenAIConfig = OpenAIConfig.fromValues("gpt-4o", apiKey, baseUrl)
val client = LLMConnect.getClient(config)

// After
val client: Result[LLMClient] =
  OpenAIConfig.fromValues("gpt-4o", apiKey, baseUrl).flatMap(LLMConnect.getClient(_))
```

A `ProviderDescriptor.buildConfig` that returned `fromValues` from a `for`'s `yield`, or
through `.map`, binds it as a generator or uses `.flatMap` instead:

```scala
// Before
for
  apiKey  <- ProviderDescriptor.requireApiKey(providerName, section)
  baseUrl <- ProviderDescriptor.resolveBaseUrl(providerName, section, configSpec)
yield AcmeConfig.fromValues(section.model.asString, apiKey, baseUrl)

// After
for
  apiKey  <- ProviderDescriptor.requireApiKey(providerName, section)
  baseUrl <- ProviderDescriptor.resolveBaseUrl(providerName, section, configSpec)
  config  <- AcmeConfig.fromValues(section.model.asString, apiKey, baseUrl)
yield config
```

Code that caught the exception - `Try(OpenAIConfig.fromValues(...)).toEither`, or a test's
`an[IllegalArgumentException] should be thrownBy` - matches on the `Left` instead. Nothing
reachable from configuration changes: `Llm4sConfig` and the provider descriptors already
rejected a missing key before calling `fromValues`, and now propagate its `Left` rather than
letting a blank one throw.

### Slice 5: `llm4s-ollama` {#slice-5-llm4s-ollama}

The first provider module of slice 5 ([#1132](https://github.com/llm4s/llm4s/issues/1132)).
Ollama goes first because it has the smallest client, no vendor SDK, and a live `@Ollama`
integration tier - so the carve is checked against a real server rather than mocks. It is in
the build but not yet in a release; `0.4.1` and earlier still ship Ollama inside `llm4s-core`.

#### What moved {#what-moved-4}

| Code | Now in |
|---|---|
| `OllamaClient`, `OllamaProvider`, `OllamaEmbeddingProvider` (`org.llm4s.llmconnect.provider`) | `llm4s-ollama` |
| `OllamaConfig` (`org.llm4s.llmconnect.config`) | `llm4s-ollama` |
| `ProviderModelListers.Ollama` → `OllamaModelLister` (`org.llm4s.config`) | `llm4s-ollama` |
| `ConfigKeys.OLLAMA_*` → `OllamaConfigKeys.OLLAMA_*` (`org.llm4s.config`) | `llm4s-ollama` |
| the `llm4s.embeddings.ollama` `reference.conf` block | `llm4s-ollama`'s `reference.conf` |

Package names are unchanged, so `import org.llm4s.llmconnect.config.OllamaConfig` keeps
working once the dependency is added:

```scala
libraryDependencies += "org.llm4s" %% "llm4s-ollama" % version
```

#### Registration is the dependency {#registration-is-the-dependency-4}

`llm4s-ollama` declares `Llm4sOllamaModule` in its `META-INF/services`, so
`ProviderRegistry.default` finds it and `provider = "ollama"` and
`EMBEDDING_MODEL=ollama/<model>` resolve as before. Without the dependency both fail with the
registry's error, which says `ollama` is not registered and names the providers that are.

`ProviderRegistry.builtin` no longer includes Ollama, because core no longer ships it. If you
used `builtin` to avoid classpath discovery (a shaded fat jar, typically), add the module
explicitly:

```scala
given ProviderRegistry = ProviderRegistry.ofModules(new Llm4sOllamaModule) // `builtin` was removed later in slice 5
```

#### Source breaks {#source-breaks-10}

Two names could not keep their fully-qualified path, because they were members of objects that
stay in core:

1. **`ProviderModelListers.Ollama` is now `OllamaModelLister`**, in the same package
   (`org.llm4s.config`). `OllamaProvider.modelLister` returns it, so code that reached the
   lister through the descriptor is unaffected.
2. **`ConfigKeys.OLLAMA_BASE_URL`, `OLLAMA_EMBEDDING_BASE_URL` and `OLLAMA_EMBEDDING_MODEL`
   are now on `OllamaConfigKeys`**, also in `org.llm4s.config`. The variable names themselves
   are unchanged.

#### What did *not* change {#what-did-not-change-4}

Every configuration key and environment variable: `llm4s.providers.<name>` with
`provider = "ollama"`, `llm4s.embeddings.ollama.*`, `OLLAMA_EMBEDDING_BASE_URL` and
`OLLAMA_EMBEDDING_MODEL`. The `reference.conf` block moved rather than changed; HOCON merges
reference files across jars, so the keys exist exactly when the provider does.

`TokenizerMapping` still recognises the `ollama/` model-name prefix. It is a naming
convention on model strings rather than a reference to the provider, and it gives the same
answer whether or not `llm4s-ollama` is on the classpath.

### Slice 4 (PR 3): providers are discovered on the classpath {#slice-4-pr-3-providers-are-discovered-on-the-classpath}

The third slice 4 change ([#1131](https://github.com/llm4s/llm4s/issues/1131)). PR 2 made a
provider a `ProviderDescriptor` that registers itself; this removes the last manual step. A
provider module on the classpath is now found without any registration code at the call site -
adding a provider is adding a dependency.

#### Declaring a provider module {#declaring-a-provider-module}

Ship a `META-INF/services/org.llm4s.llmconnect.spi.Llm4sProviderModule` naming an implementation:

```
com.example.llm4s.BedrockProviderModule
```

```scala
// Must be a `class` with a public no-arg constructor, not an `object`:
// ServiceLoader instantiates the named class, and a Scala `object` exposes its
// instance as a MODULE$ field instead. (This is also what GraalVM native-image
// needs, via its ServiceLoaderFeature.)
final class BedrockProviderModule extends Llm4sProviderModule:
  override def chatProviders: Seq[ProviderDescriptor] = Seq(BedrockProvider)
```

That is the whole registration. `ProviderRegistry.default` - what every `Llm4sConfig` and
`LLMConnect` call uses when the caller supplies no registry - is now
`ProviderRegistry.discover()`, computed once on first use.

`llm4s-core` declared its own providers the same way, through
`org.llm4s.llmconnect.provider.BuiltinProviderModule`, with no special case: they were
discovered exactly as a third-party module is. (Since slice 5 core ships no provider, and that
module is gone.)

#### One broken jar cannot take out the others {#one-broken-jar-cannot-take-out-the-others}

`java.util.ServiceLoader`'s iterator throws `ServiceConfigurationError` for an entry it cannot
load, and the `for`-comprehension you would naturally write over it propagates the first such
error and abandons every remaining provider. `discover` drives the iterator by hand and guards
each step, so an unusable entry becomes a recorded failure and the scan continues:

```scala
val registry = ProviderRegistry.discover()
registry.report.failures.foreach(f => println(f.detail))
println(registry.report.describe)
// Discovery scanned 2 modules; 1 failed: loading a provider module failed: ...
//   - org.llm4s.llmconnect.provider.BuiltinProviderModule [file:/.../llm4s-core.jar]: openai, openrouter, ...
//   ! loading a provider module failed: ... Provider com.example.Missing not found
```

Failures are logged at WARN as they happen, and the scan summary is appended to the
"provider is not registered" error, because the two failure modes that are otherwise invisible
are a dependency that was never added and a fat jar whose services files were dropped:

> Provider 'bedrock' (from llm4s.providers.my-bedrock.provider) is not registered. Registered
> providers: anthropic, azure, ... If you expected 'bedrock', add the dependency that supplies
> it, or register it explicitly with ProviderRegistry.of(...). Discovery scanned 1 module; 0 failed.

#### Fat jars {#fat-jars}

Shading tools default to *overwriting* same-named resources, which silently discards every
services file but one. Configure them to concatenate:

```scala
// sbt-assembly
assembly / assemblyMergeStrategy := {
  case PathList("META-INF", "services", _*) => MergeStrategy.filterDistinctLines
  case other                                => (assembly / assemblyMergeStrategy).value(other)
}
```

```xml
<!-- maven-shade -->
<transformer implementation="org.apache.maven.plugins.shade.resource.ServicesResourceTransformer"/>
```

If you cannot, register explicitly - this is what the escape hatch is for:

```scala
val registry = ProviderRegistry.ofModules(new Llm4sOpenAIModule).withProvider(BedrockProvider)
LLMConnect.getClient(config)(using registry)
```

`ProviderRegistry.ofModules` builds a registry from the modules you name, with no classpath scan
at all. (This section first suggested `ProviderRegistry.builtin`, the providers compiled into
`llm4s-core`; it was removed when the last of them left core.)

#### `Llm4sConfig` takes the registry {#llm4sconfig-takes-the-registry}

Every `Llm4sConfig` method that reads `llm4s.providers` now takes an implicit
`ProviderRegistry`: `provider`, `providerConfigs` (both), `providers`, `defaultProviderName`,
`defaultProvider`, `listModels` (both), and `providerFrom`. Existing call sites are unchanged -
the companion supplies `ProviderRegistry.default` - and a caller who wants a different set of
providers passes one:

```scala
given ProviderRegistry = ProviderRegistry.default.withProvider(MyProvider)
val config = Llm4sConfig.provider("my-provider")   // now resolvable
```

This is a binary-incompatible change to those signatures, and source-compatible.

#### What did *not* change {#what-did-not-change-6}

`ProviderDescriptor`, `ProviderConfigSpec`, `ProviderFeatures` and `Llm4sProviderModule` are as
PR 2 shipped them. `ProviderRegistry.of`, `ofModules`, `withProvider` and `withModule` behave as
before; registries built that way report `discovered = false` and carry no scan summary.

### Slice 4 (PR 2): the provider registration SPI {#slice-4-pr-2-the-provider-registration-spi}

The second slice 4 change ([#1131](https://github.com/llm4s/llm4s/issues/1131)). PR 1 removed the
two structures that made an out-of-module provider impossible - a closed `enum` and a `sealed`
trait. This one builds the extension point on top: a provider is now a value that describes
itself, and everything that used to enumerate providers looks them up instead.

Every provider still ships inside `llm4s-core`; what changed is that none of them is *wired in*
by hand any more. Splitting them into their own artifacts is slice 5
([#1132](https://github.com/llm4s/llm4s/issues/1132)).

#### Adding a provider {#adding-a-provider}

Before, adding one chat provider meant editing roughly eight shared files - the closed `enum`,
the `sealed` config file, two `match` expressions in `LLMConnect`, the loader's dispatch, a
validator object, a capabilities object and the capabilities registry. That surface is why 13
open provider PRs all conflict with each other.

Now it is one file:

```scala
object BedrockProvider extends ProviderDescriptor:
  val id: ProviderId = ProviderId("bedrock")

  val configSpec: ProviderConfigSpec =
    ProviderConfigSpec(requiresApiKey = true, requiresEndpoint = true)

  def buildConfig(providerName: String, section: NamedProviderConfig)(using
    ContextWindowResolver
  ): Result[ProviderConfig] =
    for
      apiKey   <- ProviderDescriptor.requireApiKey(providerName, section)
      endpoint <- ProviderDescriptor.requireField(
                    providerName, "endpoint", section.endpoint, "llm4s.providers.<name>.endpoint")
    yield BedrockConfig.fromValues(section.model.asString, apiKey, endpoint)

  def buildClient(config: ProviderConfig, options: LlmClientOptions)(using
    ModelRegistryService
  ): Result[LLMClient] =
    ProviderDescriptor
      .expectConfig[BedrockConfig](id, config)
      .flatMap(BedrockClient(_, options.metrics, options.exchangeLogging))
```

plus a `ProviderConfig` implementation, a client, and one registration:

```scala
val registry = ProviderRegistry.default.withProvider(BedrockProvider)
LLMConnect.getClient(config)(using registry)
```

Classpath discovery - registering by *adding a dependency*, with no code at all - is PR 3.
`Llm4sProviderModule` is the service type it will discover; it is already here so that a module
can group its providers today.

#### What is new {#what-is-new}

All in `org.llm4s.llmconnect.spi`:

| Type | Purpose |
|---|---|
| `ProviderDescriptor` | one provider: id, aliases, config shape, features, model lister, and the two builders |
| `ProviderConfigSpec` | which section fields the provider requires, its default base URL, and the text shown when a field is missing |
| `ProviderFeatures` | what the client actually implements, declared statically (Cohere and Mistral declared `streaming = false` until slice 5 - [#925](https://github.com/llm4s/llm4s/issues/925)) |
| `ProviderRegistry` | an immutable set of descriptors; `of`, `withProvider`, `withModule`, and lookup that returns `Result` |
| `Llm4sProviderModule` | the unit of registration - one module, several providers |

`ProviderRegistry` is resolved through a `using` clause with a default given in its companion, so
existing call sites are unchanged and a caller who wants a different set passes one:

```scala
LLMConnect.getClient(config)                    // ProviderRegistry.default
LLMConnect.getClient(config)(using myRegistry)  // only the providers you registered
```

#### What was deleted {#what-was-deleted}

All of these were `private[llm4s]`, so this costs users nothing:

| Deleted | Replaced by |
|---|---|
| `config.ProviderCapabilities` (trait + 12 objects) | `ProviderDescriptor` |
| `config.ProviderCapabilitiesRegistry` | `ProviderRegistry` |
| `config.NamedProviderValidator` (trait) and `NamedProviderValidators` (12 objects) | `ProviderConfigSpec` + one generic `NamedProviderSectionValidator` |
| the twelve-branch `match` in `NamedProviderLoader` | `descriptor.buildConfig` |
| the two `match` expressions in `LLMConnect` | `descriptor.buildClient` |
| the hard-coded `"google"`/`"vertex"` alias fold in `NamedProviderConfigNormalizer` | `ProviderDescriptor.aliases` |

Error messages for missing fields are unchanged; they are now generated from the spec rather than
written out per provider.

#### Source breaks {#source-breaks-11}

1. **`ReliableProviders`: seven per-provider factories collapse to `wrap`.**

   ```scala
   // Before - covered 7 of 12 providers, and no provider from another module
   ReliableProviders.openai(config, ReliabilityConfig.aggressive)
   ReliableProviders.anthropic(config)

   // After - covers every registered provider
   ReliableProviders.wrap(config, ReliabilityConfig.aggressive)
   ReliableProviders.wrap(config)
   ```

   The missing five were DeepSeek, Cohere, Mistral, Requesty and Vertex AI. `wrap(client,
   providerName, ...)`, for a client you already have, is unchanged.

2. **`OpenAIConfig.providerId` is derived from `baseUrl`.** It answers `openrouter` for a URL
   containing `openrouter.ai` and `openai` otherwise - which is exactly the routing `LLMConnect`
   already did with a hard-coded check, now stated by the config itself. If you build an
   `OpenAIConfig` for OpenRouter and inspect `providerId`, the answer changed from `openai` to
   `openrouter`; client routing is unchanged.

3. **`ProviderModelLister` is now public**, along with `ProviderModelListers` and its new
   `openAICompatible(provider, defaultBaseUrl, modelsPath)` factory - a provider module needs to
   supply a model lister, and most providers serve the OpenAI `/models` shape. The five
   near-identical per-provider lister objects became calls to that factory.

4. **`ProviderResultOps` and `ProviderExchangeRecorder` are now public** (they were
   `private[provider]`). A provider client outside `llm4s-core` needs both.

#### What did *not* change {#what-did-not-change-7}

`Llm4sConfig`'s signatures, `NamedProviderLoader`'s results, `DiscoveredModel`, every
`ProviderConfig` subtype's fields, and the `llm4s.providers.*` config format. A configuration
that worked before works now, including `provider = "google"` and `provider = "vertex"`.

`ProviderConfig.fromValues` still uses `require(...)`, which throws rather than returning a
`Left`. Converting it is a behaviour change (throw → `Left`) that deserves its own note, and
embeddings (`EmbeddingClient.from`, `EmbeddingsConfigLoader`'s fixed-arity reader,
`ModelDimensionRegistry`, and the duplicate `org.llm4s.rag.EmbeddingProvider` name ADT) are still
on the old dispatch. Both are tracked under #1131.

> **Since resolved.** The embedding entry points moved onto the registry in PR 4, PR 5 and the
> dimensions follow-up above; the `org.llm4s.rag.EmbeddingProvider` ADT was removed, and
> `fromValues` converted to `Result`, in the
> [slice 4 close-out](#slice-4-close-out-the-last-closed-provider-list-and-fromvalues-stops-throwing).

### Slice 4 (PR 1): `ProviderKind` becomes `ProviderId`, `ProviderConfig` opens up {#slice-4-pr-1-providerkind-becomes-providerid-providerconfig-opens-up}

The first of the slice 4 changes ([#1131](https://github.com/llm4s/llm4s/issues/1131)). No SPI
yet - this only removes the two things that make a provider impossible to supply from outside
`llm4s-core`: a closed `enum` and a `sealed` trait. It is in the build but not yet in a release,
so nothing here affects `0.4.1` or earlier.

**This is a clean break: there is no deprecated `ProviderKind` shim.** A shim would have kept a
closed list of twelve providers inside the very module whose purpose is to remove it, and it
would only have half-worked - `case ProviderKind.OpenAI =>` and `def f(k: ProviderKind)` would
still compile, while `.values`, `.ordinal`, `.fromOrdinal` and exhaustivity would not. A clear
compile error beats a partly-working deprecated type.

#### `ProviderKind` → `ProviderId` {#providerkind--providerid}

```scala
// Before
enum ProviderKind:
  case OpenAI; case Anthropic; /* ... ten more */

// After
opaque type ProviderId = String
object ProviderId:
  def apply(raw: String): ProviderId = raw.trim.toLowerCase(Locale.ROOT)  // canonicalises
  extension (id: ProviderId) def asString: String = id
```

`ProviderId` is an **open vocabulary**, not an enumeration. Any string names a provider; whether
that provider can be resolved is answered at resolution time, by whatever is on the classpath -
which is the whole point. It stays `opaque` over `String`, so `Option[ProviderId]` and
`Map[ProviderName, ProviderId]` still do not box.

| Before | After |
|---|---|
| `ProviderKind.OpenAI` | `ProviderId("openai")` |
| `ProviderKind.fromString(s)` / `fromName(s)`, returning `Option` | `ProviderId(s)`, total |
| `kind.name` | `id.asString` |
| `kind.toString` → `"OpenAI"` | `id.asString` → `"openai"` |
| `ProviderKind.all` | no replacement - ask the thing that resolves providers, not the type |
| `ProviderKind.values` / `.ordinal` / `.fromOrdinal` / `.productPrefix` | no replacement |
| exhaustive `match` on `ProviderKind` | match on `id.asString`, with a default branch |

`asString` lives in `object ProviderId` rather than beside `ModelName.asString` and friends,
because every newtype in `ProviderModelTypes` erases to `String` and a second `asString` at that
level would be a double definition after erasure. Companion-scoped extensions resolve through the
opaque type's implicit scope, so `id.asString` still needs no extra import.

**`toString` changed value.** `ProviderKind.OpenAI.toString` was `"OpenAI"`; a `ProviderId` is
its canonical lowercase spelling, so it prints `"openai"`. If you interpolated a provider into
log or error text, expect the case to change. Uppercase derivations still work:
`providerId.asString.toUpperCase` is `"OPENAI"`, as `providerKind.toString.toUpperCase` was.

#### `ProviderConfig` is no longer `sealed`, and describes itself {#providerconfig-is-no-longer-sealed-and-describes-itself}

In Scala 3 `sealed` restricts extension to the **same file**, so all ten provider configs were
stuck in one 756-line file - not merely in the same jar. `ProviderConfig` is now a plain `trait`
with three new members:

```scala
trait ProviderConfig:
  def providerId: ProviderId              // replaces `val provider: ProviderKind`
  def endpointUrl: Option[String]         // the endpoint this config will contact
  def withModel(model: String): ProviderConfig
  // model, contextWindow, reserveCompletion unchanged
```

```scala
// Before
config.provider == ProviderKind.OpenAI
// After
config.providerId == ProviderId("openai")
```

The three additions exist so that code describing a config does not have to know the set of
subtypes. Four exhaustive matches were **deleted rather than moved** by using them:
`ConfigPolicyEngine.providerName`, `ConfigPolicyEngine.baseUrlOrEndpoint`,
`PrometheusMetricsExample`'s provider-name match, and `ProviderSetupRuntime.overrideModel`. If
you have a `match` on `ProviderConfig`, that is the migration: reach for `providerId`,
`endpointUrl` or `withModel` first, and only keep the match if you genuinely need
provider-specific fields.

Losing `sealed` also means an exhaustive `match` on `ProviderConfig` now compiles with a
warning - and **fails for anyone building with `-Werror`**, as this repo does. Add a default
branch, or annotate the scrutinee `(config: @unchecked)` if you have deliberately accepted the
risk.

One behaviour change falls out of this: `ConfigPolicyEngine.baseUrlOrEndpoint` used to return
`None` for `VertexAIConfig`, because the old match had no case for it. It now returns
`Some(computedBaseUrl)`. A `requiredBaseUrlPattern` policy that silently reported "no
endpoint/baseUrl found" for Vertex AI will now actually check the URL.

#### Unknown provider ids are no longer rejected while parsing {#unknown-provider-ids-are-no-longer-rejected-while-parsing}

`NamedProviderConfigNormalizer` used to fail on an unrecognised `provider` string with
`"Configured provider 'x' has unknown provider 'moonbeam'"`. It now produces a `ProviderId`
unconditionally; only *resolution* fails, with an error naming what is registered:

```
No provider capabilities registered for provider 'moonbeam'.
Registered providers: anthropic, azure, cohere, deepseek, gemini, mistral, ollama,
openai, openrouter, requesty, vertexai, zai
```

This is what lets a provider live in a module `llm4s-core` has never heard of. The accepted
aliases are unchanged - `provider = "google"` still resolves to `gemini`, and
`provider = "vertex"` to `vertexai` - though that table moves into each provider's descriptor
when the SPI lands.

#### Validation error text is now provider-agnostic {#validation-error-text-is-now-provider-agnostic}

```
// Before
Azure OpenAI provider 'my-azure' is missing required fields:
// After
Provider 'my-azure' (provider = azure) is missing required fields:
```

The per-field guidance underneath is unchanged, including the `${?AZURE_API_KEY}` substitution
hint. (Since superseded: the `apiKey` line now names the variable the provider module binds -
`AZURE_OPENAI_API_KEY` for Azure - see
[Vendor credentials](0-4-1-to-0-5-0-configuration#vendor-credentials-a-shared-api-key-per-provider).) Only the leading sentence differs, because it used to be generated from a hard-coded
display name per provider.

#### Bug fix: `provider = "vertexai"` now works at all {#bug-fix-provider--vertexai-now-works-at-all}

`ProviderKind.VertexAI` existed, `NamedProviderLoader` built a `VertexAIConfig` from it, and
`LLMConnect` built a `VertexAIClient` from that - but Vertex AI was missing from
`ProviderCapabilitiesRegistry` and had no validator object. Since validation routes through that
registry, **every `provider = "vertexai"` config failed validation outright**, so none of the
supporting code was reachable from configuration. Both are now present, and the config path is
covered by tests.

#### What did *not* change {#what-did-not-change-8}

`ProviderConfig.fromValues`'s `require(...)` calls still throw rather than returning `Result`;
converting them is a throw-to-`Left` behaviour change and is deferred to PR 2.
`ReliableProviders`' seven per-provider factories are also unchanged here - they collapse to a
single registry-routed `wrap` in PR 2. `NamedProviderLoader`, `NamedProviderValidator`,
`ProviderCapabilities`, `ProviderCapabilitiesRegistry` and `ProviderModelLister` are all
`private[llm4s]` or `private[config]`, so their reshaping costs users nothing.
