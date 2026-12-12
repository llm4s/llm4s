---
layout: page
title: Concepts
description: "The LLM4S mental model on one page: clients, conversations, Result, provider config, modules and tiers, tools, agents, streaming and tracing."
search_title: "LLM4S concepts: the mental model before the guides"
parent: User Guide
nav_order: 50
type: guide
---

# Concepts
{: .no_toc }

The handful of types every LLM4S program uses, how they fit together, and which guide covers each in depth. Read this
before the feature guides.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## The picture

A program reads a named provider section from its configuration, turns it into a client, and sends conversations to
it. Everything returns a `Result`. An agent is a loop built on top of the same client, with tools.

```
 application.conf                           provider modules on the classpath
 llm4s.providers.<name>                     (llm4s-openai, llm4s-anthropic, ...)
        |                                              |  found by ServiceLoader
        v                                              v
 Llm4sConfig.defaultProvider() --> ProviderConfig --> LLMConnect.getClient --> LLMClient
                                                                                 |
          Conversation (messages) + CompletionOptions -------------------------->|
                                                                                 v
                                               complete / streamComplete --> Result[Completion]

 Agent (llm4s-agent) = LLMClient + tools + guardrails + middleware, run on a thread (ThreadId)
                       --> Result[AgentResult] with an AgentStatus
```

## `LLMClient` and `LLMConnect.getClient`

An {% include api.html t="org.llm4s.llmconnect.LLMClient" %} is one provider and one model. Its two main calls are
`complete`, which returns the whole reply, and `streamComplete`, which also hands you each chunk as it arrives. Both
take a `Conversation` and, optionally, `CompletionOptions`, and return `Result[Completion]`.

You do not construct a client yourself: `LLMConnect.getClient(providerConfig)` looks up the provider named in the
config and builds its client. It needs a `ModelRegistryService` in scope (model metadata: context windows, pricing,
capabilities), which `Llm4sConfig.modelRegistryService()` loads.

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.Result

val clientResult: Result[LLMClient] = for {
  providerConfig <- Llm4sConfig.defaultProvider()
  registry       <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  client <- LLMConnect.getClient(providerConfig)
} yield client
```

`clientResult` is a `Result`: the examples below unwrap it with `client <- clientResult` in a `for`, or assume a
`client` already unwrapped. A client may hold connections: call `close()` when you are done with it. Guide: [Basic Usage](basic-usage).

## `Conversation` and messages

A {% include api.html t="org.llm4s.llmconnect.model.Conversation" %} is an ordered sequence of `Message`s. There are four kinds:

| Message | Who says it |
|---|---|
| `SystemMessage` | You: instructions that frame the conversation |
| `UserMessage` | The user: text, or text with images and documents (`ContentPart`s) |
| `AssistantMessage` | The model: its reply, possibly with `toolCalls` |
| `ToolMessage` | You again: the result of one tool call, keyed by the call's `ToolCallId` |

A conversation is a value. The client keeps no history: to continue, append the reply and the next question and send
the whole conversation again.

```scala
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, SystemMessage, UserMessage }

val conversation = Conversation(Seq(
  SystemMessage("You are a Scala expert. Answer concisely."),
  UserMessage("What is a monad?")
))

val followUp = for {
  client <- clientResult
  reply  <- client.complete(conversation)
} yield conversation
  .addMessage(reply.message)              // the AssistantMessage
  .addMessage(UserMessage("Show one in Scala."))
```

A `Completion` carries the reply's `message`, its `content` and `toolCalls`, the `usage` (tokens), an
`estimatedCost`, and the `finishReason` (`Stop`, `ToolCalls`, `Length`, ...). `Conversation.userOnly(prompt)` and
`Conversation.fromPrompts(system, user)` are validating shortcuts that return a `Result`. Guides:
[Basic Usage](basic-usage#message-management), [Multimodal Content](multimodal).

## `CompletionOptions`

Per-call settings are a {% include api.html t="org.llm4s.llmconnect.model.CompletionOptions" %}, built from the
defaults with `with*` setters: temperature, `maxTokens`, reasoning effort, the tools the model may call, a response
format, prompt caching and more.

```scala
import org.llm4s.llmconnect.model.{ CompletionOptions, ReasoningEffort }

val options = CompletionOptions()
  .withTemperature(0.2)
  .withMaxTokens(1024)
  .withReasoning(ReasoningEffort.Low)

val reply = client.complete(conversation, options)
```

When a provider or model does not take an option as given, the client may drop or adjust it; each change is listed
in the completion's `adjustments`. Guides: [Cost Controls](cost-controls), [Structured Output](structured-output).

## `Result[A]` and `LLMError`

LLM4S does not throw for expected failures. Every operation that can fail returns
`Result[A]`, an alias for `Either[LLMError, A]` in `org.llm4s.types`. `Left` holds an
{% include api.html t="org.llm4s.error.LLMError" %}: a `message`, an `isRetryable` flag, and the HTTP status, the
server's `retryAfter` and request id where there is one. Subtypes such as `AuthenticationError`, `RateLimitError`,
`NetworkError` and `ConfigurationError` say what went wrong.

Results compose in a `for` comprehension, which stops at the first `Left`:

```scala
import org.llm4s.error.{ AuthenticationError, LLMError }
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.types.Result

def answer(question: String): Result[String] = for {
  conversation <- Conversation.userOnly(question)
  completion   <- client.complete(conversation)
} yield completion.content

answer("What is a type class?") match {
  case Right(text)                  => println(text)
  case Left(e: AuthenticationError) => println(s"Check the API key: ${e.message}")
  case Left(e) if e.isRetryable     => println(s"Transient, worth retrying: ${e.message}")
  case Left(e)                      => println(e.formatted)
}
```

To wrap code that does throw, `import org.llm4s.syntax.toResult` and call `.toResult` on a `Try`. Retries, a circuit
breaker and deadlines around a client are `ReliableClient`'s job. Guides: [Error Handling](error-handling),
[Reliable LLM Calling](reliability).

## `ProviderConfig` and named sections

A {% include api.html t="org.llm4s.llmconnect.config.ProviderConfig" %} is everything needed to build one client:
the provider, the model, the base URL, the credentials, timeouts and HTTP settings. You write it as a **named section**
in your application's `application.conf`, and `llm4s.defaultProvider` names the one used by default:

```hocon
llm4s {
  defaultProvider = "openai-main"
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
    claude {
      provider = "anthropic"
      model    = "claude-sonnet-5-5"
    }
  }
}
```

`Llm4sConfig.defaultProvider()` loads the default section; `Llm4sConfig.provider(ProviderName("claude"))` loads
another, so switching provider is a change of name, not of code. Only the section you load is validated.

API keys belong to the vendor, not to the section: with `OPENAI_API_KEY` set, the `llm4s-openai` module binds it to
`llm4s.credentials.openai.apiKey`, and every OpenAI section without an `apiKey` of its own uses it. Library code never
reads environment variables directly; precedence is `-D` system properties, then `application.conf`, then each
module's `reference.conf`.

**Providers are modules.** `llm4s-core` ships no provider. Each provider module (`llm4s-openai`, `llm4s-anthropic`,
`llm4s-gemini`, `llm4s-ollama`, `llm4s-openai-compatible`, `llm4s-bedrock`, ...) declares an `Llm4sProviderModule` in
`META-INF/services`, and the default `ProviderRegistry` finds every one on the classpath with Java's
`ServiceLoader`. Adding the dependency is all it takes; a section whose `provider` no module on the classpath
supplies fails only when that section is loaded.

Guides: [Configuration](../getting-started/configuration#named-provider-sections), [Providers](providers),
[Writing a Provider](writing-a-provider).

## Core, modules and tiers

`llm4s-core` is the spine: the types on this page (`LLMClient`, `Conversation`, `CompletionOptions`, `Result`,
`ProviderConfig`), the tool API, the tracing and metrics contracts, HTTP, reliability and security. It depends on no
vendor SDK. Everything else is a module beside it, and you add only the ones you use:

```
                       +------------------------------+
                       |          llm4s-core          |
                       |  client API, Result, config, |
                       |  toolapi, trace contract     |
                       +------------------------------+
                          ^          ^             ^
        +-----------------+          |             +------------------+
        |                            |                                |
 provider modules             llm4s-agent                    feature modules
 llm4s-openai                 Agent, graph runtime,          llm4s-rag, llm4s-mcp,
 llm4s-anthropic              threads, streaming events      llm4s-memory, llm4s-agent-tools,
 llm4s-gemini, ...                                           llm4s-observability, ...
```

Each module, and each public type within it, has a tier ([1.0 Scope](../reference/v1-scope)):

| Tier | Promise |
|---|---|
| **Frozen at 1.0** | Source and binary compatible across 1.x. Core, the main provider modules (`llm4s-openai`, `llm4s-anthropic`, `llm4s-gemini`, `llm4s-ollama`, `llm4s-openai-compatible`) and the stable core of `llm4s-agent` |
| **Beta** | Usable, but may change in a minor release, with a migration note. `llm4s-rag`, `llm4s-mcp`, `llm4s-agent-tools`, the observability backends, most other modules |
| **Experimental** | Expect changes. Speech, image generation, the knowledge graph, and the `@Experimental` parts of frozen modules |

A frozen module can hold experimental parts: in `llm4s-agent`, `Agent`, `AgentResult` and `AgentStatus` are `@Stable`
while the graph runtime is `@Experimental`. The annotation on each type, shown in the Scaladoc, is the source of truth.
Guides: [Installation](../getting-started/installation#optional-dependencies),
[API Stability](../reference/api-stability).

## Tools: `ToolFunction` and `ToolRegistry`

A tool is a {% include api.html t="org.llm4s.toolapi.ToolFunction" %}: a name, a description, a JSON schema for its
arguments and a handler. `ToolBuilder` builds one; `ToolRegistry.of` collects tools, refusing duplicate names. The
model sees the tools through `CompletionOptions.withTools`, answers with `toolCalls`, and something has to run each
call and send back a `ToolMessage` - which is the loop an agent runs for you.

```scala
import org.llm4s.llmconnect.model.CompletionOptions
import org.llm4s.toolapi.{ SafeParameterExtractor, Schema, ToolBuilder, ToolHandlerError, ToolRegistry }

def getWeather(params: SafeParameterExtractor): Either[ToolHandlerError, String] =
  params.getString("location").map(location => s"The weather in $location is sunny")

val weatherSchema = Schema
  .`object`[Map[String, Any]]("Weather query")
  .withProperty(Schema.property("location", Schema.string("The city")))

val registry = for {
  weather  <- ToolBuilder[String]("get_weather", "Current weather for a city", weatherSchema)
                .withHandler(getWeather)
                .build()
  registry <- ToolRegistry.of(Seq(weather))
} yield registry

// Offer the tools on a plain call; the reply's toolCalls say what the model wants to run
val reply = registry.flatMap(r => client.complete(conversation, CompletionOptions().withTools(r.tools)))
```

Ready-made tools (date and time, calculator, HTTP, files, shell, web search) are in `llm4s-agent-tools`; tools from an
MCP server come through `llm4s-mcp`'s `MCPToolRegistry`. Guides: [Build Your Own Tool](custom-tools),
[Built-in Tools](builtin-tools), [MCP](mcp).

## `Agent`, threads and the graph runtime

An {% include api.html t="org.llm4s.agent.Agent" %} (module `llm4s-agent`) runs the tool loop: it calls the model,
runs the tools it asks for, feeds back the results, and repeats until the model answers. An agent is **built once**,
with its client, system prompt, tools, guardrails, handoffs and middleware, and then **run many times**.

```scala
import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.agent.graph.ThreadId

val outcome = for {
  agent  <- Agent.builder("assistant", client)
              .withSystemPrompt("You are a helpful assistant")
              .withTools(tools)
              .build()
  first  <- agent.run(ThreadId("customer-42"), "What's the weather in Paris?")
  second <- agent.continueConversation(first, "And in Rome?")
} yield second

outcome.foreach { r =>
  r.status match {
    case AgentStatus.Completed(answer)       => println(answer)
    case AgentStatus.Truncated(partial)      => println(s"Cut off at the output limit: $partial")
    case AgentStatus.Blocked(guardrail, why) => println(s"Blocked by $guardrail: $why")
    case AgentStatus.StepLimitReached        => println("Hit the step limit")
    case AgentStatus.TokenLimitReached       => println("Hit the token budget")
    case AgentStatus.Suspended(_)            => println("Waiting for a person")
  }
}
```

- **Threads.** A conversation lives in a thread, named by a `ThreadId`, on a `GraphRuntime` (in memory unless you
  give the agent another, such as a SQLite or Postgres checkpointer). The thread holds the messages and usage; the
  agent holds the tools and guardrails. `agent.run(query)` without an id starts a new thread.
- **`AgentResult`** carries `threadId`, `runId`, `status`, `messages` and `usage`; `answer` is `Some` only when the
  status is `Completed`.
- **`AgentStatus`** is how a run ended in a defined way: `Completed`, `Truncated`, `Blocked` by a guardrail,
  `StepLimitReached`, `TokenLimitReached`, or `Suspended` waiting for a person (`agent.resume`).
- **Failures.** An ordinary tool failure - an error from the handler, invalid arguments, an unknown tool - goes back
  to the model as a `ToolMessage`, and the turn can still complete. A provider or middleware failure, or a fatal tool
  failure (`ToolOutcome.Fatal`), ends the run as a `Left`, not a status, and leaves the thread recoverable with
  `agent.recover(threadId)`.

**`Agent` or a graph?** Every agent runs on the graph runtime in `org.llm4s.agent.graph`. Use an `Agent`, with
handoffs or subagents, when the model decides what happens next. Build a graph yourself with `GraphBuilder` when you
know the steps in advance: fan-out over a list, parallel branches and a join, routing on your own conditions, a pause
at a step you choose. The graph API is `@Experimental`.

Guides: [Agents](agents/), [Handoffs](agents/handoffs), [Subagents](agents/delegation), [Graphs](agents/graphs),
[Human Review](agents/human-review), [Durable Checkpointers](agents/durable-checkpointers).

## Streaming

There are two levels. A client streams one model reply: `streamComplete` calls you with each `StreamedChunk`
(`contentDelta`, `thinkingDelta`, `toolCallDelta`) and returns the finished `Completion`.

```scala
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }

val completion = client.streamComplete(Conversation(Seq(UserMessage("Tell me a short story")))) { chunk =>
  chunk.contentDelta.foreach(print)
}
```

An agent streams a whole turn: `agent.stream(threadId, query)(listener)` delivers every event of the run - text
deltas, tool calls started and finished, model calls completed - and returns an `AgentRun` to `await()`. Build the
agent `withStreaming()` to receive the model's text as it is generated.

```scala
import org.llm4s.agent.events.AgentEvents

val streamed = for {
  run    <- agent.stream(threadId, "Explain monads in three sentences.") {
              case AgentEvents.TextDelta(d)       => print(d.text)
              case AgentEvents.ToolCallStarted(c) => println(s"\n[${c.tool}]")
              case _                              => ()
            }
  result <- run.await()
} yield result
```

`llm4s-effect` (cats-effect and fs2), `llm4s-zio` and `llm4s-pekko` wrap both as streams: `LLMClientIO`,
`LLMClientZ` and `LLMClientPekko` for a reply, `AgentIO`, `AgentZ` and `AgentPekko` for a turn's events. `llm4s-ox`
wraps only the client's reply, as an Ox `Flow` (`streamFlow`). Guides: [Streaming Events](agents/streaming), [Effect Systems](effect-systems).

## Tracing

Core defines only the contract: a {% include api.html t="org.llm4s.trace.Tracing" %} receives `TraceEvent`s. Backends
are plug-ins: a `TracingBackend` in a module's `META-INF/services`, chosen by `llm4s.tracing.mode` (bound to
`TRACING_MODE`). Core has `console` (the default) and `none`; `llm4s-observability` adds `langfuse`, and
`llm4s-observability-otel` adds `opentelemetry` and `file`.

```scala
import org.llm4s.agent.Agent
import org.llm4s.config.Llm4sConfig
import org.llm4s.trace.{ Tracing, TracingLLMClient }

val traced = for {
  settings <- Llm4sConfig.tracing()          // llm4s.tracing.*
  tracing  <- Tracing.fromSettings(settings) // the backend for the configured mode
  agent    <- Agent.builder("assistant", client).withTracing(tracing).build()
} yield (agent, TracingLLMClient(client, tracing))
```

An agent built `withTracing` records its runs, model calls, tool calls and usage; `TracingLLMClient` (experimental)
does the same for a plain client. `TracingComposer.combine` sends events to several backends at once. Metrics are a
separate contract, `MetricsCollector`, passed to `LLMConnect.getClient` in `LlmClientOptions`. Guides:
[Monitoring](observability/), [Tracing configuration](../getting-started/configuration#tracing-configuration),
[Data Protection](data-protection).

## Where next

- Make your first call: [Getting Started](/getting-started/).
- Every option for clients, messages and results: [Basic Usage](basic-usage).
- Build an agent with tools: [Agents](agents/).
- Pick the modules you need: [Installation](../getting-started/installation#optional-dependencies).
