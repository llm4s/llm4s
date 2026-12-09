---
layout: page
title: "Upgrading from 0.6.0 to 0.7.0: providers and configuration"
description: "What to change in providers, configuration, tracing, security, image and the Java API when upgrading LLM4S from 0.6.0 to 0.7.0."
search_title: "Upgrade LLM4S providers and config to 0.7.0"
parent: Migrations
nav_order: 31
cites_issues: all
---

# Upgrading from 0.6.0 to 0.7.0: providers and configuration
{: .no_toc }

The 0.7.0 notes for providers and their SPI, configuration, tracing and metrics, security, image and the Java API. The
rest are on [Upgrading from 0.6.0 to 0.7.0](0-6-0-to-0-7-0) and [agents, tools and
RAG](0-6-0-to-0-7-0-agents-tools-rag).
{: .fs-6 .fw-300 }

## On this page
{: .no_toc .text-delta }

- [Providers](#group-providers)
  - [Provider clients are final, with one factory](#provider-clients-are-final-with-one-factory-2910)
  - [`LLMConnect.getClient` is the one way to get a client](#llmconnectgetclient-is-the-one-way-to-get-a-client-2810)
  - [Provider SPI: error mapping, published helpers, report types](#provider-spi-error-mapping-published-helpers-report-types-2811)
  - [Provider SPI: one shape for both descriptors, typed embedding sections, credential suppliers](#provider-spi-one-shape-for-both-descriptors-typed-embedding-sections-credential-suppliers-2811)
  - [`Llm4sHttpClient` has one method to implement, `send`](#llm4shttpclient-has-one-method-to-implement-send-2802)
  - [`LLMClient.validate()` checks the provider](#llmclientvalidate-checks-the-provider-2830)
  - [Model registry sources, exact lookup and a sealed `RequestTransformer`](#model-registry-sources-exact-lookup-and-a-sealed-requesttransformer-2823)
  - [`StreamingAccumulator` takes the model and reports usage one way](#streamingaccumulator-takes-the-model-and-reports-usage-one-way-2813)
  - [`ProviderRegistry` lookups accept aliases](#providerregistry-lookups-accept-aliases-2812)
  - [Vertex AI no longer reads `endpoint` and `organization`](#vertex-ai-no-longer-reads-endpoint-and-organization)
  - [Every provider's content-filter stop is an error](#every-providers-content-filter-stop-is-an-error-2677)
- [Configuration and credentials](#group-configuration-and-credentials)
  - [`llm4s.providers.provider` is now `llm4s.defaultProvider`](#llm4sprovidersprovider-is-now-llm4sdefaultprovider-2806)
  - [`Llm4sConfig` takes `ProviderName`, and `embeddings()` returns the config alone](#llm4sconfig-takes-providername-and-embeddings-returns-the-config-alone-2804)
  - [`ProviderConfig` has no default members, and `EmbeddingProviderConfig` is typed](#providerconfig-has-no-default-members-and-embeddingproviderconfig-is-typed-2805)
  - [The config-policy `prod` preset allows model generations](#the-config-policy-prod-preset-allows-model-generations-2885)
  - [`Llm4sConfig.providerConfigs()` returns each section's `Result`; `providers()` and `ProvidersConfig` are internal](#llm4sconfigproviderconfigs-returns-each-sections-result-providers-and-providersconfig-are-internal-2804)
  - [The legacy embedding provider selector is removed](#the-legacy-embedding-provider-selector-is-removed)
- [Observability and tracing](#group-observability-and-tracing)
  - [A tracing backend declares its aliases, and `Tracing.create` is removed](#a-tracing-backend-declares-its-aliases-and-tracingcreate-is-removed-2799)
  - [`ProviderExchange` and `ProviderExchangeRecorder`](#providerexchange-and-providerexchangerecorder-2809)
  - [An agent run's trace and metrics report one status](#an-agent-runs-trace-and-metrics-report-one-status-2829)
  - [`TraceEvent` carries an error as it is, and `AgentInitialized` is removed](#traceevent-carries-an-error-as-it-is-and-agentinitialized-is-removed-2800)
  - [`ReliableClient`'s metrics are generic metrics](#reliableclients-metrics-are-generic-metrics-2801)
  - [`Tracing` has one abstract method](#tracing-has-one-abstract-method-2799)
  - [Langfuse traces are private and name the run's user](#langfuse-traces-are-private-and-name-the-runs-user-2828)
  - [The Langfuse backend sends OpenTelemetry spans](#the-langfuse-backend-sends-opentelemetry-spans-2883)
- [Security](#group-security)
  - [`Secret` or `Secret.token`: which one stays registered](#secret-or-secrettoken-which-one-stays-registered-2824)
  - [`NetworkSecurity` returns the addresses it vetted, and a refusal is not retryable](#networksecurity-returns-the-addresses-it-vetted-and-a-refusal-is-not-retryable-2826)
  - [`RegexSafetyManager` returns `Result`](#regexsafetymanager-returns-result-2825)
  - [`SecretPatterns` is in `llm4s-agent`](#secretpatterns-is-in-llm4s-agent-2824)
- [Speech and image](#group-speech-and-image)
  - [Image metrics are `ImageMetrics` in `llm4s-image`](#image-metrics-are-imagemetrics-in-llm4s-image-2801)
  - [The Hugging Face image client calls Inference Providers](#the-hugging-face-image-client-calls-inference-providers-2832)
  - [The OpenAI image client defaults to `gpt-image-2.6-sunburst`](#the-openai-image-client-defaults-to-gpt-image-26-sunburst-2884)
- [Java and Spring](#group-java-and-spring)
  - [`LlmException.isRetryable`, and three new `LlmErrorKind`s](#llmexceptionisretryable-and-three-new-llmerrorkinds-2916)

## Providers {#group-providers}

### Provider clients are final, with one factory {#provider-clients-are-final-with-one-factory-2910}

Issue: [#2910](https://github.com/llm4s/llm4s/issues/2910).

Most applications never name a provider client: `LLMConnect.getClient` builds one from a named section and returns
an `LLMClient`, and nothing changes for them. This is for code that builds a client class directly.

Every provider client is now a final class whose constructor is not public, with **one factory** that takes the
config and an `LlmClientOptions` and returns a `Result`. The metrics collector, the exchange logging and the HTTP
client, which were positional arguments, are the options' fields, so a new option no longer changes a signature.
A config the client refuses is a `Left`, usually a `ConfigurationError`; the constructors threw
`IllegalArgumentException`.

It applies to `AnthropicClient`, `GeminiClient`, `VertexAIClient`, `OllamaClient`, `OpenAIClient`,
`OpenAICompatibleClient`, `BedrockClient`, `WatsonXClient` and `PerplexityClient`, and to the six vendor factories
below. With `AnthropicClient` as the example:

| Before | After |
|---|---|
| `new AnthropicClient(config)` | `AnthropicClient(config)`, a `Result[AnthropicClient]`; in a `for`, `client <- AnthropicClient(config)` |
| `new AnthropicClient(config, metrics)`, `AnthropicClient(config, metrics)` | `AnthropicClient(config, LlmClientOptions(metrics = metrics))` |
| `AnthropicClient(config, metrics, exchangeLogging)` | `AnthropicClient(config, LlmClientOptions(metrics, exchangeLogging))` |
| `GeminiClient(config, metrics, exchangeLogging, httpClient)` | `GeminiClient(config, LlmClientOptions(metrics, exchangeLogging).withHttpClient(httpClient))` |
| `OllamaClient(config, httpClient = http)` | `OllamaClient(config, LlmClientOptions().withHttpClient(http))` |
| `OpenAIClient(azureConfig)`, `OpenAIClient(azureConfig, metrics)` | `OpenAIClient.azure(azureConfig)`, `OpenAIClient.azure(azureConfig, LlmClientOptions(metrics = metrics))` |
| `new OpenAICompatibleClient(settings, dialect, metrics, exchangeLogging)` | `OpenAICompatibleClient(settings, dialect, LlmClientOptions(metrics, exchangeLogging))`, a `Result` |
| `try new OpenRouterClient(config) catch { case e: IllegalArgumentException => ... }` | `OpenRouterClient(config)` is a `Left(ConfigurationError)` |
| `val client: DeepSeekClient = ...`, `Result[ZaiClient]`, `case _: OpenRouterClient` | `OpenAICompatibleClient`: the vendor types are not public. To tell vendors apart, compare `client.providerId` |
| `new DeepSeekClient(config, metrics)` | `DeepSeekClient(config, LlmClientOptions(metrics = metrics))`, a `Result[OpenAICompatibleClient]` |
| `class MyClient(...) extends OpenAICompatibleClient(settings, dialect)` | an `OpenAICompatibleDialect` passed to `OpenAICompatibleClient(settings, dialect, options)`; wrap the client to change anything else |
| `class MyClient(config) extends AnthropicClient(config)`, overriding a `protected` member | no replacement: the classes are final. Wrap the client in your own `LLMClient` |

`LlmClientOptions` is in `org.llm4s.llmconnect`. As before, a client built on a vendor SDK (`AnthropicClient`,
`OpenAIClient`, `BedrockClient`) ignores `options.httpClient`, as does `PerplexityClient`, and a client you give one to
leaves it open when it is closed.

**The vendor client types on `OpenAICompatibleClient` are no longer public.** `DeepSeekClient`, `ZaiClient`,
`OpenRouterClient`, `MistralClient`, `CohereClient` and `XaiClient` were subclasses that added nothing to
`OpenAICompatibleClient` but a vendor's settings and dialect. The classes are now private to
`llm4s-openai-compatible`, and each name is only a factory: `DeepSeekClient(config, options)` and its five siblings
return a `Result[OpenAICompatibleClient]`, which is the type to declare. A client's vendor is its `providerId`
(`deepseek`, `zai`, `openrouter`, `mistral`, `cohere`, `xai`).

`OpenAIClient` has two factories because it serves two config types: `OpenAIClient(config: OpenAIConfig, options)` and
`OpenAIClient.azure(config: AzureConfig, options)`. `OpenAICompatibleClient` has two as well, one for an
`OpenAICompatibleConfig` and one for `Settings` and a dialect; the second takes its options explicitly.

The members that were `protected[provider]` (`createRequestBody`, `parseCompletion`, `parseStreamingChunks`,
`requestTimeout`, `streamTimeout` and the like) are `private[provider]`: they were never callable from outside
`org.llm4s.llmconnect.provider`, and are no longer points to override.

### `LLMConnect.getClient` is the one way to get a client {#llmconnectgetclient-is-the-one-way-to-get-a-client-2810}

Issue: [#2810](https://github.com/llm4s/llm4s/issues/2810).

```scala
// before
LLMConnect.fromConfig(config)
LLMConnect.getClient(config, metrics)
LLMConnect.getClient(ProviderId("openai"), config)
LLMConnect.fromProvider(ProviderId("openai"), config, options)
Llm4sConfig.defaultProvider().flatMap(LLMConnect.getClient)

// after
LLMConnect.getClient(config)
LLMConnect.getClient(config, LlmClientOptions(metrics = metrics))
LLMConnect.getClient(ProviderId("openai"), config, LlmClientOptions.default)
LLMConnect.getClient(ProviderId("openai"), config, options)
Llm4sConfig.defaultProvider().flatMap(LLMConnect.getClient(_))
```

`getClient(config, options = LlmClientOptions.default)` and `getClient(provider, config, options)` remain. Only
one overload may have a default, so the provider-explicit one takes its options. `ClientEntryPoints` rewrites
all but the method value.

### Provider SPI: error mapping, published helpers, report types {#provider-spi-error-mapping-published-helpers-report-types-2811}

Issue: [#2811](https://github.com/llm4s/llm4s/issues/2811).

**`HttpErrorMapper.toError`.** `mapHttpError` returned a `Result[Nothing]` that was always a `Left`; `toError`
returns the error, and `headers` has no default.

| Before | After |
|---|---|
| `HttpErrorMapper.mapHttpError(status, body, provider, headers)` | `Left(HttpErrorMapper.toError(status, body, provider, headers))` |
| `HttpErrorMapper.mapHttpError(status, body, provider)` | `Left(HttpErrorMapper.toError(status, body, provider, Map.empty))` |

**Helpers you can now call.** `ToolCallRules.checked`, `parseArguments` and `wholeCall`, `PartEncoding.check` and
`encodeAll`, and `HttpErrorMapper.mapStreamError` are public. A provider outside `org.llm4s` no longer writes its
own tool-call check: pass the parsed `Completion` through `ToolCallRules.checked`.

| Before | After |
|---|---|
| `StreamingToolArgumentParser.parse(raw)` | `ToolCallRules.parseArguments(raw)` |
| `CostEstimator.estimateFromMetadata(metadata, usage)` | `CostEstimator.estimate(model, usage)` |

**`keylessWhen`.**

| Before | After |
|---|---|
| `keylessWhen = Some("authentication" -> "entra-id")` | `keylessWhen = Some(KeylessSetting("authentication", "entra-id"))` |
| `spec.keylessWhen.map(_._1)` | `spec.keylessWhen.map(_.key)` |

`withKeylessWhen(key, value)` still works and now takes more values.

**Registry report.** `ProviderRegistryReport`, `ProviderModuleReport`, `ProviderDiscoveryFailure` and
`ProviderIdCollision` are read-only: no public `apply`, no `with*` setters.

| Before | After |
|---|---|
| `collision.kind == "chat"` | `collision.kind == ProviderCollisionKind.Chat` |
| `collision.kind.endsWith("alias")` | `collision.kind.isAlias` |
| `module.providerIds.contains("openai")` | `module.providerIds.contains(ProviderId("openai"))` |
| `collision.id` as a `String` | `collision.id.asString` |

**Descriptors.** `EmbeddingProviderDescriptor.configSpec` is abstract: a descriptor that relied on the default adds
`val configSpec = EmbeddingConfigSpec()`. `AccessTokenProvider.invalidate` has a no-op default: an implementation
adds `override` and takes the rejected token as a `Secret` (see the next section), and a provider that caches
nothing can be a lambda.

`requireExtra` and `resolveBaseUrl` name the section in their hint (`llm4s.providers.my-section.region`), where
they printed `llm4s.providers.<name>.region`.

### Provider SPI: one shape for both descriptors, typed embedding sections, credential suppliers {#provider-spi-one-shape-for-both-descriptors-typed-embedding-sections-credential-suppliers-2811}

Issue: [#2811](https://github.com/llm4s/llm4s/issues/2811).

**Both descriptors have `buildConfig(section, context)` and `build(config, context)`.** What was a `using`
parameter, or a loose argument, is a field of the context.

| Before | After |
|---|---|
| `def buildConfig(providerName: String, section: NamedProviderConfig)(using ContextWindowResolver)` | `def buildConfig(section: NamedProviderConfig, context: ProviderConfigContext)` |
| `providerName` | `context.providerName` |
| the `ContextWindowResolver` in scope | `given ContextWindowResolver = context.contextWindows` as the method's first line |
| `def buildClient(config: ProviderConfig, options: LlmClientOptions)(using ModelRegistryService)` | `def build(config: ProviderConfig, context: ProviderBuildContext)` |
| `options.metrics`, `options.exchangeLogging`, `options.httpClient` | `context.metrics`, `context.exchangeLogging`, `context.httpClient` (`context.options` is the whole `LlmClientOptions`) |
| the `ModelRegistryService` in scope | `given ModelRegistryService = context.modelRegistry` as the method's first line |
| `override def buildConfig(section: EmbeddingProviderSection, modelOverride: Option[String])` | `override def buildConfig(section: EmbeddingProviderSection, context: EmbeddingConfigContext)`, reading `context.modelOverride` |
| `def build(config: EmbeddingProviderConfig)` | `def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext)` |

A caller of a descriptor makes the context from what is in scope:

| Before | After |
|---|---|
| `descriptor.buildConfig("main", section)` | `descriptor.buildConfig(section, ProviderConfigContext.of("main"))` |
| `descriptor.buildConfig("main", section)(using resolver)` | `descriptor.buildConfig(section, ProviderConfigContext("main", resolver))` |
| `descriptor.buildClient(config, options)` | `descriptor.build(config, ProviderBuildContext.of(options))` |
| `descriptor.buildClient(config, LlmClientOptions.default)` | `descriptor.build(config, ProviderBuildContext.of())` |
| `embeddings.buildConfig(section, Some("model"))` | `embeddings.buildConfig(section, EmbeddingConfigContext(Some("model")))` |
| `embeddings.build(config)` | `embeddings.build(config, EmbeddingBuildContext())` |

`ProviderModuleChecks.buildClient` and `assertBuildsClient` in `llm4s-provider-testkit` keep their names and
arguments; `assertBuildsEmbeddingProvider` gains an optional `EmbeddingClientOptions`.

**An embedding provider can use the caller's HTTP client.**
`EmbeddingClient.from(provider, config, EmbeddingClientOptions().withHttpClient(client))` hands `client` to the
provider as `context.httpClient`. A provider of your own should send through it and not close it:

```scala
def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
  Right(MyEmbeddings(config, context.httpClient.getOrElse(Llm4sHttpClient.create(HttpClientOptions(config.network)))))
```

`assertEmbeddingUsesSuppliedHttpClient(descriptor, config)` in the module spec proves it.

**`Llm4sProviderModule.chatProviders` is `providers`.** An unprefixed name is the chat half everywhere in the SPI
(`ProviderDescriptor`, `ProviderRegistry.find`, `ids`, `of`) and `embedding*` the embedding half.

| Before | After |
|---|---|
| `override def chatProviders: Seq[ProviderDescriptor] = Seq(MyProvider)` | `override def providers: Seq[ProviderDescriptor] = Seq(MyProvider)` |
| `module.chatProviders` | `module.providers` |

**`EmbeddingProviderSection` is typed, and an embedding provider can declare keys of its own.**

| Before | After |
|---|---|
| `EmbeddingProviderSection(baseUrl = Some("https://x"), model = Some("m"))` | `EmbeddingProviderSection(baseUrl = Some(BaseUrl("https://x")), model = Some(ModelName("m")))` |
| `section.withBaseUrl("https://x").withModel("m")` | `section.withBaseUrl(BaseUrl("https://x")).withModel(ModelName("m"))` |
| `section.baseUrl` as a `String` | `section.baseUrl.map(_.asUrl)` |
| `section.model` as a `String` | `section.model.map(_.asString)` |

`EmbeddingConfigSpec(extras = Seq(ProviderConfigKey.required("region", "...")))` declares
`llm4s.embeddings.<id>.region`. The loader applies defaults and fails the load naming a required key that is
missing; the value is `section.extra("region")` in `buildConfig` and `config.extra("region")` in `build`. Keys you do
not declare are still ignored. Nothing to change for a provider that declares none.

**The three credential suppliers share one verb, and a token is a `Secret`.**

| Before | After |
|---|---|
| `tokens.token()` giving a `Result[String]` | `tokens.current()` giving a `Result[Secret]`; `.map(_.reveal)` where the string is sent |
| `def token(): Result[String] = Right(value)` | `def current(): Result[Secret] = Right(Secret.token(value))` |
| `override def invalidate(rejected: String): Unit` | `override def invalidate(rejected: Secret): Unit` |
| `AccessToken(value, expiresAt)` | `AccessToken(Secret.token(value), expiresAt)` |
| `accessToken.value` as a `String` | `accessToken.value.reveal` |
| `IdentityTokenSource` | `IdentityTokenProvider` |
| `source.fetch()` | `provider.current()` |
| `IdentityTokenSource.static("jwt")` | `IdentityTokenProvider.static(Secret("jwt"))` |
| `IdentitySource.Literal("jwt")` | `IdentitySource.Literal(Secret("jwt"))` |

`ApiKeyProvider.current()` is unchanged. `IdentitySource` keeps its name: it is the configured form, and
`IdentityTokenProvider.from(source)` reads it.

### `Llm4sHttpClient` has one method to implement, `send` {#llm4shttpclient-has-one-method-to-implement-send-2802}

Issue: [#2802](https://github.com/llm4s/llm4s/issues/2802).

`Llm4sHttpClient` was eight abstract methods. It is now one, `send(request: HttpRequest): Result[StreamingHttpResponse]`;
`get`, `post`, `postBytes`, `postMultipart`, `put`, `delete`, `postRaw` and `postStream` keep their signatures but are
`final` conveniences over it, joined by `sendText` and `sendRaw` for a request they do not cover (a PATCH, a HEAD, a
GET of bytes). Code that only *calls* a client is unaffected.

**An implementation or test double** implements `send` alone:

```scala
// before: eight overrides
final class FakeHttp(reply: HttpResponse) extends Llm4sHttpClient {
  override def post(url: String, headers: Map[String, String], body: String, timeout: FiniteDuration) = Right(reply)
  // ... get, postBytes, postMultipart, put, delete, postRaw, postStream
}

// after
final class FakeHttp(reply: HttpResponse) extends Llm4sHttpClient {
  def send(request: HttpRequest): Result[StreamingHttpResponse] = Right(reply.toStreaming)
}
```

`request.method`, `request.url`, `request.headers`, `request.queryParams` and `request.body` (`HttpBody.Empty`,
`Text`, `Bytes` or `Multipart`) say what was asked. A real transport sends `request.fullUrl`, calls
`request.withMultipartEncoded` if it has no multipart support of its own, and wraps the body with
`StreamingHttpResponse.withIdleTimeout(request.idleTimeout)` if it has no read timeout of its own.

**A ScalaMock stub** of `get`, `post` and the rest no longer compiles, because they are final. Stub `send`, or
replace the stub with a small class as above.

**Timeouts.** A `timeout` now bounds two waits, neither a deadline for the whole call: the wait for the response's
status line and headers, and each wait for more of the body. Before, the JDK client stopped timing once the headers
arrived, so a response whose body stalled blocked its reader for good. A call that relied on that, reading a body
that pauses for longer than its `timeout`, now fails (a `TimeoutError` for a buffered call, a
`SocketTimeoutException` from a stream): raise the timeout, or set the two apart with
`HttpRequest(...).withResponseTimeout(...).withIdleTimeout(...)` and `send`.

**`MultipartPart`.** `TextField` and `FilePart` are built with `apply` and changed with `with*` setters; `copy` and
`new` are gone. `FilePart` holds a `content` (`MultipartPart.Content.File(path)` or `Content.Bytes(bytes)`) and a
`contentType` in place of `path`:

| Before | After |
|---|---|
| `part.path` | `part.content` (match on `MultipartPart.Content.File(path)`) |
| `case FilePart(name, path, filename)` | `case FilePart(name, MultipartPart.Content.File(path), filename, contentType)` |
| `part.copy(filename = f)` | `part.withFilename(f)` |
| *(bytes had to be written to a temporary file)* | `MultipartPart.FilePart.ofBytes(name, bytes, filename, contentType)` |

Field and file names are now escaped in the `Content-Disposition` header (`"`, CR and LF percent-encoded).

**`Llm4sHttpClient.create`** takes one `HttpClientOptions`:

| Before | After |
|---|---|
| `Llm4sHttpClient.create()` | unchanged |
| `Llm4sHttpClient.create(network)` | `Llm4sHttpClient.create(HttpClientOptions(network))` |
| `Llm4sHttpClient.create(connectTimeout)` | `Llm4sHttpClient.create(HttpClientOptions(connectTimeout = Some(connectTimeout)))` |
| `Llm4sHttpClient.create(network, connectTimeout)` | `Llm4sHttpClient.create(HttpClientOptions(network, Some(connectTimeout)))` |

### `LLMClient.validate()` checks the provider {#llmclientvalidate-checks-the-provider-2830}

Issue: [#2830](https://github.com/llm4s/llm4s/issues/2830).

`validate()` returned `Right(())` for every provider client, whatever the key, the endpoint or the model. It now
sends the provider one cheap request, and a client with no such request says so.

| Before | After |
|---|---|
| `client.validate()` is `Right(())` for any provider client | `Right(())` only when the provider accepted a request: a model lookup (`openai`, `anthropic`, `gemini`, `ollama`, `cohere`, `vertexai`), a model listing (`openai-compatible`, `deepseek`, `mistral`, `xai`, `requesty`, `azure`, `perplexity`), a key lookup (`openrouter`), the IAM token exchange (`watsonx`) or loading the model (`jlama`) (#2855) |
| a wrong key or an unreachable endpoint passes | `Left(AuthenticationError)`, `Left(NetworkError)` and the like, as a completion would fail |
| `bedrock`, `zai`: `Right(())` | `Left(ValidationUnsupportedError)`: nothing was checked |
| your own `LLMClient` that does not override `validate()`: `Right(())` | `Left(ValidationUnsupportedError)`; override `validate()` to check, or to return `Right(())` in a test double whose code under test calls it |
| `client.validate().isRight` in a startup check or readiness probe | match `Left(_: ValidationUnsupportedError)` as "cannot check", or the probe fails for the providers in the third row |

`validate()` is now a network call with a timeout of ten seconds: do not call it on every readiness probe without
caching its result. A provider author's own `OpenAICompatibleDialect` validates with `GET /models` unless it
overrides `validationUrl(baseUrl, model)`, and one whose vendor refuses a key with a status other than 401 or 403
overrides `refusesCredential`; the [provider guide](../guide/writing-a-provider#validate) has the rules, and
`ProviderModuleChecks.assertValidates` / `assertValidationUnsupported` check them.

### Model registry sources, exact lookup and a sealed `RequestTransformer` {#model-registry-sources-exact-lookup-and-a-sealed-requesttransformer-2823}

Issue: [#2823](https://github.com/llm4s/llm4s/issues/2823).

In `org.llm4s.model` (`llm4s-core`). There is no shim.

**`ModelRegistryConfig`** holds one `source: ModelRegistrySource`, `Resource(path)`, `File(path)` or `Url(url)`;
`withResourcePath`, `withFilePath` and `withUrl` replace it, so `ModelRegistryConfig.default.withFilePath(p)` now
loads `p` (it used to fail, the default resource still being set). The `Option` setters and the `resourcePath`,
`filePath` and `url` fields are gone:

| Before | After |
|---|---|
| `ModelRegistryConfig(resourcePath = None, filePath = Some(p), url = None)` | `ModelRegistryConfig(ModelRegistrySource.File(p))` or `ModelRegistryConfig.default.withFilePath(p)` |
| `config.filePath` | `config.source match { case ModelRegistrySource.File(p) => ... }` |

`llm4s.modelRegistry` takes at most one of `resourcePath`, `filePath` and `url`; more than one is a
`ConfigurationError` from `Llm4sConfig.modelRegistryConfig()`.

**`lookup` is exact.** `lookup(modelId)` matches an exact id, ignoring case and a `provider/` prefix; it no longer
falls back to the one id containing `modelId`. For that, call `search(query): List[ModelMetadata]`, which returns
every id containing the query, and choose. `lookup(provider, modelName)` keeps its unprefixed attempt, now exact.

**`ModelRegistryService`**: `statistics()` is removed (count `listByMode`/`listByProvider` results if you need
numbers), and `listProviders()` returns `List[String]`, never having failed.

**`ModelMetadata`** loses `inputCostPerToken`, `outputCostPerToken` and their setters: they duplicated `pricing`,
which `CostEstimator` always read. Use `metadata.pricing.inputCostPerToken` and set prices with `withPricing`.
`deprecationDate` is an `Option[java.time.LocalDate]`; `fromJson` refuses an entry whose date is not
`YYYY-MM-DD` (the registry skips it with a warning) where `isDeprecated` read it as not deprecated, and
`isDeprecatedOn(date)` is new. `ModelMetadata.apply` defaults everything but `modelId` and `provider`:

```scala
// before
ModelMetadata("m", "p", ModelMode.Chat, None, None, None, None, ModelCapabilities(), ModelPricing(), Some("2026-01-01"))
// after
ModelMetadata("m", "p", deprecationDate = Some(LocalDate.parse("2026-01-01")))
```

`ModelCapabilities.fromJson` and `ModelPricing.fromJson`, which threw on malformed JSON, are internal: use
`ModelMetadata.fromJson(id, json)`, which returns a `Result`, and read `.capabilities` or `.pricing`.

**`RequestTransformer` is sealed**: build one with `RequestTransformer.default` or `RequestTransformer.adjusted`,
and express a rule of your own as `adjusted`'s capability function, whose adjustments are then reported (an
implementation outside llm4s reported none). `transformOptions` takes `dropUnsupported` explicitly. `disallowedParams`
is removed: read `capabilities.disallowedParams` from the registry. `withOverrides` is internal.

### `StreamingAccumulator` takes the model and reports usage one way {#streamingaccumulator-takes-the-model-and-reports-usage-one-way-2813}

Issue: [#2813](https://github.com/llm4s/llm4s/issues/2813).

For provider authors using `org.llm4s.llmconnect.streaming` in `llm4s-core`.

| Before | After |
|---|---|
| `StreamingAccumulator.create()` | `StreamingAccumulator(model)`; `toCompletion`'s `Completion.model` is `model`, where it was `"unknown"` |
| `updateTokens(prompt, completion)` | `updateUsage(TokenUsage(prompt, completion, prompt + completion))` |
| `updateTokensWithThinking(prompt, completion, thinking)` | `updateUsage(TokenUsage(prompt, completion, prompt + completion + thinking, thinkingTokens = Some(thinking)))` |
| `addThinkingDelta(delta)` | `addChunk` a `StreamedChunk` whose `thinkingDelta` is `Some(delta)` |
| `SSEEvent.retry: Option[Int]`, `withRetry(Int)` | `Option[FiniteDuration]`, `withRetry(FiniteDuration)`: `retry.map(_.toMillis)` for the number |
| `SSEParser.parseStream(text)` | a `createStreamingParser()`: `addChunk(text)`, drain `nextEvent()`, then `flush()` |
| `StreamingParser#getEvents()` | drain `nextEvent()` while `hasEvents` |
| `new SSEParser.StreamingParser()` | `SSEParser.createStreamingParser()` (the class is `final`) |

`updateUsage` keeps the cache counts the removed methods dropped. The streaming parser now reads CRLF and CR line
endings, so a CRLF stream fed in raw chunks yields each event as its blank line arrives, where it yielded nothing until
`flush()` and then one merged event.

### `ProviderRegistry` lookups accept aliases {#providerregistry-lookups-accept-aliases-2812}

Issue: [#2812](https://github.com/llm4s/llm4s/issues/2812).

`find`, `resolve`, `findEmbedding` and `resolveEmbedding` accept a provider's alias as well as its id, so
`registry.resolve(registry.canonicalId(raw))` is now `registry.resolve(ProviderId(raw))`. `canonicalId` stays, for
when you need the canonical id itself.

| Before | After |
|---|---|
| `registry.get(id)` | `registry.resolve(id)` |
| `registry.resolve(registry.canonicalId(raw), path)` | `registry.resolve(ProviderId(raw), path)` |

Behaviour changes:

- **An id beats an alias.** An alias equal to another provider's id used to win, so that provider could not be
  reached from config. Now the id wins. The alias is ignored and reported as a collision of kind `chat alias` or
  `embedding alias`.
- **Alias collisions are reported.** When two providers declare the same alias, the later one still keeps it, but
  `report.collisions` now records it, the discovery log warns about it, and `ProviderModuleChecks.assertSoleSupplier`
  fails a module whose id or alias collides.
- **A version-skewed descriptor no longer aborts discovery.** A descriptor whose `id` or `aliases` throws is left out
  and recorded in `report.failures`. The module's other descriptors are kept.
- **`discover()` scans core's own class loader as well as the context loader.** A module both loaders see counts once.
  `discover(loader)` scans only the loaders you pass.

### Vertex AI no longer reads `endpoint` and `organization` {#vertex-ai-no-longer-reads-endpoint-and-organization}

Vertex AI's `endpoint` and `organization` keys, renamed to `project` and `location` in 0.5.0
([the note](0-4-1-to-0-5-0-configuration#vertex-ai-endpoint-becomes-project-organization-becomes-location)), are no longer accepted as aliases.
Rename them:

```hocon
vertex-main {
  provider = "vertexai"
  model    = "gemini-2.0-flash"
  project  = "my-gcp-project"    # was endpoint
  location = "europe-west4"      # was organization; optional, default us-central1
}
```

`endpoint` is now an unknown key: logged with a warning that names it and lists the keys Vertex AI accepts, and
ignored. A section that sets `endpoint` and no `project` fails with
`- project: the GCP project ID that owns your Vertex AI resources (set it in application.conf under llm4s.providers.<name>.project)`.
One that sets `organization` and no `location` fails too, rather than run in `us-central1` unnoticed
([#2835](https://github.com/llm4s/llm4s/issues/2835)):
``llm4s.providers.<name> sets `organization`, which Vertex AI no longer reads: the region is `location`. Replace `organization = "europe-west4"` with `location = "europe-west4"`.``
Beside a `location`, a leftover `organization` is logged and ignored.

For provider authors, the alias mechanism goes with them: `ProviderConfigKey` loses `deprecatedAliases` and
`withDeprecatedAliases`, and `ProviderConfigSpec.BuiltinAliasKeys` is removed. Before 1.0 a key is renamed outright,
with a migration note ([compatibility policy](../reference/compatibility-policy)).

### Every provider's content-filter stop is an error {#every-providers-content-filter-stop-is-an-error-2677}

Issue: [#2677](https://github.com/llm4s/llm4s/issues/2677).

The rule the Gemini clients follow since [#2563](0-5-1-to-0-6-0#a-gemini-reply-a-content-filter-stopped-is-an-error-2563) now holds
for every chat client ([RFC 0009](../rfcs/0009-model-call-contract) PR 2). A reply the provider's content filter
stopped is a `Left(ContentFilteredError)`, from `complete` and from `streamComplete` alike, even after some text. That
covers the chat-completions `finish_reason` `content_filter` (OpenAI, Azure OpenAI, Requesty and the
OpenAI-compatible clients), Anthropic's `stop_reason` `refusal`, and Bedrock's `stopReason` `guardrail_intervened`
or `content_filtered`. Azure OpenAI's 400 for a prompt its filter blocked (`code: content_filter`) is one too, with
`promptBlocked = true`, where it was a `ValidationError`. Each of these used to come back as a finished `Completion`,
possibly empty or cut short, with the provider's reason as `Other`.

- A stream's text already passed to `onChunk` stays delivered; no chunk carries the filter's reason, and the error's
  message says how many characters the filter cut after.
- `ContentFilteredError.usage` carries the tokens the provider reported for the filtered call, which it bills, on
  both paths and for Gemini and Vertex AI too (#2676). A client's metrics record them, and `TracingLLMClient` puts
  them on the call's `TraceEvent.ErrorOccurred`, whose new last field is `usage: Option[TokenUsage]`; the
  OpenTelemetry backend reports it as the `chat <model>` span's `gen_ai.usage.*`, Langfuse in the event's metadata.
  `ContentFilteredError`'s own extractor still binds four fields.
- A positional pattern on `TraceEvent.ErrorOccurred` gains a field:
  `case TraceEvent.ErrorOccurred(error, context, _, _, _, _, _, _, _, _)`. The `PositionalPatternsGainFields` Scalafix
  rule adds it to 0.6.0's nine-field pattern.
- Match `ContentFilteredError` (`provider`, `reason`, `promptBlocked`) where you read a `content_filter`, `refusal`
  or guardrail reason off a `Completion`. `ReliableClient`'s circuit breaker counts it as neither a success nor a
  failure, and it is not retried.

## Configuration and credentials {#group-configuration-and-credentials}

### `llm4s.providers.provider` is now `llm4s.defaultProvider` {#llm4sprovidersprovider-is-now-llm4sdefaultprovider-2806}

Issue: [#2806](https://github.com/llm4s/llm4s/issues/2806).

The name of the default provider section used to be a key *inside* `llm4s.providers`, beside the sections it chose
between. So `provider` meant "the default section" at `llm4s.providers.provider` and "which provider this section
is" one level down at `llm4s.providers.<name>.provider`, and a section could not be called `provider`. It is now
`llm4s.defaultProvider`, beside the block; every key of `llm4s.providers` is a section.

**`application.conf`**: move the line out of the block and rename it.

```hocon
# before
llm4s {
  providers {
    provider = "openai-main"
    provider = ${?LLM4S_PROVIDER}        # if you bound it to a variable
    openai-main { provider = "openai", model = "gpt-4o-mini" }
  }
}

# after
llm4s {
  defaultProvider = "openai-main"
  defaultProvider = ${?LLM4S_PROVIDER}
  providers {
    openai-main { provider = "openai", model = "gpt-4o-mini" }
  }
}
```

| Where | Before | After |
|---|---|---|
| HOCON | `llm4s.providers.provider = "x"` | `llm4s.defaultProvider = "x"` |
| JVM system property | `-Dllm4s.providers.provider=x` | `-Dllm4s.defaultProvider=x` |
| Spring Boot `application.properties` / YAML | `llm4s.providers.provider=x` | `llm4s.default-provider=x` (`llm4s.defaultProvider` and `llm4s.default_provider` are read too) |
| Quarkus `application.properties` | `llm4s.providers.provider=x` | `llm4s.default-provider=x` (or `llm4s.defaultProvider`) |
| Environment | none: the library binds no variable to it | unchanged: bind your own, `llm4s.defaultProvider = ${?MY_VAR}` |

The library never bound an environment variable to this key, so no variable is renamed. The *samples* bind
`LLM4S_PROVIDER` in their own `application.conf`; that binding moved to `llm4s.defaultProvider` with the key.

**If you do not change it**, `llm4s.providers.provider = "x"` no longer selects anything:
`Llm4sConfig.defaultProvider()` and `defaultProviderName()` return
`No default provider configured under llm4s.defaultProvider. llm4s.providers.provider ('x') no longer names the default section: move it out of the providers block, as llm4s.defaultProvider = "x"`.
The string is also read as a section named `provider` that is not an object, so `providerConfigs()` holds a `Left`
under `provider`; the other sections load as before, and `Llm4sConfig.provider(ProviderName("x"))` still works.

No Scala method changed name: `Llm4sConfig.defaultProvider()` and `defaultProviderName()` read the new key.

**Also in #2806.** `org.llm4s.config.ConfigKeys` is removed: it held one constant, `ConfigKeys.EMBEDDING_MODEL`;
write `"EMBEDDING_MODEL"`. Each provider module's own `<Name>ConfigKeys` object is unchanged. The `llm4s.workspace`
block (`WORKSPACE_DIR`, `WORKSPACE_IMAGE`, `WORKSPACE_PORT`) is bound by `llm4s-workspace-client`'s `reference.conf`
instead of core's: nothing changes for an application with the workspace client on its classpath, its only reader;
one that read `llm4s.workspace.*` itself *without* that module binds the three variables in its own
`application.conf`.

### `Llm4sConfig` takes `ProviderName`, and `embeddings()` returns the config alone {#llm4sconfig-takes-providername-and-embeddings-returns-the-config-alone-2804}

Issue: [#2804](https://github.com/llm4s/llm4s/issues/2804).

Follows [`Llm4sConfig.providerConfigs()` returns each section's `Result`](#llm4sconfigproviderconfigs-returns-each-sections-result-providers-and-providersconfig-are-internal-2804).
The `ProviderConfigNewtypes` Scalafix rule ([Scalafix](../reference/scalafix#migration-rules)) rewrites a literal or `String` argument of `provider` and `listModels`.

```scala
import org.llm4s.types.ProviderModelTypes.ProviderName

// before
Llm4sConfig.provider("openai-main")
Llm4sConfig.listModels("openai-main")
// after
Llm4sConfig.provider(ProviderName("openai-main"))
Llm4sConfig.listModels(ProviderName("openai-main"))
```

`defaultProviderName()` already returned a `ProviderName`, so `defaultProviderName().flatMap(Llm4sConfig.provider)`
needs no conversion. The same holds for `Llm4sSettings`.

**`embeddings()`** returned `Result[(String, EmbeddingProviderConfig)]`, the provider id beside its config. The id is
now `EmbeddingProviderConfig.providerId`, so it returns `Result[EmbeddingProviderConfig]`, and
`EmbeddingClient.from` takes the config with no provider name:

```scala
// before
for {
  pair <- Llm4sConfig.embeddings()
  (provider, config) = pair
  client <- EmbeddingClient.from(provider, config)
} yield client

// after
for {
  config <- Llm4sConfig.embeddings()          // config.providerId is the canonical provider id
  client <- EmbeddingClient.from(config)
} yield client
```

| Before | After |
|---|---|
| `Llm4sConfig.embeddings().map(_._2)` | `Llm4sConfig.embeddings()` |
| `Llm4sConfig.embeddings().map(_._1)` | `Llm4sConfig.embeddings().map(_.providerId.asString)` |
| `EmbeddingClient.from("voyage", config)` | `EmbeddingClient.from(config.withProviderId(ProviderId("voyage")))`, or build the config with that id |
| `EmbeddingClient.from(provider, config, options)` | `EmbeddingClient.from(config, options)` |
| `RAGASFactory.fromConfigs(providerCfg, (provider, embeddingCfg))`, `basicFromConfigs` (`llm4s-rag`) | `RAGASFactory.fromConfigs(providerCfg, embeddingCfg)` |
| `ProviderTestConfig.loadEmbeddings(...)`: `Result[(String, EmbeddingProviderConfig)]` (`llm4s-provider-testkit`) | `Result[EmbeddingProviderConfig]` |

**`textEmbeddingModel()`** returned `Llm4sConfig.TextEmbeddingModelSettings(provider, modelName, dimensions)`, a
copy of `EmbeddingModelConfig` with a provider string. That type is removed; the method returns
`Result[EmbeddingModelConfig]` (`name`, `dimensions`), which is what an `EmbeddingRequest` takes:

```scala
// before
for {
  settings <- Llm4sConfig.textEmbeddingModel()
  model = EmbeddingModelConfig(settings.modelName, settings.dimensions)
} yield model
// after
Llm4sConfig.textEmbeddingModel()
// the provider, if you read settings.provider: Llm4sConfig.embeddings().map(_.providerId)
```

**`ProvidersConfigModel` is removed.** It was an object used as a namespace: it held `NamedProviderConfig` and
re-exported every newtype of `org.llm4s.types.ProviderModelTypes`, so each had two import paths.

| Before | After |
|---|---|
| `import org.llm4s.config.ProvidersConfigModel.NamedProviderConfig` | `import org.llm4s.config.NamedProviderConfig` |
| `import org.llm4s.config.ProvidersConfigModel.{ ProviderName, ProviderId, ModelName, BaseUrl, ApiKey }` | `import org.llm4s.types.ProviderModelTypes.{ ... }` |
| `import org.llm4s.config.ProvidersConfigModel.*` | `import org.llm4s.config.NamedProviderConfig` and `import org.llm4s.types.ProviderModelTypes.*` |
| `ProvidersConfigModel.NamedProviderConfig` in a signature | `NamedProviderConfig` |

A provider module's descriptor is the usual place this appears (`buildConfig(section: NamedProviderConfig, ...)`).

### `ProviderConfig` has no default members, and `EmbeddingProviderConfig` is typed {#providerconfig-has-no-default-members-and-embeddingproviderconfig-is-typed-2805}

Issue: [#2805](https://github.com/llm4s/llm4s/issues/2805).

The `ProviderConfigNewtypes` Scalafix rule ([Scalafix](../reference/scalafix#migration-rules)) wraps a provider config's named `model = "..."` argument and
`withModel("...")` in `ModelName(...)`; a model passed by position is left for the compiler to report.

**`ProviderConfig`, for callers:**

| Before | After |
|---|---|
| `config.model: String` | `config.model: ModelName`; `config.model.asString` for the string |
| `config.withModel("gpt-4o")` | `config.withModel(ModelName("gpt-4o"))` |
| `config.endpointUrl: Option[String]` | `Option[BaseUrl]`; `config.endpointUrl.map(_.asUrl)` |
| `config.withApiKeyProvider(keys): ProviderConfig` | `Result[ProviderConfig]`: `Llm4sConfig.provider(name).flatMap(_.withApiKeyProvider(keys))` |
| check `config.apiKeyProvider.isDefined` afterwards | not needed: a config that cannot take one returns a `ConfigurationError` |
| `OpenAIConfig(apiKey, "gpt-4o")`, and every other provider config's `apply` | `OpenAIConfig(apiKey, ModelName("gpt-4o"))`; `fromValues(...)` still takes the model as a `String` |
| `BedrockConfig(endpointUrl = Some("https://..."))` | `Some(BaseUrl("https://..."))`; `BedrockConfig.fromValues` still takes `Option[String]` |

On a concrete config the total setter remains: `openAIConfig.withApiKeyProvider(Some(keys)): OpenAIConfig` (and
`None` to go back to the key the config holds). Configs that authenticate without an API key (`OllamaConfig`,
`VertexAIConfig`, `BedrockConfig`, `JlamaConfig`) return
`Left(ConfigurationError("provider '<id>' takes no API key, so its config cannot take an ApiKeyProvider"))`;
they used to return themselves unchanged.

**`ProviderConfig`, for implementers** (a provider module, a test double): every member is now abstract. Add the six
that had defaults:

```scala
final case class AcmeConfig(
  apiKey: String,
  model: ModelName,                                   // was String
  baseUrl: String,
  contextWindow: Int,
  reserveCompletion: Int,
  timeouts: ProviderTimeouts = ProviderTimeouts.default,
  network: HttpNetworkSettings = HttpNetworkSettings.default,
  apiKeyProvider: Option[ApiKeyProvider] = None
) extends ProviderConfig:
  val providerId: ProviderId                                = ProviderId("acme")
  def endpointUrl: Option[BaseUrl]                          = Some(BaseUrl(baseUrl))   // was Option[String]
  def withModel(model: ModelName): AcmeConfig               = copy(model = model)      // was (String)
  def withTimeouts(timeouts: ProviderTimeouts): AcmeConfig  = copy(timeouts = timeouts)
  def withNetwork(network: HttpNetworkSettings): AcmeConfig = copy(network = network)
  def withApiKeyProvider(provider: ApiKeyProvider): Result[AcmeConfig] =
    Right(copy(apiKeyProvider = Some(provider)))
```

A config that cannot honour one says so rather than inheriting a no-op:

- no API key, or a client that reads the key once: `def apiKeyProvider = None` and
  `def withApiKeyProvider(p: ApiKeyProvider) = ProviderConfig.noApiKeyProvider(providerId)` (pass a second argument,
  e.g. `"reads its key once"`, for the reason);
- no request to time out and no connection to route (a model run in-process): `def timeouts = ProviderTimeouts.default`,
  `def withTimeouts(t: ProviderTimeouts) = this`, and the same for `network`.

**A section's setting its config does not take now fails the load** instead of being dropped:

- `llm4s.providers.<name>.timeouts: provider '<id>' takes no timeouts, so the block would be ignored - remove it`
- `llm4s.providers.<name>.http: provider '<id>' takes no proxy or TLS settings, so the block would be ignored - remove it`

Of the providers in this repository only `jlama` is affected: remove `timeouts { ... }` and `http { ... }` from a
`provider = "jlama"` section. The process-wide `llm4s.http` block (and so `HTTPS_PROXY`) is not an error for it.

**`ContextWindowResolver`** is final, `resolve` returns `ContextLimits(contextWindow, reserveCompletion)` instead of
`(Int, Int)`, `fallbackResolver` is `String => ContextLimits`, and the `logPrefix` parameter is gone:

```scala
// before
val (window, reserve) = resolver.resolve(Seq("acme"), model, 128000, 4096, _ => (128000, 4096), logPrefix = "Acme ")
// after
val limits = resolver.resolve(Seq("acme"), model, 128000, 4096, _ => ContextLimits(128000, 4096))
// limits.contextWindow, limits.reserveCompletion; or: val ContextLimits(window, reserve) = resolver.resolve(...)
```

**`EmbeddingProviderConfig`:**

```scala
// before
EmbeddingProviderConfig(baseUrl = "https://api.voyageai.com/v1", model = "voyage-3", apiKey = Secret(key))
EmbeddingProviderConfig("http://localhost:11434", "nomic-embed-text", Secret(""))      // a keyless provider

// after
EmbeddingProviderConfig(ProviderId("voyage"), BaseUrl("https://api.voyageai.com/v1"), ModelName("voyage-3"), Some(Secret(key)))
EmbeddingProviderConfig(ProviderId("ollama"), BaseUrl("http://localhost:11434"), ModelName("nomic-embed-text"))
```

| Before | After |
|---|---|
| `config.baseUrl: String`, `config.model: String` | `BaseUrl`, `ModelName`; `.asUrl`, `.asString` |
| `config.apiKey: Secret` (`Secret("")` when there is none) | `Option[Secret]` (`None` when there is none) |
| `config.withApiKey(secret)` | unchanged; `withApiKey(None)` clears it |
| `config.currentApiKey(): Result[Secret]` | `Result[Option[Secret]]`; a provider that requires a key turns `None` into its own error |
| `withBaseUrl(String)`, `withModel(String)` | `withBaseUrl(BaseUrl)`, `withModel(ModelName)` |
| `EmbeddingConfigSpec.resolveModel` / `resolveBaseUrl` / `resolveApiKey`: `Result[String]` / `Result[String]` / `Result[Secret]` | `Result[ModelName]` / `Result[BaseUrl]` / `Result[Option[Secret]]` |

An `EmbeddingProviderDescriptor` that overrides `buildConfig` passes its `id` as the config's `providerId`; the loader
sets it to the descriptor's canonical id in any case.

**Local encoders.** `LocalEmbeddingModels` keeps its package, `org.llm4s.llmconnect.config`, but ships in `llm4s-rag`
(with `ModelSelector`, its only user): add `llm4s-rag` if you used it from core alone.
`ModelDimensionRegistry.localDimension(model)` is `LocalEmbeddingModels.dimension(model)`;
`ModelDimensionRegistry.LocalProvider` is removed, and `ModelDimensionRegistry.getDimension("local", model)` no
longer answers from a built-in table: `local` is a provider id like any other, answered only by a registered
embedding provider of that id.

### The config-policy `prod` preset allows model generations {#the-config-policy-prod-preset-allows-model-generations-2885}

Issue: [#2885](https://github.com/llm4s/llm4s/issues/2885).

`ConfigPolicy.prodSafeDefaults` allowed only `openai/gpt-4o(-mini)`, `anthropic/claude-3-5-sonnet.*`,
`gemini/gemini-2.x` and `deepseek/deepseek-chat`, all retired or retiring, and capped OpenAI at 128000 and Anthropic at
200000 tokens, below today's 1M windows, so a production config on a current model failed it.

- **Models**: each allowed provider is limited to its vendor's current generations, `ConfigPolicy.ModelFamilies`
  (GPT-5 and GPT-6; Claude 5 and later, Opus and Sonnet from 4.6, Haiku 4.5; Gemini 3; `deepseek-chat` and
  `deepseek-reasoner`; any Azure deployment). `bedrock` is allowed, for the same Claude families. A config on a
  retired generation (`gpt-4o-mini`, `claude-3-5-sonnet-*`, `gemini-2.5-pro`) now fails with `[allowedModels]`:
  move it to a current model, or allow the model in your own policy with
  `withAllowedModelPatterns((ConfigPolicy.prodModelPatterns :+ "openai/gpt-4o-mini")*)`.
- **Caps**: openai and azure 1050000, anthropic and bedrock 1000000, gemini 1048576, deepseek 163840: the largest
  window among each provider's current models in the bundled metadata.
- **`EnvCheckPolicies`' `staging-balanced` preset** allows the OpenAI, Anthropic and Gemini families above by pattern,
  in place of four pinned names (`PolicyBuilder.allowedModelPatterns` is **added**).

### `Llm4sConfig.providerConfigs()` returns each section's `Result`; `providers()` and `ProvidersConfig` are internal {#llm4sconfigproviderconfigs-returns-each-sections-result-providers-and-providersconfig-are-internal-2804}

Issue: [#2804](https://github.com/llm4s/llm4s/issues/2804).

`Llm4sConfig` and `Llm4sSettings` (from `Llm4sConfig.from(config)`) are now one implementation: every `Llm4sConfig`
method calls the `Llm4sSettings` of the process-wide configuration. Both are `@Stable`, and so is
`Llm4sConfig.from`, the entry point at the application edge, although it takes a Typesafe `Config`.

**`providerConfigs()`** returned `Result[(Map[ProviderName, LLMError], Map[ProviderName, ProviderConfig])]`. It
returns `Result[Map[ProviderName, Result[ProviderConfig]]]`: each section's config, or the error loading it, under
its name.

```scala
// before
Llm4sConfig.providerConfigs().map { case (errors, configs) =>
  errors.foreach((name, err) => println(s"${name.asName}: ${err.formatted}"))
  configs.get(ProviderName("openai-main"))
}

// after
Llm4sConfig.providerConfigs().map { sections =>
  sections.foreach {
    case (name, Left(err)) => println(s"${name.asName}: ${err.formatted}")
    case _                 => ()
  }
  sections.get(ProviderName("openai-main")).flatMap(_.toOption)
}
// the two maps, if you still want them:
//   sections.collect { case (name, Left(err)) => name -> err }
//   sections.collect { case (name, Right(config)) => name -> config }
```

**Removed from the public API** (none had a caller outside llm4s-core's own tests):

| Removed | Use |
|---|---|
| `Llm4sConfig.providers()`, `Llm4sSettings.providers()` | `providerConfigs()`, which reports each section separately |
| `ProvidersConfigModel.ProvidersConfig` | internal now; read sections with `provider(name)` or `providerConfigs()` |
| `Llm4sConfig.providerConfigs(map)` | internal now (it also ignored `llm4s.http`); put the section in configuration and call `provider(name)` |

**`modelRegistryConfig()`** used to answer "the bundled registry" whenever it could not read `llm4s.modelRegistry`.
A configuration that cannot be read, or a `resourcePath`, `filePath` or `url` that is not a string, is now a
`Left(ConfigurationError)` naming the key.

**`toString`**: `NamedProviderConfig.toString` shows its base URL without userinfo, query or fragment
(`https://***@host/v1`). Do not parse it.

### The legacy embedding provider selector is removed {#the-legacy-embedding-provider-selector-is-removed}

Embeddings are selected by `EMBEDDING_MODEL` (`llm4s.embeddings.model`) alone, as `provider/model`. The older form,
`EMBEDDING_PROVIDER` (`llm4s.embeddings.provider`) naming only the provider, is no longer bound or read:

```bash
# before
EMBEDDING_PROVIDER=openai
OPENAI_EMBEDDING_MODEL=text-embedding-3-small

# after
EMBEDDING_MODEL=openai/text-embedding-3-small
```

In HOCON, replace `llm4s.embeddings.provider = "openai"` with
`llm4s.embeddings.model = "openai/text-embedding-3-small"`. A configuration that still sets
`llm4s.embeddings.provider` and no model fails to load with
`llm4s.embeddings.provider ('openai') is no longer read: set EMBEDDING_MODEL (llm4s.embeddings.model) to provider/model, e.g. openai/<model>, and remove llm4s.embeddings.provider`;
one that sets only the `EMBEDDING_PROVIDER` variable gets `Missing embedding config: set EMBEDDING_MODEL ...`.
`ConfigKeys.EMBEDDING_PROVIDER` is removed. The model now always comes from `EMBEDDING_MODEL`, so the per-provider
model settings only the provider-only form read are removed too ([#2835](https://github.com/llm4s/llm4s/issues/2835)):

| Before | After |
|---|---|
| `llm4s.embeddings.<id>.model = "m"` | `llm4s.embeddings.model = "<id>/m"` (`EMBEDDING_MODEL=<id>/m`). A block that still sets `model` fails to load: ``llm4s.embeddings.openai.model ('m') is no longer read: set EMBEDDING_MODEL (llm4s.embeddings.model) to openai/<model>, e.g. openai/m, and remove llm4s.embeddings.openai.model`` |
| `OPENAI_EMBEDDING_MODEL`, `OLLAMA_EMBEDDING_MODEL`, `VOYAGE_EMBEDDING_MODEL`, `JINA_EMBEDDING_MODEL`, `COHERE_EMBEDDING_MODEL` | not bound or read: put the model in `EMBEDDING_MODEL` |
| `OpenAIConfigKeys.OPENAI_EMBEDDING_MODEL` and the `*_EMBEDDING_MODEL` constants of `OllamaConfigKeys`, `VoyageConfigKeys`, `JinaConfigKeys` and `CohereEmbeddingConfigKeys` | removed |
| `EmbeddingConfigSpec(modelEnv = Some("ACME_EMBEDDING_MODEL"))`, `withModelEnv` | removed: drop the argument, and the `model = ${?ACME_EMBEDDING_MODEL}` line from the module's `reference.conf` |
| `EmbeddingProviderSection(model = ...)`, `section.model`, `withModel` | removed: a descriptor's model is `context.modelOverride`, else `configSpec.defaultModel` |
| `EmbeddingConfigSpec.resolveModel(id, section, modelOverride, spec)` | `resolveModel(id, modelOverride, spec)` |

`EmbeddingConfigSpec.defaultModel` stays: `llm4s-rag` uses it for a provider chosen without a model
(`RAGConfig().withEmbeddings("ollama")`).

## Observability and tracing {#group-observability-and-tracing}

### A tracing backend declares its aliases, and `Tracing.create` is removed {#a-tracing-backend-declares-its-aliases-and-tracingcreate-is-removed-2799}

Issue: [#2799](https://github.com/llm4s/llm4s/issues/2799).

**`Tracing.create` is removed.** It returned `NoOpTracing`, with the reason only in the log, when the configured
backend was missing or could not start. `Tracing.fromSettings` returns that reason, and is the only factory:

| Before | After |
|---|---|
| `Tracing.create(settings)` | `Tracing.fromSettings(settings)`, a `Result[Tracing]`; in a `for`, `tracer <- Tracing.fromSettings(settings)` |
| `Llm4sConfig.tracing().map(Tracing.create)` | `Llm4sConfig.tracing().flatMap(Tracing.fromSettings)` |
| the old fallback, kept on purpose | `Tracing.fromSettings(settings).getOrElse(new NoOpTracing())`, logging the error first if you want it logged |

**The `otel` alias belongs to its backend.** Core's mode parser named a backend (`"otel"` meant
`Named("opentelemetry")`). A `TracingBackend` now declares its own `aliases`, and `llm4s-observability-otel` declares
`otel`. Nothing changes for an application that sets `TRACING_MODE=otel` and loads its settings with
`Llm4sConfig.tracing()`: with `llm4s-observability-otel` on the classpath the settings still carry
`TracingMode.Named("opentelemetry")` and the `llm4s.tracing.opentelemetry` block, because `Llm4sConfig.tracing()`
replaces an alias by its backend's mode before it reads the block. What changes:

- `TracingMode.fromString("otel")` returns `Named("otel")`. Code that compared it with `Named("opentelemetry")` should
  compare the mode of the loaded `TracingSettings`, or use `"opentelemetry"`.
- Without `llm4s-observability-otel` on the classpath, `Llm4sConfig.tracing()` with `TRACING_MODE=otel` gives
  `Named("otel")` with empty extras, and `Tracing.fromSettings` fails naming the artifact to add, as before.
- **A shaded jar that registers the backend explicitly must use the full name.** With no services files,
  `Llm4sConfig.tracing()` cannot see the backend, so it cannot replace the alias, and
  `Tracing.fromSettings(settings, TracingBackends.of(new OpenTelemetryTracingBackend))` would start the backend on its
  defaults. Set `TRACING_MODE=opentelemetry` there.

A backend of your own with more than one name overrides `aliases`:

```scala
final class DatadogTracingBackend extends TracingBackend:
  val mode: TracingMode             = TracingMode.Named("datadog")
  override val aliases: Set[String] = Set("dd")
  def create(settings: TracingSettings): Result[Tracing] = ???
```

**`TracingBackends.find` returns `Result[Option[TracingBackend]]`.** `Right(None)` is "no backend answers to this
name"; a `Left` is a `ConfigurationError` naming two that do. Explicit registration still replaces by mode
(`withBackend`, a later argument of `TracingBackends.of`). Two *discovered* backends for one mode used to resolve to
the later one on the classpath; they are now that error, from `find`, `Tracing.fromSettings` and
`Llm4sConfig.tracing()`, as are two backends that share an alias or one whose alias is another's mode. Remove one
from the classpath, or pass the one you want in a `TracingBackends.of(...)`.

### `ProviderExchange` and `ProviderExchangeRecorder` {#providerexchange-and-providerexchangerecorder-2809}

Issue: [#2809](https://github.com/llm4s/llm4s/issues/2809).

For a sink of your own:

- `exchange.provider` is a `ProviderId`: `exchange.provider.asString` for the text.
- `exchange.duration` is still there, computed from `startedAt` and `completedAt`; `withDuration` is gone, and
  `ProviderExchange.apply` takes no `duration`. Its required values come first and `model`, `requestId`,
  `correlationId`, `responseBody` and `errorMessage` default to `None`.
- `ProviderExchangeLogging.enabled(sink)` is `ProviderExchangeLogging.Enabled(sink)`.

For a provider client:

```scala
// before
ProviderExchangeRecorder.record(
  exchangeLogging = options.exchangeLogging,
  provider = providerName,
  model = Some(config.model),
  startedAt = startedAt,
  requestBody = requestText,
  responseBody = Some(responseText),
  result = result
)

// after
ProviderExchangeRecorder.record(
  options.exchangeLogging,
  ProviderExchangeCall(
    provider = ProviderId(providerName),
    startedAt = startedAt,
    requestBody = requestText,
    model = Some(config.model),
    responseBody = Some(responseText)
  ),
  result
)
```

The `clock` and `idGenerator` parameters were test seams and are no longer public. The JSONL file is unchanged.

### An agent run's trace and metrics report one status {#an-agent-runs-trace-and-metrics-report-one-status-2829}

Issue: [#2829](https://github.com/llm4s/llm4s/issues/2829).

`llm4s.agent.runs.ended` and `llm4s.agent.run.duration` took their `status` label from the runtime's terminal event, so a
guardrail block counted as `failed` and a turn that hit a limit as `completed`, while the run's trace reported `blocked`,
`step_limit_reached` and `token_limit_reached`. Both now report one status, a `TraceEvent.RunStatus`.

| `status` label before | After |
|---|---|
| `failed`, for a guardrail block | `blocked` |
| `completed`, for a turn that reached `withMaxSteps` | `step_limit_reached` |
| `completed`, for a turn that reached `RunBudgets.maxTokens` | `token_limit_reached` |
| `completed`, for an answer cut off at the output limit | `truncated` |

- **Check alerts and dashboards on `status="failed"` and `status="completed"`.** A failure-rate alert no longer fires on
  guardrail blocks; add `status="blocked"` if it should. A completion rate no longer counts limited or cut-off turns.
- No label names the guardrail: that is the trace's `blocked_by`. A graph that is not an agent turn still ends
  `completed`, `suspended`, `failed`, `cancelled` or `timed_out`.

`TraceEvent.AgentRunEnded` changes with it:

| Before | After |
|---|---|
| `status: String` (`"completed"`, ..., `"blocked:<guardrail>"`) | `status: TraceEvent.RunStatus`. `status.name` is the old string, except that a block is `"blocked"` and `blockedBy` is `Some(guardrail)` |
| `Set("failed", "cancelled", "timed_out").contains(e.status)` | `e.status.isError` |
| `TraceEvent.AgentRunEnded(thread, run, agent, "completed", messages, usage)` | `TraceEvent.AgentRunEnded(thread, run, agent, TraceEvent.RunStatus.Completed, messages, usage)` |
| `agent`: the agent active when the run ended | `agent`: the run's root agent. `activeAgent`: the agent active when it ended |

- The `invoke_agent <agent>` span (OpenTelemetry) and observation (Langfuse) of a run that handed off is named after the
  agent the run was started on, with the agent active at the end as `active_agent`. A query that groups runs by span name
  or `gen_ai.agent.name` now files such a run under its root agent.
- In `toJson`, Langfuse's metadata, OpenTelemetry's `status` attribute and `TraceCollector`, a blocked run's `status` is
  `blocked` and the guardrail is `blocked_by`. A filter on a `status` starting `blocked:` matches nothing from this
  version on.
- `AgentRunEnded` has fourteen fields: match `case e: TraceEvent.AgentRunEnded` and read its fields.
- An agent's `chat <model>` span has the model call's duration, where it was a point at the call's end: a query on
  span duration now sees model calls. The durable `AgentEvents.ModelCallCompleted` gains `duration: FiniteDuration`
  (stored in milliseconds; zero for usage recorded without a call and in an event stored before), so a positional
  pattern on it takes an eleventh binder, which the `PositionalPatternsGainFields` Scalafix rule adds: match
  `case AgentEvents.ModelCallCompleted(m)` and read its fields.

### `TraceEvent` carries an error as it is, and `AgentInitialized` is removed {#traceevent-carries-an-error-as-it-is-and-agentinitialized-is-removed-2800}

Issue: [#2800](https://github.com/llm4s/llm4s/issues/2800).

`ErrorOccurred` held a `Throwable`, but an `LLMError` is not one, so the library wrapped each in
`new RuntimeException(error.message)`: a backend reported `RuntimeException` as the type, with a stack trace of the
tracing code. The event now holds the error's `message`, its `errorType` and an optional `cause`.

| Before | After |
|---|---|
| `TraceEvent.ErrorOccurred(throwable, context)` | `TraceEvent.ErrorOccurred.of(throwable, context)` |
| `TraceEvent.ErrorOccurred(new RuntimeException(error.message), context, errorType = Some(...))` | `TraceEvent.ErrorOccurred.of(error, context)` for an `LLMError` |
| `tracing.traceError(new RuntimeException(error.formatted))` | `tracing.traceError(error, context)` |
| `e.error.getMessage`, `e.error.getClass.getSimpleName` | `e.message`, `e.errorType` |
| `e.error` | `e.cause`: `Some` for an error built from a `Throwable`, `None` for an `LLMError` |
| `e.errorType: Option[String]` | `e.errorType: String` |
| `e.withError(throwable)` | `e.withMessage(...)`, `withErrorType(...)`, `withCause(throwable)` |
| `TraceEvent.AgentInitialized(query, tools)` | Removed: nothing in the library emitted it. Trace your own with `TraceEvent.CustomEvent(name, data)` |
| `TraceEvent.ImageGenerationCompleted(model, provider, operation, ...)`, `provider: String` | `TraceEvent.ImageGenerationCompleted(model, operation, ..., provider = Some(ProviderId("openai")))`. `provider: Option[ProviderId]` is the last field |
| `case TraceEvent.ToolExecuted(name, _, _, _, _, _)` | `case e: TraceEvent.ToolExecuted => e.name` |

- **The recorded type of a library error changes.** The errors `TracingLLMClient`, `EmbeddingClient` and an agent run
  trace are `LLMError`s: `error_type` (Langfuse metadata, `TraceCollector`, the console) and OpenTelemetry's
  `error.type` on an `Error` span are now the error's own type, such as `RateLimitError` or `NodeFailed`, where they
  were `RuntimeException`. They carry no stack trace: Langfuse's `stack_trace` is empty and OpenTelemetry records no
  `exception` event for them. An error traced from a `Throwable` is recorded as before.
- An exception without a message has the message `""`, where it was `null`.
- `ErrorOccurred.of(throwable, context)` reads the exception's message when the event is built, so
  `traceError(throwable)` reads it even into a `NoOpTracing`.
- Langfuse no longer creates the `LLM4S Agent Run` trace `AgentInitialized` produced, and OpenTelemetry no longer the
  span of that name; an agent run's trace comes from `AgentRunEnded`.
- Events are growth-safe to build (`apply` and the `with*` setters) but a positional pattern names every field, so it
  stops compiling when one is added: match by type. The scalafix rule `PositionalPatternsGainFields` no longer pads a
  positional `ErrorOccurred` pattern, because its first field changed type.

### `ReliableClient`'s metrics are generic metrics {#reliableclients-metrics-are-generic-metrics-2801}

Issue: [#2801](https://github.com/llm4s/llm4s/issues/2801).

`MetricsCollector` had three methods with no-op defaults that only `ReliableClient` called: `recordRetryAttempt`,
`recordCircuitBreakerTransition` and `recordError`. A backend that did not override them dropped them silently, and
`PrometheusMetrics` did not. They are removed. `ReliableClient` records three counters declared in
`org.llm4s.reliability.ReliabilityMetrics` through `MetricsCollector.increment`, which every backend that exports
generic metrics already implements.

| Before | After |
|---|---|
| `override def recordRetryAttempt(provider, attemptNumber)` | In `increment`: `case (ReliabilityMetrics.Retries, Seq(provider))` |
| `override def recordCircuitBreakerTransition(provider, newState)` | In `increment`: `case (ReliabilityMetrics.CircuitBreakerTransitions, Seq(provider, state))` |
| `override def recordError(errorKind, provider)` | In `increment`: `case (ReliabilityMetrics.Errors, Seq(provider, errorType))` |
| `collector.recordRetryAttempt("openai", 1)` | `collector.increment(ReliabilityMetrics.Retries, Seq("openai"))` |

```scala
override def increment(metric: Metric.Counter, labelValues: Seq[String], amount: Double): Unit =
  (metric, labelValues) match {
    case (ReliabilityMetrics.CircuitBreakerTransitions, Seq(provider, state)) => alert(provider, state)
    case _                                                                    => ()
  }
```

- **Prometheus gains three series**: `llm4s_retries_total{provider}`,
  `llm4s_circuit_breaker_transitions_total{provider,state}` and `llm4s_reliability_errors_total{provider,error_type}`.
  Nothing else changes there.
- **Micrometer keeps its meters** (`llm4s.retries`, `llm4s.circuit.breaker.transitions`, `llm4s.reliability.errors`)
  and their tags. Their values now pass through the generic label guard: a provider is capped at
  `MetricsCollector.MaxLabelValues` (256) distinct values per meter, not the collector's 64, and `state` is one of
  `open`, `closed` and `half-open`, which `ReliableClient` passes from `CircuitState`. `MicrometerMetrics.Names.Retries`,
  `CircuitBreakerTransitions` and `ReliabilityErrors` are no longer constant expressions.
- The retry's attempt number is no longer passed: no backend recorded it. `error_type` arrives as its label
  (`rate_limit`, `timeout`, ...; `ReliabilityMetrics.errorTypeLabel`), not as an `ErrorKind`.

### `Tracing` has one abstract method {#tracing-has-one-abstract-method-2799}

Issue: [#2799](https://github.com/llm4s/llm4s/issues/2799).

`Tracing` declared five abstract methods, four of them wrappers every backend re-implemented. `TracingComposer.filter`
and `transform` forwarded those four to the wrapped tracer untouched, so a filter or a redacting transform did not
apply to `traceToolCall`, `traceError`, `traceCompletion` or `traceTokenUsage`. Now `traceEvent(event: TraceEvent)` is
the only abstract method and the others are `final`: each builds its event and passes it to `traceEvent`.

| Before | After |
|---|---|
| A `Tracing` overriding `traceToolCall`, `traceError`, `traceCompletion`, `traceTokenUsage` | Delete the four overrides. What they did belongs in `traceEvent`, matching `TraceEvent.ToolExecuted`, `ErrorOccurred`, `CompletionReceived` or `TokenUsageRecorded` |
| `tracing.traceToolCall(name, input, output)` (recorded zero duration and `success = true`) | `tracing.traceToolCall(name, input, output, duration, success)` |
| `tracing.shutdown()` | `tracing.close()`; `Tracing` is `AutoCloseable`. A backend overriding `shutdown()` overrides `close()` |
| `class X extends TracingComposer`, or `TracingComposer` as a type | The `TracingComposer` object: `TracingComposer.combine` / `filter` / `transform` |
| `TRACING_MODE=print` | `TRACING_MODE=console` |

- A filter or transform that let those four calls through unchanged now sees them. A predicate written for
  `traceEvent` calls only may start dropping tool calls, errors, completions and token usage: check it.
- `TraceCollectorTracing` stored the four calls as spans of their own shape (`tool:<name>`, `llm:<model>`,
  `tokens:<operation>`, `error`). They are now the spans their events become, as `traceEvent` always made them: named
  by event type (`tool_executed`, `completion_received`, `token_usage_recorded`, `error_occurred`), a completion's span
  holding `content` where the old one held `content_length`, and a tool call's `duration_ms` and `success`.
- A composed tracer's `close()` closes every tracer it wraps, whatever an earlier one throws.
- Spring Boot: the `llm4sTracing` bean's destroy method is `close`.

### Langfuse traces are private and name the run's user {#langfuse-traces-are-private-and-name-the-runs-user-2828}

Issue: [#2828](https://github.com/llm4s/llm4s/issues/2828).

`LangfuseTracing` created every trace with `public: true` and `userId: "llm4s-user"`. Langfuse serves a public trace
to anyone holding its URL, without signing in, and an agent run's trace holds the turn's messages. Traces are now
created `public: false`, and nothing is hard-coded as the user.

- **Shared links stop working for new traces.** If you relied on opening a trace's URL without signing in, set
  `llm4s.tracing.langfuse.public = true` in `application.conf` (`LangfuseConfig.publicTraces`, or
  `publicTraces = true` on `new LangfuseTracing(...)`). Traces already sent stay as they are: make one private in
  Langfuse's UI, or delete it.
- **`userId` is the run's.** The agent's tracing sets the new `TraceEvent.AgentRunEnded.userId` from
  `RunConfig.principal`, and Langfuse receives it as the trace's `userId`; a run without a principal sends none. A
  dashboard filtered on the user `llm4s-user` matches nothing from this version on.
- `AgentRunEnded` gains the field `userId` (it has fourteen fields in all), so a positional pattern on it no longer
  compiles: match `case e: TraceEvent.AgentRunEnded` and read its fields. `LangfuseConfig`'s `toString` and equality include `publicTraces`.

### The Langfuse backend sends OpenTelemetry spans {#the-langfuse-backend-sends-opentelemetry-spans-2883}

Issue: [#2883](https://github.com/llm4s/llm4s/issues/2883).

Langfuse removed its legacy batch ingestion API, `POST /api/public/ingestion`, from Langfuse Cloud on 2026-11-16, and a
self-hosted Langfuse v4 in `events_only` mode rejects it. The `langfuse` tracing mode now sends OTLP/HTTP JSON to
Langfuse's OpenTelemetry endpoint, `<url>/api/public/otel/v1/traces`, with `x-langfuse-ingestion-version: 4`; each
trace, span, generation and event it sent is a span whose `langfuse.*` attributes carry the same fields. The mode,
the `llm4s.tracing.langfuse.*` keys and the `LANGFUSE_*` variables are unchanged.

- **`LANGFUSE_URL` is the host.** `LangfuseConfig.DEFAULT_URL` is `https://cloud.langfuse.com`, was
  `https://cloud.langfuse.com/api/public/ingestion`. A URL that still ends in `/api/public/ingestion` keeps working:
  it is read as the host it is on. A self-hosted Langfuse must be v3.22 or later, which has the OTel endpoint.
- **An unplaced run's trace id.** A run traced without a placement (a hand-built `AgentRunEnded`) was the trace whose
  id is the run id; OTLP trace ids are 32 hex digits, so it is now the trace `TraceContext.rootFor(runId).traceId`.
  The run id stays in the trace's `run_id` metadata. Any other event without a placement is a trace of its own, as
  before. A run's trace now has a root span (`LLM4S Agent Run`) with its messages under it.
- **`LangfuseBatchSender`** has `sendTraces(request: ujson.Obj, config)`, an OTLP `ExportTraceServiceRequest`, and
  `sendScores(scores: Seq[ujson.Obj], config)`, posted to `/api/public/scores`; `sendBatch(events, config)` and
  `DefaultLangfuseBatchSender.normalizeIngestionUrl` are removed. A `LangfuseTracing` subclass that overrode
  `sendBatch(events: Seq[ujson.Obj])` overrides `sendBatch(request: ujson.Obj)`, the export.
- **`RAGASLangfuseObserver.logEvaluation(result, traceId)`** scores the trace with that id. To add its
  `Evaluation Details` span to the trace too, the id must be an OpenTelemetry trace id (32 hex digits), as every trace
  llm4s sends now has; any other id gets the scores alone, with a warning.
- Message spans no longer carry `tags` (Langfuse observations have none; the trace keeps `llm4s`, `agent`,
  `conversation`), and a model call's `usage` no longer has `unit: TOKENS`.

## Security {#group-security}

### `Secret` or `Secret.token`: which one stays registered {#secret-or-secrettoken-which-one-stays-registered-2824}

Issue: [#2824](https://github.com/llm4s/llm4s/issues/2824).

Nothing changed here; the contract is now written down, on `Secret` and in
[Security best practices](../guide/patterns/security-best-practices#api-keys). Creating a `Secret` registers its value
process-wide for exact-match scrubbing. `Secret(value)` is a configured credential and is never evicted;
`Secret.token(value)` may be evicted once the registry holds more than 4096 values; a value under 8 characters is not
registered; nothing can be forgotten on request.

If your application creates a `Secret(...)` per tenant, per user or per request, change those to `Secret.token(...)`:
each distinct `Secret(...)` is held, and matched against every scrubbed text, for the life of the process. llm4s logs
one warning, naming this cause, when the registry passes 4096 values.

### `NetworkSecurity` returns the addresses it vetted, and a refusal is not retryable {#networksecurity-returns-the-addresses-it-vetted-and-a-refusal-is-not-retryable-2826}

Issue: [#2826](https://github.com/llm4s/llm4s/issues/2826).

`NetworkSecurity.validateUrl` and `validateHostname` return `Result[Seq[InetAddress]]`, the addresses the host
resolved to and that passed the check, in place of `Result[Unit]`. A caller that only asks "is it allowed" is
unchanged (`.isRight`, a `for` that discards the value); a caller that connects can now connect to one of those
addresses, which is what closes DNS rebinding. (`NetworkSecurity` is also in `org.llm4s.security` now, not
`org.llm4s.core.safety`: see [#2821](0-6-0-to-0-7-0#result-helpers-and-conversions-move-and-errormapper-is-removed-2821).)

A refusal - a blocked host name or address, a protocol that is not allowed, a URL that cannot be parsed - is now a
`ValidationError` (field `url` or `hostname`), which is not recoverable, where it was a
`NetworkError(_, None, "ssrf-protection")`, which retry logic treats as retryable. A host name that does not resolve
is still a `NetworkError`; its `endpoint` is now the host name.

| Before | After |
|---|---|
| `case Left(e: NetworkError) if e.endpoint == "ssrf-protection"` | `case Left(e: ValidationError)` |
| `validateUrl(url, additionalBlockedHostnames = hosts)` | `validateUrl(url, hosts, Set("http", "https"))` |
| `validateUrl(url, allowedProtocols = protocols)` | `validateUrl(url, Set.empty, protocols)` |
| `NetworkSecurity.validateIP(ip)` | `NetworkSecurity.isBlockedIP(InetAddress.getByName(ip))`, or `validateHostname(ip)` |
| `NetworkSecurity.DefaultBlockedHostnames` | private; ask `NetworkSecurity.isBlockedHostname(host)` |

`validateUrl`, `validateHostname` and `isBlockedHostname` no longer have default arguments: each has a one-argument
form and a form taking every argument. `validateIP` is removed: it resolved host names, so it was never a check of
an IP address alone.

`llm4s-rag`'s `UrlPolicy` is unchanged: it still reports a refusal as a `NetworkError`.

### `RegexSafetyManager` returns `Result` {#regexsafetymanager-returns-result-2825}

Issue: [#2825](https://github.com/llm4s/llm4s/issues/2825).

`RegexSafetyManager.safeCompile` and `safeFind` (`org.llm4s.security`) return `Result`, not `Either[String, _]`: a
refusal is a `ValidationError` for the field `pattern` or `input`, and the text that was the `Left` is in its
`message` after `Invalid pattern: ` or `Invalid input: `.

```scala
RegexSafetyManager.safeCompile(userPattern) match
  case Right(pattern) => RegexSafetyManager.safeFind(pattern, text) // Result[Boolean]
  case Left(error)    => refuse(error.message)                      // was: case Left(reason) => refuse(reason)
```

- **`safeFind` takes no `maxSteps`.** The budget is the documented 10000000 character accesses.
- **Removed, with no caller in llm4s:** `safeMatches` (anchor the pattern with `^...$` and use `safeFind`),
  `compileLiteralCaseInsensitive` (`compileLiteral(text, Pattern.CASE_INSENSITIVE)`), `replaceAllLiteral` and
  `replaceFirstLiteral` (`String.replace`, or `compileLiteral(text).matcher(input).replaceFirst(Matcher.quoteReplacement(r))`),
  and the `RegexComplexityException` class, which never escaped the object.
- **A quantified alternation compiles.** `safeCompile`, and so `RegexValidator("...")` and a `FileBackend`'s `grep`,
  refused every `(x|y)+` and `(x|y)*`, such as `(foo|bar)+` and `^(GET|POST)+$`. They now refuse only one whose
  alternatives overlap, such as `(a|ab)*`, as documented. A pattern your application relied on being refused may
  now run, within the step budget.

### `SecretPatterns` is in `llm4s-agent` {#secretpatterns-is-in-llm4s-agent-2824}

Issue: [#2824](https://github.com/llm4s/llm4s/issues/2824).

`SecretPatterns`, with `SecretType` and `SecretMatch`, moved from `org.llm4s.util` in `llm4s-core` to
`org.llm4s.agent.guardrails.patterns` in `llm4s-agent`, beside `PIIPatterns` and its one consumer,
`SecretLeakGuardrail`. Change the import; there is no forwarder:

```scala
import org.llm4s.agent.guardrails.patterns.SecretPatterns            // was org.llm4s.util.SecretPatterns
import org.llm4s.agent.guardrails.patterns.SecretPatterns.SecretType
```

- **`SecretType` is open.** It was sealed, so `SecretLeakGuardrail(secretTypes)` could only choose among the built-in
  types. `new SecretType(name, pattern, placeholder)` adds a credential format of your own. A `match` over the
  built-in case objects now needs a `case _`.
- **Group 1 of a pattern is the secret.** `SecretType.JwtToken.pattern` now has a capturing group, and its whole match
  can start before the token. Code that applied `secretType.pattern` itself reads group 1 when the pattern has one,
  or calls `secretType.findAll(text)` or the new `secretType.redact(text)`.
- **`SecretType.PrivateKeyPem` matches the whole key**, from `-----BEGIN ... PRIVATE KEY-----` through
  `-----END ... PRIVATE KEY-----`, not the header line: `SecretMatch.value` is the block, and `redactAll` leaves no
  key body behind.
- **`SecretType.OpenAIKey` and `AnthropicKey` match keys holding `-` and `_`** (`sk-proj-...`, `sk-svcacct-...`,
  `sk-admin-...`, `sk-ant-...`), which they cut short or missed.
- **Removed:** `SecretPatterns.redactAllWithPlaceholder` (fold `secretType.findAll` over the text for a placeholder of
  your own), and `SecretMatch.withSecretType`, `withValue`, `withStartIndex` and `withEndIndex`: a match is a result,
  built with `SecretMatch(secretType, value, startIndex, endIndex)`.

## Speech and image {#group-speech-and-image}

### Image metrics are `ImageMetrics` in `llm4s-image` {#image-metrics-are-imagemetrics-in-llm4s-image-2801}

Issue: [#2801](https://github.com/llm4s/llm4s/issues/2801).

`MetricsCollector.observeImageGeneration` and `recordImageGenerationCost` are removed: image generation lives in
`llm4s-image`, and its metrics are now declared there, as `ImageMetrics`, and recorded through the collector's
generic `increment` and `observe`, the way `ReliabilityMetrics` are.

**Nothing changes on a dashboard.** Every image series keeps its name, type, labels and buckets in both
`llm4s-observability-prometheus` and `llm4s-observability-micrometer` (`llm4s_image_generations_total`,
`llm4s_images_generated_total`, `llm4s_image_generation_duration_seconds`, `llm4s_image_generation_cost_usd_total`,
`llm4s_image_generation_errors_total`), and a failed image generation still counts in `llm4s_errors_total`. Three
things differ that are not a series' identity: the Micrometer duration meter's description gains " in seconds", the
Prometheus duration `_sum` is exact to the nanosecond where it was to the millisecond, and the Micrometer collector no
longer maps an unknown `operation` to `other` (the instrumented client only sends `generate` and `edit`).

**A collector of your own** that overrode the two methods no longer compiles. Image generation reaches it through
the generic methods; match on the metric:

```scala
import org.llm4s.imagegeneration.ImageMetrics

override def increment(metric: Metric.Counter, labelValues: Seq[String], amount: Double): Unit = metric match
  case ImageMetrics.Generations     => () // labelValues: provider, model, operation, status
  case ImageMetrics.ImagesGenerated => () // provider, model; amount is the number of images
  case ImageMetrics.CostUsd         => () // provider, model; amount is the cost in USD
  case ImageMetrics.Errors          => () // provider, model, operation, error_type
  case _                            => ()

override def observe(metric: Metric.Timer, labelValues: Seq[String], duration: FiniteDuration): Unit =
  if metric == ImageMetrics.Duration then () // provider, model, operation
```

A collector that implements the three generic methods for every `Metric`, as the two shipped backends do, needs no
image code at all.

| Before | After |
|---|---|
| `MicrometerMetrics.Names.ImageGenerations` | `ImageMetrics.Generations.name` |
| `MicrometerMetrics.Names.ImagesGenerated` | `ImageMetrics.ImagesGenerated.name` |
| `MicrometerMetrics.Names.ImageGenerationDuration` | `ImageMetrics.Duration.name` |
| `MicrometerMetrics.Names.ImageGenerationCostUsd` | `ImageMetrics.CostUsd.name` |
| `MicrometerMetrics.Names.ImageGenerationErrors` | `ImageMetrics.Errors.name` |

`MetricsCollector.Errors` is new: the failed-operations counter (`llm4s_errors_total`) as a `Metric`, so that a module
of your own can add its failed operations to it with
`metrics.increment(MetricsCollector.Errors, Seq(provider, errorType))`. A backend of your own that keeps that count in
a meter of its own should record this metric into it.

### The Hugging Face image client calls Inference Providers {#the-hugging-face-image-client-calls-inference-providers-2832}

Issue: [#2832](https://github.com/llm4s/llm4s/issues/2832).

Hugging Face retired the serverless Inference API at `api-inference.huggingface.co`, which `HuggingFaceClient` posted
to; it now posts to Hugging Face's own `hf-inference` provider on the
[Inference Providers router](https://huggingface.co/docs/inference-providers/tasks/text-to-image),
`https://router.huggingface.co/hf-inference/models/<model>`, in the format that page documents.

- **The default model** is `stabilityai/stable-diffusion-3-medium-diffusers` (was `stabilityai/stable-diffusion-xl-base-1.0`,
  which `hf-inference` does not serve): the text-to-image model the Hub lists for `hf-inference`. A model only
  third-party providers serve does not work with this client.
- **The token** needs the "Make calls to Inference Providers" permission.
- **`HuggingFaceConfig`** gains a last field, `baseUrl` (default `HuggingFaceConfig.DefaultBaseUrl`), for a proxy or a
  test server; a pattern match on its three fields no longer compiles.
- **`Parameters`** (the request body's `parameters`) names its steps field `num_inference_steps`, as the API does,
  where it was `inferenceSteps`, which the API never read; it gains `width` and `height`, from
  `ImageGenerationOptions.size` (none for `ImageSize.Auto`). An absent optional parameter is left out of the body.
- **`health()`** asks the Hub whether `hf-inference` serves the model
  (`GET https://huggingface.co/api/models/<model>?expand[]=inferenceProviderMapping`): `Healthy` when it does, live;
  `Degraded` otherwise.

| Before | After |
|---|---|
| `Parameters(guidance_scale, inferenceSteps, negative_prompt, seed)` | `Parameters(guidance_scale, num_inference_steps, negative_prompt, width, height, seed)` |
| `HuggingFaceConfig(apiKey, model, timeout)` | `HuggingFaceConfig(apiKey, model, timeout, baseUrl)` |

### The OpenAI image client defaults to `gpt-image-2.6-sunburst` {#the-openai-image-client-defaults-to-gpt-image-26-sunburst-2884}

Issue: [#2884](https://github.com/llm4s/llm4s/issues/2884).

OpenAI shut down `dall-e-2`, the client's old default, on 2026-05-12, and `editImage` always sent `dall-e-2`.

- **The default model** (`OpenAIConfig.DefaultModel`, also the default of `ImageGeneration.openAIClient` and
  `generateWithOpenAI`) is `gpt-image-2.6-sunburst`. An explicit `model` is kept.
- **`editImage` sends the configured model**, with `size = auto` when no size is given (a GPT Image model; a legacy
  model still keeps the source image's size).
- **For a GPT Image model** the client never sends `response_format`, and refuses `responseFormat = Some("url")` and
  `style` with an `ImageValidationError` before any request: those models always return base64 and take no style.
- **`OpenAIImageClient.deprecationWarningMessage` is removed**; `retirementWarning(model): Option[String]` covers every
  image model OpenAI has shut down or is shutting down, with OpenAI's replacements.

## Java and Spring {#group-java-and-spring}

### `LlmException.isRetryable`, and three new `LlmErrorKind`s {#llmexceptionisretryable-and-three-new-llmerrorkinds-2916}

Issue: [#2916](https://github.com/llm4s/llm4s/issues/2916).

The Java facade follows the one error model:

| Before | After |
|---|---|
| `e.isRecoverable()` | `e.isRetryable()`: core's `LLMError.isRetryable`, so `false` for a `SERVICE` error with a 400 or a 404 |
| `e.getKind() == LlmErrorKind.VALIDATION` for a content-filter block | `LlmErrorKind.CONTENT_FILTER` |
| a context-length overflow: `VALIDATION` or `SERVICE` | `LlmErrorKind.CONTEXT_LENGTH` |
| an unknown model: `SERVICE` with status 404 | `LlmErrorKind.MODEL_NOT_FOUND` |

A `switch` over `LlmErrorKind` with no `default`, and a Kotlin `when` with no `else`, need the three new cases.
`getStatusCode()` and `getRetryAfter()` now answer for every error that carries the fact (a `RATE_LIMIT` reports 429,
an `AUTHENTICATION` 401 or 403), and `getRequestId()` is new. A scripted failure of the fake client (`failure(kind, message)`) builds
an error of each new kind. In Kotlin, `error.isRecoverable` is `error.isRetryable`.
