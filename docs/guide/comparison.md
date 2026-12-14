---
layout: page
title: Comparing LLM4S
description: "How LLM4S compares with LangChain4j, Spring AI, Koog and Embabel for JVM LLM apps: capabilities, gaps, and when to choose or avoid it."
search_title: "LLM4S vs LangChain4j, Spring AI, Koog and Embabel"
parent: Coming from Another Library
nav_order: 601
grand_parent: User Guide
# Issues this page links, by how it cites them. scripts/check-cited-issues.sh (weekly, and on docs pull requests)
# fails when a cites_open_issues issue is closed, a cites_closed_issues issue is open, or a linked issue is in neither.
cites_closed_issues: [1467, 1472, 1473, 1475, 1484, 1485, 1486]
type: evaluate
---

# Comparing LLM4S with other JVM libraries
{: .no_toc }

This page compares LLM4S with LangChain4j, Spring AI, Koog and Embabel, so that you can decide quickly whether it fits
your project. It states facts and trade-offs, not rankings.

**Last verified: 2026-10-25 for LLM4S, 2026-11-24 for the other projects.** The statements about LLM4S describe the
`main` branch on that date; the latest release is v{{ site.data.project.latest_release }}; v0.5.0 was the first to publish the module split described in
the [v1 scope](../reference/v1-scope). LLM4S's providers, their streaming and tool-calling support and the versions it is
tested with are generated from the code into the [compatibility matrix](../reference/compatibility-matrix). Every
statement about another project comes from that project's own documentation, fetched on 2026-11-24 and listed under
[Sources](#sources). A cell that says *not verified* means it was not checked, not that the feature is absent. The
other projects change quickly: re-check anything that matters to you before relying on it, and expect this page to be
refreshed at each LLM4S release.

1. TOC
{:toc}

## At a glance, by audience

- **Scala developers.** LLM4S is written for Scala 3 only ([troubleshooting](../reference/troubleshooting)). It reports
  errors as `Result[A]` values, and its tools, agents, RAG and memory are Scala APIs. The other four projects in the
  table are Java or Kotlin libraries (see the first row); a Scala program can call them, but their documented APIs are
  written for those languages. Calling a model with a Scala client such as sttp-ai or openai-scala-client today:
  [Coming from sttp-ai or openai-scala-client](migrating-from-scala-llm-clients).
- **Java developers.** LLM4S has a Java facade (`llm4s-java-api`, [guide](java)). `JLlmClient` completes and streams a
  reply and returns structured output as a Java record; tools are defined from Java with `@Tool` methods or a lambda
  builder; and `JAgent` runs, continues, streams the events of, resumes and recovers an agent run (added in
  [#1484](https://github.com/llm4s/llm4s/issues/1484), [#1485](https://github.com/llm4s/llm4s/issues/1485) and
  [#1486](https://github.com/llm4s/llm4s/issues/1486)); `completeAsync` and `runAsync` return a `CompletableFuture`.
  Some Scala types still appear in its signatures ([what Java cannot do](java#what-is-not-here-yet)). Moving a Java
  codebase over: [Moving a Java app from LangChain4j or Spring AI](java-migration).
- **Spring shops.** LLM4S has a Spring Boot starter (`llm4s-spring-boot-starter`, [guide](spring-boot)). A flat
  `llm4s.provider` key covers OpenAI, Anthropic and Ollama, and every other provider on the classpath is configured
  under `llm4s.providers` ([#1467](https://github.com/llm4s/llm4s/issues/1467)). Spring AI is the Spring project's own
  library, and LangChain4j publishes Spring Boot starters too.

## Capability table

{% comment %}The provider counts are read from docs/_data/capabilities.yml, which `sbt generateCompatibilityMatrix` writes from the code.{% endcomment %}
{% assign llm4s_chat_providers = 0 %}{% assign llm4s_embedding_providers = 0 %}{% for p in site.data.capabilities.providers %}{% if p.chat %}{% assign llm4s_chat_providers = llm4s_chat_providers | plus: 1 %}{% endif %}{% if p.embeddings %}{% assign llm4s_embedding_providers = llm4s_embedding_providers | plus: 1 %}{% endif %}{% endfor %}
| Capability | LLM4S (`main`) | LangChain4j | Spring AI | Koog | Embabel |
|---|---|---|---|---|---|
| Language and API style | Scala 3 only; `Result[A]` errors; a Java facade, with declarative AI services from Java (an annotated interface llm4s implements, experimental: [Java AI services](java-ai-services), registered as beans by the Spring Boot starter's `@AiService`: [guide](spring-boot#ai-services)), and a Kotlin coroutine API | Java; AI Services are interfaces the library implements (annotated `@AiService` in Spring Boot) [L1][L8] | Java; fluent `ChatClient` [S6] | Kotlin DSL and fluent builder-style Java APIs [K1] | Written in Kotlin, usable from Java [E1] |
| Typed structured output | `completeStructured[A]` with an `ObjectSchema[A]`, written by hand or derived from a case class with `derives` (`llm4s-schema-derivation`, Experimental, [guide](derived-schemas), [#1472](https://github.com/llm4s/llm4s/issues/1472)); the schema is sent as a JSON-Schema response format; Anthropic gets a best-effort prompt instruction that is not schema-enforced (its Scaladoc). From Java, `complete(prompt, SomeRecord.class)` | Return a POJO or record from an AI Service method; JSON Schema for the providers it lists, prompting otherwise [L1][L7] | `BeanOutputConverter` derives a JSON Schema from a Java class; `entity()` on `ChatClient` [S4][S6] | not verified | not verified |
| Tools | `ToolBuilder` with a hand-written parameter schema, or `Tool.of` over a function whose argument type's schema is derived ([typed tools](derived-schemas#typed-tools), [#1473](https://github.com/llm4s/llm4s/issues/1473)); `@Tool` methods or a lambda builder from Java; built-in calculator, date and time, UUID, JSON, file, HTTP, shell and web-search tools ([guide](builtin-tools)) | AI Services can be configured with tools, methods annotated `@Tool`, that the model can call [L1] | `@Tool` on a method, or `MethodToolCallback` and `FunctionToolCallback`; the input schema is generated from the method's parameters [S7]; tool calls are observed [S5] | not verified | not verified |
| Agents | Agent runtime on a typed graph runtime, handoffs ([guide](agents/)) | `langchain4j-agentic`, marked experimental: sequential, loop, parallel and conditional workflows and a supervisor agent [L10]; an example of an agent with memory, tools and RAG [L2] | A guide to agentic patterns (chain, parallelization, routing, orchestrator-workers, evaluator-optimizer) built on `ChatClient` [S10]; the Advisors API intercepts and enhances model interactions [S6] | Basic, graph-based, functional and planner (beta) agents [K1] | Goal Oriented Action Planning by default; Utility AI supported [E1] |
| Guardrails | Input and output guardrails, including LLM-as-judge ones, and composition ([guide](agents/guardrails)) | Input and output guardrails on AI Services, marked experimental [L11] | not verified | not verified | not verified |
| Memory | `llm4s-memory`: in-memory, SQLite and embedding-backed stores; a Postgres store in the separate `llm4s-memory-postgres` artifact ([guide](agents/memory)) | Chat memory, shared or per user through `ChatMemoryProvider` [L1] | `ChatMemory`, with `MessageWindowChatMemory` as its built-in implementation, backed by `ChatMemoryRepository` implementations, including in-memory, JDBC, Cassandra, Neo4j, MongoDB and Redis [S6]; that API is deprecated since 2.1.0 in favour of session memory [S6] | not verified | not verified |
| RAG and stores | Vector stores: SQLite, PostgreSQL (pgvector), Qdrant, Elasticsearch and OpenSearch (`llm4s-vectorstore-elasticsearch`, Experimental), Redis and Valkey (`llm4s-vectorstore-redis`, Experimental); keyword indexes: SQLite FTS5, PostgreSQL full-text; hybrid fusion and Cohere reranking ([guide](vector-store)) | `ContentRetriever` and `RetrievalAugmentor` [L1]; a long table of embedding stores [L4] | A list of vector store implementations [S2] | not verified | not verified |
| Model providers | {{ llm4s_chat_providers }} chat and {{ llm4s_embedding_providers }} embedding provider ids on `main`, each row generated from the provider modules' descriptors in the [compatibility matrix](../reference/compatibility-matrix), with streaming and tool-calling flags; any OpenAI-compatible endpoint through configuration ([providers](providers)) | A table of supported language models [L3] | A comparison table of supported chat models [S8] | not verified | not verified |
| MCP | Client (stdio, SSE and Streamable HTTP transports) and a server class in `llm4s-mcp`, with a [user guide](mcp) | Client with Streamable HTTP, stdio, WebSocket and Docker stdio [L5]; a stdio server in the `langchain4j-community-mcp-server` module [L9] | Client and server; stdio, Streamable HTTP, stateless Streamable HTTP and SSE; Spring Boot starters [S3] | MCP and A2A integrations, both marked beta [K1] | not verified |
| Observability | Langfuse, OpenTelemetry and Prometheus modules, a trace collector and cost tracking ([guide](observability/)) | Listeners and events; Micrometer listeners; OpenTelemetry semantic conventions; Arize integrations [L6] | Micrometer metrics and tracing for `ChatClient`, `ChatModel`, `EmbeddingModel`, `ImageModel` and `VectorStore` [S5] | OpenTelemetry is listed among its integrations [K1] | not verified |
| Testing and evaluation | RAGAS-style metrics and a benchmark harness for RAG ([guide](rag-evaluation)); LLM-as-judge guardrails; `llm4s-testkit` (scripted clients for application tests, [#1475](https://github.com/llm4s/llm4s/issues/1475)); `llm4s-provider-testkit` for provider authors | not verified | `Evaluator`, `RelevancyEvaluator` and `FactCheckingEvaluator` [S1] | not verified | not verified |
| Frameworks and runtimes | Spring Boot 3 and 4 starter, every provider ([guide](spring-boot)), with `@AiService` interfaces registered as beans ([AI services](spring-boot#ai-services)), a Quarkus extension, built from source and outside the 1.0 scope ([guide](quarkus)), Micronaut, Helidon and Jakarta EE (Open Liberty) samples ([Micronaut](micronaut), [Helidon](helidon), [Jakarta EE](jakarta-ee)), cats-effect ([guide](cats-effect)), ZIO ([guide](zio)), Pekko Streams ([guide](pekko)), Project Reactor ([guide](java-reactor)), a Kotlin coroutine API, a Java facade ([guide](java)); the versions each is tested with are in the [compatibility matrix](../reference/compatibility-matrix#tested-versions) | Spring Boot 3 and 4 starters and `@AiService`; example projects for Spring Boot, Quarkus, Helidon, Payara Micro, WildFly and Jakarta EE/MicroProfile [L2][L8] | Spring AI 2.0.x supports Spring Boot 4.0.x and 4.1.x [S9]; Spring Boot starters, for example for its MCP client and server [S3] | Spring Boot and Ktor integrations (both beta) [K1] | Built on Spring [E1] |
| Java baseline | JDK 21: CI runs only JDK 21, and the agent runtime depends on Ox, whose jars are JDK 21 bytecode ([Scala and JDK support](../reference/v1-scope#scala-and-jdk-support)) | Its Spring Boot integration page states a minimum Java version, quoted in the note below the table [L8] | not verified | not verified | not verified |
| Maturity | Latest release v{{ site.data.project.latest_release }}; seven modules frozen at 1.0, binary compatible across 1.x; stability tiers (Frozen, Beta, Experimental) in the [v1 scope](../reference/v1-scope) | Latest release 1.24.0, 2026-11-18 [R1]; some modules, such as agents and guardrails, are marked experimental [L10][L11] | Latest GA release 2.1.0, 2026-11-20 [R2] | Latest release 1.3.0, 2026-09-24 [R3]; its Spring Boot, Ktor and planner agents are marked beta [K1] | Latest release 1.5.4, 2026-10-28 [R4] |

Note on the *Java baseline* row: LangChain4j's Spring Boot integration page says "LangChain4j Spring Boot integration requires Java 17" [L8]. This is a statement about that project, quoted as fetched on 2026-11-24. <!-- doc-support: ignore -->

## What LLM4S has not got yet

Plainly, as of the date above:

- **A stable schema derivation.** `llm4s-schema-derivation` is Experimental, outside the 1.0 frozen surface.
- **A smaller integration catalogue.** Vector stores for SQLite, PostgreSQL, Qdrant, Elasticsearch, OpenSearch, Redis
  and Valkey, against the long lists of LangChain4j and Spring AI. Quarkus has a [guide](quarkus) and a
  JVM-mode extension, built from source and outside the 1.0 scope, without Dev Services or a Dev UI.
- **No Scala 2.13 artifact.** The artifacts are Scala 3 only.
- **A frozen API beyond seven modules.** The 1.x compatibility promise covers `llm4s-core`, the Stable core of
  `llm4s-agent` and five provider modules; RAG, memory, MCP, the Java and Kotlin APIs and the rest of the agent
  runtime are Beta or Experimental ([1.0 Scope](../reference/v1-scope)).

## When not to choose LLM4S

- Your application is Java and needs an API with no Scala types in its signatures (see
  [what has no direct equivalent](java-migration#what-has-no-direct-equivalent-yet)). Declarative AI services exist
  from Java, but are experimental ([Java AI services](java-ai-services)) and have no Scala equivalent.
- You are a Spring team that wants the widest set of ready-made integrations, or you need a vector store or model
  provider that LLM4S does not have a module for. The two projects whose pages list their stores, LangChain4j and Spring AI,
  each list far more vector stores than LLM4S has.
- You need to stay on a JDK older than 21.
- You need a frozen API for something outside the seven frozen modules, such as RAG, memory or the graph runtime:
  those are Beta or Experimental and can change in a 1.x minor release.

## When LLM4S fits

These are the things its code does today, not claims about quality:

- You write Scala 3 and want errors as `Result[A]` values with typed error classes
  ([error handling](error-handling)) instead of exceptions.
- You want a provider layer that is a small published interface (`ProviderDescriptor`), so that adding a provider is
  adding a dependency ([writing a provider](writing-a-provider)).
- You want guardrails (input and output validators, including LLM-as-judge ones) and agent handoffs in the same library
  as the client, usable on an agent run ([guardrails](agents/guardrails)).
- You use cats-effect or ZIO and want `AgentIO` or `AgentZ` ([cats-effect](cats-effect), [ZIO](zio)).

## Sources

All fetched on 2026-11-24, against LangChain4j 1.24.0, Spring AI 2.1.0, Koog 1.3.0 and Embabel 1.5.4. The column shows the fact taken from each page; nothing else on these pages is relied on.

| Tag | Page | Fact used |
|---|---|---|
| L1 | [LangChain4j: AI Services](https://docs.langchain4j.dev/tutorials/ai-services) | Return-type structured output; tools; chat memory (shared or per user); `ContentRetriever` for RAG |
| L2 | [langchain4j-examples](https://github.com/langchain4j/langchain4j-examples) | Example projects for Spring Boot, Quarkus, Helidon, Payara Micro, WildFly, Jakarta EE/MicroProfile; an agent example with memory, tools and RAG |
| L3 | [LangChain4j: language models](https://docs.langchain4j.dev/integrations/language-models/) | A comparison table of supported language models |
| L4 | [LangChain4j: embedding stores](https://docs.langchain4j.dev/integrations/embedding-stores/) | A comparison table of supported embedding stores |
| L5 | [LangChain4j: MCP](https://docs.langchain4j.dev/tutorials/mcp) | MCP client; Streamable HTTP, stdio, WebSocket (not standardized) and Docker stdio; links to the MCP server page [L9] |
| L6 | [LangChain4j: observability](https://docs.langchain4j.dev/tutorials/observability) | Listeners and events; Micrometer listeners; OpenTelemetry Generative AI Semantic Conventions; Arize Phoenix and AX |
| L7 | [LangChain4j: structured outputs](https://docs.langchain4j.dev/tutorials/structured-outputs) | JSON Schema for Amazon Bedrock, Azure OpenAI, Google AI Gemini, Mistral, Ollama and OpenAI; prompting otherwise; POJOs and records |
| L8 | [LangChain4j: Spring Boot integration](https://docs.langchain4j.dev/tutorials/spring-boot-integration) | Starters for Spring Boot 3 (3.5+) and 4 (4.0+); `@AiService`; its stated Java minimum (see the note below the capability table) |
| L9 | [LangChain4j: building a Java MCP server](https://docs.langchain4j.dev/tutorials/mcp-stdio-server) | A stdio MCP server in the community module `langchain4j-community-mcp-server` |
| L10 | [LangChain4j: agents and agentic AI](https://docs.langchain4j.dev/tutorials/agents) | `langchain4j-agentic`, experimental; sequential, loop, parallel, conditional workflows; supervisor agent |
| L11 | [LangChain4j: guardrails](https://docs.langchain4j.dev/tutorials/guardrails) | Input and output guardrails, only on AI Services; experimental |
| S1 | [Spring AI: evaluation testing](https://docs.spring.io/spring-ai/reference/api/testing.html) | `Evaluator`, `RelevancyEvaluator`, `FactCheckingEvaluator` |
| S2 | [Spring AI: vector databases](https://docs.spring.io/spring-ai/reference/api/vectordbs.html) | A list of vector store implementations |
| S3 | [Spring AI: MCP overview](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-overview.html) | Client and server; stdio, Streamable HTTP, stateless Streamable HTTP, SSE; Spring Boot starters |
| S4 | [Spring AI: structured output converters](https://docs.spring.io/spring-ai/reference/api/structured-output/converters.html) | `BeanOutputConverter` derives a JSON Schema from a Java class |
| S5 | [Spring AI: observability](https://docs.spring.io/spring-ai/reference/observability/index.html) | Micrometer metrics and tracing for `ChatClient`, `ChatModel`, `EmbeddingModel`, `ImageModel`, `VectorStore`; `spring.ai.tool` observations |
| S6 | [Spring AI: ChatClient](https://docs.spring.io/spring-ai/reference/api/chatclient.html) | Fluent API; `entity()`; Advisors API; `ChatMemory` with `MessageWindowChatMemory` as the built-in implementation, and its `ChatMemoryRepository` implementations; the page marks the `ChatMemory` API deprecated since 2.1.0, for removal in 3.0.0, in favour of session memory |
| S7 | [Spring AI: tool calling](https://docs.spring.io/spring-ai/reference/api/tools.html) | `@Tool`, `MethodToolCallback`, `FunctionToolCallback`; input schema generated from the method's parameters |
| S8 | [Spring AI: chat models comparison](https://docs.spring.io/spring-ai/reference/api/chat/comparison.html) | A comparison table of supported chat models |
| S9 | [Spring AI: getting started](https://docs.spring.io/spring-ai/reference/getting-started.html) | Spring AI 2.0.x supports Spring Boot 4.0.x and 4.1.x (the page, now headed 2.1.0, says nothing of 2.1.x) |
| S10 | [Spring AI: building effective agents](https://docs.spring.io/spring-ai/reference/api/effective-agents.html) | Chain, parallelization, routing, orchestrator-workers and evaluator-optimizer patterns |
| K1 | [Koog documentation](https://docs.koog.ai/) | JetBrains JVM agent framework; Kotlin DSL and fluent builder-style Java APIs; basic, graph, functional and planner (beta) agents; Spring Boot and Ktor (beta); OpenTelemetry; MCP and A2A (beta) |
| E1 | [embabel-agent](https://github.com/embabel/embabel-agent) | Agent framework for the JVM; written in Kotlin with a natural Java usage model; GOAP by default and Utility AI; built on Spring |
| R1 | [LangChain4j releases](https://github.com/langchain4j/langchain4j/releases) | Latest release 1.24.0, published 2026-11-18 |
| R2 | [Spring AI releases](https://github.com/spring-projects/spring-ai/releases) | Latest GA release v2.1.0, published 2026-11-20 |
| R3 | [Koog releases](https://github.com/JetBrains/koog/releases) | Latest release 1.3.0, published 2026-09-24 |
| R4 | [Embabel releases](https://github.com/embabel/embabel-agent/releases) | Latest release v1.5.4, published 2026-10-28 |

If you spot a statement here that is out of date or unfair to another project, please open an issue or a pull request.
