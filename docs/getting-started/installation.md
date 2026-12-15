---
layout: page
title: Installation
description: "Add LLM4S to an sbt, Maven, Gradle, Scala CLI or Mill build: JDK 21 and Scala 3.7, llm4s-core, a provider module and the BOM."
search_title: "Install LLM4S: add the Scala LLM library to sbt"
parent: Getting Started
nav_order: 1
type: start
module: llm4s-bom
---

# Installation
{: .no_toc }

Add `llm4s-core` and the module of the provider you call. Everything else is optional: [Modules](../reference/modules)
lists every artifact, with its tier and what it is for.
{: .fs-6 .fw-300 }

1. TOC
{:toc}

## Prerequisites

- **JDK 21**
- **Scala 3.7.x** (llm4s {{ site.data.project.latest_release }} is built with 3.7.1)
  - Scala 2.13: call-only, via the TASTy reader, best effort (not a supported configuration); see [Using LLM4S from Scala 2.13](scala-2-13)
- **sbt 1.10.6** or higher, or Maven, Gradle, Scala CLI or Mill
- An API key from at least one LLM provider (OpenAI, Anthropic, Azure OpenAI, ...), or a local [Ollama](ollama-quickstart) server, which needs none

## Add LLM4S to your project

`llm4s-core` holds no provider client: add the module of each provider you call (`llm4s-openai`, `llm4s-anthropic`,
`llm4s-gemini`, `llm4s-ollama`, ...). Without one, loading a provider section fails because no module registers that
provider. Every module is released at the same version.

### sbt

```sbt
// build.sbt
ThisBuild / scalaVersion := "3.7.1"

val llm4sVersion = "{{ site.data.project.latest_release }}"

libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % llm4sVersion,
  "org.llm4s" %% "llm4s-openai" % llm4sVersion  // or the provider module you use
)
```

In a multi-project build, put the same `libraryDependencies` in the `.settings(...)` of the project that calls llm4s.

### Maven

Maven has no Scala cross-versioning, so write the `_3` suffix:

```xml
<dependency>
    <groupId>org.llm4s</groupId>
    <artifactId>llm4s-core_3</artifactId>
    <version>{{ site.data.project.latest_release }}</version>
</dependency>
<dependency>
    <groupId>org.llm4s</groupId>
    <artifactId>llm4s-openai_3</artifactId>
    <version>{{ site.data.project.latest_release }}</version>
</dependency>
```

For Java, the [Maven quick start](maven) has a complete `pom.xml` for `llm4s-java-api_3`.

### Gradle

Gradle does **not** add the Scala suffix either. In the Kotlin DSL (in Groovy, `implementation '...'`):

```kotlin
// build.gradle.kts
repositories { mavenCentral() }

dependencies {
    implementation("org.llm4s:llm4s-core_3:{{ site.data.project.latest_release }}")
    implementation("org.llm4s:llm4s-openai_3:{{ site.data.project.latest_release }}")
}

// Pin the Scala 3 library (scala3-library_3 only; scala-library stays at 2.13.x)
configurations.all {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.scala-lang" && requested.name == "scala3-library_3") {
            useVersion("3.7.1")
        }
    }
}
```

With Spring Boot, Ktor or a dependency conflict, see the [Gradle guide](gradle) and
[dependency conflicts](/reference/dependency-conflicts).

### Scala CLI

No build at all: declare the dependency in the file.

```scala
//> using scala 3.7.1
//> using jvm 21
//> using dep org.llm4s::llm4s-core:{{ site.data.project.latest_release }}
//> using dep org.llm4s::llm4s-openai:{{ site.data.project.latest_release }}
```

The [Scala CLI quick start](scala-cli) has a complete file that makes a first call.

### Mill

In `build.mill` (Mill 1.x), `::` adds the Scala suffix as `%%` does in sbt:

```scala
val llm4sVersion = "{{ site.data.project.latest_release }}"

object app extends ScalaModule {
  def scalaVersion = "3.7.1"
  def mvnDeps = Seq(
    mvn"org.llm4s::llm4s-core:$llm4sVersion",
    mvn"org.llm4s::llm4s-openai:$llm4sVersion"
  )
}
```

The [Mill quick start](mill) has a complete project: a first call, its configuration, and a test that needs no API key.

### Align versions with the BOM

A Maven or Gradle project that uses several llm4s modules can state the version once, in the bill of materials
`org.llm4s:llm4s-bom` (no code, no Scala suffix), and leave it off every module:

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>org.llm4s</groupId>
      <artifactId>llm4s-bom</artifactId>
      <version>{{ site.data.project.latest_release }}</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

```kotlin
dependencies {
    implementation(platform("org.llm4s:llm4s-bom:{{ site.data.project.latest_release }}"))
    implementation("org.llm4s:llm4s-core_3")
    implementation("org.llm4s:llm4s-openai_3")
}
```

Gradle's `platform(...)` treats the BOM's versions as recommendations; an application that wants them strict uses
`enforcedPlatform(...)`, and a published library keeps `platform(...)`. Mill imports
the BOM with `bomMvnDeps` ([Mill quick start](mill#aligning-versions-with-llm4s-bom)). sbt has no BOM import: keep one
`val llm4sVersion`, as above.

### Unreleased changes (`main`)

No snapshots are published. To try what is on `main`, build it and publish it to your local repository:

```bash
git clone https://github.com/llm4s/llm4s && cd llm4s
sbt publishLocal   # for sbt; use `sbt publishM2` for Maven or Gradle (mavenLocal())
sbt version        # prints the version it published, for example 1.0.0+12-abc12345-SNAPSHOT
```

Then depend on the version `sbt version` printed. These pages describe the latest release.

## Quick Start with the Starter Kit

The fastest way to a working sbt project is the [llm4s.g8](https://github.com/llm4s/llm4s.g8) template:

```bash
sbt new llm4s/llm4s.g8 --llm4s_version={{ site.data.project.latest_release }}
cd <your project name>
sbt run
```

The generated project has an sbt build with `llm4s-ollama` and `llm4s-openai`, a logging backend, an
`application.conf` with [named provider sections](configuration#named-provider-sections), a small program and its
tests.

## Optional Dependencies

Providers, the agent runtime and every other feature are separate modules. [Modules](../reference/modules) lists all
of them by area, with each one's tier, dependencies and guide. The ones most projects start with:

- <a id="for-openai-azure-openai-and-requesty"></a>OpenAI, Azure OpenAI and Requesty: [`llm4s-openai`](../reference/modules#providers)
- <a id="for-anthropic"></a>Anthropic: [`llm4s-anthropic`](../reference/modules#providers)
- <a id="for-gemini-and-vertex-ai"></a>Gemini and Vertex AI: [`llm4s-gemini`](../reference/modules#providers)
- <a id="for-ollama-local-models"></a>Ollama (local models): [`llm4s-ollama`](../reference/modules#providers)
- <a id="for-deepseek-zai-openrouter-mistral-cohere-and-any-openai-compatible-endpoint"></a>DeepSeek, Z.ai, OpenRouter,
  Mistral, Cohere, xAI and any OpenAI-compatible endpoint: [`llm4s-openai-compatible`](../reference/modules#providers)
- <a id="for-aws-bedrock"></a>AWS Bedrock: [`llm4s-bedrock`](../reference/modules#providers)
- <a id="for-agents-agent-guardrails-handoffs-graphs"></a>Agents: [`llm4s-agent`](../reference/modules#agents-and-tools);
  <a id="for-built-in-tools-web-search-http-filesystem-shell"></a>built-in tools: [`llm4s-agent-tools`](../reference/modules#agents-and-tools)
- <a id="for-rag-vector-stores-chunking-reranking-and-document-extraction"></a>RAG: [`llm4s-rag`](../reference/modules#rag-memory-and-knowledge-graphs)
- <a id="for-mcp-model-context-protocol"></a>MCP: [`llm4s-mcp`](../reference/modules#agents-and-tools)
- <a id="for-kotlin-coroutines-and-flow"></a>Kotlin: [`llm4s-kotlin-api`](../guide/kotlin#installation), no `_3` suffix
- <a id="checking-your-setup-the-doctor"></a>Checking your setup: [`llm4s-doctor`](../reference/doctor), in test scope

## Configure a provider and verify

llm4s reads provider configuration from named sections of your `application.conf`. With `OPENAI_API_KEY` set,
`llm4s-openai` supplies the key, so a section needs only a provider and a model:

```hocon
# src/main/resources/application.conf
llm4s {
  defaultProvider = "openai-main"
  providers {
    openai-main {
      provider = "openai"
      model    = "gpt-5.6-luna"
    }
  }
}
```

[Configuration](configuration) has a section for every provider and the environment variables llm4s reads. Then
make a first call:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.model.ModelRegistryService

object VerifyInstall extends App {
  val result = for {
    providerConfig <- Llm4sConfig.defaultProvider()
    registry       <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry
    client   <- LLMConnect.getClient(providerConfig)
    response <- client.complete(Conversation(Seq(UserMessage("Say 'LLM4S is working!'"))))
  } yield response

  println(result.fold(error => s"Error: $error", _.content))
}
```

If it fails, `llm4s-doctor` names what to fix, and [Troubleshooting](troubleshooting) covers the common first-run
errors: a missing API key, a provider no module registers, an old JDK. In Maven or Gradle, an artifact that does not
resolve usually lacks its `_3` suffix.

## Next steps

[Write your first program](first-example), [configure more providers](configuration), or browse the
[examples](/examples/).
