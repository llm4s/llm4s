---
layout: page
title: ZIO Integration
description: "Use LLM4S with ZIO: llm4s-zio wraps LLMClient and Agent in ZIO effects, with ZLayer, ZIO Streams and LLMError in the error channel."
search_title: "LLM4S with ZIO: LLM calls and agents as effects"
parent: Frameworks and Runtimes
nav_order: 503
grand_parent: User Guide
type: guide
module: llm4s-zio
---

# ZIO Integration

The `llm4s-zio` module wraps the synchronous `LLMClient` and `Agent` APIs in
[ZIO](https://zio.dev) effects, shifting blocking LLM calls to ZIO's blocking
thread pool and surfacing `LLMError` directly in the ZIO error channel.

## Dependency

```scala
// build.sbt
libraryDependencies += "org.llm4s" %% "llm4s-zio" % "{{ site.data.project.latest_release }}"
```

## LLMClientZ

`LLMClientZ` is the ZIO wrapper for `LLMClient`.

### Acquire via ZLayer

Use `LLMClientZ.layer` to load the default provider section of your `application.conf` (the one
`llm4s.defaultProvider` names), build the client, and release it on scope exit:

```scala
import org.llm4s.llmconnect.model.{Conversation, UserMessage}
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.zio.LLMClientZ
import zio.{ZIO, ZIOAppDefault}

object MyApp extends ZIOAppDefault {
  def run: ZIO[Any, Any, Any] =
    (for {
      client <- ZIO.service[LLMClientZ]
      c      <- client.complete(Conversation(Seq(UserMessage("What is 2 + 2?"))))
      _      <- ZIO.debug(c.content)
    } yield ()).provide(LLMClientZ.layer)
}
```

For another section of `llm4s.providers`, name it: `LLMClientZ.layerFor(ProviderName("anthropic-main"))`
(`ProviderName` is `org.llm4s.types.ProviderModelTypes.ProviderName`).

### Wrap an existing client

```scala
import org.llm4s.zio.LLMClientZ

val wrapped: LLMClientZ = LLMClientZ(existingClient)
```

### Streaming

`streamComplete` returns a `ZStream[Any, LLMError, StreamedChunk]` that delivers chunks
incrementally. The blocking provider call runs on an interruptible blocking thread and feeds a
bounded queue, so a slow consumer applies backpressure, and stopping early or interrupting the
fiber interrupts the call. If the call fails mid-stream, chunks already received are emitted
first and the stream then fails with the `LLMError`:

```scala
client
  .streamComplete(conversation)
  .map(_.contentDelta.getOrElse(""))
  .runCollect
  .map(_.mkString)
```

### Structured output

`completeStructured` sends the conversation with a schema as the response format and completes with the reply read
into your own type: `client.completeStructured(conversation, schema)` is a `ZIO[Any, LLMError, A]`, run with
`ZIO.attemptBlockingInterrupt` like `complete`, so interrupting the fiber interrupts the provider call. A reply that is
not JSON, or does not read as `A`, fails with a `ValidationError` whose field is `structured_output`. See
[structured output](structured-output) for the schema and what each provider does with it.

## AgentZ

`AgentZ` wraps an `Agent`, shifting the blocking agent loop to ZIO's blocking pool. `client.agent(id)(configure)` builds the agent from `Agent.builder(id, client)` with `configure` applied, so tools, guardrails, handoffs and middleware are set there; a builder that does not build fails with its `LLMError`.
`LLMError` is the native error type — no wrapping needed.

```scala
for {
  agentZ <- client.agent("assistant")(_.withTools(tools).withSystemPrompt("You are concise."))
  result <- agentZ.run("Summarise this")
  _      <- ZIO.debug(result.answer.toString)
} yield ()
```

### Multi-turn conversations

```scala
for {
  s1 <- agentZ.run("What's the weather in Paris?")
  s2 <- agentZ.continueConversation(s1, "And London?")
} yield s2
```

## Streaming a run

`agentZ.stream(threadId, query)` runs one turn on a named thread and returns a
`ZStream[Any, LLMError, AgentStreamItem]`: every event of the turn, then `Done(result)`. `streamResume(threadId, answers)`
and `streamRecover(threadId)` are `resume` and `recover` as streams. A refused start or a failed turn fails the stream
with the `LLMError`. A slow consumer loses live events and receives a `StreamEvent.LiveGap` instead; it does not cancel
the run. Interrupting the stream, or stopping it early with `take`, cancels the turn and returns once it has ended, leaving
the thread for `recover`.

## Cancellation

Cancellation is by thread interrupt, matching the llm4s core contract. `LLMClientZ.complete`, `AgentZ` and the streaming
methods all run the provider call on an interruptible blocking thread, so cancelling the fiber (or
a timeout) interrupts the call instead of waiting for it to finish.

## Effectful tools (`ToolZ`)

`ToolZ` builds typed tools (using `SchemaOf` parameter validation and `ReadWriter` codecs just like `Tool.of`) whose
handler returns `ZIO[R, E, B]`. `ToolZ.of` captures the current ZIO `Runtime[R]`, preserving services in `R`, `FiberRef`
context and ZIO thread pools. Interrupting the agent run interrupts the in-flight handler fiber and runs its finalizers;
typed errors `E` (formatted via `ToolErrorRenderer[E]`, with built-in givens for `String`, `LLMError`, `Throwable` and
`Nothing`) become tool errors that the model sees:

```scala
import org.llm4s.agent.Agent
import org.llm4s.error.LLMError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.schema.SchemaOf
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.zio.{ AgentZ, ToolErrorRenderer, ToolZ }
import upickle.default.ReadWriter
import zio.ZIO

final case class WeatherArgs(city: String) derives SchemaOf, ReadWriter
final case class Forecast(city: String, celsius: Double) derives ReadWriter
final case class LookupError(reason: String)

given ToolErrorRenderer[LookupError] with {
  def render(error: LookupError): String = error.reason
}

def weatherAgent(client: LLMClient): ZIO[Any, LLMError, String] =
  for {
    tool <- ToolZ.of[Any, LookupError, WeatherArgs, Forecast]("get_weather", "Look up a city forecast") { args =>
      if (args.city.isEmpty) ZIO.fail(LookupError("city must not be empty"))
      else ZIO.succeed(Forecast(args.city, 21.0))
    }
    registry <- ZIO.fromEither(ToolRegistry.of(Seq(tool)))
    agent    <- ZIO.fromEither(Agent.builder("assistant", client).withTools(registry).build())
    result   <- AgentZ(agent).run("What is the weather in Oslo?")
  } yield result.answer.getOrElse("")
```

## Serving an agent over HTTP

[Serving an Agent over HTTP](http-reference-apps) includes a tested ZIO HTTP app over `AgentZ`: `POST /chat` answers
as JSON and `POST /chat/stream` streams `AgentZ.stream` as server-sent events, with errors mapped to HTTP statuses and
the run cancelled when the client disconnects. Run it with
`sbt "examplesHttp/runMain org.llm4s.examples.http.ziohttp.ZioChatServerMain --fake"`.

## Error handling

`LLMError` flows naturally in the ZIO error channel:

```scala
client.complete(conversation).catchAll { err =>
  ZIO.debug(s"LLM error: ${err.message}") *> ZIO.fail(err)
}
```

## Environment variables

The variables llm4s reads, such as `OPENAI_API_KEY`, are listed in
[Environment variables llm4s reads](../getting-started/configuration#environment-variables-llm4s-reads).
The provider and model are chosen by a named section in `application.conf`; see
[Named provider sections](../getting-started/configuration#named-provider-sections).

## Differences from `Agent`

`AgentZ` is a deliberately thin wrapper over `Agent.start` and `AgentRun.await`. It exposes `run`,
`continueConversation`, `recover` and `resume`, each taking a `RunConfig` and returning
`ZIO[Any, LLMError, AgentResult]`, `abandon`, and the streaming methods below. It does not expose a named `ThreadId` on `run` (each `run` starts a
new thread, and `continueConversation` continues the thread of a previous result) or `history`; for
those, build the `Agent` yourself and call `agent.start(...)` inside `ZIO.attemptBlocking`.

Interrupting the fiber (or a timeout) cancels the run and returns once its turn has ended, so the
thread can be recovered at once with `recover` - or closed without running anything again with
`abandon(threadId, reason)`, which wraps `Agent.abandon` and returns `ZIO[Any, LLMError, Unit]`. A one-shot
`run(query)`'s thread has an id no result carries, so a `run` that fails or is interrupted forgets its thread once the
turn has ended, as `Agent.run` does; to keep a turn for `recover`, name its thread with `stream(threadId, query)`.

Errors arrive in the `LLMError` channel: a provider, tool or middleware failure is a `GraphError`
(a provider error is `GraphError.NodeFailed(cause)`; an exception thrown by user code arrives as a
`NodeFailed` carrying the original). A guardrail block, the step limit and a suspension for approval
are not failures: they are the `AgentResult`'s `status`.

Tool calls are not a failure of the effect either. When the model calls a tool with arguments that do not
fit the tool's schema, the agent hands a structured error result (`{"error": ...}`) back to the model so it
can correct itself; the run continues and only the step limit or a provider error ends it. If you
need to see those results, read the `ToolMessage`s in `AgentResult.messages`.
