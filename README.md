# LLM4S - Large Language Models for Scala

<h4 align="center">
    <a href="https://github.com/llm4s/llm4s/blob/main/LICENSE">
        <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt ="License">
    </a>
    <a href="https://github.com/llm4s/llm4s/blob/main/CODE_OF_CONDUCT.md">
        <img src="https://img.shields.io/badge/Contributor%20Covenant-2.1-4baaaa.svg" alt="Contributor Covenant 2.1">
    </a>
    <a href="https://discord.gg/4uvTPn6qww">
        <img src="https://img.shields.io/static/v1?label=Chat%20on&message=Discord&color=blue&logo=Discord&style=flat-square" alt="Discord">
    </a>
    <a href="https://codecov.io/gh/llm4s/llm4s">
        <img src="https://codecov.io/gh/llm4s/llm4s/branch/main/graph/badge.svg?token=WQSNRKV121" alt="codecov">
    </a>
    <a href="https://central.sonatype.com/artifact/org.llm4s/llm4s-core_3">
        <img src="https://img.shields.io/maven-central/v/org.llm4s/llm4s-core_3?label=Maven%20Central" alt="Maven Central">
    </a>
</h4>
<h4 align="center">
    <img src="docs/image_assets/llm4s_logo.png" width="100pt" alt="LLM4S Logo">
</h4>

## ⭐ Stars Over Time

<p align="center">
  <!-- star-history:start -->
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/star-history/star-history-dark.svg">
  <img alt="Star history" src="assets/star-history/star-history-light.svg">
</picture>
<!-- star-history:end -->
</p>




## Project Momentum

![GitHub Repo stars](https://img.shields.io/github/stars/llm4s/llm4s?style=for-the-badge&label=Stars&color=yellow)
![GitHub forks](https://img.shields.io/github/forks/llm4s/llm4s?style=for-the-badge&label=Forks&color=green)
![GitHub contributors](https://img.shields.io/github/contributors/llm4s/llm4s?style=for-the-badge&label=Contributors&color=blue)
![GitHub issues](https://img.shields.io/github/issues/llm4s/llm4s?style=for-the-badge&label=Open%20Issues&color=purple)
[![Ask DeepWiki](https://deepwiki.com/badge.svg)](https://deepwiki.com/llm4s/llm4s)

### Linux Foundation LFX Insights

LLM4S is now onboarded and tracked on **Linux Foundation LFX Insights**, providing an independent, data-driven view of project health, maintainer activity, development, contributors, and security practices. LFX Insights tracking does not mean that LLM4S is hosted by or part of the Linux Foundation.

This visibility helps contributors, adopters, and organizations evaluate the project's activity and sustainability, strengthening transparency, trust, and readiness for broader community and enterprise adoption.

<p align="center">
  <a href="https://insights.linuxfoundation.org/project/llm4s">
    <img src="docs/image_assets/lfx-insights-overview.png" alt="LLM4S project overview on LFX Insights" width="900"/>
  </a>
</p>

**[View LLM4S on LFX Insights →](https://insights.linuxfoundation.org/project/llm4s)**

LLM4S appears in the [LLM API Gateways & Local Inference collection](https://insights.linuxfoundation.org/collection/details/llm-api-gateways) alongside widely adopted projects such as **Ollama, vLLM, LiteLLM, and Vercel AI SDK**. For developers exploring production-minded LLM infrastructure—especially on the JVM and Scala—this makes LLM4S easier to discover, compare, and explore. Collection inclusion provides category context; it does not imply ranking or endorsement.

<p align="center">
  <a href="https://insights.linuxfoundation.org/collection/details/llm-api-gateways">
    <img src="docs/image_assets/lfx-insights-llm-api-gateways-collection.png" alt="LLM4S listed in the LFX Insights LLM API Gateways and Local Inference collection" width="900"/>
  </a>
</p>

## Overview

LLM4S provides a simple, robust, and scalable framework for building LLM applications in Scala. While most LLM work is done in Python, we believe that Scala offers a fundamentally better foundation for building reliable, maintainable AI-powered applications.

<p align="center">
  <img src="docs/image_assets/llm4s-overview.jpeg" alt="LLM4S Overview" width="600"/>
  <br>
  <em></em>
</p>

<br>

## Current Status

The latest published release is [v1.0.0](https://github.com/llm4s/llm4s/releases/tag/v1.0.0), for Scala 3.7.1 and JDK 21. From 1.0.0 llm4s follows semantic versioning: the seven frozen modules (`llm4s-core`, `llm4s-agent`, `llm4s-openai`, `llm4s-openai-compatible`, `llm4s-anthropic`, `llm4s-gemini` and `llm4s-ollama`) are source and binary compatible across 1.x, checked by MiMa on every pull request, and a frozen API is removed only in a major release, after a deprecation. Every other module is Beta or Experimental and may change in a minor release, with a migration note; in `llm4s-agent` a small `@Stable` core is frozen and the rest of the runtime is Experimental. See the [compatibility policy](https://llm4s.org/reference/compatibility-policy) and the [support policy](https://llm4s.org/reference/support-policy).

The framework already provides multi-provider clients, agents and tool calling, RAG and vector stores, memory, guardrails, tracing and metrics, reliability wrappers, workspace isolation, MCP support, and image and speech APIs.

Since 0.5.0, llm4s ships as separate modules. RAG, knowledge graph, memory, MCP, shared media types, image, and speech have been carved out of `llm4s-core` into focused modules with smaller dependency footprints, and providers register through an SPI. Provider clients have moved into modules of their own - `llm4s-ollama`, `llm4s-gemini`, `llm4s-anthropic`, `llm4s-openai`, `llm4s-openai-compatible` (DeepSeek, Z.ai, OpenRouter, Mistral, Cohere and any OpenAI-compatible endpoint) and `llm4s-voyage` - and `llm4s-core` holds none. Langfuse tracing, the trace collector and store, and `CostTracker` are in `llm4s-observability`, and Prometheus metrics in `llm4s-observability-prometheus`, leaving `llm4s-core` with only the tracing and metrics contracts, console and no-op tracing, and no observability dependency. The agent runtime is in `llm4s-agent` and the built-in tools in `llm4s-agent-tools`, so `llm4s-core` is now a small spine; its API review finished in 0.7.0, the release the compatibility baseline was set at ([#1281](https://github.com/llm4s/llm4s/issues/1281)). Upgrading from a 0.x release? Start with [Migrating from 0.x to 1.0](https://llm4s.org/migrations/0x-to-1x); from 0.4.x, with [Upgrading from 0.4.1 to 0.5.0](https://llm4s.org/migrations/0-4-1-to-0-5-0). See the [1.0 scope](https://llm4s.org/reference/v1-scope) and [migration guide](https://github.com/llm4s/llm4s/blob/main/docs/reference/migration.md) for module maturity and upgrade details.

The work that led to 1.0 was stable API boundaries, provider capability parity and contract tests, Java/Kotlin/Spring/Gradle interoperability, security hardening, deterministic CI, production observability and cost controls, runnable documentation, and maintained reference applications. See the [roadmap](https://llm4s.org/reference/roadmap) for where each stands.

## Why Scala for LLMs?

- **Type Safety**: Catch errors at compile time, not in production.
- **Functional Programming**: Immutable data and pure functions for predictable, maintainable systems.
- **JVM Ecosystem**: Access to mature, production-grade libraries and tooling.
- **Concurrency**: Advanced models for safe, efficient parallelism.
- **Performance**: JVM speed with functional elegance.
- **Ecosystem Interoperability**: Seamless integration with enterprise JVM systems and cloud-native tooling.

Choosing between JVM libraries? [Comparing LLM4S](https://llm4s.org/guide/comparison) sets LLM4S beside LangChain4j,
Spring AI, Koog and Embabel, with a source and a date for every claim, and
[Migrating from LangChain4j](https://llm4s.org/guide/migrating-from-langchain4j) maps its concepts to LLM4S.

## Features

- **Multi-Provider Support**: Eighteen chat providers behind one API: OpenAI, Azure OpenAI, Requesty, Anthropic, Google Gemini, Vertex AI, Amazon Bedrock, IBM watsonx.ai (Beta, unverified against the live service), Mistral, Cohere, DeepSeek, xAI, Z.ai, OpenRouter, Perplexity, Ollama, Jlama (a model run inside your JVM) and any OpenAI-compatible endpoint.
- **Execution Environments**: Run LLM-driven operations in secure, containerized or non-containerized setups.
- **Error Handling**: Robust mechanisms to catch, log, and recover from failures gracefully.
- **MCP Support**: Model Context Protocol primitives for richer tool and context integration.
- **Agent Framework**: Build single or multi-agent workflows with standardized interfaces.
- **Multimodal Generation**: Support for text, image, voice, and other LLM modalities.
- **RAG (Retrieval-Augmented Generation)**: Built-in tools for search, embedding, retrieval workflows, and RAGAS evaluation with benchmarking harness.
- **Observability**: Detailed trace logging, monitoring, and analytics for debugging and performance insights.
- **Raw Provider Exchange Logging**: Persist request/response exchanges, including streaming responses for streaming-capable providers, to inspect raw provider payloads during development and debugging.

## Architecture

```text
        ┌───────────────────────────┐
        │    LLM4S API Layer        │
        └──────────┬────────────────┘
                   │
          Multi-Provider Connector
        (OpenAI | Anthropic | DeepSeek | ...)
                   │
         ┌─────────┴─────────┐
         │ Execution Manager │
         └─────────┬─────────┘
                   │
        ┌──────────┴──────────┐
        │   Agent Framework   │
        └──────────┬──────────┘
                   │
      ┌────────────┴────────────┐
      │  RAG Engine + Tooling   │
      └────────────┬────────────┘
                   │
     ┌─────────────┴─────────────┐
     │   Observability Layer     │
     └───────────────────────────┘

```

## Project Structure

- **modules/core**: Core LLM4S framework
- **modules/workspace**: Workspace runner/client/shared
- **modules/samples**: Usage examples
- **docs**: Documentation site and references
- **hooks**: Pre-commit hook installer

## Getting Started

To get started with the LLM4S project, check out this teaser talk presented by **Kannupriya Kalra** at the Bay Area Scala Conference. This recording is essential for understanding where we’re headed:

🎥 **Teaser Talk:** https://www.youtube.com/watch?v=SXybj2P3_DE&ab_channel=SalarRahmanian

<br>

<p align="center">
  <img src="docs/image_assets/talks/BayAreaScalaConference_tubiOffice.jpeg" alt="Bay Area Scala Conference at Tubi Office" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/BayAreaScalaConference_GenAiSlide.jpeg" alt="Bay Area Scala Conference Generative AI Slide" width="400"/>
  <br>
  <em>LLM4S was officially introduced at the Bay Area Scala Conference in San Francisco on February 25, 2025.</em>
</p>

<br>

### Use LLM4S in your project

LLM4S is on Maven Central; the current release is **1.0.0**, for Scala 3.7.x (built with 3.7.1) on JDK 21.
`llm4s-core` holds no provider client, so add the module of the provider you call next to it:

```scala
// build.sbt
ThisBuild / scalaVersion := "3.7.1"

val llm4sVersion = "1.0.0"

libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % llm4sVersion,
  "org.llm4s" %% "llm4s-openai" % llm4sVersion  // or llm4s-anthropic, llm4s-gemini, llm4s-ollama, ...
)
```

Providers are named sections in your `application.conf` (see [Setup your LLM Environment](#setup-your-llm-environment)).
To start from a generated project instead, use the [starter kit](#usage-using-starter-kit-llm4sg8). The
[installation guide](https://llm4s.org/getting-started/installation) has Maven, Gradle, the BOM (`llm4s-bom`) and
every optional module; the [Scala CLI quick start](https://llm4s.org/getting-started/scala-cli) makes a first call
from a single file, and [first steps](https://llm4s.org/getting-started/first-example) walks through the API.
The sections below, from pre-commit hooks to the containerised demo, are for working on LLM4S itself.

### Setting Up Pre-commit Hooks

To ensure code quality, we use a Git pre-commit hook that automatically checks code formatting and runs tests before allowing commits:

```bash
# Install the pre-commit hook
./hooks/install.sh

# The hook will automatically:
# - Check code formatting with scalafmt
# - Compile code
# - Run tests

# To skip the hook temporarily (not recommended):
# git commit --no-verify
```

### Prerequisites

- JDK 21+ (see [supported JDKs](docs/reference/v1-scope.md#scala-and-jdk-support))
- SBT
- Docker

#### Verify Java installation

```bash
java -version
```

#### Windows

Set `JAVA_HOME` and update your `PATH`.

#### macOS (Homebrew)

```bash
brew install openjdk@21
echo 'export PATH="/opt/homebrew/opt/openjdk@21/bin:$PATH"' >> ~/.zshrc
```

### Building the Project

```bash
sbt compile

# Build and test
sbt buildAll
```
### Setup your IDE
> **See:** [docs/reference/contributing.md#IDE-Setup](docs/reference/contributing.md#IDE-Setup)


### Setup your LLM Environment

You will need an API key for at least one cloud provider, or a local Ollama installation for local models.

llm4s reads providers from named sections under `llm4s.providers` in `application.conf`. Each
provider module binds its vendor's API-key variable (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, ...)
to a shared key, so with the variable set a section needs only `provider` and `model` - a section
for a second account sets its own `apiKey = ${?OTHER_VAR}`. Nothing reads `LLM_MODEL`:

```hocon
llm4s {
  defaultProvider = "openai-main"          # the default: the name of a section below
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
  }
}
```

The samples in this repository already have an `application.conf` whose default is a local Ollama
section (`ollama-local`, model `llama3:latest`, overridable with `OLLAMA_MODEL` and
`OLLAMA_BASE_URL`). Run `ollama pull llama3` once, or set `OLLAMA_MODEL` to a model you already
have (`ollama list`). To run them against a cloud provider, put a section like the one above in
`modules/samples/src/main/resources/application.local.conf` (ignored by git) and select it:

```bash
export OPENAI_API_KEY=<your_openai_api_key>
export LLM4S_PROVIDER=openai-main   # bound by the samples' application.conf
```

Anthropic, Gemini, Azure, OpenRouter, Z.ai, DeepSeek, Mistral, Cohere, xAI and generic OpenAI-compatible
endpoints work the same way with `provider = "anthropic"`, `"gemini"`, `"azure"`, `"openrouter"`,
`"zai"`, `"deepseek"`, `"mistral"`, `"cohere"`, `"xai"` or `"openai-compatible"`, and the vendor's own
key variable (`ANTHROPIC_API_KEY`, `GOOGLE_API_KEY`/`GEMINI_API_KEY`, `AZURE_OPENAI_API_KEY`, ...);
each provider module's `reference.conf` has an example section. See the
[API keys table](docs/getting-started/configuration.md#api-keys), the
[configuration guide](docs/getting-started/configuration.md#named-provider-sections) for all of them
and [running the samples](docs/getting-started/configuration.md#running-the-samples) for the
samples' own bindings.

To check the whole setup in one run - the JDK, the provider section, its module, its API key (where it was found,
never its value) and, with `--local`, whether Ollama is running and has the model - run the
[doctor](docs/reference/doctor.md); each step that fails prints the fix:

```bash
sbt "configPolicy/runMain org.llm4s.configpolicy.DoctorCli --config modules/samples/src/main/resources/application.conf --local"
```

No build tool yet? The [Scala CLI quick start](docs/getting-started/scala-cli.md) makes a first call from a single file.

### Running the Examples

The quickest start is the [cookbook](docs/examples/cookbook.md): complete, runnable programs that need no API key
(a scripted client stands in for the model; add `--live` for your configured provider), each run in CI. Recipes:
[classify text into an enum](docs/examples/cookbook/structured-output.md), [extract data from an email](docs/examples/cookbook/email-extraction.md), [summarise a long document](docs/examples/cookbook/summarise.md), [answer questions over a folder of files](docs/examples/cookbook/folder-qa.md), [an agent that calls two tools](docs/examples/cookbook/tool-calling.md), [a guardrailed chatbot](docs/examples/cookbook/guardrails.md), [stream tokens](docs/examples/cookbook/streaming.md), [fall back between providers](docs/examples/cookbook/fallback.md), [cache repeated calls](docs/examples/cookbook/caching.md), [evaluate an answer with a judge](docs/examples/cookbook/judge.md), [keyword search](docs/examples/cookbook/document-qa.md), [memory](docs/examples/cookbook/memory.md), [several agents in one graph](docs/examples/cookbook/multi-agent-graph.md), [evaluate an agent's tool use](docs/examples/cookbook/agent-eval.md).

```bash
sbt "samples/runMain org.llm4s.samples.cookbook.StructuredOutputRecipe"
```

Every other sample:

```bash
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```

### Run containerized demo

```bash
sbt workspaceRunner/Docker/publishLocal
sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ContainerisedWorkspaceDemo"
```

### Scala Version

LLM4S targets Scala 3.7.1 only; sources live in each module's `src/main/scala`. There are no Scala 2.13 artifacts:
calling LLM4S from Scala 2.13 through the TASTy reader is best effort, probed in CI but not a supported configuration
(see [the TASTy-reader page](docs/getting-started/scala-2-13.md)). The build has these aliases:

```bash
# Compile the repo
sbt compileAll

# Test the repo
sbt testAll

# Clean, compile, and test
sbt buildAll

# Publish current Scala 3 artifacts
sbt publishAll
```

## Roadmap

Our goal is to build a production-grade, type-safe AI application framework for Scala and the JVM, with multi-provider, multimodal, agentic, RAG, observability, and governance capabilities.

### Detailed Roadmap

**For the current roadmap, see the [LLM4S Roadmap](https://llm4s.org/reference/roadmap).**

The roadmap covers:
- **Current Capability Map**: What exists today and what still needs hardening
- **Production Pillars**: Testing, API stability, provider parity, JVM adoption, security, performance, cost, documentation, and observability
- **2026 Stabilization Phases**: The path from broad 0.x functionality to v1.0
- **Reference Applications**: The maintained end-to-end apps

### High-Level Goals

| Goal | Current state | Next focus |
|------|---------------|------------|
| Single API access to multiple LLM providers | Implemented across many providers; a [capability and tested-versions matrix](https://llm4s.org/reference/compatibility-matrix) generated from the code | Contract tests, parity for streaming/tools/structured output/timeouts/cost |
| Tooling for LLM applications | Tool calling, built-in tools, RAG, retrieval, evaluation, tracing, metrics, and reliability primitives exist | Stable APIs, security policies, runnable docs, and production examples |
| Agentic framework | Single-agent workflows, handoffs, memory, guardrails, streaming events, async tools, reasoning modes, and serialization exist | API freeze, replay/debugging, maintained reference apps |
| RAG and retrieval | Vector stores, hybrid search, reranking, permission-aware RAG, RAGAS-style evaluation, and benchmarking exist | Cost/latency tracking, deployment patterns, compile-tested golden paths |
| JVM ecosystem adoption | Scala-first path is the main supported API | Java facade, Kotlin coroutine API, Spring Boot starter, Maven/Gradle examples |
| Stable v1.0 platform | 1.0.0 released: seven frozen modules, binary compatible across 1.x and checked by MiMa | Keeping the promise across 1.x: MiMa on every pull request, deprecation before removal |

## Tool Calling

A tool is a function the model can call, with a JSON schema for its arguments. Build one with `ToolBuilder` and a
`Schema` (or derive the schema from a case class with `derives SchemaOf`, from `llm4s-schema-derivation`), collect
tools in a `ToolRegistry`, and give the registry to an agent, which runs the calls the model makes and sends back
the results:

```scala
import org.llm4s.agent.Agent
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }

val weatherSchema = Schema
  .`object`[Map[String, Any]]("Weather query parameters")
  .withProperty(Schema.property("location", Schema.string("The city to look up")))

val result = for {
  weather <- ToolBuilder[String]("get_weather", "Current weather for a city", weatherSchema)
               .withHandler(args => args.getString("location").map(city => s"Sunny in $city"))
               .build()
  tools   <- ToolRegistry.of(Seq(weather))
  agent   <- Agent.builder("weather-agent", client).withTools(tools).build()
  answer  <- agent.run("What's the weather in Paris?")
} yield answer
```

Ready-made tools (date and time, calculator, HTTP, web search, files, shell) are in `llm4s-agent-tools`, and MCP
servers' tools come in through `llm4s-mcp`. Tools run in your JVM; for code a model writes, the optional workspace
modules run it in a Docker container instead. See [Custom tools](https://llm4s.org/guide/custom-tools).

## Comprehensive Tracing & Observability

Tracing isn’t just for debugging - it’s the backbone of understanding model behavior.LLM4S’s observability layer includes:

- Detailed token usage reporting
- Multi-backend trace output (console and none in `llm4s-core`; Langfuse from `llm4s-observability`, OpenTelemetry from `llm4s-observability-otel`)
- Agent state visualization
- Integration with monitoring dashboards

### Tracing Modes

Configure tracing behavior using the `TRACING_MODE` environment variable. Console output
(the default) and no tracing are built into `llm4s-core`; every other mode comes from a
backend module you add as a dependency:

```bash
# Send traces to Langfuse - needs "org.llm4s" %% "llm4s-observability"
TRACING_MODE=langfuse
LANGFUSE_PUBLIC_KEY=pk-lf-your-key
LANGFUSE_SECRET_KEY=sk-lf-your-secret

# Print detailed traces to console with colors and token usage
TRACING_MODE=print

# Disable tracing completely
TRACING_MODE=none
```

### Basic Usage

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.trace.{ ConsoleTracing, Tracing }

// Build the tracer llm4s.tracing.mode selects; fall back to the console tracer
val tracer: Tracing = Llm4sConfig
  .tracing()
  .flatMap(Tracing.fromSettings)
  .fold(_ => new ConsoleTracing(), identity)

// Trace events, completions, and token usage
tracer.traceEvent("Starting LLM operation")
tracer.traceCompletion(completion, completion.model) // prefer the model reported by the API
tracer.traceTokenUsage(tokenUsage, completion.model, "chat-completion")
// An agent built withTracing(tracer) ends each run with a TraceEvent.AgentRunEnded
```

### Usage using starter kit `llm4s.g8`

#### A carefully crafted starter kit to unlock the power of llm4s

> **Note:** The LLM4S template has moved to its own repository for better maintainability and independent versioning.

The llm4s.g8 starter kit helps you quickly create AI-powered applications using llm4s.
It is a starter kit for building AI-powered applications using [llm4s][llm4s] with improved SDK usability and developer ergonomics. You can now spin up a fully working scala project with a single `sbt` command.
The starter kit comes pre-configured with best practices, prompt execution examples, CI, formatting hooks, unit testing, documentation, and cross-platform support.

**Template Repository:** [github.com/llm4s/llm4s.g8](https://github.com/llm4s/llm4s.g8)

Using `sbt`, do:

```
sbt new llm4s/llm4s.g8 \
--name=<your.project.name> \
--package=<your.organization> \
--version=<your.project.version> \
--llm4s_version=1.0.0 \
--scala_version=3.7.1 \
--munit_version=1.1.1 \
--force
```

to create new project.

Since 0.5.0 `llm4s-core` ships no provider, so the generated `build.sbt` adds `llm4s-ollama` and `llm4s-openai` at the
same version as `llm4s-core`, with a local Ollama section as the default; add any other provider module you use.

For more information about the template, including its options, compatibility matrix and documentation, visit the
[template repository](https://github.com/llm4s/llm4s.g8).

---

## Configuration: Unified Loaders

llm4s exposes a single configuration flow with sensible precedence:

- Precedence: `-D` system properties > `application.conf` (if your app provides it) > `reference.conf` defaults.
- Environment variables are read only where a `${?ENV}` substitution binds them: in a module's `reference.conf`
  (tracing, embeddings, tools, and each provider module's vendor key under `llm4s.credentials`) or in your own
  `application.conf`. No `.env` reader is required, and nothing reads `LLM_MODEL`.

Preferred typed entry points (PureConfig-backed via `Llm4sConfig`):

- Provider / model:
  - `Llm4sConfig.defaultProvider(): Result[ProviderConfig]` – the typed config of the section `llm4s.defaultProvider` names.
  - `Llm4sConfig.provider(name: String): Result[ProviderConfig]` – the typed config of the section `llm4s.providers.<name>`.
  - `LLMConnect.getClient(config: ProviderConfig): Result[LLMClient]` – builds a client from a typed config (with a `given ModelRegistryService` from `Llm4sConfig.modelRegistryService()`).
- Tracing:
  - `Llm4sConfig.tracing(): Result[TracingSettings]` – returns typed tracing settings.
  - `Tracing.fromSettings(settings: TracingSettings): Result[Tracing]` – builds the tracer the mode selects; a missing backend is an error.
- Embeddings:
  - `Llm4sConfig.embeddings(): Result[EmbeddingProviderConfig]` – the validated config; its `providerId` names the provider.
  - `EmbeddingClient.from(cfg: EmbeddingProviderConfig): Result[EmbeddingClient]` – builds an embeddings client from typed config.

Recommended usage patterns:

- Model name for display: `Llm4sConfig.defaultProvider().map(_.model)` or prefer `completion.model` from API responses.
- Tracing:
  - `Llm4sConfig.tracing().flatMap(Tracing.fromSettings)`; add `.getOrElse(new NoOpTracing())` to run untraced when the backend is missing.
- Workspace (samples): `WorkspaceConfigSupport.load()` to get `workspaceDir`, `imageName`, `hostPort`.
- Embeddings sample (samples): `EmbeddingUiSettings.loadFromEnv`, `EmbeddingTargets.loadFromEnv`, `EmbeddingQuery.loadFromEnv` (sample helpers backed by `Llm4sConfig`).

### Config Keys → Typed Settings

Use these loaders to convert flat keys and HOCON paths into typed, validated settings used by the code:

- LLM provider and model selection
  - Keys: `llm4s.defaultProvider` (the default section's name) and `llm4s.providers.<name>.{provider, model, apiKey, baseUrl, ...}`.
    No environment variable is bound: bind your own with `${?VAR}` in `application.conf`
  - Type: `ProviderConfig` (with provider-specific subtypes)
  - Loader: `Llm4sConfig.defaultProvider()` or `Llm4sConfig.provider(ProviderName("name"))` + `LLMConnect.getClient(...)`

- Tracing configuration
  - Keys: `llm4s.tracing.mode` | `TRACING_MODE` (`llm4s-core`); `llm4s.tracing.langfuse.*` | `LANGFUSE_URL`, `LANGFUSE_PUBLIC_KEY`, `LANGFUSE_SECRET_KEY`, `LANGFUSE_ENV`, `LANGFUSE_RELEASE`, `LANGFUSE_VERSION` (bound by `llm4s-observability`); `llm4s.tracing.opentelemetry.*` | `OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_ENDPOINT` (bound by `llm4s-observability-otel`)
  - Type: `TracingSettings` (the mode, plus the selected mode's block as `extras`); `LangfuseConfig` via `LangfuseConfigLoader.default()`
  - Loader: `Llm4sConfig.tracing()` → then `Tracing.fromSettings`

- Workspace settings (samples)
  - Keys: `llm4s.workspace.dir` | `WORKSPACE_DIR`, `llm4s.workspace.image` | `WORKSPACE_IMAGE`, `llm4s.workspace.port` | `WORKSPACE_PORT`
  - Type: `WorkspaceSettings`
  - Loader: `WorkspaceConfigSupport.load()`

- Embeddings sample settings (samples only; bound under `llm4s.samples.embeddings` in the samples' `application.conf`)
  - Input paths: `EMBEDDING_INPUT_PATHS` or `EMBEDDING_INPUT_PATH` → `EmbeddingSampleConfig.inputs()` → `EmbeddingTargets.fromInputs(...)`
  - Query: `EMBEDDING_QUERY` → `EmbeddingSampleConfig.inputs()` (or `EmbeddingQuery.loadFromEnv()`) → `EmbeddingQuery`
  - Chunking: `CHUNK_SIZE`, `CHUNK_OVERLAP`, `CHUNKING_ENABLED` → `EmbeddingSampleConfig.chunking()`
  - UI knobs: `MAX_ROWS_PER_FILE`, `TOP_DIMS_PER_ROW`, `GLOBAL_TOPK`, `SHOW_GLOBAL_TOP`, `COLOR`, `TABLE_WIDTH` → `EmbeddingSampleConfig.ui()` → `EmbeddingUiSettings`
  - Non-text stubs: `ENABLE_EXPERIMENTAL_STUBS`, `LLM4S_EMBEDDINGS_LOCAL_{IMAGE,AUDIO,VIDEO}_MODEL` → `EmbeddingSampleConfig.experimentalStubs()`, `.localModels()`

- Embeddings: provider configuration
  - Key: `EMBEDDING_MODEL` / `llm4s.embeddings.model` as `provider/model`
  - Supported providers: `openai` (`llm4s-openai`), `voyage` (`llm4s-voyage`), `jina` (`llm4s-jina`), `cohere` (`llm4s-cohere`), `ollama` (`llm4s-ollama`); each registered by its module
  - Type: `(String, EmbeddingProviderConfig)`
  - Loader: `Llm4sConfig.embeddings()`
  - Provider-specific keys:
    - **OpenAI**: `OPENAI_EMBEDDING_BASE_URL`, and `OPENAI_API_KEY` - the same key
      OpenAI chat sections use
    - **Voyage**: `VOYAGE_EMBEDDING_BASE_URL`, `VOYAGE_API_KEY`
    - **Jina**: `JINA_EMBEDDING_BASE_URL`, `JINA_API_KEY`
    - **Cohere**: `COHERE_EMBEDDING_BASE_URL`, `COHERE_API_KEY`
    - **Ollama** (local): `OLLAMA_EMBEDDING_BASE_URL` (default: `http://localhost:11434`)

- Provider API keys and endpoints
  - Keys: `apiKey` and `baseUrl` inside each `llm4s.providers.<name>` section, plus the provider's own
    keys - `organization` (OpenAI, Requesty, OpenRouter), `endpoint` and `apiVersion` (Azure),
    `project` and `location` (Vertex AI). A section without `apiKey` uses its vendor's shared
    `llm4s.credentials.<provider>.apiKey`, which the provider module binds to `OPENAI_API_KEY`,
    `ANTHROPIC_API_KEY` and so on; a section's own `apiKey` wins
  - Type: concrete `ProviderConfig` (e.g., `OpenAIConfig`, `AnthropicConfig`, `AzureConfig`, `OllamaConfig`, `GeminiConfig`, `DeepSeekConfig`, `CohereConfig`)
  - Loader: `Llm4sConfig.defaultProvider()` or `Llm4sConfig.provider(ProviderName("name"))`

Tracing

- Configure mode via `llm4s.tracing.mode` (default: `console`). Supported: `console` and `noop` (built into
  `llm4s-core`), `langfuse` (with `llm4s-observability`), `opentelemetry` (with `llm4s-observability-otel`),
  and any mode a `TracingBackend` on the classpath registers.
- Override with env: `TRACING_MODE=langfuse` (or system property `-Dllm4s.tracing.mode=langfuse`).
- Build tracers:
  - Checked: `Llm4sConfig.tracing().flatMap(Tracing.fromSettings)` → `Result[Tracing]`
  - Falling back to no tracing is the caller's choice, written where the tracer is built: `.getOrElse(new NoOpTracing())`
  - Low-level: `LangfuseConfigLoader.default().map(LangfuseTracing.from)` (`llm4s-observability`)

Example (no application.conf required):

```
sbt -Dllm4s.defaultProvider=openai-main -Dllm4s.providers.openai-main.provider=openai -Dllm4s.providers.openai-main.model=gpt-5.6-terra -Dllm4s.providers.openai-main.apiKey=sk-... "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```

Or with an `openai-main` section (`provider = "openai"` and a `model`) in
`modules/samples/src/main/resources/application.local.conf` and the samples' `LLM4S_PROVIDER` binding:

```
export LLM4S_PROVIDER=openai-main
export OPENAI_API_KEY=sk-...
sbt "samples/runMain org.llm4s.samples.basic.BasicLLMCallingExample"
```


## Continuous Integration (CI)

LLM4S uses GitHub Actions for continuous integration to ensure code quality and compatibility across supported platforms.

### CI Workflows

#### Main CI Pipeline (`ci.yml`)

Our unified CI workflow runs on every push and pull request to main/master branches:

- **Quick Checks**: formatting, scalafix, compilation and the build's policy checks, in one sbt server. It runs
  alongside the test jobs rather than before them, and gates the merge through `All Tests Pass`
- **Code Coverage**: per-module coverage floors, enforced in four parallel legs (`Code Coverage (<leg>)`)
- **Cross-Platform Testing**: The full suite runs on Ubuntu with Scala 3.7.1; on pull requests and nightly, a
  Windows job runs the platform-sensitive tests (`sbt testPlatform`: paths, files, processes, SQLite)
- **Caching**: Optimized caching strategy with Coursier for faster builds

#### Claude (`claude.yml`, `claude-external-pr-comment.yml`)

AI assistance on issues and pull requests, started by an `@claude` comment or review; a pull request from a fork
gets a comment from a separate workflow explaining how a maintainer can run it.

#### Release Pipeline (`release.yml`)

Automated release process triggered by version tags (format: `v0.3.2`):

- **Tag Format**: Must use `v` prefix (e.g., `v0.3.2`, not `0.3.2`)
- **Pre-release Checks**: Runs full CI suite before publishing
- **GPG Signing**: Artifacts are signed for security
- **Maven Central**: Publishes to Sonatype/Maven Central

See [RELEASE.md](RELEASE.md) for detailed release instructions.

### Running CI Locally

You can run the same checks locally before pushing:

```bash
# Check formatting
sbt scalafmtCheckAll

# Compile
sbt compile

# Run all tests
sbt test

# Full build (compile + test)
sbt buildAll
```

## Hands-On Sessions & Live Collaboration

Stay hands-on with **LLM4S**! Join us for interactive **mob programming** sessions, live debugging, and open-source collaboration. These events are great for developers, contributors, and anyone curious about Scala + GenAI.

<br>

<p align="center">
  <img src="docs/image_assets/llm4s_dev_hour/banner/llm4s-dev-hour-banner.png" alt="LLM4S Dev Hour Banner" width="800"/>
  <br>
  <em>🗓️ Weekly live coding and collaboration during LLM4S Dev Hour, join us every Sunday at 09:00 London time on Discord!</em>
</p>

<br>

| Date                                           | Session Title                                             | Description                                                                                                                                                                                                                                                                                                                                               | Location                            | Hosts                         | Details URL                                                                                                                                                                                                                                                                                                                                                                                                                                                       | Featured In                                                 |
| ---------------------------------------------- | --------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------- | ----------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------- |
| **20-Jul-2025 onwards (Weekly Sundays, 09:00 London time)** | 🗓️ LLM4S Dev Hour - Weekly Live Coding & Collaboration | A weekly **mob programming** session where we code, debug, and learn together - open to all! <br><br> 📌 *Updates are shared by the host in the `#llm4s-dev-hour` Discord channel after each session.  [Weekly changing Luma invite link](https://luma.com/calendar/cal-Zd9BLb5jbZewxLA) (for scheduling in your calendar)* | Online, London, UK (9am local time) | Kannupriya Kalra, Rory Graves | [LinkedIn](https://www.linkedin.com/posts/kannupriyakalra_ai-llms-scala-activity-7352669046288384000-av_n) <br><br> [Reddit1](https://www.reddit.com/r/scala/comments/1m4oxf6/llm4s_dev_hour_sundays_9am_london_time) <br><br> [Reddit2](https://www.reddit.com/r/scala/comments/1o6mkol/llm4s_dev_hour_weekly_live_coding_collaboration/?utm_source=share&utm_medium=web3x&utm_name=web3xcss&utm_term=1&utm_content=share_button) <br><br> [Bluesky](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3lufjgszijk2o) <br><br> [Mastodon](https://functional.cafe/@kannupriyakalra/114885664201722837) <br><br> [X/Twitter](https://x.com/KannupriyaKalra/status/1946915693644890537) | [Scala Times – Issue #537](https://scalatimes.com/15edab7583) |

**When is Dev Hour in your time zone?** LLM4S is a global community: the maintainers and contributors are spread across the world, and everyone joins from where they are. Dev Hour is every **Sunday at 09:00 London time**:

| London | Italy, Germany | India | Singapore | New York | San Francisco |
| ------ | -------------- | ----- | --------- | -------- | ------------- |
| 09:00 | 10:00 | 13:30 (summer) / 14:30 (winter) | 16:00 (summer) / 17:00 (winter) | 04:00 | 01:00 |

"Summer" is while the UK is on British Summer Time (late March to late October). The time follows London's clocks, so it can move by an hour elsewhere when clocks change; see the [full schedule](docs/community/index.md#llm4s-dev-hours) and the [Luma calendar](https://luma.com/calendar/cal-Zd9BLb5jbZewxLA) for details.

## 📢 Talks & Presentations

See the talks being given by maintainers and open source developers globally and witness the engagement by developers around the world.

Stay updated with talks, workshops, and presentations about **LLM4S** happening globally. These sessions dive into the architecture, features, and future plans of the project.

The [Events page on llm4s.org](https://llm4s.org/events/) shows what's coming up next, including the next Dev Hour.

<p align="center">
  <img src="docs/image_assets/talks/LondonScalaTalks_2025_Rory_szork_demo.jpeg" alt="London Scala Talks 2025 – Rory Szork Demo Slide" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/BayAreaScalaConference_IntroSlide.JPG" alt="Bay Area Scala Conference 2025 – Introductory Slide" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/Scalac_FunctionalWorld2025_Poland.png" alt="Functional World 2025 Poland – Scalac Conference Talk" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/ScalaIndia_Talk_Banner.png" alt="Scala India 2025 Talk Banner" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/DallasScalaEnthusiastsConference_Talk_Banner.png" alt="Dallas Scala Enthusiasts Conference 2025 Talk Banner" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/LondonScalaTalks_LLM4S_talk_2025_Banner.png" alt="London Scala Talks 2025 – LLM4S Session Banner" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/LondonScalaTalks_2025_kannupriya_multimodal_slide.jpeg" alt="London Scala Talks 2025 – Kannupriya Multimodal Slide" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/ScalaDays2025_Talk_Banner.jpg" alt="Scala Days 2025 Official Talk Banner" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/scaladays2025-llm4s-team.jpg" alt="Scala Days 2025 – LLM4S Team Photo" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/scaladays2025-szork-innerworld-slide.jpg" alt="Scala Days 2025 – Szork Innerworld Demo Slide" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/ZurichScalaEnthusiasts_2025_Banner.jpg" alt="Zurich Scala Enthusiasts 2025 Banner" width="400"/>
  <img src="docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/GSoC_2025_Lighting_talks_switzerland.jpg" alt="Google Summer of Code 2025 – Lightning Talks hosted by Scala Center, Switzerland" width="400"/>
  <img src="docs/image_assets/talks/ICFP2025_Mentoring_in_the_Scala_Ecosystem_Insights_from_GSoC_Kannupriya_Kalra.png" alt="ICFP2025_Mentoring_in_the_Scala_Ecosystem_Insights_from_GSoC_Kannupriya_Kalra, Singapore" width="400"/>
  <img src="docs/image_assets/talks/GEN_AI_London_2025/Banner_GenAI_London_Building_Reliable_AI_Systems__From_Hype_to_Practical_Toolkits_Kannupriya_Kalra.png" alt="GenAI_London_Building_Reliable_AI_Systems, London" width="400"/>
  <img src="docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_mentor_summit_2025/LLM4S_x_GSoC_2025_Engineering_GenAI_Agents_in_Functional_Scala/Banner_LLM4S x GSoC 2025 Engineering GenAI Agents in Functional Scala_Kannupriya_Kalra.png" alt="Google Summer of Code 2025 – LLM4S Mentor Summit Banner" width="400"/>
  <img src="docs/image_assets/talks/Oaisys_2025_AI_Practitioners_Conference/Banner_LLM4S_Building_Reliable_AI_Systems_in_the_JVM_Ecosystem_Kannupriya_Kalra.png" alt="Oaisys AI Practitioners Conference 2025 – LLM4S Building Reliable AI Systems (Kannupriya Kalra)" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/AI_Compute_%26_Hardware_Conference/Banner_Functional_Intelligence_Building_Scalable_AI_Systems_for_the_Hardware_Era_2025_Kannupriya_Kalra.jpg" alt="AI Compute & Hardware 2025 Conference - Functional Intelligence: Building Scalable AI Systems for the Hardware Era" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/Microsoft_Global_Hackathon_2026/Build_with_LLMs_Open_Source_AI_for_the_JVM_with_Kannupriya_Kalra_Microsoft_Global_Hackathon_2026.png" alt="Microsoft Global Hackathon 2026 – Build with LLMs: Open Source AI for the JVM" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/VIPS_TC_2026/Banner_VIPS_TC_Speaker_Announcement_2026_Kannupriya_Kalra.png" alt="VIPS-TC 2026 speaker announcement featuring Kannupriya Kalra" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/VIPS_TC_2026/Poster_VIPS_TC_E_Cell_Orientation_2026_Kannupriya_Kalra.jpg" alt="VIPS-TC E-Cell Orientation 2026 event poster featuring Kannupriya Kalra" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/VIPS_TC_2026/Banner_VIPS_TC_LLM4S_Foundation_A_Retrospective_2026_Kannupriya_Kalra.png" alt="E-Cell Orientation & Pitch Please, VIPS-TC – LLM4S Foundation: A Retrospective" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/DataverseHub_2026/Banner_DataverseHub_LLM4S_Foundation_A_Retrospective_2026_Kannupriya_Kalra.png" alt="DataverseHub 2026 – LLM4S Foundation: A Retrospective" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/Open_Source_Singapore_2026/Banner_LLM4S_1.0_From_Idea_to_Production_AI_in_Scala_JVM_Open_Source_Singapore_2026_Kannupriya_Kalra.png" alt="Open Source Singapore Meetup 2026 – LLM4S 1.0: From Idea to Production AI in Scala/JVM (Kannupriya Kalra)" width="400" style="margin-right: 10px;"/>
  <img src="docs/image_assets/talks/AWS_User_Group_Singapore_2026/Banner_AWS_User_Group_Singapore_Building_Agentic_AI_on_Amazon_Bedrock_with_LLM4S_1.0_2026_Kannupriya_Kalra_Event_1600x900@2x.jpg" alt="AWS User Group Singapore 2026 – Building Agentic AI on Amazon Bedrock with LLM4S 1.0 (Kannupriya Kalra)" width="400" style="margin-right: 10px;"/>

</p>
<p align="center">
<br>
  <em>Snapshots from LLM4S talks held around the world 🌍.</em>
</p>

<br>
<br>

### Talks & Presentations Archive

| Date                | Event/Conference                         | Talk Title                                                      | Location                                                                                    | Speaker Name                  | Details URL                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | Recording Link URL                                                                            | Featured In                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
|---------------------| ---------------------------------------- | --------------------------------------------------------------- | ------------------------------------------------------------------------------------------- | ----------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **25-Feb-2025**     | Bay Area Scala                           | Let's Teach LLMs to Write Great Scala! (Original version)       | Tubi office, San Francisco, CA, USA 🇺🇸                                                    | Kannupriya Kalra              | [Event Info](https://lu.ma/5fz2y9or) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1ipr596/scala_meetup_san_francisco_designing_the_library/?share_id=3IdgjEpmpDcwoIFgNOy1d&utm_content=1&utm_medium=android_app&utm_name=androidcss&utm_source=share&utm_term=3) , [Mastodon Post](https://social.softinio.com/@softinio/statuses/01JM3MD5H0R4ZS5CHXN37S878E) , [Bluesky Post](https://bsky.app/profile/salarrahmanian.bsky.social/post/3li6lh3funk2q) , [X/Twitter Post](https://x.com/SalarRahmanian/status/1890575797947388070) , [Meetup Event](https://www.meetup.com/scala-bay/events/306178503/?eventOrigin=group_past_events) | [Watch Recording](https://www.youtube.com/watch?v=SXybj2P3_DE&t=779s&ab_channel=SalarRahmanian)  | –                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| **20-Apr-2025**     | Scala India                              | Let's Teach LLMs to Write Great Scala! (Updated from Feb 2025)  | India 🇮🇳                                                                                  | Kannupriya Kalra              | [Event Info](https://www.linkedin.com/posts/activity-7318299169914249216-Sec-?utm_source=share&utm_medium=member_desktop&rcm=ACoAAA8qk7UBmvcZ2O7aAJfMpsdEXBvcKSNiHWM) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1k0r1c7/upcoming_scala_india_talk_on_topic_lets_teach/?share_id=aPCwPdh0wOkxuPfsU7f3j&utm_content=1&utm_medium=android_app&utm_name=androidcss&utm_source=share&utm_term=3) , [X/Twitter Post](https://x.com/themightysid888/status/1912758284509134866)                                                                                                                                                                       | [Watch Recording](https://www.youtube.com/watch?v=PiUaVKuV0dM&ab_channel=ScalaIndia)             | –                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| **28-May-2025**     | Functional World 2025 by Scalac          | Let's Teach LLMs to Write Great Scala! (Updated from Apr 2025)  | Gdansk, Poland 🇵🇱                                                                         | Kannupriya Kalra              | [LinkedIn Post 1](https://www.linkedin.com/posts/scalac_ai-functionalworld-scala-ugcPost-7326538223818563584-U2Ru) , [LinkedIn Post 2](https://www.linkedin.com/posts/scalac_lets-teach-llms-to-write-great-scala-ugcPost-7332752921190625281-K2YD) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1krvvgv/meetup_lets_teach_llms_to_write_great_scala/) , [Meetup Link](https://www.meetup.com/functionalworld/events/307654612/?eventOrigin=group_upcoming_events) , [X/Twitter Post](https://x.com/FunctionalWorld/status/1920776605015674943)                                                                                           | [Watch Recording](https://www.youtube.com/watch?v=cNAmsIpSsgk&ab_channel=Scalac)                 | [Scalendar (May 2025)](https://www.linkedin.com/pulse/scalendar-may-2025-scalac-qck6e/?trackingId=aSO5CkxeSB2O0U4GPUxJuw%3D%3D) , [Scala Times 1](https://scalatimes.com/ead904f5c2) , [Scala Times 2](https://scalatimes.com/af935bf2d5)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| **13-Jun-2025**     | Dallas Scala Enthusiasts                 | Let's Teach LLMs to Write Great Scala! (Updated from May 2025)  | Dallas, Texas, USA 🇺🇸                                                                     | Kannupriya Kalra              | [Meetup Event](https://www.meetup.com/dallas-scala-enthusiasts/events/307717420/?eventOrigin=find_page%24all) , [LinkedIn Post](https://www.linkedin.com/posts/kannupriyakalra_scala-ai-llm4s-activity-7338339521807212544-t5gT) , [X/Twitter Post](https://x.com/KannupriyaKalra/status/1932864594025836700) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1l9iheb/talk_llm4s_talk_in_dallas_scala_meets_ai_june_13/) , [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3lrfuplb3oc2n) , [Mastodon Post](https://functional.cafe/@kannupriyakalra/114672918629990024)                                        | [Watch Recording](https://www.youtube.com/watch?v=-PnsSSWTye0&ab_channel=DallasScalaEnthusiasts) | [Scalendar (June 2025)](https://www.linkedin.com/pulse/scalendar-june-2025-scalac-fmiwe/?trackingId=ifE4kllzPvQvBqItbqXL4w%3D%3D)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| **13-Aug-2025**     | London Scala Users Group                 | Scala Meets GenAI: Build the Cool Stuff with LLM4S              | [The Trade Desk](https://www.thetradedesk.com/) office, London, UK 🇬🇧                        | Kannupriya Kalra, Rory Graves | [Meetup Event](https://www.meetup.com/london-scala/events/308564399/?utm_medium=email&utm_campaign=rsvp-confirmation-social) , [X/Twitter Post](https://x.com/KannupriyaKalra/status/1949925385992622131) , [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3lv2g77b2yk2s) , [LinkedIn Post](https://www.linkedin.com/posts/kannupriyakalra_scala-genai-llms-activity-7357084500595482626-CxBe?utm_source=share&utm_medium=member_desktop&rcm=ACoAAA8qk7UBmvcZ2O7aAJfMpsdEXBvcKSNiHWM)                                                                                                                                                | Recording pending                                               | [Scalendar (August 2025)](https://www.linkedin.com/pulse/scalendar-august-2025-scalac-cxoje/?trackingId=c5MNCnKeSOeff0LojUz0ug%3D%3D)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| **21-Aug-2025**     | Scala Days 2025                          | Scala Meets GenAI: Build the Cool Stuff with LLM4S              | SwissTech Convention Center,[EPFL](https://www.epfl.ch/en/) campus, Lausanne, Switzerland 🇨🇭 | Kannupriya Kalra, Rory Graves | [Talk Info](https://scaladays.org/editions/2025/talks/scala-meets-genai-build-the) , [LinkedIn Post](https://www.linkedin.com/feed/update/urn:li:activity:7348123421945262080/) , [X/Twitter Post](https://x.com/KannupriyaKalra/status/1942369453267947900) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1lua1ud/talk_llm4s_at_scala_days_2025_scala_meets_genai/) , [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3ltfyhmlsi22p) , [Mastodon Post](https://functional.cafe/@kannupriyakalra/114814671581110365)                                                                                          | [Watch Recording](https://www.youtube.com/watch?v=5od95FbNjiI)                                               | [Scala Days 2025: August in Lausanne – Code, Community &amp; Innovation](https://scalac.io/blog/scala-days-2025-august-lausanne-code-community-innovation/) , [Scalendar (August 2025)](https://www.linkedin.com/pulse/scalendar-august-2025-scalac-cxoje/?trackingId=c5MNCnKeSOeff0LojUz0ug%3D%3D) , [Scala Days 2025 LinkedIn Post](https://www.linkedin.com/posts/scalac_scala-scalac-scaladays2025-activity-7359538627879571456-5YKa?utm_source=share&utm_medium=member_desktop&rcm=ACoAAA8qk7UBmvcZ2O7aAJfMpsdEXBvcKSNiHWM) , [Scala Days 2025 Highlights](https://www.linkedin.com/posts/scalac_scala-days-2025-highlights-our-key-takeaways-activity-7370816575886483456-3g6w?utm_source=share&utm_medium=member_desktop&rcm=ACoAAA8qk7UBmvcZ2O7aAJfMpsdEXBvcKSNiHWM) , [Scala Days 2025 Wrap](https://www.linkedin.com/posts/scalac_scala-days-2025-ugcPost-7364632095945547778-8sAk?utm_source=share&utm_medium=member_desktop&rcm=ACoAAA8qk7UBmvcZ2O7aAJfMpsdEXBvcKSNiHWM) , [Scala Days 2025 Recap – A Scala Community Reunion](https://scalac.io/blog/scala-days-2025-recap-a-scala-community-reunion/) , [Xebia Scala days blog](https://xebia.com/blog/scala-days-2025-ai-integration/) |
| **25-Aug-2025**     | Zürich Scala Enthusiasts                | Fork It Till You Make It: Career Building with Scala OSS        | Rivero AG, ABB Historic Building, Elias-Canetti-Strasse 7, Zürich, Switzerland 🇨🇭        | Kannupriya Kalra              | [Meetup Event](https://lnkd.in/emMVS8Mj) , [LinkedIn Post](https://www.linkedin.com/posts/kannupriyakalra_scala-opensource-llm4s-activity-7354152797799342080-O_ik) , [X/Twitter Post](https://x.com/KannupriyaKalra/status/1948388464837226568) , [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3lupqmo2z722j) , [Mastodon Post](https://functional.cafe/@kannupriyakalra/114908674646390403) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1m867vu/zurich_career_growth_through_scala_oss_join_our/)                                                                                                      | Recording pending                                               | [Scalendar (August 2025)](https://www.linkedin.com/pulse/scalendar-august-2025-scalac-cxoje/?trackingId=c5MNCnKeSOeff0LojUz0ug%3D%3D)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| **18-Sept-2025**    | Scala Center Talks                       | Lightning Talks Powered by GSoC 2025 for Scala                  | EPFL campus, Lausanne, Switzerland 🇨🇭                                                     | Kannupriya Kalra              | [Event Invite](https://luma.com/3eda0rsz) , [LinkedIn Post](https://www.linkedin.com/posts/shubham-vish_ai-generativeai-artificialintelligence-activity-7373039711487070208-WlYm?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) , [Scala Center's LinkedIn Post](https://www.linkedin.com/posts/davidgilmendez_lightning-talks-powered-by-gsoc-2025-activity-7373294561311391746-9gpG?utm_source=share&utm_medium=member_desktop&rcm=ACoAAA8qk7UBmvcZ2O7aAJfMpsdEXBvcKSNiHWM) , [X/Twitter Post](https://x.com/KannupriyaKalra/status/1968408400330416301) , [Mastodon Post](https://functional.cafe/@kannupriyakalra/115221495411735909) , [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3lz2oedo5rs2o) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1nk2t4b/event_today_scala_center_org_google_summer_of/?utm_source=share&utm_medium=web3x&utm_name=web3xcss&utm_term=1&utm_content=share_button)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     | Recording pending, View LLM4S Slides  [1](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Anshuman_Awasthi_LLM4S_Support_image_voice_and_other_LLM_modalites.pdf), [2](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Elvan_Konukseven_LLM4S_Implement_an_agentic_toolkit_for_Large_Language_Models.pdf), [3](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Gopi_Trinadh_Maddikunta_LLM4S_RAG_in_a_box.pdf), [4](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Shubham_Vishwakarma_LLM4S_Tracing_support.pdf), Download LLM4S Slides  [1](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Anshuman_Awasthi_LLM4S_Support_image_voice_and_other_LLM_modalites.pptx), [2](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Elvan_Konukseven_LLM4S_Implement_an_agentic_toolkit_for_Large_Language_Models.pptx), [3](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Gopi_Trinadh_Maddikunta_LLM4S_RAG_in_a_box.pptx), [4](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_lighting_talks_2025/slides/Shubham_Vishwakarma_LLM4S_Tracing_support.pptx)                                                         | –                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| **12-18-Oct-2025**  | ICFP/SPLASH 2025 (The Scala Workshop 2025) | Mentoring in the Scala Ecosystem: Insights from Google Summer of Code |  Peony West, Marina Bay Sands Convention Center, Singapore 🇸🇬  | Kannupriya Kalra              | [ICFP/SPLASH 2025 Event Website](https://conf.researchr.org/home/icfp-splash-2025) , [The Scala Workshop 2025 Schedule](https://2025.workshop.scala-lang.org/#program) ,  [LinkedIn Post](https://www.linkedin.com/posts/kannupriyakalra_icfp2025-splash2025-functionalprogramming-activity-7379263313022730240-5uOk?utm_source=share&utm_medium=member_desktop&rcm=ACoAAA8qk7UBmvcZ2O7aAJfMpsdEXBvcKSNiHWM) , [X/Twitter Post](https://x.com/KannupriyaKalra/status/1973507011003424968) , [Mastodon Post](https://functional.cafe/@kannupriyakalra/115301118970199281) , [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3m25zmx47nc2u) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1o5g0wn/announcement_paper_presentation_at_icfpsplash/?utm_source=share&utm_medium=web3x&utm_name=web3xcss&utm_term=1&utm_content=share_button)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  | [Watch Recording](https://www.youtube.com/live/OtFPJNFJSsA?si=XIg9LM2OaRBuXR2C&t=26236)                                             | –                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| **23-25-Oct-2025** | Google Summer Of Code Mentor Summit 2025 | LLM4S x GSoC 2025: Engineering GenAI Agents in Functional Scala | Google Office, Munich, Erika-Mann-Str. 33 · 80636 München, Germany 🇩🇪 | Kannupriya Kalra | [Event Website](https://sites.google.com/view/2025mentorsummit/home) | Recording pending. [View Scala Center Slides](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_mentor_summit_2025/LLM4S_x_GSoC_2025_Engineering_GenAI_Agents_in_Functional_Scala/LLM4S_x_GSoC_2025_Engineering_GenAI_Agents_in_Functional_Scala_by_Kannupriya_Kalra.pdf), [Download Scala Center Slides](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_mentor_summit_2025/LLM4S_x_GSoC_2025_Engineering_GenAI_Agents_in_Functional_Scala/LLM4S_x_GSoC_2025_Engineering_GenAI_Agents_in_Functional_Scala_by_Kannupriya_Kalra.pptx), [View GSoC Mentor Summit All Speakers Slides](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_mentor_summit_2025/LLM4S_x_GSoC_2025_Engineering_GenAI_Agents_in_Functional_Scala/GSoC_2025_Lightning_Talk_Mentor_Summit_Slides_Germany.pdf), [Download GSoC Mentor Summit All Speakers Slides](docs/image_assets/gsoc_assets/gsoc_2025/talks/gsoc_mentor_summit_2025/LLM4S_x_GSoC_2025_Engineering_GenAI_Agents_in_Functional_Scala/GSoC_2025_Lightning_Talk_Mentor_Summit_Slides_Germany.pptx) | – |
| **24-Oct-2025**     | GEN AI London 2025 | Building Reliable AI systems: From Hype to Practical Toolkits | Queen Elizabeth II Center in the City of Westminster, London, UK 🇬🇧 | Kannupriya Kalra              | [GEN AI London Event Website](https://www.genailondon.uk/speakers) , [GEN AI London 2025 Schedule](https://www.genailondon.uk/programme) , [LinkedIn Post 1](https://www.linkedin.com/posts/genailondon_genailondon-genailondon2025-genailondonspeaker-ugcPost-7385254431333883904-1eZk?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) , [LinkedIn Post 2](https://www.linkedin.com/posts/kannupriyakalra_genai-genai-ai-activity-7387419483914522624--NfX?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) , [LinkedIn Post 3](https://www.linkedin.com/posts/kannupriyakalra_genailondon2025-genailondon-activity-7387421709043204096-yUJs?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) , [X/Twitter Post](https://x.com/KannupriyaKalra/status/1981647405071368231) , [Mastodon Post](https://functional.cafe/@kannupriyakalra/115428352731873350) , [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3m3wjhmkhfs25) , [Reddit Discussion](https://www.reddit.com/r/scala/comments/1oexkzw/announcement_my_mentor_is_going_to_talk_at_genai/) | Recording pending, [View Slides](docs/image_assets/talks/GEN_AI_London_2025/Kannupriya_Kalra_GenAI_London_Building%20Reliable%20AI%20Systems_From_Hype_to_Practical_Toolkits.pdf), [Download Slides](docs/image_assets/talks/GEN_AI_London_2025/Kannupriya_Kalra_GenAI_London_Building%20Reliable%20AI%20Systems_From_Hype_to_Practical_Toolkits.pptx) | – |
| **29-30-Nov-2025** | Oaisys Conf 2025: AI Practitioners Conference | LLM4S: Building Reliable AI Systems in the JVM Ecosystem | MCCIA, Pune, India 🇮🇳 | Kannupriya Kalra, Shubham Vishwakarma | [Event Website](https://theoaisys.com/#registration), [LinkedIn Post](https://www.linkedin.com/posts/kannupriyakalra_ai-genai-llm-ugcPost-7400455606865911808-JWd7?utm_source=share), [X/Twitter Post](https://x.com/KannupriyaKalra/status/1994683063054500035?s=20), [Mastodon Post](https://functional.cafe/@kannupriyakalra/115631876757606748), [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3m6qx6fkwcs2y), [Reddit Post](https://www.reddit.com/r/scala/comments/1p9ovvk/upcoming_talk_llm4s_reliable_genai_for_the_jvm/) | Recording pending. [View Slides](docs/image_assets/talks/Oaisys_2025_AI_Practitioners_Conference/LLM4S_Building_Reliable_AI_Systems_in_the_JVM_Ecosystem.pdf), [Download Slides](docs/image_assets/talks/Oaisys_2025_AI_Practitioners_Conference/LLM4S_Building_Reliable_AI_Systems_in_the_JVM_Ecosystem.pptx) | – |
| **10-Dec-2025** |AI Compute & Hardware Conference 2025 | Functional Intelligence: Building Scalable AI Systems for the Hardware Era | Samsung HQ, San Jose, California, USA 🇺🇸 | Kannupriya Kalra | [Event Website](https://luma.com/ql64e6yo?tk=RWbeu7), [Event details on Meetup](https://www.meetup.com/bay-area-computer-vision-and-deep-learning-meet-up/events/312286702/?eventOrigin=group_upcoming_events), [LinkedIn Post](https://www.linkedin.com/posts/kannupriyakalra_scala-genai-llm4s-activity-7403208643388903424-nV1c), [X/Twitter Post](https://x.com/KannupriyaKalra/status/1997431694006333475?s=20), [Mastodon Post](https://functional.cafe/@kannupriyakalra/115674987787442544), [Bluesky Post](https://bsky.app/profile/kannupriyakalra.bsky.social/post/3m7dzzdii222w), [Reddit Post](https://www.reddit.com/r/scala/comments/1pg5fn0/talk_at_samsung_semiconductor_san_jose_functional/?utm_source=share&utm_medium=web3x&utm_name=web3xcss&utm_term=1&utm_content=share_button) | Recording pending. Slides pending | – |
| **16-Sep-2026** | Microsoft Global Hackathon 2026 | Build with LLMs: Open Source AI for the JVM | Microsoft Silicon Valley Campus, 1045 La Avenida St, Mountain View, CA 94043, USA 🇺🇸 | Kannupriya Kalra | [Event Website](https://techcommunity.microsoft.com/blog/mvp-blog/microsoft-global-hackathon-2026-where-mvp-and-rd-community-expertise-meets-innov/4542420), [LinkedIn Post](https://www.linkedin.com/feed/update/urn:li:activity:7505713170179784705/), [X/Twitter Post](https://x.com/llm4sfoundation/status/2099956953363653058?s=20), [Bluesky Post](https://bsky.app/profile/llm4s-foundation.bsky.social/post/3mvlhgkfs3s25), [Mastodon Post](https://mastodon.social/@llm4s_foundation/117276944163595609) | Recording pending. [View Slides](docs/image_assets/talks/Microsoft_Global_Hackathon_2026/Build_with_LLMs_Open_Source_AI_for_the_JVM_Kannupriya_Kalra.pdf), [Download Slides](docs/image_assets/talks/Microsoft_Global_Hackathon_2026/Build_with_LLMs_Open_Source_AI_for_the_JVM_Kannupriya_Kalra.pptx) | – |
| **23-Oct-2026** | E-Cell Orientation & Pitch Please \| Vivekananda Institute of Professional Studies-Technical Campus (VIPS-TC) | LLM4S Foundation: A Retrospective | Vivekananda Institute of Professional Studies-Technical Campus (VIPS-TC), Pitampura, Delhi, India 🇮🇳 · 10:00 am–3:00 pm | Kannupriya Kalra | [Contact E-Cell VIPS-TC](mailto:ecell@vips.edu)<br>[Event](https://e-cellvips.netlify.app/events/ecell-orientation-2026)<br>[Instagram post 1](https://www.instagram.com/p/DewrJQZToeq/)<br>[Instagram post 2](https://www.instagram.com/p/DexAULBE9OR/)<br>[LinkedIn post 1](https://lnkd.in/p/ggdeiydS)<br>[LinkedIn post 2](https://lnkd.in/p/g7SJV_Gy)<br>[LinkedIn post 3](https://lnkd.in/p/gGPUwZM9)<br>[LinkedIn post 4](https://lnkd.in/p/gC8qGGaS)<br>[Bluesky](https://bsky.app/profile/llm4s-foundation.bsky.social/post/3myfjtq5klc2e)<br>[Reddit](https://www.reddit.com/r/scala/s/8gN6AKtv7J)<br>[X/Twitter](https://x.com/llm4sfoundation/status/2112952346674430300?s=20)<br>[Mastodon](https://mastodon.social/@llm4s_foundation/117479898546636829) | Upcoming — Recording pending. [View Slides](docs/image_assets/talks/VIPS_TC_2026/LLM4S_Foundation_A_Retrospective_VIPS_TC_2026_Kannupriya_Kalra.pdf), [Download Slides](docs/image_assets/talks/VIPS_TC_2026/LLM4S_Foundation_A_Retrospective_VIPS_TC_2026_Kannupriya_Kalra.pptx) | – |
| **31-Oct-2026** | DataverseHub | LLM4S Foundation: A Retrospective | [Apple India, Waverock Building, Tower 2.2, TSIIC Limited, No. 115, Nanakramguda, Serilingampally Mandal, Gachibowli, Hyderabad 500008, Telangana, India 🇮🇳](https://maps.apple.com/place?_provider=9902&address=Apple+India+Private+Limited%2C+Waverock+Building%2C+Tower+2.2%2C+TSIIC+Limited%2C+No.+115%2C+Nanakramguda+Serilingampally+Mandal+Gachibowli%2C+Hyderabad%2C+500008%2C+Telangana%2C+India&coordinate=17.418562%2C78.346864&map=explore&name=Hyderabad+2&place-id=IA10DFA47139804AF) · 12:00–1:00 pm | Kannupriya Kalra | [Event Page](https://dataversehub.in/events/llm4s-foundation-a-retrospective), [Event Image](https://dataversehub.in/api/drive-image?id=1TBOJ_M-x1rWtLx_kGLshY3b8rIggtGbx) | [Watch Recording](https://www.youtube.com/watch?v=Jbav_Gl8LaU) | – |
| **17-Nov-2026** | Open Source Singapore Meetup (hosted by Black Duck) | LLM4S 1.0: From Idea to Production AI in Scala/JVM | 5 Temasek Blvd, Level 17, Singapore 🇸🇬 · 6:30–8:30 pm SGT | Kannupriya Kalra | [Event Page](https://luma.com/rbz02r24)<br>[Open Source Singapore Events](https://luma.com/ossg?period=past)<br>[LinkedIn post 1](https://lnkd.in/p/gN6iyd4E)<br>[LinkedIn post 2](https://lnkd.in/p/giY3DKex)<br>[LinkedIn post 3](https://lnkd.in/p/gxuNhykW)<br>[LinkedIn post 4](https://lnkd.in/p/gFur4QqT)<br>[LinkedIn post 5](https://www.linkedin.com/feed/update/urn:li:activity:7527974045313683456)<br>[X/Twitter](https://x.com/llm4sfoundation/status/2121867325838393449)<br>[Mastodon](https://mastodon.social/@llm4s_foundation/117619234348909518)<br>[Bluesky](https://bsky.app/profile/llm4s-foundation.bsky.social/post/3n2dkyp3unk26)<br>[Reddit](https://www.reddit.com/r/scala/s/fUbAzGEd43)<br>[Instagram](https://www.instagram.com/p/DfxLw8SxSEp/) | [Watch Recording (talk starts at 46:10)](https://www.youtube.com/live/h05Ld8awlQo?t=2770), [View Slides](docs/image_assets/talks/Open_Source_Singapore_2026/LLM4S_1.0_From_Idea_to_Production_AI_in_Scala_JVM_Open_Source_Singapore_2026_Kannupriya_Kalra.pdf), [Download Slides](docs/image_assets/talks/Open_Source_Singapore_2026/LLM4S_1.0_From_Idea_to_Production_AI_in_Scala_JVM_Open_Source_Singapore_2026_Kannupriya_Kalra.pptx) | – |
| **18-Nov-2026** | AWS User Group Singapore | Building Agentic AI on Amazon Bedrock with LLM4S 1.0 | IOI Central Boulevard Towers, Level 5 (hosted at AWS), Singapore 🇸🇬 · 6:30–9:00 pm SGT | Kannupriya Kalra | [Event Page](https://www.meetup.com/aws-sg/events/316829731/)<br>[LinkedIn post](https://lnkd.in/p/gp6EiXgk) | Upcoming — Recording pending. [View Slides](docs/image_assets/talks/AWS_User_Group_Singapore_2026/Kannupriya_Kalra_AWS_User_Group_Singapore_2026_Building_Agentic_AI_on_Amazon_Bedrock_with_LLM4S_1.0.pdf), [Download Slides](docs/image_assets/talks/AWS_User_Group_Singapore_2026/Kannupriya_Kalra_AWS_User_Group_Singapore_2026_Building_Agentic_AI_on_Amazon_Bedrock_with_LLM4S_1.0.pptx) | – |
| **25-Nov-2026** | London Scala Users Group | LLM4S 1.0: From Idea to Production AI in Scala/JVM | London, UK 🇬🇧 | Kannupriya Kalra, Rory Graves | [Meetup Group](https://www.meetup.com/london-scala/) | Upcoming — Recording pending | – |
| **26-Nov-2026** | LLMday + Prompt Engineering Conference London Q4 2026 | LLM4S 1.0: From Idea to Production AI in Scala/JVM | Everyman Canary Wharf, London, UK 🇬🇧 | Kannupriya Kalra, Rory Graves | [Event Website](https://llmday.com/2026-london-q4/Kannupriya_Kalra__Rory_Graves_LLM4S_Foundation__The_Trade_Desk_LLM4S_10_From_Idea_to_Production_AI_i) | Upcoming — Recording pending | – |


> 📝 *Want to invite us for a talk or workshop? Reach out via our respective emails or connect on Discord: [https://discord.gg/4uvTPn6qww](https://discord.gg/4uvTPn6qww)*

### Why You Should Contribute to LLM4S?

- Build AI-powered applications in a statically typed, functional language designed for large systems.
- Help shape the Scala ecosystem’s future in the AI/LLM space.
- Learn modern LLM techniques like zero-shot prompting, tool calling, and agentic workflows.
- Collaborate with experienced Scala engineers and open-source contributors.
- Gain real-world experience working with Dockerized environments and multi-LLM providers.
- Contribute to a project that offers you the opportunity to become a mentor or contributor funded by Google through its [Google Summer of Code (GSoC)](https://summerofcode.withgoogle.com/) program.
- Join a global developer community focused on type-safe, maintainable AI systems.

## Contributing

Interested in contributing? Start here:

 **LLM4S GitHub Issues:** https://lnkd.in/eXrhwgWY

 **Security:** to report a vulnerability, follow [SECURITY.md](SECURITY.md); please do not use a public issue.

## Join the Community

Want to be part of developing this and interact with other developers? Join our Discord community!

Please review our [Code of Conduct](https://github.com/llm4s/llm4s/blob/main/CODE_OF_CONDUCT.md) to understand our community guidelines and expectations.

 **Help and adopters:** see [SUPPORT.md](SUPPORT.md) for where to ask what, and add your organisation to [ADOPTERS.md](ADOPTERS.md) if you use LLM4S.

 **LLM4S Discord:** https://lnkd.in/eb4ZFdtG

## Google Summer of Code (GSoC)

<br>

<p align="center">
  <img src="docs/image_assets/gsoc_assets/gsoc_2025/gsoc_llm4s_images/Cracking_GSoC_with_LLM4S_banner_1.png" alt="GSoC Logo" width="400"/>
  <br>
  <em>LLM4S was selected for GSoC 2025 under the Scala Center Organisation.</em>
</p>

<br>

LLM4S participated in **Google Summer of Code (GSoC) 2025** under the Scala Center organisation. To learn about the 2025 projects and contributors, check out the details here:

👉 **Scala Center GSoC Ideas:** [https://lnkd.in/enXAepQ3](https://lnkd.in/enXAepQ3)

To know everything about GSoC and how it works, check out this talk:

🎥 **GSoC Process Explained:** [https://lnkd.in/e_dM57bZ](https://lnkd.in/e_dM57bZ)

To learn about the experience of GSoC contributors of LLM4S, check out their blogs in the section below.

📚 **Explore Past GSoC Projects with Scala Center:** [https://www.gsocorganizations.dev/organization/scala-center/](https://www.gsocorganizations.dev/organization/scala-center/)
This page includes detailed information on all GSoC projects with Scala Center from past years - including project descriptions, code repositories, contributor blogs, and mentor details.

### 👥 GSoC Contributor Onboarding Resources Archive

> Hello GSoCers and future GSoC aspirants! Here are some essential onboarding links to help you collaborate and stay organized within the LLM4S community.

- 🔗 **LLM4S GSoC GitHub Team**:You have been invited to join the LLM4S GitHub team for GSoC participants. Accepting this invite will grant you access to internal resources and coordination tools.👉 [https://github.com/orgs/llm4s/teams/gsoc/members](https://github.com/orgs/llm4s/teams/gsoc/members)
- 📌 **Private GSoC Project Tracking Board**:
  Once you're part of the team, you will have access to our private GSoC tracking board. This board helps you track tasks, timelines, and project deliverables throughout the GSoC period.
  👉 [https://github.com/orgs/llm4s/projects/3](https://github.com/orgs/llm4s/projects/3)

## GSoC 2025: Google Open Source Funded Project Ideas from LLM4S

### LLM4S - Implement an agentic toolkit for Large Language Models

- **Contributor:** [Elvan Konukseven](https://github.com/elvankonukseven) | [GSoC Final Report URL](https://elvankonukseven.com/gsoc-links.html)
- **LinkedIn:** [https://www.linkedin.com/in/elvan-konukseven/](https://www.linkedin.com/in/elvan-konukseven/) | **Email:** [elvankonukseven0@gmail.com](mailto:elvankonukseven0@gmail.com) | **Discord:** `elvan_31441`
- **Mentors:** [Kannupriya Kalra](https://www.linkedin.com/in/kannupriyakalra/) (Email: [kannupriyakalra@gmail.com](mailto:kannupriyakalra@gmail.com)), [Rory Graves](https://www.linkedin.com/in/roryjgraves/) (Email: [rory.graves@fieldmark.co.uk](mailto:rory.graves@fieldmark.co.uk))
- **Announcement:** [Official Acceptance Post](https://www.linkedin.com/posts/elvan-konukseven_got-accepted-into-the-google-summer-of-code-activity-7326980179812139008-OoMU?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [Volunteering at Scala Center 1](https://www.linkedin.com/posts/scala-center_a-huge-thank-you-to-our-incredible-volunteers-ugcPost-7363630531332194305-0bW3?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0), [2](https://www.linkedin.com/posts/lausanne-capitale-olympique_scaladays2025-scala-epfl-ugcPost-7371447794642997248-aYd5?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0), [3](https://www.linkedin.com/posts/scaladays_such-a-smooth-and-productive-start-to-the-activity-7363237831990824960-44hS?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [Python Vs Scala](https://www.linkedin.com/posts/elvan-konukseven_gsoc2025-scalacenter-activity-7371455676214046720-OeEI?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0)
- **Contributor Blogs:** 📌 [elvankonukseven.com/blog](https://www.elvankonukseven.com/blog)
- **Work log:** 📌 [GitHub Project Board](https://github.com/users/elvankonukseven/projects/4/views/1)

### LLM4S - RAG in a box

- **Contributor:** [Gopi Trinadh Maddikunta](https://github.com/GOPITRINADH3561) | [ GSoC Final Report URL](https://gopitrinadh.site/final-work-submission/)
- **LinkedIn:** [https://www.linkedin.com/in/gopitrinadhmaddikunta/](https://www.linkedin.com/in/gopitrinadhmaddikunta/) | **Email:** [trinadh7341@gmail.com](mailto:trinadh7341@gmail.com) | **Discord:** `g3nadh_58439`
- **Mentors:** [Kannupriya Kalra](https://www.linkedin.com/in/kannupriyakalra/) (Email: [kannupriyakalra@gmail.com](mailto:kannupriyakalra@gmail.com)), [Rory Graves](https://www.linkedin.com/in/roryjgraves/) (Email: [rory.graves@fieldmark.co.uk](mailto:rory.graves@fieldmark.co.uk)), [Dmitry Mamonov](https://www.linkedin.com/in/dmamonov/) (Email: [dmitry.s.mamonov@gmail.com](mailto:dmitry.s.mamonov@gmail.com))
- **Announcement:** [Official Acceptance Post](https://www.linkedin.com/posts/gopitrinadhmaddikunta_gsoc-googlesummerofcode-scalacenter-activity-7328890778594803714-uP8t?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [Midterm evaluation post](https://www.linkedin.com/posts/gopitrinadhmaddikunta_gsoc-gsoc2025-scalacenter-activity-7352132732191207424-NItx?utm_source=share&utm_medium=member_desktop&rcm=ACoAADFpDrQB56LGBguVZFlinC7-yOKG5O6RI70) | [Lightning talk post](https://www.linkedin.com/posts/gopitrinadhmaddikunta_ai-generativeai-artificialintelligence-activity-7373215190328201217-PSor?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0)| [GSoC Final Report post](https://www.linkedin.com/posts/gopitrinadhmaddikunta_certification-of-completion-gsoc-2025-activity-7403225921349951490-_988)
- **Contributor Blogs:** 📌 [Main Blog](https://gopitrinadh.site/blog) | 📌 [Scala at Light Speed – Part 1](https://gopitrinadh.site/scala-at-lightspeed-part1/) | 📌 [Scala at Light Speed – Part 2](https://gopitrinadh.site/scala-at-light-speed-gsoc-part2/)
- **Work log:**  📌 [Work Log → GitHub Project](https://github.com/users/GOPITRINADH3561/projects/1/views/1)

### LLM4S - Support image, voice and other LLM modalities

- **Contributor:** [Anshuman Awasthi](https://github.com/AnshumanAI) | [GSoC Final Report URL](https://awesomegsoc.hashnode.dev/gsoc-2025-with-scala-center-the-final-report)
- **LinkedIn:** [https://www.linkedin.com/in/let-me-try-to-fork-your-responsibilities/](https://www.linkedin.com/in/let-me-try-to-fork-your-responsibilities/) | **Email:** [mcs23026@iiitl.ac.in](mailto:mcs23026@iiitl.ac.in) | **Discord:** `anshuman23026`
- **Mentors:** [Kannupriya Kalra](https://www.linkedin.com/in/kannupriyakalra/) (Email: [kannupriyakalra@gmail.com](mailto:kannupriyakalra@gmail.com)), [Rory Graves](https://www.linkedin.com/in/roryjgraves/) (Email: [rory.graves@fieldmark.co.uk](mailto:rory.graves@fieldmark.co.uk))
- **Announcement:** [Official Acceptance Post](https://www.linkedin.com/posts/let-me-try-to-fork-your-responsibilities_big-announcement-im-thrilled-to-activity-7327724651726405635-3Y7V?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [Midterm evaluation post](https://www.linkedin.com/posts/let-me-try-to-fork-your-responsibilities_gsoc-googlesummerofcode-opensource-activity-7352249524486066176-loNn?utm_source=share&utm_medium=member_desktop&rcm=ACoAADFpDrQB56LGBguVZFlinC7-yOKG5O6RI70) | [Rock the JVM post](https://www.linkedin.com/posts/let-me-try-to-fork-your-responsibilities_scala-catseffect-rockthejvm-activity-7366439188415569922-HHUf?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [Lightning talk post](https://www.linkedin.com/posts/let-me-try-to-fork-your-responsibilities_ai-generativeai-artificialintelligence-activity-7373069282827517952-Z4sc?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [GSoC Final Report post](https://www.linkedin.com/posts/let-me-try-to-fork-your-responsibilities_gsoc-scala-opensource-activity-7382077946968166400-pR2N?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0)
- **Contributor Blogs:** 📌 [Anshuman&#39;s GSoC Journey](https://awesomegsoc.hashnode.dev/)
- **Work Log:** 📌 [GitHub Project Board](https://github.com/users/AnshumanAI/projects/2/views/1)

### LLM4S - Tracing support

- **Contributor:** [Shubham Vishwakarma](https://github.com/Vi-shub) | [ GSoC Final Report URL](https://shubhams-gsoc-journey.hashnode.dev/my-gsoc-2025-final-report-tracing-the-road-to-multi-agent-reliability)
- **LinkedIn:** [https://www.linkedin.com/in/shubham-vish/](https://www.linkedin.com/in/shubham-vish/) | **Email:** [smsharma3121@gmail.com](mailto:smsharma3121@gmail.com) | **Discord:** `oxygen4076`
- **Mentors:** [Kannupriya Kalra](https://www.linkedin.com/in/kannupriyakalra/) (Email: [kannupriyakalra@gmail.com](mailto:kannupriyakalra@gmail.com)), [Rory Graves](https://www.linkedin.com/in/roryjgraves/) (Email: [rory.graves@fieldmark.co.uk](mailto:rory.graves@fieldmark.co.uk)), [Dmitry Mamonov](https://www.linkedin.com/in/dmamonov/) (Email: [dmitry.s.mamonov@gmail.com](mailto:dmitry.s.mamonov@gmail.com))
- **Announcement:** [Official Acceptance Post](https://www.linkedin.com/posts/shubham-vish_gsoc2025-scalacenter-llm4s-activity-7326533865836068864-kQVf?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) |  [Midterm evaluation post](https://www.linkedin.com/posts/shubham-vish_gsoc-llm4s-scala-activity-7352409971654848512-Ulyt?utm_source=share&utm_medium=member_desktop&rcm=ACoAADFpDrQB56LGBguVZFlinC7-yOKG5O6RI70) |  [Midway journey post](https://www.linkedin.com/posts/shubham-vish_%F0%9D%90%8C%F0%9D%90%A2%F0%9D%90%9D%F0%9D%90%B0%F0%9D%90%9A%F0%9D%90%B2-%F0%9D%90%AD%F0%9D%90%A1%F0%9D%90%AB%F0%9D%90%A8%F0%9D%90%AE%F0%9D%90%A0%F0%9D%90%A1-%F0%9D%90%A6%F0%9D%90%B2-%F0%9D%90%86%F0%9D%90%92%F0%9D%90%A8-activity-7368485328724144128-1LfG?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [Lightning talk post](https://www.linkedin.com/posts/shubham-vish_ai-generativeai-artificialintelligence-activity-7373039711487070208-WlYm?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0) | [Rock the JVM post](https://www.linkedin.com/posts/shubham-vish_gsoc-scala-functionalprogramming-activity-7396026842106974208-lbUJ?utm_source=share&utm_medium=member_desktop&rcm=ACoAADmu6soBQhs2fe8_CNIw2ChlNe0Oon4E3G0)
- **Contributor Blogs:** 📌 [Cracking the Code: My GSoC 2025 Story](https://shubhams-gsoc-journey.hashnode.dev/cracking-the-code-my-gsoc-2025-story)
- **Work log:** 📌 [GitHub Project Board](https://github.com/users/Vi-shub/projects/2/views/1)

Feel free to reach out to the contributors or mentors listed for any guidance or questions related to **GSoC 2026**.

<br>

<p align="center">
 <img src="docs/image_assets/gsoc_assets/gsoc_2025/gsoc_2025_contributors_shoutout.png" alt="Contributors_banner_shoutout" width="600"/>
  <br>
  <em>Contributors selected across the globe for GSoC 2025 program.</em>
</p>

<br>

## 🚧 Behind the Build: Blogs & Series

We’ve got exciting news to share - **Scalac**, one of the leading Scala development companies, has officially partnered with **LLM4S** for a dedicated **AI-focused blog series**!

This collaboration was initiated after our talk at **Functional World 2025**, and it’s now evolving into a full-fledged multi-part series and an upcoming eBook hosted on Scalac’s platform. The series will combine practical Scala code, GenAI architecture, and reflections from the LLM4S team - making it accessible for Scala developers everywhere who want to build with LLMs.

📝 The first post is already drafted and under review by the Scalac editorial team. We’re working together to ensure this content is both technically insightful and visually engaging.

> 🎉 Thanks to Matylda Kamińska, Rafał Kruczek, and the Scalac marketing team for this opportunity and collaboration!

Stay tuned - the series will be published soon on [scalac.io/blog](https://scalac.io/blog/), and we’ll link it here as it goes live.

<br>

<p align="center">
  <img src="docs/image_assets/blogging_with_scalac/LLM4s_x_Scalac_Collab_Banner.png" alt="LLM4S x Scalac Collaboration" width="600"/>
  <br>
  <em>LLM4S blogs powered by Scalac.</em>
</p>

<br>

---

### 📖 Community blogs & articles

Technical deep-dives, production stories, and insights from LLM4S contributors. These articles chronicle real-world implementations, architectural decisions, and lessons learned from building type-safe LLM infrastructure in Scala.

| Author                                                     | Title | Topics Covered | Part of Series                                                                                                                             | Link                                                                                                                                                                   |
|------------------------------------------------------------|-------|----------------|--------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| [Vitthal Mirji](https://www.linkedin.com/in/vitthal10/)    | llm4s: type-safe LLM infrastructure for Scala that stay 1-step ahead of everything | Introduction to llm4s, why type safety matters, runtime → compile-time errors, provider abstraction, agent framework overview | [Building type-safe LLM infrastructure](https://vitthalmirji.com/series/llm4s-building-type-safe-llm-infrastructure-for-scala/) (Part 1/7) | [Read article](https://vitthalmirji.com/2025/10/llm4s-type-safe-llm-infrastructure-for-scala-that-stay-1-step-ahead-of-everything-make-runtime-errors-compile-errors/) |
| [Vitthal Mirji](https://www.linkedin.com/in/vitthal10/) | Developer experience: How we turned 20-minute llm4s setup into 60 seconds | Giter8 template creation, onboarding friction elimination, starter kit design, 95% time savings ([PR #101](https://github.com/llm4s/llm4s/pull/101)) | [Building type-safe LLM infrastructure](https://vitthalmirji.com/series/llm4s-building-type-safe-llm-infrastructure-for-scala/) (Part 2/7) | [Read article](https://vitthalmirji.com/2025/07/developer-experience-how-we-turned-20-minute-llm4s-setup-into-60-seconds/)                                             |
| [Vitthal Mirji](https://www.linkedin.com/in/vitthal10/) | Production error handling: When our LLM pipeline threw 'Unknown error' for everything | Type-safe error hierarchies, ADTs, Either-based error handling, 60% faster debugging ([PR #137](https://github.com/llm4s/llm4s/pull/137)) | [Building type-safe LLM infrastructure](https://vitthalmirji.com/series/llm4s-building-type-safe-llm-infrastructure-for-scala/) (Part 3/7) | [Read article](https://vitthalmirji.com/2025/08/production-error-handling-when-our-llm-pipeline-threw-unknown-error-for-everything/)                                   |
| [Vitthal Mirji](https://www.linkedin.com/in/vitthal10/) | Error hierarchy refinement: Smart constructors and the code we deleted | Smart constructors, trait-based error classification, eliminating boolean flags, -263 lines ([PR #197](https://github.com/llm4s/llm4s/pull/197)) | [Building type-safe LLM infrastructure](https://vitthalmirji.com/series/llm4s-building-type-safe-llm-infrastructure-for-scala/) (Part 4/7) | [Read article](https://vitthalmirji.com/2025/08/error-hierarchy-refinement-smart-constructors-and-the-code-we-deleted/)                                                |
| [Vitthal Mirji](https://www.linkedin.com/in/vitthal10/) | Type system upgrades: The 'asistant' typo that compiled and ran in production | String literals → MessageRole enum, 6 type classes, compile-time typo prevention, 43-file migration ([PR #216](https://github.com/llm4s/llm4s/pull/216)) | [Building type-safe LLM infrastructure](https://vitthalmirji.com/series/llm4s-building-type-safe-llm-infrastructure-for-scala/) (Part 5/7) | [Read article](https://vitthalmirji.com/2025/08/type-system-upgrades-the-asistant-typo-that-compiled-and-ran-in-production/)                                           |
| [Vitthal Mirji](https://www.linkedin.com/in/vitthal10/) | Safety refactor: The P1 streaming bug that showed wrong errors and 47 try-catch blocks | Eliminating 47 try-catch blocks, safety utilities, resource management, streaming bug fix, -260 net lines ([PR #260](https://github.com/llm4s/llm4s/pull/260)) | [Building type-safe LLM infrastructure](https://vitthalmirji.com/series/llm4s-building-type-safe-llm-infrastructure-for-scala/) (Part 6/7) | [Read article](https://vitthalmirji.com/2025/09/safety-refactor-the-p1-streaming-bug-that-showed-wrong-errors-and-47-try-catch-blocks/)                                |
| [Vitthal Mirji](https://www.linkedin.com/in/vitthal10/) | 5 Production patterns from building llm4s: What actually works | Pattern-based design, type-safe foundations, developer experience first, migration playbooks, production lessons learned | [Building type-safe LLM infrastructure](https://vitthalmirji.com/series/llm4s-building-type-safe-llm-infrastructure-for-scala/) (Part 7/7) | [Read article](https://vitthalmirji.com/2025/10/5-production-patterns-from-building-llm4s-what-actually-works/)                                                        |

> 💡 **You can contribute writing blogs** Share your LLM4S experience, architectural insights, or production lessons. Reach out to maintainers on [Discord](https://discord.gg/4uvTPn6qww) or create a PR updating this table.

---

### ✍️ Blogs Powered by GSoC

Our **Google Summer of Code (GSoC) 2025** contributors have actively documented their journeys, sharing insights and implementation deep-dives from their projects. These blog posts offer valuable perspectives on how LLM4S is evolving from a contributor-first lens.

| Contributor                       | Blog(s)                                                                                                                                                                                                                               | Project                   |
| --------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------- |
| **Elvan Konukseven**        | [elvankonukseven.com/blog](https://www.elvankonukseven.com/blog)                                                                                                                                                                         | Agentic Toolkit for LLMs  |
| **Gopi Trinadh Maddikunta** | [Main Blog](https://gopitrinadh.site/blog) <br> [Scala at Light Speed – Part 1](https://gopitrinadh.site/scala-at-lightspeed-part1/) <br> [Scala at Light Speed – Part 2](https://gopitrinadh.site/scala-at-light-speed-gsoc-part2/) | RAG in a Box              |
| **Anshuman Awasthi**        | [Anshuman&#39;s GSoC Journey](https://awesomegsoc.hashnode.dev/)                                                                                                                                                                         | Multimodal LLM Support    |
| **Shubham Vishwakarma**     | [Cracking the Code: My GSoC 2025 Story](https://shubhams-gsoc-journey.hashnode.dev/cracking-the-code-my-gsoc-2025-story)                                                                                                                 | Tracing and Observability |

> 💡 These blogs reflect first-hand experience in building real-world AI tools using Scala, and are great resources for future contributors and researchers alike.

### 📚 Where Innovation Speaks: Articles by GSoC's Brightest

#### **Elvan Konukseven**

- 🌐 [Main Blog](https://www.elvankonukseven.com/blog)
- 📝 Articles:
  - [The Application](https://elvankonukseven.com/blog/gsoc-application)
  - [First Task](https://elvankonukseven.com/blog/first-task)
  - [Final GSoC Report URL](https://elvankonukseven.com/gsoc-links.html)

#### **Gopi Trinadh Maddikunta**

- 🌐 [Main Blog](https://gopitrinadh.site/blog)
- 📝 Articles:
  - [Spark of Curiosity](https://gopitrinadh.site/spark-of-curiosity/)
  - [The Hunt Begins](https://gopitrinadh.site/the-hunt-begins/)
  - [Enter Scala Center](https://gopitrinadh.site/enter-scala-center/)
  - [Understanding the Mission](https://gopitrinadh.site/understanding-the-mission/)
  - [Locking the Vision](https://gopitrinadh.site/locking-the-vision/)
  - [The Proposal Sprint](https://gopitrinadh.site/the-proposal-sprint/))
  - [The Acceptance Moment](https://gopitrinadh.site/the-acceptance-moment/)
  - [Stepping In](https://gopitrinadh.site/stepping-in/)
  - [Fiel for the Mission](https://gopitrinadh.site/fuel-for-the-mission/)
  - [Scala at Light Speed – Part 1](https://gopitrinadh.site/scala-at-lightspeed-part1/)
  - [Scala at Light Speed – Part 2](https://gopitrinadh.site/scala-at-light-speed-gsoc-part2/)
  - [From Documents to Embeddings](https://gopitrinadh.site/diving-into-llmclient/)
  - [Universal Extraction + Embedding Client = One step closer to RAG](https://gopitrinadh.site/embedding-anything/)
  - [Midterm Milestone- Modular RAG in Motion](https://gopitrinadh.site/blog/#)
  - [ GSoC Final Report URL](https://gopitrinadh.site/final-work-submission/)


#### **Anshuman Awasthi**

- 🌐 [Main Blog : Anshuman&#39;s GSoC Journey](https://awesomegsoc.hashnode.dev/)
- 📝 Articles:
  - [My Journey to Google Summer of Code 2025](https://awesomegsoc.hashnode.dev/my-journey-to-google-summer-of-code-2025)
  - [Community Bonding Experience at GSoC 2025](https://awesomegsoc.hashnode.dev/community-bonding-experience-at-gsoc-2025)
  - [Milestone 1 : Successfully Added Image Generation Capabilities into the LLM4S Library](https://awesomegsoc.hashnode.dev/milestone-1-successfully-added-image-generation-capabilities-into-the-llm4s-library)
  - [ GSoC Final Report URL](https://awesomegsoc.hashnode.dev/gsoc-2025-with-scala-center-the-final-report)

#### **Shubham Vishwakarma**

- 🌐 [Main Blog : Shubham&#39;s GSoC Journey](https://shubhams-gsoc-journey.hashnode.dev)
- 📝 Articles:
  - [Cracking the Code: My GSoC 2025 Story](https://shubhams-gsoc-journey.hashnode.dev/cracking-the-code-my-gsoc-2025-story)
  - [My Scala Sprint: JVM to Poland Insights](https://shubhams-gsoc-journey.hashnode.dev/my-scala-sprint-jvm-to-poland-insights)
  - [ GSoC Final Report URL](https://shubhams-gsoc-journey.hashnode.dev/my-gsoc-2025-final-report-tracing-the-road-to-multi-agent-reliability)

## Maintainers

Want to connect with maintainers? The LLM4S project is maintained by:

- **Rory Graves** - [https://www.linkedin.com/in/roryjgraves/](https://www.linkedin.com/in/roryjgraves/) | Email: [rory@llm4s.org](mailto:rory@llm4s.org), [rory.graves@fieldmark.co.uk](mailto:rory.graves@fieldmark.co.uk) | Discord: `rorybot1`
- **Kannupriya Kalra** - [https://www.linkedin.com/in/kannupriyakalra/](https://www.linkedin.com/in/kannupriyakalra/) | Email: [kannupriya@llm4s.org](mailto:kannupriya@llm4s.org), [kannupriyakalra@gmail.com](mailto:kannupriyakalra@gmail.com) | Discord: `kannupriyakalra_46520`

## Changelog & Migration

- [CHANGELOG.md](CHANGELOG.md) — full release history from v0.1.0 to present, following [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) format
- [Migration guides](docs/migrations/) — step-by-step upgrade instructions between versions
  - [0.x → 1.0 consolidated guide](docs/migrations/0x-to-1x.md) — how to upgrade to 1.0 from any 0.x release
  - [v0.2.9 → v0.3.0](docs/migrations/v0.2.9-to-v0.3.0.md) — migrate throwing APIs to type-safe `Result[T]`

## License

This project is licensed under the MIT License - see the [LICENSE](LICENSE) file for details.

---

[llm4s]: https://github.com/llm4s/llm4s
[Scala 3]: https://dotty.epfl.ch/
