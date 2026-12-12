---
layout: page
title: "0.4.1 to 0.5.0 in detail: API cleanup"
description: "The per-change notes for the 0.5.0 pre-baseline API cleanup, eight passes of renames and removals before the 1.0 baseline."
search_title: "LLM4S 0.5.0 API cleanup migration notes"
parent: Migrations
nav_order: 65
cites_issues: all
type: upgrade
---

# 0.4.1 to 0.5.0 in detail: API cleanup
{: .no_toc }

The per-change detail behind [Upgrading from 0.4.1 to 0.5.0](0-4-1-to-0-5-0), for the API cleanup passes. Start from
that page: it is grouped by what you use and links here.
{: .fs-6 .fw-300 }

## On this page
{: .no_toc .text-delta }

- [Across modules](#group-across-modules)
  - [Pre-baseline API cleanup, pass 8](#pre-baseline-api-cleanup-pass-8)
  - [Pre-baseline API cleanup, pass 7](#pre-baseline-api-cleanup-pass-7)
  - [Pre-baseline API cleanup, pass 6](#pre-baseline-api-cleanup-pass-6)
  - [Pre-baseline API cleanup, pass 5](#pre-baseline-api-cleanup-pass-5)
  - [Pre-baseline API cleanup, pass 4](#pre-baseline-api-cleanup-pass-4)
  - [Pre-baseline API cleanup, pass 3](#pre-baseline-api-cleanup-pass-3)
  - [Pre-baseline API cleanup, pass 2](#pre-baseline-api-cleanup-pass-2)
  - [Pre-baseline API cleanup, pass 1](#pre-baseline-api-cleanup-pass-1)
- [Model calls, messages and core types](#group-model-calls-messages-and-core-types)
  - [Slice 7: `UsageSummary` and `ModelUsage` move to `org.llm4s.llmconnect.model`](#slice-7-usagesummary-and-modelusage-move-to-orgllm4sllmconnectmodel)
- [Speech and image](#group-speech-and-image)
  - [Image generation errors are `LLMError`s](#image-generation-errors-are-llmerrors)

## Across modules {#group-across-modules}

### Pre-baseline API cleanup, pass 8 {#pre-baseline-api-cleanup-pass-8}

In 0.5.0; continues pass 7 below. It closes the last gaps in the frozen modules'
public API found by checking the [re-audit](https://github.com/llm4s/llm4s/issues/1133#issuecomment-5935792540)
against `main`.

- **`llm4s-agent`'s console UI is internal.** `ConsoleInterface`, `ConsoleConfig` (and its
  `StyleConfig`) and `MessageType` are `private[assistant]`: `ConsoleConfig`'s colours were fansi
  `Attrs` and `MessageType` carried a public `cats.Show`, which would have frozen both libraries
  into `llm4s-agent`'s API. `AssistantAgent` loses its `consoleConfig` parameter and the
  four-argument compatibility constructor; construct it with named arguments:

  ```scala
  new AssistantAgent(client, tools, sessionDir = "./sessions", agentContext = AgentContext.Default)
  ```

- `SessionState.localDateTimeRW`, a public implicit upickle codec for `java.time.LocalDateTime`
  that any `import SessionState._` picked up, is `private[assistant]`.
- `org.llm4s.llmconnect.utils.SimilarityUtils` is `private[llm4s]`: only core's caching client
  and `llm4s-rag` use it. Applications needing cosine similarity can compute it directly.

### Pre-baseline API cleanup, pass 7 {#pre-baseline-api-cleanup-pass-7}

In 0.5.0; continues pass 6 below, which typed the times a caller supplies. This pass
types the times the library **reports**: an elapsed time is a `FiniteDuration`, a point in time an
`Instant`, and the unit leaves the name. Every JSON, trace and wire format keeps its keys and
millisecond values (`duration_ms`, `durationMs`, `executionTimeMs`, ...).

```scala
// before
case AgentCompleted(state, steps, durationMs, _) => println(s"Done in ${durationMs}ms")
// after
case AgentCompleted(state, steps, duration, _) => println(s"Done in ${duration.toMillis}ms")
```

Check string interpolation in particular: `s"${duration}ms"` still compiles, but prints
`150 millisecondsms`.

| Module | Before | After |
|---|---|---|
| `llm4s-core` | `TraceEvent.ToolExecuted.duration: Long`, `RAGOperationCompleted.durationMs`, `ImageGenerationCompleted.durationMs`, `Tracing.traceRAGOperation(durationMs)` | `duration: FiniteDuration` |
| | `ProviderExchange.durationMs: Long` | `duration: FiniteDuration` |
| | `RateLimitError.requestsRemaining`, `RateLimitError.resetTime` | removed: no constructor could set them, so they were always `None` |
| `llm4s-agent` | `AgentEvent.ToolCallCompleted.durationMs`, `AgentCompleted.durationMs`, `AgentEvent.toolCompleted`/`agentCompleted`'s `durationMs` | `duration: FiniteDuration` |
| `llm4s-agent-tools` | `ShellResult.executionTimeMs`, `HTTPResult.responseTimeMs` | `executionTime`, `responseTime` (the tool's JSON keeps the `...Ms` keys) |
| `llm4s-rag` | `TimingInfo.durationMs`, `durationSeconds`, `avgPerItemMs` | `duration`, `avgPerItem: Option[FiniteDuration]` |
| | `ExperimentResult.totalTimeMs`/`totalTimeSeconds` | `totalTime: FiniteDuration` |
| | `BenchmarkResults.startTime`/`endTime: Long` (epoch ms), `totalDurationMs`/`totalDurationSeconds` | `Instant`s, `totalDuration: FiniteDuration` |
| `llm4s-image` | `ServiceStatus.averageGenerationTime: Option[Long]` (ms) | `Option[FiniteDuration]` |
| `llm4s-speech` | `Transcription.processingTimeMs: Option[Long]` | `processingTime: Option[FiniteDuration]` |
| workspace | `ExecuteCommandResponse.durationMs`, `CommandCompletedMessage.durationMs` | `duration: FiniteDuration` (the protocol keeps `durationMs`) |

### Pre-baseline API cleanup, pass 6 {#pre-baseline-api-cleanup-pass-6}

In 0.5.0; continues pass 5 below. A time the caller supplies is typed: a duration is
a `scala.concurrent.duration.FiniteDuration` and a point in time a `java.time.Instant`, never a
raw `Int`/`Long` whose unit lives in its name or its Scaladoc. Names lose their unit suffix
(`timeoutMs` becomes `timeout`). Defaults are unchanged, and so are the wire formats: HOCON keys,
JSON sent to Exa and the workspace runner, and HTTP headers.

```scala
import scala.concurrent.duration.*

// before
Left(RateLimitError("openai", 1000L))              // milliseconds, documented as seconds
CrawlerConfig(delayMs = 500, timeoutMs = 30000)
// after
Left(RateLimitError("openai", 1.second))
CrawlerConfig(delay = 500.millis, timeout = 30.seconds)
```

#### `llm4s-core` errors, retry and reliability {#llm4s-core-errors-retry-and-reliability}

- `RecoverableError.retryDelay`, `RateLimitError.retryAfter`/`retryDelay` and
  `ServiceError.retryDelay` are `Option[FiniteDuration]`; `RateLimitError(provider, retryAfter)`
  takes a `FiniteDuration` and the `RateLimitError(message, retryAfter, provider)` extractor yields
  one. `RateLimitError.resetTime` is an `Option[Instant]`. The fallback delay is named
  `RateLimitError.DefaultRetryDelay` (30 seconds, as before).
- `TimeoutError.timeoutDuration`, `ReliabilityConfig.deadline`/`withDeadline`,
  `CircuitBreakerConfig.recoveryTimeout`/`withRecoveryTimeout`, every `RetryPolicy` delay
  (`exponentialBackoff`, `linearBackoff`, `fixedDelay`, `custom`'s function, `delayFor`'s result)
  and `ErrorRecovery`'s `recoveryTimeout` were `Duration` and are `FiniteDuration`: an infinite
  delay or deadline could not be slept or added to a clock. Code passing `5.seconds` is unchanged.
- `ReliableClient` and `ErrorRecovery.CircuitBreaker` take `clock: () => Instant` (was
  milliseconds since the epoch); `ReliableClient`'s `sleep`, `ErrorRecovery`'s and
  `LLMClientRetry`'s `sleepFn` take a `FiniteDuration` (was a `Long` of milliseconds).
  `ErrorRecovery.recoverWithBackoff`'s `baseDelay` is a `FiniteDuration`.

#### `llm4s-agent` {#llm4s-agent}

`OrchestrationError.AgentTimeoutError` carries `timeout: FiniteDuration` (was `timeoutMs: Long`).

#### Beta modules {#beta-modules}

| Module | Before | After |
|---|---|---|
| `llm4s-agent-tools` | `ExaSearchToolConfig`/`BraveSearchToolConfig`/`DuckDuckGoSearchToolConfig` `timeoutMs: Int`, `ShellConfig.timeoutMs: Long`, `HttpConfig.timeoutMs: Int` | `timeout` |
| | `ExaSearchToolConfig.livecrawlTimeout: Option[Int]` (ms) | `Option[FiniteDuration]`, still sent to Exa in ms |
| `llm4s-rag` | `CrawlerConfig.delayMs`/`timeoutMs`, `withDelay(ms)`/`withTimeout(ms)` (also on `WebCrawlerLoader`), `UrlLoader.timeoutMs`/`withTimeout(ms)` | `delay`/`timeout`, `withDelay(FiniteDuration)`/`withTimeout(FiniteDuration)` |
| | `RobotsTxtParser.isAllowed`/`getRules` `timeoutMs`, `RobotsTxt.crawlDelay: Option[Int]` (s) | `timeout`, `Option[FiniteDuration]` (fractional `Crawl-delay` values are now kept) |
| | `EvaluatorOptions.timeoutMs`, `ChunkingUtils` `windowSeconds`/`clipSeconds`, `RateLimitedLogger` `throttleSeconds` | `timeout`, `window`/`clip`, `throttle` |
| | `HikariDefaults.CONNECTION_TIMEOUT_MS`/`IDLE_TIMEOUT_MS`/`MAX_LIFETIME_MS` | `ConnectionTimeout`/`IdleTimeout`/`MaxLifetime` |
| `llm4s-mcp` | `MCPServerConfig`/transport `timeout: Duration`, `MCPToolRegistry` `cacheTTL: Duration`, `MCPServer.stop(delay: Int)` | `FiniteDuration` |
| | `StdioTransportImpl` `startupTimeoutMs: Int` | `startupTimeout` |
| `llm4s-image` | `ImageGenerationConfig.timeout: Int` (ms), the `imagegeneration.provider.HttpClient` methods' `timeout: Int` | `FiniteDuration` |
| | OpenAI/Anthropic vision configs' `connectTimeoutSeconds`/`requestTimeoutSeconds` | `connectTimeout`/`requestTimeout` |
| workspace | `executeCommand` `timeout: Option[Int]` (s), `WorkspaceSandboxConfig.defaultCommandTimeoutSeconds` | `Option[FiniteDuration]`, `defaultCommandTimeout`; the JSON still carries whole seconds under the old keys |

**Test doubles** of `imagegeneration.provider.HttpClient` type the timeout as `FiniteDuration`; a
ScalaMock `onCall` lambda typed `_: Int` compiles but fails at runtime.

### Pre-baseline API cleanup, pass 5 {#pre-baseline-api-cleanup-pass-5}

In 0.5.0; continues pass 4 below. It settles the provider-author SPI's API quality
before the binary-compatibility baseline.

#### Growth-prone data types: construct with named arguments, change with `with*` {#growth-prone-data-types-construct-with-named-arguments-change-with-with}

A case class cannot gain a field without breaking binary compatibility - its constructor,
`apply` and `copy` all change - so the types the library will plausibly extend now have a private
constructor, a public companion `apply` carrying the defaults, and `with*` setters:
`CompletionOptions`, `Completion`, `StreamedChunk`, `TokenUsage`, `ModelCapabilities`,
`ModelMetadata`, `ProviderConfigSpec`, `EmbeddingConfigSpec`, `ProviderFeatures`,
`NamedProviderConfig`, `ReliabilityConfig`, `CircuitBreakerConfig`, `RateLimitConfig`,
`ContextConfig`.

Construction is unchanged. `.copy(...)` is no longer available outside the type:

```scala
// before
val opts = CompletionOptions(temperature = 0.2).copy(maxTokens = Some(500))

// after
val opts = CompletionOptions(temperature = 0.2).withMaxTokens(500)
```

Every field has a `withX`. An `Option` field's setter takes either the value or an `Option`
(`withMaxTokens(500)`, `withMaxTokens(None)`). Match these types by name (`c.usage`), not by
position: a positional pattern breaks when a field is added.

#### `Llm4sHttpClient` returns `Result` and takes `FiniteDuration` {#llm4shttpclient-returns-result-and-takes-finiteduration}

Every request method (`get`, `post`, `postBytes`, `postMultipart`, `put`, `delete`, `postRaw`,
`postStream`) returns `Result[...]` and never throws for a transport failure: a timeout is a
`TimeoutError`, a connection or I/O failure a `NetworkError`, an invalid URL, header or timeout a
`ValidationError`, an interruption an `ExecutionError` (with the interrupt flag restored). A
non-2xx status is still a `Right`. `getResult` is removed - `get` is now a `Result` itself.

```scala
// before
val response = Try(http.post(url, headers, body, timeout = 120000)).toResult
// after
import scala.concurrent.duration.*
val response: Result[HttpResponse] = http.post(url, headers, body, timeout = 120.seconds)
```

`HttpRawResponse` and `StreamingHttpResponse` carry `headers`, and every response type has a
case-insensitive `header(name)`. Pass the headers to `HttpErrorMapper.mapHttpError(status, body,
provider, headers)` so a 429's `Retry-After` (seconds or an HTTP date) becomes the
`RateLimitError`'s delay; every built-in provider does.

**Test doubles that implement the trait** return `Result[...]` and take `FiniteDuration`; return a
`Left` to simulate a failure instead of throwing. With ScalaMock, `.returns(resp)` becomes
`.returns(Right(resp))` and `.throws(e)` becomes `.returns(Left(error))`; type the timeout in
`onCall`/`where` lambdas as `FiniteDuration` - a lambda typed `_: Int` still compiles but fails at
runtime.

#### `StreamingAccumulator` {#streamingaccumulator}

| Before | After |
|---|---|
| `new StreamingAccumulator()` | `StreamingAccumulator.create()` (the class is `final`) |
| `getCurrentContent`, `getCurrentThinking`, `getCurrentToolCalls` | `currentContent`, `currentThinking`, `currentToolCalls` |
| `snapshot()`, `AccumulatorSnapshot` | `toCompletion(created)` |
| `StreamingAccumulator.withInitialState(...)` | `create()`, then `addChunk` / `updateTokens` |

#### `RequestTransformer` and `TransformationResult` {#requesttransformer-and-transformationresult}

- `TransformationResult.warnings` is removed: nothing ever filled it.
- `TransformationResult.transform(modelId, options, messages, transformer, dropUnsupported = true)`
  - the required `transformer` now comes before the defaulted flag.
- `RequestTransformer#getDisallowedParams` is now `disallowedParams`.

#### `llm4s-provider-testkit` {#llm4s-provider-testkit}

New, Beta. A provider module's spec mixes in `org.llm4s.testkit.ProviderModuleChecks`; see
[Writing a provider](../guide/writing-a-provider#testing). In this repository,
`CredentialsRoundTrip` and `LocalProviderTestServer` moved from core's test sources to
`org.llm4s.testkit`.

#### Internal now {#internal-now}

`Llm4sConfig.providerFrom(source)` and `apiKeySourcesFrom(source)` took a pureconfig
`ConfigSource`, which is not part of llm4s's API; they are `private[llm4s]`. Load configuration
with `Llm4sConfig.provider(name)` / `defaultProvider()` / `apiKeySources()`.

### Pre-baseline API cleanup, pass 4 {#pre-baseline-api-cleanup-pass-4}

In 0.5.0; continues pass 3 below. Vendor fields leave `NamedProviderConfig`.

**Config files: no change.** `organization`, `endpoint`, `apiVersion`, `contextWindow` and
`reserveCompletion` keep their names in `llm4s.providers.<name>` sections. What changed is who owns
them: each is now a provider-specific key that only its provider declares.

| Key | Declared by |
|---|---|
| `organization` | `openai`, `requesty`, `openrouter` |
| `endpoint` (required), `apiVersion` (default `V2025_01_01_PREVIEW`) | `azure` |
| `contextWindow`, `reserveCompletion` | `openai-compatible` |

In a section for any other provider these keys used to be read and silently ignored; they are now
reported once as unknown keys, with a warning, and dropped - delete them. Vertex AI's deprecated
`endpoint`/`organization` aliases for `project`/`location` work exactly as before. A non-numeric
`contextWindow`/`reserveCompletion` is now reported when the section is resolved, naming the key
(`llm4s.providers.<name>.contextWindow must be a positive whole number, got '...'`), rather than as a
type error while reading the block.

**Scala callers:**

1. `NamedProviderConfig` no longer has `organization`, `endpoint`, `apiVersion`, `contextWindow` or
   `reserveCompletion`. Read the validated value from the section's extras:
   `config.organization` → `config.extra("organization")` (or `OpenAIConfig.OrganizationKey`),
   `config.endpoint` → `config.extra(AzureProvider.EndpointKey)`,
   `config.apiVersion` → `config.extra(AzureProvider.ApiVersionKey)`,
   `config.contextWindow` → `config.extra(OpenAICompatibleProvider.ContextWindowKey).map(_.toInt)`
   (likewise `ReserveCompletionKey`). Values are strings.
2. Code constructing `NamedProviderConfig(...)` drops those arguments; pass them in
   `extras = Map("endpoint" -> ..., ...)` if the descriptor needs them. Positional calls
   `NamedProviderConfig(id, model, baseUrl, apiKey, org, endpoint, apiVersion)` become
   `NamedProviderConfig(id, model, baseUrl, apiKey)`.
3. `ProviderConfigSpec(requiresEndpoint = true, endpointDescription = "...")` →
   `ProviderConfigSpec(extras = Seq(ProviderConfigKey.required("endpoint", "...")))`.
   `ProviderConfigSpec.BuiltinKeys` is now `provider, model, baseUrl, apiKey, headers`, and
   `BuiltinAliasKeys` is `baseUrl, apiKey` - a `deprecatedAliases` entry naming one of the moved keys
   still works, resolved from the section's extras.
4. `ProviderModelListers.openAICompatible` is now in `llm4s-openai-compatible` (package
   `org.llm4s.config` unchanged): a provider module calling it adds that dependency. It no longer
   sends `OpenAI-Organization` from the section; pass
   `sectionHeaders = ProviderModelListers.openAIOrganizationHeader` (and declare
   `OpenAIConfig.OrganizationConfigKey`) to keep it, or any `NamedProviderConfig => Map[String, String]`
   to derive other headers. `ProviderModelLister` and `DiscoveredModel` stay in `llm4s-core`.

### Pre-baseline API cleanup, pass 3 {#pre-baseline-api-cleanup-pass-3}

In 0.5.0; continues pass 2 below.

#### `llmconnect.middleware`, `ReliableProviders` and `ReliabilitySyntax` are removed {#llmconnectmiddleware-reliableproviders-and-reliabilitysyntax-are-removed}

The middleware package had no users outside its own tests and duplicated `caching` and the
metrics every provider client already records. `LLMClient` is a trait, so a decorator is a class
that implements it and delegates. `ReliableProviders.wrap` and `.withReliability(...)` were
shorthand for one constructor:

```scala
// before
val reliable = ReliableProviders.wrap(client, "openai", config)
val other    = client.withReliability("openai")

// after
val reliable = ReliableClient(client, "openai", config)
val other    = ReliableClient(client, "openai", ReliabilityConfig.default)
```

(The constructor has since become private: this is the companion's `apply`, see
[`ReliableClient` has a private constructor](0-6-0-to-0-7-0#reliableclient-has-a-private-constructor-2797).)

`ReliableClient`'s companion factories (`ReliableClient(client)`, `ReliableClient(client, config)`,
`ReliableClient(client, config, metrics)`, `ReliableClient.withProviderName`) go too: three of them
guessed the provider name from the client's class name. Use `ReliableClient(client, name, config)`. For a client built
from config, the name is `providerConfig.providerId.asString`.

Behaviour fix: **`ReliableClient` now applies `ReliabilityConfig.rateLimit` itself**, before every
attempt, retries included. Before, only `ReliableProviders.wrap` honoured it, so a
`ReliableClient` built directly with rate limiting enabled was not rate limited.

#### OpenAI's model rules leave `RequestTransformer` {#openais-model-rules-leave-requesttransformer}

`RequestTransformer.default` now applies only the registry's capabilities. The o-series
constraints (no system message, no native streaming, temperature 1, no sampling penalties) and
the `max_completion_tokens` rule for o-series and gpt-5 moved into `llm4s-openai`, which is the
only client that needs them; the Anthropic and Gemini clients no longer apply them to models
named like OpenAI's.

| Removed | Use instead |
|---|---|
| `RequestTransformer#requiresMaxCompletionTokens`, `TransformationResult.requiresMaxCompletionTokens` | none in core; it is an OpenAI wire parameter |
| `DefaultRequestTransformer` (now package-private) | `RequestTransformer.default(service)` or `withOverrides(...)` |
| (new) | `RequestTransformer.adjusted(service)((modelId, capabilities) => ...)`, for a provider module's own rules on top of the registry |

#### Provider-author SPI {#provider-author-spi}

The plumbing provider modules build on is a public, frozen SPI; see
[Writing a provider](../guide/writing-a-provider). Two OpenAI-format helpers moved to
`llm4s-openai-compatible`, with unchanged packages: `org.llm4s.llmconnect.model.ResponseFormatMapper`
and `org.llm4s.llmconnect.serialization.{ToolCallDeserializer, StandardToolCallDeserializer}`.
`ProviderResultOps` (`tapRight` / `tapLeft`) is now `private[llm4s]`.

### Pre-baseline API cleanup, pass 2 {#pre-baseline-api-cleanup-pass-2}

In 0.5.0; continues pass 1 below.

| Removed | Use instead |
|---|---|
| `ToolRegistry#getToolDefinitionsSafe(provider)` | `getOpenAITools()`. It returned the same JSON for every provider it accepted and failed for the rest; every client takes this format |
| `CancellationToken#cancellationFuture`, `cachedCancellationFuture` | `whenCancelled`, a shared `Future[Unit]` that *succeeds* on cancel: `token.whenCancelled.map(_ => Left(myError))` |
| `CancellationToken#throwIfCancelled()`, `orchestration.CancellationException` | `if (token.isCancelled) Left(...)` |
| `ManagedResource.fileInputStream`, `dataOutputStream`, `byteArrayInputStream` | `ManagedResource.fromTry(() => Try(new ...), s => Try(s.close()))`, or `scala.util.Using` |
| `ManagedResource` `map` / `flatMap` (`ManagedResourceOps`) | none: they never released the underlying resource. Nest `use` calls instead |

Behaviour fix: a `PlanRunner` node cancelled while running now fails the plan with
`OrchestrationError.PlanExecutionError("Node <id> cancelled", ...)`. It used to surface as a
`NodeExecutionError` wrapping `CancellationException`, because the cancellation future only ever
failed and the mapping to the cancelled error never ran.

These utilities moved to the one module that uses them. Package names are unchanged, so code that
already depends on that module needs nothing; code that used them through `llm4s-core` alone adds
the module:

| Utility | Now in |
|---|---|
| `org.llm4s.util.SqlIdentifier`, `org.llm4s.llmconnect.utils.ChunkingUtils` | `llm4s-rag` |
| `org.llm4s.resource.ManagedResource` | `llm4s-speech` |
| `org.llm4s.util.LiftToResult` | `llm4s-observability` |

### Pre-baseline API cleanup, pass 1 {#pre-baseline-api-cleanup-pass-1}

In 0.5.0; from the
[spine re-audit](https://github.com/llm4s/llm4s/issues/1133#issuecomment-5935792540). A later
pre-1.0 release sets the binary-compatibility baseline, so public API that nothing used, or that was
already deprecated, is removed now rather than frozen.

| Removed | Use instead |
|---|---|
| `Result.fromTry(t)` | `t.toResult` (`import org.llm4s.types.TryOps`) or `Safety.fromTry(t)` |
| `error.isRecoverable` | `LLMError.isRecoverable(error)`, or match on `RecoverableError` / `NonRecoverableError` |
| `LLMError.fromThrowable(t)` | `t.toLLMError` (`org.llm4s.error.ThrowableOps.RichThrowable`) |
| `ToolBuilder#build()` | `buildSafe()`, which returns `Result[ToolFunction]` |
| `ToolRegistry#getToolDefinitions(p)` | `getToolDefinitionsSafe(p)` |
| `LLMCompressor.compress(...)`, `LLMCompressedConversation` | `ContextManager.withDefaults(tokenCounter, Some(llmClient))` then `manageContext(conversation, budget)`; no direct equivalent (see below) |
| `Agent` overloads taking `debug`, `tracing` or `traceLogPath` (`run`, `runStep`, `continueConversation`, `runMultiTurn`, `runWithEvents`, `continueConversationWithEvents`, `runCollectingEvents`, `runWithStrategy`, `continueConversationWithStrategy`) | the same method with `context = AgentContext(debug = ..., tracing = ..., traceLogPath = ...)` |
| `ContextConfig(..., enableRollingSummary = ..., ...)`, `ContextConfig.legacy(...)` | drop the argument (nothing read it); `ContextConfig(...)` or `ContextConfig.default.copy(...)` |
| `Safety.sequenceV(xs)` | `xs.traverse(_.toValidatedNec)` with `import cats.syntax.all.*`, which keeps every error; or, given items and a validator, `Result.validateAll(items)(validate)`. Not `Result.sequence`, which stops at the first error |
| `LLMError.llmErrorShow`, `error.show`, `error.display` | `error.formatted` |
| `org.llm4s.types` aliases and wrappers the library never used (`CompletionId`, `ToolName`, `ToolCallId`, `Url`, `MessageId`, `WorkspaceId`, `Json`, `Timeout`, `TokenCount`, the MCP/image/audio/video/plugin/workflow/metrics types, ...) | the underlying type, e.g. `String`, `ujson.Value`, `Long`, `Int` |
| `ConnectionStatus`, `ProviderCapabilities`, `ClientHealth`, `StreamingOptions`, `RuntimeId`, `ModelId` | none; nothing used them |

`LLMCompressor.compress` summarised a whole conversation with one LLM call, optionally with a
custom prompt. Nothing replaces it one-for-one: `LLMCompressor.squeezeDigest` only shrinks messages
already marked `[HISTORY_SUMMARY]` and returns any other conversation unchanged, so do not swap
one call for the other. `ContextManager.manageContext` is the supported path - it builds the
digests, compresses them and trims to the budget (`ContextConfig.enableLLMCompression` gates the
LLM step); the custom prompt has no counterpart.

`RateLimitedLogger`, `ProvidersConfigModel.RawNamedProviderSection` / `RawProvidersConfig`,
`agent.orchestration.MDCContext` and `assistant.ShowInstances` are now package-private.

`org.llm4s.types` keeps `Result`, `AsyncResult`, `TryOps` / `OptionOps` / `FutureOps`, and the
newtypes the library's APIs take: `SessionId`, `TraceId`, `FilePath`, `DirectoryPath`, `AgentId`,
`PlanId` (both removed later with orchestration, #1330), `SemanticBlockId`, `ArtifactKey`, `ExternalizedContent`, `ContentSize`,
`HeadroomPercent` and the `TokenBudget`, `ContextWindowSize`, `ByteCount` and
`ExternalizationThreshold` aliases.

## Model calls, messages and core types {#group-model-calls-messages-and-core-types}

### Slice 7: `UsageSummary` and `ModelUsage` move to `org.llm4s.llmconnect.model` {#slice-7-usagesummary-and-modelusage-move-to-orgllm4sllmconnectmodel}

In 0.5.0; the preparation step of slice 7
([#1242](https://github.com/llm4s/llm4s/issues/1242), decision D1).

Slice 7 carves the agent runtime out of `llm4s-core` into `llm4s-agent`. `UsageSummary` and
`ModelUsage` were in `org.llm4s.agent`, but they depend only on `TokenUsage`, and
`llm4s-observability`'s `CostTracker` builds them too. Leaving them in the agent package would make
`llm4s-observability` depend on the agent runtime; moving the file to core while keeping its
package would split `org.llm4s.agent` across two jars. So they move to `org.llm4s.llmconnect.model`,
beside `TokenUsage`, and stay in `llm4s-core`.

This is the one change to an import in the slice; every other move keeps its package.

```scala
// before
import org.llm4s.agent.{ ModelUsage, UsageSummary }

// after
import org.llm4s.llmconnect.model.{ ModelUsage, UsageSummary }
```

Code that only reads `AgentState.usageSummary` or `CostTracker.snapshot` needs no change. The JSON
form is unchanged, so an `AgentState` saved before the move still loads.

## Speech and image {#group-speech-and-image}

### Image generation errors are `LLMError`s {#image-generation-errors-are-llmerrors}

In 0.5.0 ([#1331](https://github.com/llm4s/llm4s/issues/1331)). `llm4s-image`'s
generation clients return `Either[LLMError, _]`, so an interrupted call can return
`CancelledError`, and `ImageGenerationError` extends `LLMError`. Source breaks, with no shims:

- **Five cases are renamed** so they no longer share a name with an `org.llm4s.error` type. Both are
  `LLMError`s, so a `match` that imported the wrong one would compile and never fire:

  | Before (`org.llm4s.imagegeneration`) | After |
  |---|---|
  | `AuthenticationError` | `ImageAuthenticationError` |
  | `RateLimitError` | `ImageRateLimitError` |
  | `ServiceError` | `ImageServiceError` |
  | `ValidationError` | `ImageValidationError` |
  | `UnknownError` | `ImageUnknownError` |

- **`ImageServiceError(message, statusCode)`**: the second field was `code: Int`, which clashed with
  `LLMError.code: Option[String]`. It is a sealed type now (`TransientImageServiceError` for `0`, `408`,
  `429` and `5xx`, `RejectedImageServiceError` otherwise); build and match it through
  `ImageServiceError(message, status)` as before.
- **A match on a client's result** needs a case for other `LLMError`s, `CancelledError` among them.
