---
layout: page
title: cats-effect Integration
description: "Use LLM4S with cats-effect: llm4s-effect wraps LLMClient and Agent in IO, streams with fs2 and keeps blocking calls off the compute pool."
search_title: "LLM4S with cats-effect and fs2: LLM calls in IO"
parent: Frameworks and Runtimes
nav_order: 502
grand_parent: User Guide
type: guide
module: llm4s-effect
---

# cats-effect Integration

The `llm4s-effect` module wraps the synchronous `LLMClient` and `Agent` APIs in
[cats-effect](https://typelevel.org/cats-effect/) `IO` (or any `Async[F]` type),
keeping the compute thread pool free while long-running LLM calls block on the
dedicated blocking pool.

## Dependency

```scala
// build.sbt
libraryDependencies += "org.llm4s" %% "llm4s-effect" % "{{ site.data.project.latest_release }}"
```

## LLMClientIO

`LLMClientIO[F[_]]` is the cats-effect wrapper for `LLMClient`.

### Acquire from the environment

Use `LLMClientIO.resource[F]` to load the default provider section of your `application.conf` (the one
`llm4s.defaultProvider` names), build the client, and release it on scope exit:

```scala
import cats.effect.{IO, IOApp}
import org.llm4s.effect.cats.LLMClientIO
import org.llm4s.llmconnect.model.{Conversation, UserMessage}

object MyApp extends IOApp.Simple {
  def run: IO[Unit] =
    LLMClientIO.resource[IO].use { client =>
      for {
        completion <- client.complete(Conversation(Seq(UserMessage("What is 2 + 2?"))))
        _          <- IO.println(completion.content)
      } yield ()
    }
}
```

For another section of `llm4s.providers`, name it: `LLMClientIO.resourceFor[IO](ProviderName("anthropic-main"))`
(`ProviderName` is `org.llm4s.types.ProviderModelTypes.ProviderName`). Acquire one resource per provider to use several.

### Wrap an existing client

If you already hold an `LLMClient` (e.g. constructed manually):

```scala
import org.llm4s.effect.cats.LLMClientIO

val wrapped = LLMClientIO[IO](existingClient)
```

### Streaming

`streamComplete` returns an `fs2.Stream[F, StreamedChunk]` that delivers chunks incrementally.
The blocking provider call runs on an interruptible blocking thread and feeds a bounded queue,
so a slow consumer applies backpressure to the provider thread, and stopping early (`take`,
fiber cancellation) interrupts the call. If the call fails mid-stream, chunks already received
are emitted first and the stream then fails with `LLMException`:

```scala
client
  .streamComplete(conversation)
  .evalMap(chunk => IO.print(chunk.contentDelta.getOrElse("")))
  .compile
  .drain
```

### Structured output

`completeStructured` sends the conversation with a schema as the response format and completes with the reply read
into your own type: `client.completeStructured(conversation, schema)` is an `F[A]`, run on an interruptible blocking
thread like `complete`, so cancelling the fiber interrupts the provider call. A reply that is not JSON, or does not
read as `A`, raises an `LLMException` whose `error` is a `ValidationError` with field `structured_output`. See
[structured output](structured-output) for the schema and what each provider does with it.

## AgentIO

`AgentIO[F[_]]` wraps an `Agent`, shifting the blocking agent loop to the blocking pool. `client.agent(id)(configure)` builds the agent from `Agent.builder(id, client)` with `configure` applied, so tools, guardrails, handoffs and middleware are set there; a builder that does not build fails the effect with its error.

```scala
for {
  agentIO <- client.agent("assistant")(_.withTools(tools).withSystemPrompt("You are concise."))
  result  <- agentIO.run("Summarise this")
  _       <- IO.println(result.answer)
} yield ()
```

### Multi-turn conversations

```scala
for {
  s1 <- agentIO.run("What's the weather in Paris?")
  s2 <- agentIO.continueConversation(s1, "And London?")
} yield s2
```

## Streaming a run

`agentIO.stream(threadId, query)` runs one turn on a named thread and returns a `Stream[F, AgentStreamItem]`: every
event of the turn, then `Done(result)`. `streamResume(threadId, answers)` and `streamRecover(threadId)` are `resume` and
`recover` as streams. A refused start or a failed turn raises `LLMException`. A slow consumer loses live events and
receives a `StreamEvent.LiveGap` instead; it does not cancel the run. Interrupting the stream cancels the turn and returns
once it has ended, leaving the thread for `recover`.

## Cancellation

Cancellation is by thread interrupt, matching the llm4s core contract. `LLMClientIO.complete`, `AgentIO` and the streaming
methods all run the provider call on an interruptible blocking thread, so cancelling the fiber (or
a timeout) interrupts the call instead of waiting for it to finish.

## Effectful tools (`ToolIO`)

`ToolIO` builds typed tools (using `SchemaOf` parameter validation and `ReadWriter` codecs just like `Tool.of`) whose
handler returns `F[R]` (`IO[R]`). Handlers run on your cats-effect runtime through a `Dispatcher[F]`; when the agent run
is cancelled or times out, the in-flight `IO` fiber is cancelled and its finalizers run before cancellation completes.
Failed effects (`LLMException`, `Either[String, R]` via `ToolIO.either`, or other non-fatal errors) become tool errors
that the model receives on its next turn:

```scala
import cats.effect.IO
import org.llm4s.agent.Agent
import org.llm4s.effect.cats.{ AgentIO, LLMException, ToolIO }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.schema.SchemaOf
import org.llm4s.toolapi.ToolRegistry
import upickle.default.ReadWriter

final case class WeatherArgs(city: String) derives SchemaOf, ReadWriter
final case class Forecast(city: String, celsius: Double) derives ReadWriter

def weatherAgent(client: LLMClient): IO[String] =
  ToolIO
    .resource[IO, WeatherArgs, Forecast]("get_weather", "Look up a city forecast") { args =>
      IO.pure(Forecast(args.city, 21.0))
    }
    .use { tool =>
      for {
        registry <- IO.fromEither(ToolRegistry.of(Seq(tool)).left.map(LLMException(_)))
        agent <- IO.fromEither(
          Agent.builder("assistant", client).withTools(registry).build().left.map(LLMException(_))
        )
        result <- AgentIO[IO](agent).run("What is the weather in Oslo?")
      } yield result.answer.getOrElse("")
    }
```

If you already hold an implicit `Dispatcher[F]`, use `ToolIO.of` or `ToolIO.either` directly instead of `ToolIO.resource`.

## Error handling

All `LLMError` values are raised as `LLMException` in the `F` error channel:

```scala
import org.llm4s.effect.cats.LLMException

client.complete(conversation).handleErrorWith {
  case e: LLMException => IO.println(s"LLM error: ${e.error.message}")
  case t               => IO.raiseError(t)
}
```

## Serving an agent over HTTP

[Serving an Agent over HTTP](http-reference-apps) is a tested http4s (Ember) app over `AgentIO[IO]`: `POST /chat`
answers as JSON and `POST /chat/stream` streams the answer as server-sent events, with errors mapped to HTTP statuses
and the run cancelled when the client disconnects. Run it with `sbt "examplesHttp/run --fake"`. The same guide has a
Tapir variant: the two endpoints as Tapir definitions with typed error outputs, served by `tapir-http4s-server` over
the same `AgentIO[IO]`, with generated OpenAPI documentation and a Swagger UI at `/docs`.

## Environment variables

The variables llm4s reads, such as `OPENAI_API_KEY`, are listed in
[Environment variables llm4s reads](../getting-started/configuration#environment-variables-llm4s-reads).
The provider and model are chosen by a named section in `application.conf`; see
[Named provider sections](../getting-started/configuration#named-provider-sections).

## Differences from `Agent`

`AgentIO` is a deliberately thin wrapper over `Agent.start` and `AgentRun.await`. It exposes `run`,
`continueConversation`, `recover` and `resume`, each taking a `RunConfig` and returning an `F[AgentResult]`, `abandon`,
and the streaming methods above.
It does not expose a named `ThreadId` on `run` (each `run` starts a new thread, and
`continueConversation` continues the thread of a previous result) or `history`; for those, build the
`Agent` yourself and call `agent.start(...)` inside `IO.blocking`.

Cancelling the fiber cancels the run and returns once its turn has ended, so the thread can be
recovered at once with `recover` - or closed without running anything again with
`abandon(threadId, reason)`, which wraps `Agent.abandon` and returns `F[Unit]`. A one-shot `run(query)`'s thread
has an id no result carries, so a `run` that fails or is cancelled forgets its thread once the turn has ended, as
`Agent.run` does; to keep a turn for `recover`, name its thread with `stream(threadId, query)`.

Errors arrive as `LLMException` in the effect's error channel: a provider, tool or middleware failure
is a `GraphError` (a provider error is `GraphError.NodeFailed(cause)`; an exception thrown by user
code arrives as a `NodeFailed` carrying the original). A guardrail block, the step limit and a
suspension for approval are not failures: they are the `AgentResult`'s `status`.

Tool calls are not a failure of the effect either. When the model calls a tool with arguments that do not
fit the tool's schema, the agent hands a structured error result (`{"error": ...}`) back to the model so it
can correct itself; the run continues and only the step limit or a provider error ends it. If you
need to see those results, read the `ToolMessage`s in `AgentResult.messages`.
