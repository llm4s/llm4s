---
layout: page
title: Micronaut
description: "Call a model from a Micronaut 4 app with LLM4S: llm4s-micronaut gives clients, an agent, a health indicator and metrics as beans, configured in application.yml."
search_title: "Use LLM4S with Micronaut: LLM client as a bean"
parent: Java and Kotlin
nav_order: 410
grand_parent: User Guide
cites_open_issues: [1463]
type: guide
module: llm4s-micronaut
since: 1.2.0
---

# Using LLM4S with Micronaut
{: .no_toc }

Call a model from a Micronaut 4 application: `llm4s-micronaut` makes the clients, an embedding client, an agent, a health indicator and metrics beans, configured in `application.yml`.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

The module (Experimental) is for Micronaut 4, not Micronaut 5, which needs a newer JDK. Its beans are the [Java API](java)'s types.
Every Java, YAML and Gradle snippet on this page is an excerpt of the runnable sample,
[`modules/samples/micronaut-java`](https://github.com/llm4s/llm4s/tree/main/modules/samples/micronaut-java), which CI
builds and tests against the library on every pull request.

## Run the sample

You need **JDK 21 or newer** and **Gradle 8.11 or newer**. The module is new in 1.2.0; until that is released, publish
your checkout to your local Maven repository, which the sample's build reads by default. Its default provider is a local
[Ollama](../getting-started/ollama-quickstart) server at `http://localhost:11434`, which needs no key:

```bash
sbt 'set ThisBuild / version := "0.1.0-SNAPSHOT"; publishM2'
ollama pull llama3.2
cd modules/samples/micronaut-java
gradle run
```

Then ask it something, once as a whole reply and once streamed:

```bash
curl -X POST -H 'Content-Type: text/plain' -d 'What is Micronaut, in one sentence?' http://localhost:8080/chat
curl -N -X POST -H 'Content-Type: text/plain' -d 'What is Micronaut?' http://localhost:8080/chat/stream
curl http://localhost:8080/health
```

`-Pllm4sVersion=` builds against a release instead. `gradle test` needs neither Ollama nor a key: the tests use a
[`FakeLlmClient`](#testing) or a stub server.

## Dependencies

`llm4s-micronaut` brings `llm4s-java-api`, `llm4s-agent` and the Scala library, but no provider: declare the provider
modules your configuration names. llm4s is Scala 3 only, and the `_3` suffix is part of every artifact name. Set
`llm4sVersion` to 1.2.0 or later.

```kotlin
    // The annotation processor writes the bean definitions of this project's classes, the controller's here. The llm4s
    // beans need none: llm4s-micronaut's jar brings their definitions.
    annotationProcessor(platform("io.micronaut.platform:micronaut-platform:$micronautVersion"))
    annotationProcessor("io.micronaut:micronaut-inject-java")
    annotationProcessor("io.micronaut.serde:micronaut-serde-processor")
    implementation(platform("io.micronaut.platform:micronaut-platform:$micronautVersion"))
    implementation("io.micronaut:micronaut-http-server-netty")
    implementation("io.micronaut:micronaut-management")
    implementation("io.micronaut.serde:micronaut-serde-jackson")
    runtimeOnly("org.yaml:snakeyaml")
    runtimeOnly("ch.qos.logback:logback-classic")

    // Scala 3 only, and the _3 suffix is part of the name. llm4s-micronaut brings llm4s-java-api, llm4s-agent and the
    // Scala library, but no provider: declare the ones application.yml names.
    implementation("org.llm4s:llm4s-micronaut_3:$llm4sVersion")
    runtimeOnly("org.llm4s:llm4s-ollama_3:$llm4sVersion")
    runtimeOnly("org.llm4s:llm4s-openai-compatible_3:$llm4sVersion")
```

The sample builds with Micronaut 4.10. Maven works the same way: the Micronaut parent POM and the llm4s artifacts above
as dependencies.

## Configuration

Each section of `llm4s.providers` is a client, and its name is yours to choose:

```yaml
llm4s:
  providers:
    main:
      provider: ollama
      model: llama3.2
      # base-url: http://localhost:11434
```

The keys are those of the [Spring Boot starter](spring-boot) and the [Quarkus extension](quarkus), and every
[provider](providers)'s own are there too.

| Property | Meaning |
|---|---|
| `llm4s.providers.<name>.*` | a client: `provider`, `model`, `base-url`, `api-key` and the provider's other settings |
| `llm4s.default-provider` | the section of the default client; needed only when there are several |
| `llm4s.credentials.<vendor>.*` | a vendor's key, shared by its sections |
| `llm4s.embeddings.model` | the embedding model, `provider/model`, such as `ollama/nomic-embed-text` |
| `llm4s.embeddings.<provider>.*` | that provider's embedding settings |
| `llm4s.agent.*` | the [agent](#an-agent) |
| `llm4s.health.*` | the [health check](#health-check) |
| `llm4s.enabled` | `false` registers no client, embedding client, agent or health indicator |

An environment variable overrides a file, as everywhere in Micronaut: `LLM4S_PROVIDERS_MAIN_MODEL` is
`llm4s.providers.main.model`, and `LLM4S_PROVIDERS_MAIN_API_KEY` is its `api-key`. A variable cannot spell a key with
dots of its own, such as a header; give that one a placeholder in the file, `${TEAM_ID}`. A provider's own variable,
such as `OPENAI_API_KEY`, supplies a key no section sets.

The sections come from Micronaut's configuration alone: a `llm4s.providers` block of an `application.conf` is not read.

## The client beans

Inject `JLlmClient` for the default client, and `@Named("fast") JLlmClient` for the client of section `fast`. A section
written `bigModel` is named `big-model`, as Micronaut names configuration.

A client is built when it is first injected, and one that cannot be built fails that injection with the section and the
reason. It is thread-safe, serves the whole application, and is closed when the application context stops.

With `llm4s.embeddings.model` set there is a `JEmbeddingClient` too. To use a client of your own instead, give its
factory method `@Replaces(JLlmClient.class)`.

## Calling it from a controller

`JLlmClient.complete` blocks until the model answers, which can take seconds. A Micronaut controller runs on a Netty
event-loop thread unless told otherwise, and a blocking call there stalls every request that thread serves.
`@ExecuteOn(TaskExecutors.BLOCKING)` moves the call to the blocking executor, which on JDK 21 gives each request a
virtual thread ([Virtual threads](java-threading-and-cancellation#virtual-threads)).

```java
    @Post(consumes = MediaType.TEXT_PLAIN, produces = MediaType.TEXT_PLAIN)
    @ExecuteOn(TaskExecutors.BLOCKING)
    public HttpResponse<String> chat(@Body String question) {
        if (question == null || question.isBlank()) {
            return HttpResponse.badRequest("Send a question as the request body");
        }
        LlmResult<String> answer = client.complete(ConversationBuilder.create()
            .system("You are a concise assistant.")
            .user(question)
            .build());
        if (answer.isSuccess()) {
            return HttpResponse.ok(answer.get());
        }
        LlmException error = answer.getError();
        return HttpResponse.<String>status(HttpStatus.valueOf(statusOf(error)))
            .body(error.getKind() + ": " + error.getMessage());
    }
```

A failed call is an `LlmResult` value, not an exception, so the controller reads its
[kind](java#handling-a-failure) and answers with a status: a rate limit stays a 429, a timeout becomes a 504, and
anything else a 502.

The streamed endpoint needs no executor. `streamAsPublisher` returns a JDK `Flow.Publisher` that runs the call on a
thread of its own; `FlowAdapters` (from Reactive Streams, which Micronaut already depends on) turns it into the
`Publisher` Micronaut writes out, and each piece of text becomes a server-sent `Event`:

```java
    @Post(value = "/stream", consumes = MediaType.TEXT_PLAIN, produces = MediaType.TEXT_EVENT_STREAM)
    public Publisher<Event<String>> stream(@Body String question) {
        Publisher<String> pieces = FlowAdapters.toPublisher(client.streamAsPublisher(ConversationBuilder.create()
            .system("You are a concise assistant.")
            .user(question)
            .build()));
        return Publishers.map(pieces, Event::of);
    }
```

Return `Event`s, not bare `String`s: a `Publisher<String>` is written as raw text with no `data:` framing, which a
browser's `EventSource` cannot read.

## An agent

`llm4s.agent.enabled=true` adds a `JAgent` bean over the default client. It offers the application's `JTool` beans to
the model, keeps its threads in the application's `Checkpointer` bean, or in memory without one, and reports to its
`Tracing` bean when there is one.

| Property | Default | Meaning |
|---|---|---|
| `llm4s.agent.id` | `assistant` | the agent's name in runs and traces |
| `llm4s.agent.system-prompt` | none | sent first on every model call |
| `llm4s.agent.streaming` | `false` | whether model calls stream, so `JAgent.stream` carries the text as it comes |
| `llm4s.agent.max-steps` | `50` | the most model calls and tool rounds of one turn |
| `llm4s.agent.timeout` | none | the longest one turn may take, such as `30s` |
| `llm4s.agent.max-tokens` | none | the most tokens one turn may use |

For several agents, or tools read from `@Tool` methods with `JTool.fromAnnotated`, build them in a `@Factory` with
[`Llm4s.agentBuilder`](java) over the injected client.

## Health check

With `micronaut-management`, `GET /health` and `/health/readiness` have an `llm4s` entry with the default client's
section, provider and model. It does not call the model: UP with `probe: disabled` says that the client was built, not
that the provider answers. It is not part of `/health/liveness`, since restarting the application does not bring a
provider back.

| Property | Default | Meaning |
|---|---|---|
| `llm4s.health.enabled` | `true` | whether there is an entry |
| `llm4s.health.probe` | `false` | send a one-token completion, which costs tokens; DOWN when it fails |
| `llm4s.health.probe-timeout` | `10s` | how long to wait for it |
| `llm4s.health.probe-ttl` | `60s` | how long its outcome is reused |

`endpoints.health.details-visible: ANONYMOUS` in `application.yml` shows the details to every caller; restrict it
in production.

## Metrics

Add `llm4s-observability-micrometer` and one of Micronaut's Micrometer registries. The clients' requests, tokens, cost
and errors are then recorded in the application's `MeterRegistry`, under the names the
[Micrometer guide](observability/micrometer) lists. `MetricsCollector` beans of your own are told of every call too.

## Testing

`FakeLlmClient` from `llm4s-java-api` ([Testing your code](java#testing-your-code)) is a real `JLlmClient` that
answers from a script, with no network and no key. When the context has a bean of that type, it answers for the default
client and for every named one:

```java
    // llm4s-micronaut answers every client with this bean when there is one. The property keeps it to this test.
    @Factory
    @Requires(property = "spec.name", value = "ChatControllerTest")
    static class FakeClient {

        @Singleton
        FakeLlmClient fake() {
            return FakeLlmClient.builder()
                .reply("Micronaut is a JVM framework.")
                .failWith(LlmErrorKind.RATE_LIMIT, "slow down")
                .reply("Streamed answer")
                .build();
        }
    }
```

The `@MicronautTest` then calls `/chat`, `/chat/stream` and `/health` over HTTP and checks the replies, the 429 of
the scripted failure and the prompt the fake recorded (`fake.prompts()`).

## Pitfalls

- **Scala results as JSON.** Micronaut's annotation processor sees only your sources, so no llm4s class is
  introspected or serializable by Micronaut Serde: map llm4s results to your own records before returning them.
- **The event loop.** Every blocking `JLlmClient` and `JAgent` method needs `@ExecuteOn(TaskExecutors.BLOCKING)`; the
  streamed and `*Async` methods do not.
- **JDK 21.** llm4s is JDK 21 bytecode; compile and run the application on 21 or newer.
- **Vendor SDKs.** `llm4s-openai` and `llm4s-anthropic` bring the vendors' Java SDKs and their Jackson; the Micronaut
  platform BOM may pin a different Jackson. The sample avoids both with `openai-compatible`; if you add them, check
  `gradle dependencies` for the Jackson version that wins.
- **Native image.** Not supported: llm4s ships no GraalVM metadata yet
  ([#1463](https://github.com/llm4s/llm4s/issues/1463)).

## Where next

- [Java](java): conversations, completion options, structured output and failures from Java.
- [Java threading and cancellation](java-threading-and-cancellation): which calls block and how to cancel them.
- [Helidon](helidon), [Quarkus](quarkus) and [Jakarta EE](jakarta-ee): the same client in the other JVM frameworks.
