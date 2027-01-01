---
layout: page
title: Error Handling
description: "Handle failures in LLM4S with Result[A] and LLMError: the basic pattern, for-comprehensions, error types, converting to exceptions and combining results."
search_title: "Error handling in Scala LLM apps: Result and LLMError"
parent: Calling Models
nav_order: 103
grand_parent: User Guide
type: guide
module: llm4s-core
---

# Error Handling with Result
{: .no_toc }

How to work with `Result[A]` and `LLMError` in practice.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

LLM4S does not throw exceptions for failures it expects: a missing API key, a rate limit, a timeout
and a rejected request all come back as values. If you know Java or Python, this replaces
`try`/`catch` with something the compiler checks. This page shows how to use it day to day.

Every snippet after section 1 (which only shows definitions) is compiled and run by
[`ErrorHandlingGuideSpec`](https://github.com/llm4s/llm4s/blob/main/modules/core/src/test/scala/org/llm4s/error/ErrorHandlingGuideSpec.scala),
so the names and calls in it match the current API, and each snippet shows the imports it needs. If you
change one, change the other.

## 1. What is `Result[A]`?

```scala
type Result[+A] = Either[LLMError, A]
```

A call either succeeds with a `Right(value)` or fails with a `Left(error)`, where `error` is an
`LLMError`. There is no third outcome: nothing is thrown past you, and a `null` is never returned in
place of an error.

One import brings both the type alias and its helper object (`Result.success`, `Result.traverse` and
friends, used in [section 8](#8-combining-results)). The conversions to a `Result` are extension methods
in `org.llm4s.syntax`, in scope only when you import them:

```scala
import org.llm4s.syntax.toResult // Try(...).toResult; or org.llm4s.syntax.* for all the extensions
import org.llm4s.types.Result    // the type alias and the helper object
```

## 2. The basic pattern

Match on the result. `Right` holds the value and `Left` holds the error:

```scala
import org.llm4s.llmconnect.model.Completion
import org.llm4s.types.Result

def basicPattern(result: Result[Completion]): String =
  result match {
    case Right(completion) => s"Response: ${completion.content}"
    case Left(error)       => s"Error: ${error.message}"
  }
```

A completion's text is `completion.content`. `error.message` is for people;
`error.formatted` adds the error's type, code and context, which is what to log.

## 3. Chaining with for-comprehensions

Most programs make several calls that can each fail. A `for` comprehension runs them in order and
stops at the first `Left`, which becomes the result. The calls after it do not run:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.Result

def chained(): Result[String] =
  for {
    providerConfig <- Llm4sConfig.defaultProvider()
    registry       <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry
    client       <- LLMConnect.getClient(providerConfig)
    conversation <- Conversation.userOnly("What is Scala?")
    completion   <- client.complete(conversation)
  } yield completion.content
```

Loading the configuration, building the client, building the conversation (which validates it) and
making the call are four steps that can each fail, and you handle them once, at the end.
`Llm4sConfig.defaultProvider()` reads the section `llm4s.defaultProvider` names; see
[Configuration](../getting-started/configuration#named-provider-sections).

## 4. Error types and when each is raised

Every error is an `LLMError`, carrying a `message`, an optional `code` and a `context` map, and answering four
questions the same way whatever its type:

- **`isRetryable`**: whether sending the identical request again may succeed, with nobody in the loop. It is the one
  rule in the library: `ReliableClient`'s `RetryPolicy`, the agent graph's node retry and the Java and Kotlin APIs
  all read it. It is `false` unless an error says otherwise, so an error type of your own is not retried until it
  overrides the member.
- **`httpStatus`**: the HTTP status of the provider's response, `None` when the error is not a response.
- **`retryAfter`**: the delay the server asked for (its `Retry-After` header), and only that. It is `None` when the
  server gave none; how long to wait then is the retry policy's decision, never reported as if the server said it.
- **`requestId`**: the provider's id for the failed request, from the response's headers, for a support ticket.

| Error | Retryable | Where the library raises it |
|---|---|---|
| `AuthenticationError` | no | A provider rejects the credentials: HTTP 401 or 403, Anthropic's `UnauthorizedException`, Bedrock's access-denied or missing-credentials exceptions, Gemini's invalid-key 400. Also when Vertex AI or watsonx cannot obtain a token, and from the OpenAI, Anthropic, Bedrock and Spring AI clients for an SDK exception whose message names HTTP status 401 (`HTTP 401`, `401 Unauthorized`, `status code: 401`). |
| `ConfigurationError` | no | Configuration is missing or invalid: no provider section, no API key, a provider id that no module on the classpath registers, an embedding model with no known dimensions, or a block a config loader cannot read (providers, embeddings, tracing, metrics, tools, RAG, speech). |
| `ValidationError` | no | A request or value is rejected: an invalid message or conversation, a model the model registry does not know, a guardrail rejecting input or output (the built-in guardrails reject with one), HTTP 400 (on field `request`, with `httpStatus` 400), Anthropic's or Bedrock's invalid-request exceptions, or a response body that cannot be parsed. |
| `ContextLengthError` | no | The provider refused the request because the conversation, with the room asked for the reply, does not fit the model's context window: OpenAI's `context_length_exceeded` (and the OpenAI-compatible services that copy it), Anthropic's `prompt is too long`, Gemini's `input token count ... exceeds the maximum`, Bedrock's `Input is too long`. It carries `limit` and `requestedTokens` when the provider's message states them. Shorten the conversation, lower `maxTokens`, or use a model with a larger window. |
| `ModelNotFoundError` | no | The provider does not know the model the request named: OpenAI's `model_not_found`, Anthropic's 404 `not_found_error`, Gemini's 404 for an unknown `models/...`, Ollama's 404 for a model that is not pulled, and the same from an OpenAI-compatible service. It carries the `model` when the client knows it. A 404 that does not say the model is unknown (a wrong `baseUrl`) stays a `ServiceError`. |
| `ContentFilteredError` | no | The provider's content filter stopped the call: Gemini or Vertex AI blocked the prompt (`promptFeedback.blockReason`) or stopped the reply with a filter `finishReason` (`SAFETY`, `RECITATION`, `PROHIBITED_CONTENT`, `BLOCKLIST`, `SPII`, the image ones and others), even after some text; also `llm4s-image`'s vision clients for a refusal or a filtered reply. It carries the `provider`, the `reason` and `promptBlocked`. `ReliableClient`'s circuit breaker counts it as neither a success nor a failure. |
| `InvalidInputError` | no | Only `llm4s-image`'s image processing (`LocalImageProcessor`, `ProcessedImage.saveToFile`): an unreadable path, an image over the size limits, a bad operation, a path traversal, an existing file saved without `overwrite`. It carries the `field`, the `value` and the `reason`. Image generation's `GeneratedImage.saveToFile` and `bytes` give an `ImageGenerationError` instead: `ImageValidationError` for an image with no inline data, invalid base64 or an existing file, `ImageUnknownError` for a failed write. |
| `RateLimitError` | yes | A provider's rate limit: HTTP 429, or Anthropic's or Bedrock's throttling exception. Also `ReliableClient`'s own limiter, and the OpenAI, Anthropic, Bedrock and Spring AI clients for an SDK exception whose message names HTTP status 429 (`HTTP 429`, `429 Too Many Requests`, `status code: 429`). It carries `retryAfter` when the provider says how long to wait. |
| `ServiceError` | 408, 429 and 5xx | Any other non-2xx status from a provider (through `HttpErrorMapper` or `Llm4sHttpClient`, and from Bedrock and watsonx). Also `llm4s-image`'s vision clients (OpenAI, Anthropic, Gemini), for a non-2xx answer or a reply with no text. It carries its `status`; see the note below. |
| `NetworkError` | yes | A connection fails, a host is unknown or I/O breaks, in llm4s's HTTP client or the Bedrock client; `Safety.fromThrowable`, which the OpenAI and Anthropic clients use for I/O failures, gives one for a refused connection, and for a socket timeout when the section configures no timeout. Also a URL refused by the SSRF check, and a failed `llm4s-rag` URL, web-crawl or S3 load, including a non-2xx answer to `UrlLoader`. |
| `TimeoutError` | yes | A connect, request or socket timeout elapses in llm4s's own HTTP client, or a `ReliableClient` deadline passes. The vendor-SDK clients map timeouts themselves: the OpenAI-family (`openai`, `azure`, `requesty`) and Anthropic clients report a call that runs into a configured `timeouts.request` or `timeouts.stream` as a `TimeoutError` carrying that duration, and Bedrock reports its call timeout as one. |
| `ExecutionError` | yes | Nothing in the library: it is there for an operation of your own that failed in a way worth trying again. Tool and MCP failures are other types; see the note below. |
| `CircuitOpenError` | no | A `ReliableClient` refused the call without making it: its circuit is open, or half-open with a probe in flight. `remaining` is the time left before a probe is let through; sending the call again at once is what the open circuit prevents. |
| `OptimisticLockFailure` | no | Only `llm4s-memory-postgres`'s `PostgresMemoryStore`, when another writer updated the same memory record first; re-read it and try again: the same update fails until you do. |
| `CancelledError` | no | The thread was interrupted. Interruption is how llm4s cancels work, and a cancelled call is never retried. |
| `ProcessingError` | no | A storage, parsing or processing step fails: a vector-store, keyword-index or memory-store operation, RAG document loading, extraction or permissions, knowledge-graph storage, extraction or queries, speech audio processing, image encoding or saving a processed image. |
| `NotFoundError` | no | A memory store (in-memory, SQLite, Postgres) is asked to update a memory it does not hold, or `VectorStoreFactory` is given an unknown backend name. |
| `ContextError` | no | Context compression fails: `LLMCompressor`'s LLM call fails, or `ToolOutputCompressor` cannot store an artifact or parse JSON content. |
| `TokenizerError` | no | `ConversationTokenCounter` has no tokenizer for the requested id. |
| `ValidationUnsupportedError` | no | Only `LLMClient.validate()`, on a client with no request to check itself with (Bedrock, Z.ai, and any client that does not implement the check): nothing was checked, and the client may well work ([startup validation](observability/health-and-cost#startup-validation)). |
| `SimpleError` | no | The MCP client and its transports (`llm4s-mcp`): connection, session, JSON-RPC and server-process failures. |
| `UnknownError` | no | An unexpected exception, wrapped: the fallback of `Safety.fromThrowable` (and so of `toResult` and `toLLMError`), an unexpected failure in llm4s's HTTP client, or a tracing backend that fails to start or to export. |

The table lists the `LLMError` types in `org.llm4s.error`, the package that is the source of truth for this core
set. Other modules define errors of their own, below.

**Same name, different type.** A failed tool call is not an `org.llm4s.error.ExecutionError`.
`ToolRegistry.execute`, and the MCP tool registry, return a `ToolCallError` (`org.llm4s.toolapi`), whose
case for a tool that threw is `ToolCallError.ExecutionError`. `ToolCallError` is not an `LLMError`, and the
agent hands it back to the model as the tool's result instead of failing the run. A graph's tool loop fails
with `GraphError.ToolFailed`, described below.

**`ServiceError` and its status.** A `ServiceError` is retryable only when its status is one a retry may fix:
5xx, 429 and 408. A 404 or a 409 is not going to fix itself, so `ServiceError(404, ...).isRetryable` is `false`.

**One rule, everywhere.** Every retry in the library - `ReliableClient`'s `RetryPolicy` and the agent graph's
default node retry - resends the identical request with nobody in the loop, and asks `error.isRetryable` whether to.
Two errors are worth another attempt only after something else happens, and so are not retryable: an
`OptimisticLockFailure` (re-read the record first) and a `CircuitOpenError` (wait for the circuit). Match on their
types to handle them.

**Which status becomes which error.** The status mapping in the table is `HttpErrorMapper`'s: 401 and
403 to `AuthenticationError`, 429 to `RateLimitError`, a response that says the request is too long for the model
to `ContextLengthError`, one that says the model is unknown to `ModelNotFoundError`, any other 400 to
`ValidationError`, and any other non-2xx to `ServiceError`. Each carries the response's `httpStatus`, its
`requestId` and its `retryAfter`. The OpenAI, Azure, Requesty, Gemini, Vertex AI, Ollama, watsonx and OpenAI-compatible
clients use it; Gemini first turns a 400 that reports an invalid API key into an `AuthenticationError`.
The Anthropic client maps its SDK's exceptions instead: unauthorized (401) to `AuthenticationError`, rate
limited to `RateLimitError`, `prompt is too long` to `ContextLengthError`, a 404 naming the model to
`ModelNotFoundError`, invalid data to a `ValidationError` on field `input`,
and anything else by its type ([section 7](#7-turning-exceptions-into-errors)) and then by a 401 or 429 its
message names, usually to an `UnknownError`. The Bedrock client maps the
AWS SDK's exceptions: throttling or an exceeded quota to `RateLimitError`, an invalid request to
`ValidationError`, access denied, a 401 or 403, or missing credentials to `AuthenticationError`, any other
service status to `ServiceError`, and any other client failure to `NetworkError`.

**The next step, in the message.** A 401 or 403, a 429 or a 404 from `HttpErrorMapper` or the Anthropic client ends
its message with one sentence saying what to do and a link to its entry in
[First-Run Troubleshooting](/getting-started/troubleshooting), for example
`... See https://llm4s.org/1.1/getting-started/troubleshooting/#rate-limited`. The first-run configuration errors (a
missing API key, no default provider, an unknown section, a provider that is not registered, an unreadable
`application.conf`) end with their link and the [doctor](/reference/doctor)'s command. Only the text changes: match on
the error's type and fields, never on its message.

### Errors defined by other modules

Some modules add their own `LLMError` subtypes, and each says whether it is retryable the same way, through
`isRetryable`:

| Module | Package | Errors | Retryable |
|---|---|---|---|
| `llm4s-core` | `org.llm4s.error` | `EmbeddingError`: how `EmbeddingClient.embed` and the embedding providers (OpenAI, Ollama, Voyage, Cohere, Jina, Mistral) report a failure other than cancellation, except that all of them but Ollama report a 429 as a `RateLimitError`. The Bedrock provider reports the errors of the Bedrock chat client (`ServiceError`, `AuthenticationError` and so on), and an `EmbeddingError` only for an answer it cannot read | when its `code` is the status 408, 429 or 5xx, as a `ServiceError` with it would be |
| `llm4s-rag` | `org.llm4s.rag.evaluation`, `org.llm4s.reranker` | `EvaluationError` from RAGAS evaluation and the RAG benchmark tools; `RerankError` from the Cohere and LLM rerankers (`Reranker.rerank`) | no |
| `llm4s-speech` | `org.llm4s.speech.stt`, `.tts`, `.io` | `STTError`, `TTSError`, `WavFileGenerator.WavError`, `AudioIO.AudioIOError` | only `STTError.EngineNotAvailable` and `TTSError.EngineNotAvailable` |
| `llm4s-agent` | `org.llm4s.agent.graph` | `GraphError`, from the graph runtime | only `DeadlineExceeded` and `ThreadBusy` |
| `llm4s-image` | `org.llm4s.imagegeneration` | `ImageGenerationError`, from the image-generation clients | `ImageRateLimitError`, and an `ImageServiceError` with a transient status |

The image module's cases that would share a name with an `org.llm4s.error` type carry an `Image` prefix. An
`ImageRateLimitError` carries the provider's `Retry-After` as `retryAfter`. The module's vision clients
(`org.llm4s.imageprocessing`) return the core errors in the table above.

## 5. Handling specific error types

Match on the type to react differently to each failure. Put the specific cases first and finish with
a catch-all:

```scala
import org.llm4s.error._
import org.llm4s.reliability.RetryPolicy
import org.llm4s.types.Result

def describe(result: Result[String]): String =
  result match {
    case Right(text) => s"ok: $text"
    case Left(e: RateLimitError) =>
      s"wait ${e.retryAfter.getOrElse(RetryPolicy.DefaultRateLimitDelay)}, then retry"
    case Left(e: AuthenticationError) => s"fix the credentials for ${e.provider}"
    case Left(e: ContextLengthError)  => s"shorten the conversation: ${e.message}"
    case Left(e) if e.isRetryable     => s"transient, may succeed on retry: ${e.message}"
    case Left(e)                      => s"not retried: ${e.message}"
  }
```

`retryAfter` is the delay the provider asked for, and `None` when it did not say; `RetryPolicy.DefaultRateLimitDelay`
(30 seconds) is what the library's own retries wait then.

Two things to know:

- **`LLMError` is not sealed**, so the compiler cannot tell you that a match is complete. Always end
  with a `case Left(e)`.
- **A custom error is not retried unless it says so.** If you define your own error type for a transient failure,
  override `isRetryable`; left alone it is `false`.

```scala
import org.llm4s.error.LLMError

final case class VendorError(message: String) extends LLMError

final case class FlakyVendorError(message: String) extends LLMError {
  override def isRetryable: Boolean = true
}
```

## 6. Converting to exceptions (when you must)

Sometimes a framework expects an exception: a test setup, a `main` that should crash on bad
configuration, an API you do not control. Convert at the edge, in one place, and keep the error's
details:

```scala
import org.llm4s.types.Result

def orThrow[A](result: Result[A]): A =
  result.fold(error => throw new RuntimeException(error.formatted), identity)
```

`error.formatted` carries the error's type and context, so the stack trace says what went wrong.

Prefer `fold` to `result.getOrElse(throw new RuntimeException("LLM call failed"))`. The second
compiles, but it discards the error, so the exception cannot say what went wrong. And do not use
`result.getOrElse(default)` unless a silent fallback is what you want: a failure becomes the default
with no trace.

Do not throw from library code you write: return a `Result` and let the caller decide.

## 7. Turning exceptions into errors

The other direction matters just as much, because the JDK and other libraries throw. Wrap them at
the boundary so the rest of your code only sees `Result`:

```scala
import org.llm4s.error.NotFoundError
import org.llm4s.syntax.{ toLLMError, toResult }
import org.llm4s.types.Result

import scala.util.Try

Try("123".toInt).toResult                                  // Right(123)
Try("abc".toInt).toResult                                  // Left(...), the exception mapped to an LLMError
Result.safely(1 / 0)                                       // Left(...), a throwing block captured
new IllegalStateException("boom").toLLMError               // a Throwable as an LLMError
Option.empty[String].toResult(NotFoundError("no such key", "model")) // Left(NotFoundError)
```

`toResult`, `toLLMError` and `Result.safely` map an exception with `Safety.fromThrowable`
(`org.llm4s.error`), by its type alone: an interrupt becomes a `CancelledError`, a socket timeout or a
refused connection a `NetworkError`, and anything else an `UnknownError` that keeps the exception. The
message is never read for meaning, so an exception that says `HTTP 401` or `429: unexpected token` is an
`UnknownError`; for a finer mapping, match on the exception yourself (`Try(...).toEither.left.map { ... }`).

The clients built on a vendor SDK (OpenAI, Anthropic, Bedrock, Spring AI) take one more step for an
exception their SDK threw, because an SDK often reports an HTTP failure only in its message: a message
that names HTTP status 401 or 429 becomes an `AuthenticationError` (code `401`, with the redacted message)
or a `RateLimitError`, carrying the provider's name. A message names a status only in an HTTP context, at
a word boundary - after `HTTP`, `status`, `status code`, `error code` or `response code`, before its reason
phrase (`401 Unauthorized`, `429 Too Many Requests`), or leading the message as `openai-java` and
`anthropic-java` write it (`401: <body>`) - so `Index 4012 out of bounds` or `port 14290` stays an
`UnknownError`. A JSON-style `"status": 429` or `http_status=401` counts too. Only the first 4 KiB and the
last 1 KiB of a message are scanned.

`Try` (and so
`Result.safely`) never captures an `InterruptedException`, which Scala treats as fatal, so let an
interrupt propagate or map it yourself with `toLLMError`.

To make an error yourself, use the type's smart constructor:

```scala
import org.llm4s.error.{ ConfigurationError, NotFoundError, ValidationError }

ValidationError("model", "must not be empty")
ConfigurationError("no provider configured", List("llm4s.defaultProvider"))
NotFoundError("no such key", "model")
```

## 8. Combining results

When you have a list of things to do, `Result` has helpers so you do not write the loop:

```scala
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import scala.util.Try

def parseAll(inputs: List[String]): Result[Seq[Int]] =
  Result.traverse(inputs)(s => Try(s.toInt).toResult)

parseAll(List("1", "2", "3")) // Right(Seq(1, 2, 3))
parseAll(List("1", "x", "y")) // Left(...), the first failure
```

- `Result.traverse` stops at the first failure: it does not call the function on the elements after
  it, so side effects and expensive work stop there too. `Result.sequence` returns the first failure
  in a list of results that have already been computed.
- `Result.validateAll(items)(check)` runs every check and returns **all** the failures as a
  `Left(Seq[LLMError])`: use it when you want to report every problem at once.

## 9. Recovering from failures

A retryable error is worth a retry. `ReliableClient` wraps any `LLMClient` and retries its calls, up to its
`RetryPolicy`'s `maxAttempts` in all, waiting between attempts. It is the library's one retry and circuit-breaker
mechanism. Here `client` is any `LLMClient` and `conversation` a `Conversation`, built as in
[section 3](#3-chaining-with-for-comprehensions):

```scala
import org.llm4s.reliability.{ ReliabilityConfig, ReliableClient, RetryPolicy }

import scala.concurrent.duration._

val reliable = ReliableClient(
  client,
  providerName = "openai",
  config = ReliabilityConfig(retryPolicy = RetryPolicy.exponentialBackoff(maxAttempts = 3, baseDelay = 1.second))
)

val result = reliable.complete(conversation)
```

It retries what every retry in the library retries (an error that is `isRetryable`; see
[section 4](#4-error-types-and-when-each-is-raised)). An error whose provider gave a `retryAfter` waits that long, and
a `RateLimitError` without one waits `RetryPolicy.DefaultRateLimitDelay` (30 seconds).
A `retryAfter` of up to two minutes is always waited, so a provider's usual `Retry-After: 60` is a wait and a retry.
One longer than two minutes, and than the policy's own longest delay (`exponentialBackoff`'s `maxDelay`;
`linearBackoff`'s `baseDelay * maxAttempts`; `fixedDelay`'s `delay`), is not
waited: the call ends at once with that error, still carrying its `retryAfter`, so one `Retry-After: 86400` cannot
hold a thread for a day and the caller decides what to do with the wait. Under a `deadline` too short for the wait, a
rate limit, or an error with a `retryAfter`, is returned as itself, not as a `TimeoutError`.
Every other wait is the policy's: `RetryPolicy.exponentialBackoff` (`baseDelay`, doubled after each attempt, up to `maxDelay`),
`linearBackoff`, `fixedDelay`, or your own with `RetryPolicy.custom`.

Every other error comes back unchanged straight away, whichever attempt it happens on: a
`ValidationError` on the last attempt, after a retried timeout, is still a `ValidationError`. That
includes a `ServiceError` with any other status, an `OptimisticLockFailure` and a
`CircuitOpenError`. A
`CancelledError` is never retried or wrapped, and an interrupt during a wait returns one.

When the last attempt fails with a retried error, you get that error, unchanged: its type is kept, so the code
that handles a `RateLimitError` from one call handles it after three. A `ReliabilityConfig` also sets a deadline for
the attempts taken together (five minutes by default); once it has passed no further attempt starts and the result
is a `TimeoutError`.

The same wrapper stops calling a provider that keeps failing. After `failureThreshold` failures in a row (a success
resets the count) its circuit opens, and further calls fail fast with a `CircuitOpenError` without reaching the
provider, until `recoveryTimeout` has passed and a single probe call is let through. A `CircuitOpenError` is not
retried.

A failure is an error that says the provider is in trouble or out of reach, a rejected credential included
(`AuthenticationError`). An error that says the *request* was wrong counts as neither a success nor a failure, so one
caller's bad requests do not open the circuit for everyone sharing the client: a `ValidationError`, a
`ContextLengthError`, a `ModelNotFoundError`, a `ServiceError` with status 400, 413 or 422, and a
`ContentFilteredError`. So do a cancellation and the client's own rate limit.

`ReliableClient` retries model calls. For an operation of your own, a `RetryPolicy` gives the same rule and the
same waits: `policy.isRetryable(error)` and `policy.delayFor(attemptNumber, error)`.

The [reliability guide](reliability) covers the configuration, the rate limit and the metrics. See
[Error Recovery](patterns/error-recovery) for retry strategies, fallbacks and graceful degradation.

## 10. Testing code that returns Result

Check the `Right` and the `Left` the same way you would any value. With ScalaTest's `EitherValues`,
`.value` unwraps a `Right` and `.left.value` unwraps a `Left`, failing the test with a clear message
if it is the other one:

```scala
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ResultSpec extends AnyWordSpec with Matchers with EitherValues {
  "a Result" should {
    "unwrap with EitherValues, and check the error type" in {
      val ok: Result[String]     = Right("expected")
      val failed: Result[String] = Left(ValidationError("model", "empty"))

      ok.value shouldBe "expected"
      ok.map(_.toUpperCase) shouldBe Right("EXPECTED")
      failed.left.value shouldBe a[ValidationError]
      failed.left.value.message should include("empty")
    }
  }
}
```

To test code that calls an LLM without a network, give it a client that returns what you choose.
See [Testing LLM Code](testing-with-the-testkit).

## Rules of thumb

- Return `Result` from your own functions; do not throw.
- Convert exceptions to errors where they enter your code, and errors to exceptions only where a
  framework forces you to, in one place.
- Match on specific types first, then on `isRetryable`, then a catch-all.
- Retry only what is `isRetryable`, with a limit and a delay. That leaves out a `CancelledError`, a client-error
  status, an `OptimisticLockFailure` and a `CircuitOpenError`, as the library's own retries do.
- Log `error.formatted`, show `error.message`, and never put an API key in either.

## See also

- [Basic Usage](basic-usage): your first calls and the `Result` type
- [Error Recovery](patterns/error-recovery): retries, circuit breakers and fallbacks
- [Configuration](../getting-started/configuration): named provider sections and API keys
- [Testing LLM Code](testing-with-the-testkit): testing with a scripted client
