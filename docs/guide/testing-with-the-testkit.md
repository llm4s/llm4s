---
layout: page
title: Testing with the Testkit
description: "Test code that calls an LLM with llm4s-testkit: a scriptable fake LLMClient that records what you sent and never touches the network."
search_title: "Test LLM code in Scala with the LLM4S testkit"
parent: Core
nav_order: 113
grand_parent: User Guide
cites_closed_issues: [1497]
cites_issues: [459]
---

# Testing with the Testkit

`llm4s-testkit` is a scriptable fake `LLMClient` for the tests of **your** code. It answers from a script you write, records what your code sent, and never touches the network, so a test that calls an LLM is fast, free and the same on every run.

It is for people who *use* llm4s. If you are writing a provider module, see [Writing a provider](writing-a-provider) instead (`llm4s-provider-testkit`).

```sbt
// same version as llm4s-core; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-testkit" % llm4sVersion % Test
```

The module depends on `llm4s-core` only and has no test framework in its API, so it works with whichever one you use. The examples below use ScalaTest; [Other test frameworks](#other-test-frameworks) shows the same test in MUnit, munit-cats-effect, weaver and ZIO Test.

## A first test

A `Reply` is what one call returns. `ScriptedLLMClient.sequence` answers the first call with the first reply, the second call with the second, and so on. Every example on this page needs these imports; each section adds the ones its own code needs.

```scala
import org.llm4s.llmconnect.model._
import org.llm4s.testkit.{ Reply, ScriptedLLMClient, UnscriptedCallError }
```

```scala
val client = ScriptedLLMClient.sequence(Reply.text("Paris"))
val result = client.complete(Conversation(Seq(UserMessage("Capital of France?"))), CompletionOptions())

result.map(_.content) shouldBe Right("Paris")
client.callCount shouldBe 1
```

## Check what your code sent

Every request is recorded, in order, whether it came through `complete` or `streamComplete`:

```scala
client.calls.head.lastUserText shouldBe Some("Capital of France?")
```

A `RecordedCall` also holds the whole `conversation`, the `options` and whether it was `streamed`, so a test can check the system prompt, the temperature or the tools your code offered.

## An agent with a tool, end to end

Here is a small feature built on an `Agent` with one tool of its own:

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.GraphError
import org.llm4s.error.{ LLMError, ProcessingError, RateLimitError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.toolapi._
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import upickle.default._
```

```scala
final case class Temperature(city: String, celsius: Double) derives ReadWriter

val temperatureTool: Result[ToolFunction[Temperature]] =
  ToolBuilder[Temperature](
    "get_temperature",
    "Current temperature in a city, in Celsius.",
    Schema
      .`object`[Map[String, Any]]("Parameters")
      .withProperty(Schema.property("city", Schema.string("City name")))
  ).withHandler(params => params.getString("city").map(city => Temperature(city, 21.0))).build()

def packingAdvice(client: LLMClient, city: String): Result[String] =
  for {
    tool     <- temperatureTool
    registry <- ToolRegistry.of(Seq(tool))
    agent    <- Agent.builder("packing-assistant", client).withTools(registry).build()
    run      <- agent.run(s"What should I pack for $city today?")
    answer   <- run.answer.toRight(ProcessingError("packing-advice", s"the run did not complete: ${run.status}"))
  } yield answer
```

The model's side of the conversation is the script: first it asks for the tool, then it answers with what the tool returned.

```scala
val client = ScriptedLLMClient.sequence(
  Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
  Reply.text("It is 21 degrees in Oslo: pack light layers.")
)

packingAdvice(client, "Oslo") shouldBe Right("It is 21 degrees in Oslo: pack light layers.")
```

The tool's arguments are a JSON object written as a string, so the test needs no JSON library. Text that is not a JSON object throws an `IllegalArgumentException` when the script is built, naming the tool, rather than failing later inside the code under test. Without an `id`, the client numbers the call (`call-1-1`: call 1, first tool call); `id = Some("...")` sets one. For an answer that calls several tools, chain `.withToolCall(name, argumentsJson)`; `Reply.toolCalls(...)` takes core's `ToolCall`s as they are.

The recorded calls show what the agent really did:

```scala
client.callCount shouldBe 2
client.calls.head.options.tools.map(_.name) shouldBe Seq("get_temperature")
client.calls(1).messages.last.content should include("21")
```

The first request offered the tool, and the second carried the tool's result back to the model.

## Make the provider fail

`Reply.failure` takes any `LLMError`, so a test can see how your code reacts to a rate limit, a timeout or a bad key, with the real error types:

```scala
val failing = ScriptedLLMClient.sequence(Reply.failure(RateLimitError(ProviderId("openai"))))

val outcome = packingAdvice(failing, "Oslo")

outcome.left.map(providerError) shouldBe Left(RateLimitError(ProviderId("openai")))
```

An agent wraps a provider error in a `GraphError.NodeFailed` that names the failing node; the error you scripted is its `cause`. `providerError` is the small helper that takes it out:

```scala
def providerError(error: LLMError): LLMError = error match {
  case GraphError.NodeFailed(_, _, cause) => cause
  case other                              => other
}
```

To test retries, put the scripted client under a `ReliableClient`, with a retry policy whose delay is short enough that the test does not wait. A rate limit is the exception: the policy waits the delay the provider asked for (`retryAfter`), else `RetryPolicy.DefaultRateLimitDelay` (30 seconds), whatever its own delay. So script a `RateLimitError` with a short `retryAfter`, as below; a `RateLimitError` without one makes the test wait 30 seconds:

```scala
import org.llm4s.reliability.{ ReliabilityConfig, ReliableClient, RetryPolicy }
import scala.concurrent.duration._
```

```scala
val limited  = RateLimitError(ProviderId("openai"), retryAfter = 1.millis)
val flaky    = ScriptedLLMClient.sequence(Reply.failure(limited), Reply.text("recovered"))
val quick    = ReliabilityConfig.default.withRetryPolicy(RetryPolicy.fixedDelay(maxAttempts = 3, delay = 1.millis))
val reliable = ReliableClient(flaky, "openai", quick)

reliable.complete(conversation, options).map(_.content) shouldBe Right("recovered")
flaky.callCount shouldBe 2
```

(`conversation` and `options` are any `Conversation` and `CompletionOptions`.)

## When the code makes a call you did not script

A call past the end of the script does not hang or throw. It returns a `Left(UnscriptedCallError)`: an error type of its own, so a test can tell "my code made a call I did not script" apart from any error a provider (or a `Reply.failure`) returns. It carries the `callNumber`, the `reason` and the `lastMessage`, and its message says which call it was and what was asked, so a test that makes one call too many fails with a message that explains why:

```scala
val error = ScriptedLLMClient.sequence().complete(conversation, options).left.value

error shouldBe an[UnscriptedCallError]
error.message should include("no reply is scripted for call 1")
error.message should include("Capital of France?")
```

Inside an agent, that error arrives wrapped in the same `NodeFailed` as any provider error. It is not retryable, so a `ReliableClient` does not retry it.

## Check that every reply was used

The opposite mistake is quieter: the code makes fewer calls than you scripted, usually because it took a wrong branch, and the test still passes. `assertExhausted()` returns `Right(())` when every reply of a `sequence` script was used, and otherwise a `Left` whose message names each unused reply and its position:

```scala
val client = ScriptedLLMClient.sequence(Reply.text("Paris"), Reply.text("Rome"))
client.complete(conversation, options)

client.remaining shouldBe 1
client.assertExhausted().left.value should include("""reply 2: text "Rome"""")
```

The message reads:

```text
1 of 2 scripted replies was not used (the code under test made 1 call):
  reply 2: text "Rome"
```

End a test with `client.assertExhausted() shouldBe Right(())`, or let a fixture do it for every test, as the next sections show. `remaining` and `unusedReplies` give the same information as values. A `respondingTo` or `always` client has no fixed script, so for it nothing is ever unused.

## From llm4s-effect and llm4s-zio

The scripted client is an ordinary `LLMClient`, so it drives an agent run through `AgentIO` (cats-effect, `llm4s-effect`) or `AgentZ` (ZIO, `llm4s-zio`) exactly as through `Agent`. Both examples use the same agent as above, built by a small helper:

```scala
def packingAgent(client: LLMClient): Result[Agent] =
  for {
    tool  <- temperatureTool
    tools <- ToolRegistry.of(Seq(tool))
    agent <- Agent.builder("packing-assistant", client).withTools(tools).build()
  } yield agent
```

With cats-effect:

```scala
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.effect.cats.AgentIO
```

```scala
val client = ScriptedLLMClient.sequence(
  Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
  Reply.text("It is 21 degrees in Oslo: pack light layers.")
)

val run = AgentIO[IO](packingAgent(client).value).run("What should I pack for Oslo today?").unsafeRunSync()

run.answer shouldBe Some("It is 21 degrees in Oslo: pack light layers.")
client.callCount shouldBe 2
client.calls.head.options.tools.map(_.name) shouldBe Seq("get_temperature")
client.calls(1).messages.last.content should include("21")
```

With ZIO, in a `ZIOSpecDefault` test, with the same `client`:

```scala
import org.llm4s.zio.AgentZ
import zio.ZIO
import zio.test.*
```

```scala
for {
  agent <- ZIO.fromEither(packingAgent(client))
  run   <- AgentZ(agent).run("What should I pack for Oslo today?")
} yield assertTrue(
  run.answer.contains("It is 21 degrees in Oslo: pack light layers."),
  client.callCount == 2,
  client.calls.head.options.tools.map(_.name) == Seq("get_temperature"),
  client.calls(1).messages.last.content.contains("21")
)
```

A call the script has no reply for fails the effect like any provider error: `AgentIO` raises an `LLMException` whose `error` is the `NodeFailed` around the `UnscriptedCallError`, and `AgentZ` fails with that `NodeFailed`. These examples are the `ScriptedAgentIOSpec` and `ScriptedAgentZSpec` tests of `llm4s-effect` and `llm4s-zio`, which depend on the testkit `% Test` as your build would.

## Other test frameworks

The testkit has no test framework in its API, so each framework needs a few lines of glue: a fixture that gives each test a fresh scripted client and fails the test when a scripted reply was not used. Each example below tests the same packing assistant as above, and is a suite in `modules/samples` that CI runs. They reuse `temperatureTool` and `packingAdvice` from [An agent with a tool, end to end](#an-agent-with-a-tool-end-to-end).

### MUnit

```sbt
libraryDependencies += "org.scalameta" %% "munit" % "1.0.0" % Test
```

A `FunFixture` whose teardown fails the test:

```scala
def scripted(replies: Reply*): FunFixture[ScriptedLLMClient] =
  FunFixture(
    setup = _ => ScriptedLLMClient.sequence(replies*),
    teardown = client => client.assertExhausted().left.foreach(unused => fail(unused))
  )
```

```scala
scripted(
  Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
  Reply.text("It is 21 degrees in Oslo: pack light layers.")
).test("the packing assistant calls the tool, then answers") { client =>
  assertEquals(packingAdvice(client, "Oslo"), Right("It is 21 degrees in Oslo: pack light layers."))
  assertEquals(client.calls.head.options.tools.map(_.name), Seq("get_temperature"))
}
```

### munit-cats-effect

```sbt
libraryDependencies += "org.typelevel" %% "munit-cats-effect" % "2.0.0" % Test
```

With cats-effect, the fixture is a `Resource` whose release fails when a reply was not used. The same resource serves munit-cats-effect and weaver:

```scala
def scripted(replies: Reply*): Resource[IO, ScriptedLLMClient] =
  Resource.make(IO(ScriptedLLMClient.sequence(replies*)))(client =>
    // `defer`: check when the release runs, after the test, not when the release is built
    IO.defer(IO.fromEither(client.assertExhausted().left.map(unused => new AssertionError(unused))))
  )
```

`IO.defer` matters: `ResourceFunFixture` builds the release as soon as the resource is acquired, and without it the check would run then, before the test made any call. The test builds its agent through `LLMClientIO`:

```scala
import cats.effect.{ IO, Resource }
import munit.CatsEffectSuite
import org.llm4s.effect.cats.{ LLMClientIO, LLMException }
```

```scala
val packing = ResourceFunFixture(
  scripted(
    Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
    Reply.text("It is 21 degrees in Oslo: pack light layers.")
  )
)

packing.test("the packing assistant calls the tool, then answers") { client =>
  for {
    tools <- IO.fromEither(temperatureTool.flatMap(tool => ToolRegistry.of(Seq(tool))).left.map(new LLMException(_)))
    agent <- LLMClientIO[IO](client).agent("packing-assistant")(_.withTools(tools))
    run   <- agent.run("What should I pack for Oslo today?")
  } yield {
    assertEquals(run.answer, Some("It is 21 degrees in Oslo: pack light layers."))
    assertEquals(client.calls.head.options.tools.map(_.name), Seq("get_temperature"))
  }
}
```

### weaver

```sbt
libraryDependencies += "com.disneystreaming" %% "weaver-cats" % "0.8.4" % Test
testFrameworks += new TestFramework("weaver.framework.CatsEffect")
```

From 0.9.0 weaver is published as `"org.typelevel" %% "weaver-cats"` and needs cats-effect 3.6; the code is the same. A script belongs to one test, so each test `use`s its own `scripted` resource (the one above) rather than a suite-wide `SharedResource`:

```scala
test("the packing assistant calls the tool, then answers") {
  scripted(
    Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
    Reply.text("It is 21 degrees in Oslo: pack light layers.")
  ).use { client =>
    for {
      tool  <- IO.fromEither(temperatureTool.left.map(new LLMException(_)))
      tools <- IO.fromEither(ToolRegistry.of(Seq(tool)).left.map(new LLMException(_)))
      agent <- LLMClientIO[IO](client).agent("packing-assistant")(_.withTools(tools))
      run   <- agent.run("What should I pack for Oslo today?")
    } yield expect.all(
      run.answer.contains("It is 21 degrees in Oslo: pack light layers."),
      client.calls.head.options.tools.map(_.name) == Seq("get_temperature")
    )
  }
}
```

### ZIO Test

```sbt
libraryDependencies ++= Seq(
  "dev.zio" %% "zio-test"     % zioVersion % Test,
  "dev.zio" %% "zio-test-sbt" % zioVersion % Test
)
```

A `ZLayer` provides the scripted client and the `LLMClientZ` over it. Its finalizer fails the test when the test succeeded but left a reply unused; a test that already failed keeps its own error:

```scala
import org.llm4s.zio.LLMClientZ
import zio.{ Exit, ZIO, ZLayer }
import zio.test.*
```

```scala
def scripted(replies: Reply*): ZLayer[Any, Nothing, ScriptedLLMClient & LLMClientZ] =
  ZLayer.scoped(
    ZIO.acquireReleaseExit(ZIO.succeed(ScriptedLLMClient.sequence(replies*))) {
      case (client, Exit.Success(_)) =>
        ZIO.fromEither(client.assertExhausted()).orDieWith(unused => new AssertionError(unused))
      case _ => ZIO.unit // the test already failed: keep its own error
    }
  ) >+> ZLayer.fromFunction((client: ScriptedLLMClient) => LLMClientZ(client))
```

```scala
test("the packing assistant calls the tool, then answers") {
  for {
    client <- ZIO.service[ScriptedLLMClient]
    tools  <- ZIO.fromEither(temperatureTool.flatMap(tool => ToolRegistry.of(Seq(tool))))
    agent  <- ZIO.serviceWithZIO[LLMClientZ](_.agent("packing-assistant")(_.withTools(tools)))
    run    <- agent.run("What should I pack for Oslo today?")
  } yield assertTrue(
    run.answer.contains("It is 21 degrees in Oslo: pack light layers."),
    client.calls.head.options.tools.map(_.name) == Seq("get_temperature")
  )
}.provide(
  scripted(
    Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
    Reply.text("It is 21 degrees in Oslo: pack light layers.")
  )
)
```

Each suite also has a test that proves its fixture fails a test that leaves a reply unused: `TestkitMUnitSuite`, `TestkitMUnitCatsEffectSuite`, `TestkitWeaverSuite` and `TestkitZioSpec`, in `modules/samples/src/test/scala/org/llm4s/samples/guides`.

## Choose the reply from the conversation

When the answer should not depend on how many calls came before, use `respondingTo`. The first case that matches the conversation decides the reply; a conversation no case matches fails like an unscripted call:

```scala
val client = ScriptedLLMClient.respondingTo {
  case LastUser(text) if text.contains("Oslo")  => Reply.text("cold")
  case LastUser(text) if text.contains("Cairo") => Reply.text("hot")
}

client.complete(Conversation(Seq(UserMessage("Weather in Cairo?"))), options).map(_.content) shouldBe Right("hot")
client.complete(Conversation(Seq(UserMessage("Weather in Oslo?"))), options).map(_.content) shouldBe Right("cold")
```

`LastUser` is one of the extractors the kit has for these rules. Each matches the `Conversation` of a call and says where in a turn the call is:

```scala
import org.llm4s.testkit.{ AfterCorrection, AfterToolResult, EndsWithUser, LastUser }
```

| Extractor | Matches | Extracts |
|---|---|---|
| `EndsWithUser(text)` | The last message is a user message: the first model call of a turn. | Its text. |
| `LastUser(text)` | The conversation has a user message, whatever follows it: every call of a turn. | The text of the latest one, which is also `conversation.lastUserText` and `RecordedCall.lastUserText`. |
| `AfterToolResult(tool, content)` | The last message is a tool result: the model call after a tool ran. | The tool's name and the result's text. |
| `AfterToolResults(results)` | The same, when the model called several tools at once. | Every result that ends the conversation, as `(tool, content)` in order. |
| `AfterCorrection()` | The last message is the agent's request to correct a structured answer. | Nothing: write the parentheses. |

With them the agent of [An agent with a tool, end to end](#an-agent-with-a-tool-end-to-end) is scripted by what it sends, not by the order of its calls:

```scala
val client = ScriptedLLMClient.respondingTo {
  case EndsWithUser(s"What should I pack for $city today?") =>
    Reply.toolCall("get_temperature", s"""{"city": "$city"}""")
  case AfterToolResult("get_temperature", result) if result.contains("21") =>
    Reply.text("Pack light layers.")
}

packingAdvice(client, "Oslo") shouldBe Right("Pack light layers.")
client.callCount shouldBe 2
```

A tool result carries the id of its call, not the tool's name. `AfterToolResult` reads the name from the call with that id in the assistant message right before the results, and does not match when that call is not there, rather than guess. When the model called several tools at once the conversation ends with one result for each: `AfterToolResult` extracts the last of them, and `AfterToolResults` all of them.

An agent built with `withOutput` asks the model once more when its answer does not match the schema. `AfterCorrection()` matches that request, so a test can script the invalid answer and the corrected one. The request is a user message too, so its rule goes before one for `EndsWithUser`:

```scala
val temperatureSchema: ObjectSchema[Temperature] = ObjectSchema[Temperature](
  "A temperature reading",
  Seq(
    PropertyDefinition("city", StringSchema("City name")),
    PropertyDefinition("celsius", NumberSchema("Degrees Celsius"))
  )
)
```

```scala
val client = ScriptedLLMClient.respondingTo {
  case AfterCorrection() => Reply.text("""{"city": "Oslo", "celsius": 21}""")
  case EndsWithUser(_)   => Reply.text("""{"city": "Oslo", "celsius": "mild"}""")
}

val reading = for {
  agent   <- Agent.builder("weather-reader", client).withOutput(temperatureSchema).build()
  run     <- agent.run("How warm is Oslo?")
  reading <- run.decodeOutput[Temperature]
} yield reading

reading shouldBe Right(Temperature("Oslo", 21.0))
client.callCount shouldBe 2
```

`ScriptedLLMClient.always(reply)` gives every call the same reply.

## Streaming

`streamComplete` replays the reply as chunks: the text in pieces of at most `chunkSize` characters (16 unless you change it), each tool call, then a last chunk that carries the finish reason (`stop`, or `tool_calls` when the reply calls tools).

```scala
import scala.collection.mutable.ArrayBuffer
```

```scala
val client = ScriptedLLMClient.sequence(Reply.text("Hello, world")).withChunkSize(5)

val chunks = ArrayBuffer.empty[StreamedChunk]
client.streamComplete(conversation, options)(chunks += _)

chunks.flatMap(_.contentDelta).mkString shouldBe "Hello, world"
chunks.last.finishReason shouldBe Some(FinishReason.Stop)
```

## Usage, model and context window

A reply can report token usage and a model name (`Reply.text("hi").withModel("gpt-test").withUsage(...)`), which is what code that tracks cost reads. The client reports a 128,000-token context window and reserves 4,096 tokens for the answer; `withContextWindow` and `withReserveCompletion` change that, which is how you test code that trims a conversation to fit.

## Record and replay a provider's HTTP

A scripted client sits above the provider, so it never sees the request the provider client builds. A `temperature` the model refuses, or a `max_tokens` over its limit, passes every scripted test and fails on the first real call. `CassetteHttpClient` records what a real provider client sends and gets back over HTTP, once, into a JSON file (a cassette), then replays it in every later run with no network and no API key. A request that no longer matches the recording fails the test and names the field that changed ([#459](https://github.com/llm4s/llm4s/issues/459)).

```scala
import org.llm4s.testkit.{ CassetteHttpClient, CassetteMismatchError, CassetteMode }
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.{ LLMConnect, LlmClientOptions }
import scala.util.Using
```

Pass it to the provider client as its HTTP client. With `RecordIfMissing`, the first run (with a real key in `providerConfig`) records the cassette; commit it, and every later run replays it. The live client is yours: create it, and close it when the test is done, since neither the cassette nor the provider client closes a client it was given. A run that replays never sends through it. Close the cassette client too: that releases its hold on the cassette, which several clients can share.

```scala
Using.resource(Llm4sHttpClient.create()) { live =>
  Using.resource(CassetteHttpClient(cassettePath, CassetteMode.RecordIfMissing, live).value) { cassette =>
    val client = LLMConnect.getClient(providerConfig, LlmClientOptions.default.withHttpClient(cassette))

    client.flatMap(_.complete(conversation)).map(_.content) shouldBe Right("Paris")
```

When your code changes what it sends, replay fails with a `CassetteMismatchError` instead of calling the provider:

```scala
    val changed = client.flatMap(_.complete(conversation, CompletionOptions().withTemperature(0.2)))
    changed.swap.toOption.collect { case e: CassetteMismatchError => e.reason } shouldBe
      Some("the body differs from the recorded one at $.temperature: recorded (absent), sent 0.2")
  }
}
```

- **Modes.** `Replay` only reads the cassette and fails if it is missing. `Record` starts it over and sends every request through the live client. `RecordIfMissing` records when the file is absent and replays when it is there, so a run with the cassette checked in never reaches the network. `RecordNew` replays what the cassette holds and records, appended, every request it lacks: use it to complete a cassette a failed or timed-out live call left partial, or to add a step, not in CI. It does not write a `401`, `403`, `429` or `5xx` answer, so the next run asks again. It does not replay a recording whose response had a value masked, such as a token exchange's `access_token`: that request goes live, so the client holds a real token for the calls that follow, and the fresh exchange replaces the old one in the file. `CassetteHttpClient.replay(path)` replays with no live client at all.
- **Matching.** A request matches a recording with the same method, URL and body; a JSON body is compared as JSON, so key order does not matter, and its prompts are compared exactly, after that masking. Headers are not compared by default, so a dummy key replays a recording made with a real one. Name the ones that matter in `matchHeaders` (`CassetteHttpClient(path, mode, live, matchHeaders = Seq("anthropic-beta"))`, or `CassetteHttpClient.replay(path, Seq("anthropic-beta"))`): their values are written to the cassette, and a replayed request whose value differs fails with a `CassetteMismatchError` naming the header. A credential header (`Authorization`, `x-api-key`, anything named like a key, token, secret or cookie) is never compared and stays masked; naming one is an error. Each recording plays once per client; a request made twice gets its two recordings in the order they were recorded. `unplayed` lists the ones no request asked for.
- **Several clients, one cassette.** Clients that record to the same file in one JVM (a target model and a judge model, say) share its interactions and its write lock, so the cassette keeps every client's exchanges and a later replay serves them all. Open them all before either sends: opening one in `Record` starts the shared cassette over. Close each one when done: once the last client on a file is closed, the next one reads the file afresh.
- **Secrets.** Written as `[REDACTED]`: every key llm4s holds as a `Secret`, wherever it appears; the value of every request header except a few harmless ones (`Accept`, `Content-Type`, `User-Agent`, `anthropic-version`, ...), so a gateway token in a custom header is masked too; credential response headers (`Set-Cookie`, ...), credential query parameters (`key`, `api_key`, ..., the name checked percent-decoded) and the URL's `user:password@`; in a JSON body, request or response, the value under any credential-named key (`access_token`, `client_secret`, `password`, ...), tool-call arguments and tool schemas included, and any repeat of that value elsewhere in the same body, the model's text included. So a token a token exchange returns is masked before llm4s knows it. A request body that is form-encoded gets llm4s's log redaction; a response that is not JSON (an SSE stream, plain text) only has registered secrets removed, so a streamed reply's tool-call arguments are not masked by key. A string that itself holds JSON (a tool call's arguments sent as a string, a JSON-mode answer, a prompt that is a JSON object) is masked like any other JSON, seven levels down at most; a repeat of a value masked inside such a string is masked only within that string. A redirect's `Location` or `Content-Location` URL has its credential query parameters and `user:password@` masked. Prompts and answers are otherwise written as they are, so a key pasted into a prompt would be too: read a new cassette before you commit it.
- **Streaming.** A streamed reply is recorded as the provider sent it and replayed to the provider's own parser, so `streamComplete` gets the same chunks. A recording run reads each reply whole before passing it on.
- **Reach.** It works with every provider that sends through `Llm4sHttpClient`: `openai-compatible` and its dialects (DeepSeek, Mistral, Cohere, OpenRouter, xAI, Z.ai), Gemini, Vertex AI, Ollama, Perplexity and watsonx. The `openai`, `anthropic` and `bedrock` chat clients send through their vendors' SDKs and ignore it.
- **Limits.** A body over 8 MiB, a cassette over 64 MiB and a multipart body are refused with an error that says so. A failure of the live client is returned as it is and not recorded.
- **Known limitations.**
  - Replay returns what was written, masked: a value under a credential-named key, such as a tool-call argument named `token` holding a pagination token, replays as `[REDACTED]`, so a flow that sends that value back cannot replay.
  - A response that is not JSON, such as a form-encoded OAuth token response, and JSON nested deeper than llm4s's structural redaction reads, only have registered secrets removed.
  - What is masked, and so what matches, depends on which secrets the JVM has registered as `Secret`s: a request recorded in a JVM that held a secret may not match the same request replayed in one that did not.
  - Embedding clients that take a supplied HTTP client (`voyage`, `jina`, `cohere`, `openai` embeddings) record and replay too; the `openai`, `anthropic` and `bedrock` chat clients ignore `options.httpClient`.

## Good to know

- The client is thread-safe: calls from several threads are recorded one at a time and each gets its own position in the script.
- `withContextWindow`, `withReserveCompletion` and `withChunkSize` return a **fresh** client, with the same script and no recorded calls.
- The kit registers no provider, so it never changes which provider `ProviderRegistry` or `Llm4sConfig` selects. You pass the client to the code under test yourself.
- It does not contain a fake embedding client or a fake tracer. Real provider traffic is recorded and replayed with `CassetteHttpClient` ([above](#record-and-replay-a-providers-http)).
- Its API is Scala. Java code tests with `FakeLlmClient` from `llm4s-java-api` instead ([A test with FakeLlmClient](java-migration#a-test-with-fakellmclient), [#1497](https://github.com/llm4s/llm4s/issues/1497)).
- The hand-written mocks in the [Testing Guide](../getting-started/testing-guide) (`MockLLMClient`, `FailingMockClient` and the rest) do the same job with more code, and are still fine for a one-off.

## See also

- [Error Handling](error-handling) for the error types a `Reply.failure` can carry.
- [Reliability Guide](reliability) for `ReliableClient`.
