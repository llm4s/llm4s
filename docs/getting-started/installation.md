---
layout: page
title: Installation
description: "Add LLM4S to an sbt build: JDK 21 and Scala 3.7 requirements, the llm4s-core artifact, and which provider module to depend on."
search_title: "Install LLM4S: add the Scala LLM library to sbt"
parent: Getting Started
nav_order: 1
cites_closed_issues: [2274, 2479]
---

# Installation
{: .no_toc }

Get LLM4S up and running in minutes.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Prerequisites

Before installing LLM4S, ensure you have:

- **Java Development Kit (JDK) 21**
- **Scala 3.7.x** (llm4s {{ site.data.project.latest_release }} is built with 3.7.1)
  - Scala 2.13: call-only, via the TASTy reader, best effort (not a supported configuration); see [Using LLM4S from Scala 2.13](scala-2-13)
- **sbt 1.10.6** or higher
- An API key from at least one LLM provider (OpenAI, Anthropic, Azure OpenAI, ...), or a local [Ollama](ollama-quickstart) server, which needs none

### Verify Prerequisites

```bash
# Check Java version
java -version  # Should show 21

# Check Scala version
scala -version  # 3.7.1

# Check SBT version
sbt version  # 1.10.6 or higher
```

---

## Add LLM4S to Your Project

### SBT

Add LLM4S to your `build.sbt`:

```scala
// Scala 3
ThisBuild / scalaVersion := "3.7.1"
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % "{{ site.data.project.latest_release }}",
  "org.llm4s" %% "llm4s-openai" % "{{ site.data.project.latest_release }}"  // or the provider module you use
)
```

`llm4s-core` holds no provider client: add the module of each provider you call (`llm4s-openai`,
`llm4s-anthropic`, `llm4s-gemini`, `llm4s-ollama`, ...; see [Optional Dependencies](#optional-dependencies)).
Without one, loading a provider section fails because no module registers that provider. The Maven and Gradle
snippets below show `llm4s-core` only; add the provider module the same way, with the `_3` suffix
(`llm4s-openai_3`).

### Maven

```xml
<!-- For Scala 3 -->
<dependency>
    <groupId>org.llm4s</groupId>
    <artifactId>llm4s-core_3</artifactId>
    <version>{{ site.data.project.latest_release }}</version>
</dependency>

```

For Java, the [Maven quick start](maven) has a complete `pom.xml` for `llm4s-java-api_3`.

### Gradle (Kotlin DSL)

Gradle does **not** resolve Scala cross-version suffixes automatically — you must append the `_3` suffix explicitly (LLM4S is Scala 3 only):

```kotlin
// build.gradle.kts
repositories { mavenCentral() }

dependencies {
    implementation("org.llm4s:llm4s-core_3:{{ site.data.project.latest_release }}")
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

### Gradle (Groovy DSL)

```groovy
// build.gradle
repositories { mavenCentral() }

dependencies {
    implementation 'org.llm4s:llm4s-core_3:{{ site.data.project.latest_release }}'
}

configurations.all {
    resolutionStrategy.eachDependency { details ->
        if (details.requested.group == 'org.scala-lang' && details.requested.name == 'scala3-library_3') {
            details.useVersion '3.7.1'
        }
    }
}
```

> **Using Spring Boot, Ktor, or encountering dependency conflicts?**
> See the full [Gradle integration guide](gradle) for dependency alignment recipes
> and the [dependency conflicts reference](/reference/dependency-conflicts).


### Scala CLI

No build at all: declare the dependency in the file.

```scala
//> using scala 3.7.1
//> using jvm 21
//> using dep org.llm4s::llm4s-core:{{ site.data.project.latest_release }}
//> using dep org.llm4s::llm4s-openai:{{ site.data.project.latest_release }}
```

Add the provider module you use next to `llm4s-core` (`llm4s-openai` above). The
[Scala CLI quick start](scala-cli) has a complete file that makes a first call.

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

### Multi-Module Project

If you have a multi-module project:

```scala
lazy val myProject = (project in file("."))
  .settings(
    name := "my-llm-project",
    scalaVersion := "3.7.1",
    libraryDependencies ++= Seq(
      "org.llm4s" %% "llm4s-core"   % "{{ site.data.project.latest_release }}",
      "org.llm4s" %% "llm4s-openai" % "{{ site.data.project.latest_release }}"
    )
  )
```

### Align versions with the BOM

A project that uses several llm4s modules (a provider, `llm4s-rag`, `llm4s-observability`) can state the
version once, in the bill of materials `llm4s-bom`, and leave it off every module. The BOM contains no code;
it supplies the versions released together. Explicit overrides and dependency conflict resolution can still
select different versions, so check the resolved dependency graph.

Maven and Gradle have no notion of Scala cross-versioning, so the modules are written with the Scala binary
suffix (`llm4s-core_3`), and the BOM itself has none (`llm4s-bom`).

**Maven** (import scope):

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

<dependencies>
  <dependency>
    <groupId>org.llm4s</groupId>
    <artifactId>llm4s-core_3</artifactId>
  </dependency>
  <dependency>
    <groupId>org.llm4s</groupId>
    <artifactId>llm4s-openai_3</artifactId>
  </dependency>
</dependencies>
```

**Gradle** (Kotlin DSL; in Groovy write `implementation platform("org.llm4s:llm4s-bom:...")`):

```kotlin
dependencies {
    implementation(platform("org.llm4s:llm4s-bom:{{ site.data.project.latest_release }}"))
    implementation("org.llm4s:llm4s-core_3")
    implementation("org.llm4s:llm4s-openai_3")
}
```

Gradle `platform(...)` treats the BOM versions as recommendations that other dependencies can upgrade.
For strict version pinning in an application, use `enforcedPlatform(...)` instead. Publishing libraries
should generally keep `platform(...)` to avoid forcing their versions on consumers. See the
[Gradle platform documentation](https://docs.gradle.org/current/userguide/platforms.html#sub:bom_import).

**Mill** imports it with `bomMvnDeps`; the [Mill quick start](mill#aligning-versions-with-llm4s-bom) shows how.

**sbt** has no BOM import, so the BOM is optional there: keep one `val` for the version, as the sections
below do (`%%` adds the `_3` suffix itself):

```scala
val llm4sVersion = "{{ site.data.project.latest_release }}"

libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"   % llm4sVersion,
  "org.llm4s" %% "llm4s-openai" % llm4sVersion
)
```

### Unreleased changes (`main`)

No snapshots are published: releases are cut from tags only, and nothing publishes between them. To try
what is on `main`, build it and publish it to your local repository:

```bash
git clone https://github.com/llm4s/llm4s && cd llm4s
sbt publishLocal   # for sbt; use `sbt publishM2` for Maven or Gradle (mavenLocal())
sbt version        # prints the version it published, for example 1.0.0+12-abc12345-SNAPSHOT
```

Then depend on that version, for example
`libraryDependencies += "org.llm4s" %% "llm4s-core" % "1.0.0+12-abc12345-SNAPSHOT"` (use the one `sbt version`
printed). This guide describes the latest release; `main` may have modules and configuration that it does not
have yet.

---

## Quick Start with the Starter Kit

The fastest way to a working sbt project is the **llm4s.g8** template:

```bash
sbt new llm4s/llm4s.g8 --llm4s_version={{ site.data.project.latest_release }}

# Answer the remaining prompts (name, package, scala_version, ...) or accept the defaults
cd <your project name>
sbt run
```

Pass `--llm4s_version` (or type the version at its prompt) so the project starts on
{{ site.data.project.latest_release }}. `llm4s-core` ships no provider, so the generated `build.sbt` adds
`llm4s-ollama` and `llm4s-openai` at the same version; add the module of any other provider you use, for example
`"org.llm4s" %% "llm4s-anthropic" % "{{ site.data.project.latest_release }}"`.

The generated project has an sbt build, a logging backend, an `application.conf` with
[named provider sections](configuration#named-provider-sections), a small sample program and its tests.

[View the starter kit →](https://github.com/llm4s/llm4s.g8)

---

## Optional Dependencies

{: .note }
> `llm4s-core` is the spine: types, configuration, the `LLMClient` interface and the tool API. Providers, the agent
> runtime and everything below are separate modules, released at the same version. Check [Maven Central](https://central.sonatype.com/namespace/org.llm4s) for available artifacts.

### For RAG, vector stores, chunking, reranking and document extraction

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-rag" % llm4sVersion
```

Brings `llm4s-knowledgegraph` with it, along with Tika, POI, PDFBox, jsoup and the AWS S3
client — the document-extraction and loader dependencies that `llm4s-core` no longer carries.
Package names are unchanged, so existing `org.llm4s.rag.*` imports keep working; see the
[migration note](../reference/migration#slice-1-llm4s-rag-and-llm4s-knowledgegraph).

To keep the vectors in an Elasticsearch or OpenSearch cluster you already run, add the
Elasticsearch store module (Experimental), which holds both `ElasticsearchVectorStore` and
`OpenSearchVectorStore`. It talks to the REST API through `llm4s-core`'s HTTP client, so it brings no
client library; see [Elasticsearch](../guide/vector-store#elasticsearch) and
[OpenSearch](../guide/vector-store#opensearch).

```scala
// same version as llm4s-rag
libraryDependencies += "org.llm4s" %% "llm4s-vectorstore-elasticsearch" % llm4sVersion
```

To keep them in Redis (Redis Stack, or Redis 8 and later) or Valkey (with `valkey-search`), add the Redis store
(Experimental). It brings the Jedis client; see [Redis and Valkey](../guide/vector-store#redis-and-valkey).

```scala
// same version as llm4s-rag
libraryDependencies += "org.llm4s" %% "llm4s-vectorstore-redis" % llm4sVersion
```

### For agent memory

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-memory" % llm4sVersion

// only if you store memories in Postgres/pgvector
libraryDependencies += "org.llm4s" %% "llm4s-memory-postgres" % llm4sVersion
```

`llm4s-memory` carries `MemoryStore`, the memory managers, and the in-memory and SQLite-backed
stores; it adds sqlite-jdbc to your classpath and nothing else. `PostgresMemoryStore` lives in
`llm4s-memory-postgres`, which brings HikariCP and the Postgres JDBC driver — the two
dependencies `llm4s-core` no longer carries. Package names are unchanged, so existing
`org.llm4s.agent.memory.*` imports keep working; see the
[migration note](../reference/migration#slice-2-llm4s-memory-and-llm4s-memory-postgres).

### For MCP (Model Context Protocol)

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-mcp" % llm4sVersion
```

Carries the MCP client, server, transports (stdio, HTTP, SSE) and `MCPToolRegistry`. It adds no
third-party dependency of its own. Package names are unchanged, so existing `org.llm4s.mcp.*`
imports keep working; see the
[migration note](../reference/migration#slice-3-llm4s-mcp).

### For speech (STT / TTS)

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-speech" % llm4sVersion
```

Carries speech-to-text (Vosk for offline recognition, Whisper), text-to-speech (Tacotron 2), cloud
text-to-speech (OpenAI, ElevenLabs, Azure) and speech-to-text (OpenAI, Azure) (selected with `SPEECH_TTS_MODEL` /
`SPEECH_STT_MODEL`, see [Speech](../guide/speech)), and the audio IO, conversion and validation helpers. **This is the module that brings Vosk**,
a 25 MB dependency that used to sit on every `llm4s-core` user's classpath — which is much of
the point of the split. Package names are unchanged; see the
[migration note](../reference/migration#slice-3-llm4s-speech).

### For Ollama (local models)

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-ollama" % llm4sVersion
```

Carries the Ollama chat client, the Ollama embedding provider and Ollama model listing. It adds
no third-party dependency of its own. Adding it is all the registration there is: the module
declares itself to the provider registry, so `provider = "ollama"` and
`EMBEDDING_MODEL=ollama/<model>` resolve with no code change. Without it, both fail with an error
saying `ollama` is not registered and naming the providers that are. Package names are
unchanged; see the
[migration note](../reference/migration#slice-5-llm4s-ollama).

### For Gemini and Vertex AI

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-gemini" % llm4sVersion
```

Carries both of Google's chat providers: the Gemini API client and model listing, and the
Vertex AI client with its OAuth authentication. It adds no third-party dependency of its own -
Vertex AI authentication is implemented without a Google SDK. Adding it is all the registration
there is: the module declares itself to the provider registry, so `provider = "gemini"` (or
`"google"`) and `provider = "vertexai"` (or `"vertex"`) resolve with no code change. Without it,
they fail with an error saying the provider is not registered and naming the providers that
are. Package names are unchanged; see the
[migration note](../reference/migration#slice-5-llm4s-gemini).

### For Anthropic

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-anthropic" % llm4sVersion
```

Carries the Anthropic Claude chat client and Anthropic model listing. **This is the module that
brings the Anthropic Java SDK** (`com.anthropic:anthropic-java`), which used to sit on every
`llm4s-core` user's classpath. Adding it is all the registration there is: the module declares
itself to the provider registry, so `provider = "anthropic"` resolves with no code change.
Without it, it fails with an error saying the provider is not registered and naming the
providers that are. Package names are unchanged; see the
[migration note](../reference/migration#slice-5-llm4s-anthropic).

### For OpenAI, Azure OpenAI and Requesty

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-openai" % llm4sVersion
```

Carries the three providers that share `OpenAIClient` - OpenAI, Azure OpenAI and Requesty - the
OpenAI embedding provider, and OpenAI and Requesty model listing. **This is the module that
brings OpenAI's Java SDK** (`com.openai:openai-java`, with OkHttp, Jackson and the Kotlin
standard library), which serves Azure OpenAI as well. It replaced Microsoft's deprecated
`com.azure:azure-ai-openai`, which used to sit on every `llm4s-core` user's classpath;
`llm4s-core` depends on no vendor SDK. Adding it is
all the registration there is: the module declares itself to the provider registry, so
`provider = "openai"`, `"azure"` and `"requesty"`, and `EMBEDDING_MODEL=openai/<model>`, resolve
with no code change. Without it, they fail with an error saying the provider is not registered
and naming the providers that are.

OpenRouter, DeepSeek and Z.ai speak the OpenAI wire format with no SDK, and are in
`llm4s-openai-compatible` (below), which this module depends on for `OpenAIConfig`.
`llm4s-rag`'s `RAGConfig.default` embeds with `openai`, so a RAG pipeline built from the default
needs this module too, or `.withEmbeddings(...)` naming a provider you do ship. Package names are
unchanged; see the [migration note](../reference/migration#slice-5-llm4s-openai).

### For Azure OpenAI with Microsoft Entra ID

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-azure-identity" % llm4sVersion
```

Keyless authentication for Azure OpenAI ([#2274](https://github.com/llm4s/llm4s/issues/2274)): an
`azure` section with `authentication = "entra-id"` takes Microsoft Entra ID tokens from Azure's
`DefaultAzureCredential` (a managed identity, workload identity or `az login`) instead of an API key,
and `AzureEntraId` turns any `TokenCredential` into the tokens a config or embedding provider takes.
It brings Azure's `azure-identity` (MIT, with `azure-core`, MSAL4J, Netty and Reactor), which is why
it is not part of `llm4s-openai`. See
[Enterprise authentication](../guide/providers#azure-openai-with-microsoft-entra-id).

### For API keys read from HashiCorp Vault

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-secrets-vault" % llm4sVersion
```

`VaultApiKeyProvider` ([#2479](https://github.com/llm4s/llm4s/issues/2479)) reads a provider's API key from
Vault's KV secrets engine, caches it and reads it again every refresh interval, for a deployment that cannot run
Vault Agent or a CSI driver to write the key to an `apiKeyFile`. It talks to Vault's HTTP API with llm4s's own
HTTP client, so it brings no Vault SDK. See
[Secrets and key rotation](../guide/production-deployment#secrets-and-key-rotation).

### For API keys read from AWS Secrets Manager

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-secrets-aws" % llm4sVersion
```

`AwsSecretsManagerApiKeyProvider` ([#2479](https://github.com/llm4s/llm4s/issues/2479)) reads a provider's API key
from AWS Secrets Manager, caches it and reads it again every refresh interval, for a deployment that cannot run the
Secrets Store CSI driver or External Secrets Operator to write the key to an `apiKeyFile`. It calls `GetSecretValue`
with llm4s's own HTTP client and signs the request with Signature Version 4 itself, so it brings no AWS SDK. See
[Secrets and key rotation](../guide/production-deployment#secrets-and-key-rotation).

### For DeepSeek, Z.ai, OpenRouter, Mistral, Cohere and any OpenAI-compatible endpoint

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-openai-compatible" % llm4sVersion
```

One SDK-free client for the OpenAI `/chat/completions` API, and the providers that run on it:
DeepSeek (`provider = "deepseek"`), Z.ai (`"zai"`), OpenRouter (`"openrouter"`), Mistral
(`"mistral"`), Cohere (`"cohere"`, through Cohere's OpenAI-compatibility API), xAI (`"xai"`), and a generic
`"openai-compatible"` provider for any other endpoint that speaks the API - Groq, Together,
Fireworks, NVIDIA NIM, OrcaRouter, UberLLM, a vLLM, LM Studio or llama.cpp server, an internal
gateway - configured with a `baseUrl` and a `model`, and no code. See
[OpenAI-compatible endpoints](../guide/providers#openai-compatible-endpoints) for a
configuration recipe per provider. The module
brings no dependency beyond `llm4s-core`, and adding it registers the providers. Package names
are unchanged; see the
[migration note](../reference/migration#slice-5-llm4s-openai-compatible), and for Mistral and
Cohere [this one](../reference/migration#slice-5-mistral-cohere-and-voyage-leave-core-core-ships-no-provider).

### For AWS Bedrock

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-bedrock" % llm4sVersion
```

The AWS Bedrock chat provider (`provider = "bedrock"`), over the Converse and ConverseStream APIs,
so one client reaches Claude, Llama, Mistral, Nova and Titan models. It brings the AWS SDK for
Java v2 `bedrockruntime` artifact (Apache-2.0, the same SDK release train `llm4s-rag` uses for S3);
`llm4s-core` gains no dependency. A section needs a `region` and a `model`:

```hocon
llm4s.providers.claude-bedrock {
  provider = "bedrock"
  model    = "us.anthropic.claude-sonnet-5-5"   # an inference profile id
  region   = ${?AWS_REGION}
}
```

Credentials come from the AWS default credential chain (environment variables, web identity (EKS
IRSA), `~/.aws` profiles including `role_arn` and SSO, an instance or task role), or from a `profile`, or from explicit `accessKeyId` / `secretAccessKey`
(plus `sessionToken` for temporary credentials).

### For Voyage AI embeddings

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-voyage" % llm4sVersion
```

The Voyage AI embedding provider (`EMBEDDING_MODEL=voyage/<model>`), with its
`llm4s.embeddings.voyage` config block. It is the first community provider module under
`modules/providers/`, and brings no dependency beyond `llm4s-core`.

### For Jina AI embeddings

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-jina" % llm4sVersion
```

The Jina AI embedding provider (`EMBEDDING_MODEL=jina/<model>`), with its
`llm4s.embeddings.jina` config block and a typed `JinaTask` (`retrieval.query`,
`retrieval.passage`, ...). A community provider module under `modules/providers/`; it brings no
dependency beyond `llm4s-core`.

### For Cohere embeddings

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-cohere" % llm4sVersion
```

The Cohere embedding provider (`EMBEDDING_MODEL=cohere/<model>`), on Cohere's native `/v2/embed`,
with its `llm4s.embeddings.cohere` config block and a typed `CohereInputType` (`search_document`,
`search_query`, ...). Cohere chat is a different module: `llm4s-openai-compatible`. A community
provider module under `modules/providers/`; it brings no dependency beyond `llm4s-core`.

### For the Jev decision model

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-jev" % llm4sVersion
```

A typed client for TypeSafe's Jev decision model: send a state and typed questions (Noul, Choice, Score), get typed answers.
It is not a chat provider and returns no `Completion`. Configured under `llm4s.jev`, with the key in `TYPESAFE_API_KEY`. A
community module under `modules/providers/`; it brings no dependency beyond `llm4s-core`. See
[Jev decision model](../guide/jev).

### For IBM watsonx.ai

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-watsonx" % llm4sVersion
```

The IBM watsonx.ai chat provider (`provider = "watsonx"`), brings no dependency beyond
`llm4s-core`. It is Beta and ships unverified against the live watsonx.ai service: no test has run against a real
account. See [IBM watsonx.ai](../guide/providers#ibm-watsonxai).

### For Perplexity

```scala
libraryDependencies += "org.llm4s" %% "llm4s-perplexity" % llm4sVersion
```

The Perplexity Agent API chat provider (`provider = "perplexity"`): answers grounded in web search, with
citations. It brings no dependency beyond `llm4s-core`. See [Perplexity](../guide/providers#perplexity).

### For a local model in the JVM (Jlama)

```scala
libraryDependencies += "org.llm4s" %% "llm4s-jlama" % llm4sVersion
run / fork := true
run / javaOptions ++= Seq("--add-modules=jdk.incubator.vector", "--enable-preview")
```

A model run inside your JVM by [Jlama](https://github.com/tjake/Jlama) (`provider = "jlama"`): no API key and no
model server. It brings `jlama-core` and its dependencies. See
[First answer, no key, no server](local-jlama).

### For Java, Spring Boot, cats-effect and ZIO

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-java-api"             % llm4sVersion  // Java facade
libraryDependencies += "org.llm4s" %% "llm4s-java-rag"             % llm4sVersion  // Java facade for RAG (Experimental)
libraryDependencies += "org.llm4s" %% "llm4s-reactor"              % llm4sVersion  // Reactor Flux over the Java facade (Experimental)
libraryDependencies += "org.llm4s" %% "llm4s-spring-boot-starter"  % llm4sVersion  // Spring Boot auto-configuration
libraryDependencies += "org.llm4s" %% "llm4s-spring-ai"            % llm4sVersion  // Spring AI ChatModel / EmbeddingModel interop (Experimental)
libraryDependencies += "org.llm4s" %% "llm4s-effect"               % llm4sVersion  // cats-effect 3 / fs2
libraryDependencies += "org.llm4s" %% "llm4s-zio"                  % llm4sVersion  // ZIO 2 / ZIO Streams
libraryDependencies += "org.llm4s" %% "llm4s-pekko"                % llm4sVersion  // Apache Pekko Streams
libraryDependencies += "org.llm4s" %% "llm4s-ox"                   % llm4sVersion  // Ox direct style (Experimental)
```

`llm4s-java-api` is the Java-friendly facade (a runnable Gradle sample is in
[`modules/samples/gradle-java`](https://github.com/llm4s/llm4s/tree/main/modules/samples/gradle-java), and a Quarkus
application on the quarkus-llm4s extension in [`modules/samples/quarkus-java`](https://github.com/llm4s/llm4s/tree/main/modules/samples/quarkus-java),
see [Quarkus](../guide/quarkus)) and the base of the Spring starter, which adds the
`llm4s.*` properties, an `LLM4STemplate` and an Actuator health indicator. `llm4s-java-rag` puts `llm4s-rag`'s
pipeline behind one Java class, `JRag` ([Java RAG](../guide/java-rag)); it is a separate artifact so that a Java
facade user who only calls a model does not receive document parsing and the database drivers. `llm4s-reactor` turns
a streamed reply into a Reactor `Flux<String>` ([Java Reactor](../guide/java-reactor)), apart from the facade so that it
does not bring `reactor-core` to an application without Reactor. `llm4s-spring-ai` exposes an llm4s client as a Spring
AI `ChatModel` and `EmbeddingModel`, and a Spring AI `ChatModel` as an llm4s client; Spring AI 2.0.x is a provided
dependency, which the application brings ([Using LLM4S with Spring AI](../guide/spring-ai)). `llm4s-effect`,
`llm4s-zio` and `llm4s-pekko` wrap `LLMClient` and `Agent` for their effect and streaming systems. `llm4s-ox` adds an
Ox `Flow` of a streamed reply, bounded fan-out, races and retries to direct-style code ([Direct style](../guide/direct-style)).

### For Kotlin (coroutines and Flow)

`llm4s-kotlin-api` is the Kotlin coroutine API over the Java facade: `LLMClientKt` and `AgentKt` with suspend
functions, and `Flow`s of an agent turn's events. It is a Kotlin artifact, so it has **no** `_3` suffix, and it is
released at the same version as every other llm4s module, so the BOM manages it too:

It is on Maven Central from 0.6.0; a release workflow fault left it out of 0.5.0 and 0.5.1.

```kotlin
// build.gradle.kts
dependencies {
    implementation(platform("org.llm4s:llm4s-bom:{{ site.data.project.latest_release }}"))
    implementation("org.llm4s:llm4s-kotlin-api")   // brings llm4s-java-api_3 and kotlinx-coroutines-core
    implementation("org.llm4s:llm4s-ollama_3")     // the provider module you call
}
```

Without the BOM, write the version on it: `implementation("org.llm4s:llm4s-kotlin-api:{{ site.data.project.latest_release }}")`.
It runs on JDK 21, like the Java facade it wraps. The module is built by Gradle (`modules/kotlin-api`), not sbt, so
`sbt publishLocal` does not build it. To build it yourself, check out the release tag (`git checkout v{{ site.data.project.latest_release }}`)
and run `gradle publishToMavenLocal -Pllm4sVersion={{ site.data.project.latest_release }}` in `modules/kotlin-api`,
then add `mavenLocal()` to your repositories; it depends on `llm4s-java-api_3` at that version, which is on Maven
Central. Without `-Pllm4sVersion` it builds at `0.1.0-SNAPSHOT`; to try it from `main`, run `sbt publishM2` first and
pass the version sbt published.

Its entry point is `org.llm4s.kotlin.Llm4s`: `createDefaultClient()` builds an `LLMClientKt` from `application.conf`,
and `wrapClient(JLlmClient)` wraps one configured in code with the Java facade's builders (see the Java guide's
[Configure in code](../guide/java#configure-in-code)); `createAgent` and `wrapAgent` give an `AgentKt`. A Kotlin DSL
declares tools (`tools { tool(...) { ... } }`), completion options (`completionOptions { ... }`) and clients
(`Llm4s.openAi { ... }`); see the Java guide's [Kotlin DSL](../guide/java#the-kotlin-dsl).

### For image generation and vision

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-image" % llm4sVersion
```

Carries image generation (`org.llm4s.imagegeneration` — Stable Diffusion, Stability AI,
Hugging Face, OpenAI) and image processing (`org.llm4s.imageprocessing` — the OpenAI and
Anthropic vision clients plus a local `javax.imageio` processor). It adds no third-party
dependency of its own, and brings `llm4s-media` with it.

Package names are unchanged, so existing `org.llm4s.imagegeneration.*` and
`org.llm4s.imageprocessing.*` imports keep working — but note that image *formats* did change,
in `llm4s-media`. See the [migration note](../reference/migration#slice-3-llm4s-image).

### For media types (`MediaType`, `MediaCategory`)

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-media" % llm4sVersion
```

The shared vocabulary the multimodal modules speak: `MediaType` (MIME string, canonical
extension, category, and lookups by extension, path or MIME type) and `MediaCategory`. It has
no dependencies at all and does no I/O — deciding what a file is from its bytes needs Tika and
lives in `llm4s-rag`.

You will usually get it transitively, from `llm4s-core` or `llm4s-rag`; declare it directly
only if you name these types in your own signatures. It replaces three overlapping image-format
types that used to ship in `llm4s-core`, which is a source break — see the
[migration note](../reference/migration#slice-3-llm4s-media).

### For agents (`Agent`, guardrails, handoffs, graphs)

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent" % llm4sVersion // same version as llm4s-core
```

The agent runtime - `org.llm4s.agent` (`Agent`, `AgentResult`, guardrails, handoffs,
the graph runtime) and the console assistant, `org.llm4s.assistant` - lives here.
Agent memory is the separate `llm4s-memory`; the ready-made tools are `llm4s-agent-tools`.
`llm4s-core` keeps what the agent is built on: `LLMClient`, the tool API and the tracing
contract. Package names are unchanged. See the
[migration note](../reference/migration#slice-7-llm4s-agent---the-agent-runtime-leaves-core).

### For durable agent threads (SQLite checkpointer)

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-checkpoint-sqlite" % llm4sVersion // same version as llm4s-agent
```

`SqliteCheckpointer` (`org.llm4s.agent.graph.sqlite`) keeps graph and agent threads - checkpoints, pending
writes, event logs and run claims - in one SQLite file, so a run survives a restart and `recover` continues it
in a new process. It brings the SQLite JDBC driver (`org.xerial:sqlite-jdbc`), which `llm4s-agent` itself does
not depend on. See [Durable Checkpointers](../guide/agents/durable-checkpointers#the-sqlite-store).

### For agent threads shared across machines (PostgreSQL checkpointer)

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-checkpoint-postgres" % llm4sVersion // same version as llm4s-agent
```

`PostgresCheckpointer` (`org.llm4s.agent.graph.postgres`) keeps the same threads in a PostgreSQL schema that
runtimes on several machines share, with claims and retention judged by the database's clock. It brings the
PostgreSQL JDBC driver and HikariCP. See [Durable Checkpointers](../guide/agents/durable-checkpointers#the-postgresql-store).

### For semantic memory in agents

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-memory" % llm4sVersion // same version as llm4s-agent
```

`SemanticMemoryMiddleware` (`org.llm4s.agent.harness.memory`) recalls a tenant's memories before each turn and
records the turn after it, on an `llm4s-memory` store. It depends on `llm4s-agent` and `llm4s-memory`. See
[Semantic Memory Middleware](../guide/agents/memory#semantic-memory-middleware).

### For AG-UI front ends

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-agui" % llm4sVersion // same version as llm4s-agent
```

AG-UI protocol support (`org.llm4s.agent.agui`), experimental: an agent run's events become AG-UI events and SSE
frames, approvals and questions become AG-UI interrupts. It depends on `llm4s-agent` only, with no HTTP library: a
server writes the frames to its own response. Being built in slices; see [RFC 0012](../rfcs/0012-agui-protocol).

### For built-in tools (web search, HTTP, filesystem, shell)

```scala
libraryDependencies += "org.llm4s" %% "llm4s-agent-tools" % llm4sVersion // same version as llm4s-core
```

`BuiltinTools` and everything under `org.llm4s.toolapi.builtin` - DateTime, Calculator, UUID,
JSON, file access, HTTP, shell, and the Brave, DuckDuckGo and Exa search tools - live here, with
`ToolsConfigLoader` and the `llm4s.tools` settings the search tools read. `llm4s-core` keeps the
tool API they implement (`ToolFunction`, `ToolRegistry`). Package names are unchanged. See the
[migration note](../reference/migration#slice-7-llm4s-agent-tools---the-built-in-tools-leave-core).

### For tapir endpoints as tools

```scala
libraryDependencies += "org.llm4s" %% "llm4s-tapir" % llm4sVersion // same version as llm4s-core
```

`EndpointTools` turns tapir endpoints into tools, each schema derived from its endpoint's inputs, called through
sttp client 3. It depends on `tapir-core` 1.11, not on the agent runtime (Experimental). See
[Tapir Endpoints as Tools](../guide/tapir-tools).

### For your own sttp backend as the HTTP transport

```scala
libraryDependencies += "org.llm4s" %% "llm4s-sttp" % llm4sVersion // same version as llm4s-core
```

`SttpLlm4sHttpClient` sends the SDK-free provider clients' requests through an sttp 4 synchronous backend you
already have: its pool, proxy, logging, tracing, or a stub in tests. It depends on sttp client 4's `core` only
(Experimental). See [Your HTTP Client](../guide/http-transport).

### For tracing and metrics (Langfuse, OpenTelemetry, in-process trace store, Prometheus)

```scala
// same version as llm4s-core
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-observability"            % llm4sVersion, // TRACING_MODE=langfuse
  "org.llm4s" %% "llm4s-observability-otel"       % llm4sVersion, // TRACING_MODE=opentelemetry
  "org.llm4s" %% "llm4s-observability-prometheus" % llm4sVersion, // llm4s.metrics.enabled = true
  "org.llm4s" %% "llm4s-observability-micrometer" % llm4sVersion   // MicrometerMetrics over your MeterRegistry
)
```

`llm4s-core` builds only the `console` (default) and `noop` tracers. `llm4s-observability`
registers Langfuse and carries the in-process trace collector and store
(`TraceCollectorTracing`, `org.llm4s.trace.store`, `org.llm4s.trace.model`) and `CostTracker`,
with no third-party dependency; `llm4s-observability-otel` registers OpenTelemetry and brings the
OpenTelemetry SDK. Adding the dependency is all the registration there is, and the
`LANGFUSE_*` / `OTEL_*` variables keep their names. `llm4s-observability-prometheus` carries
`PrometheusMetrics`, the `/metrics` endpoint and `MetricsConfigLoader`, with the Prometheus client
and HTTP server; core keeps only the `MetricsCollector` interface every client accepts. Package
names are unchanged. See the migration notes for
[Langfuse and the collector](../reference/migration#slice-6-llm4s-observability---langfuse-the-trace-collector-and-costtracker-leave-core)
and for [Prometheus](../reference/migration#slice-6-llm4s-observability-prometheus---prometheus-leaves-core).

`llm4s-observability-micrometer` is the Micrometer counterpart: a `MetricsCollector` that records into a `MeterRegistry`
you already have, with the same series names as the Prometheus module. It depends on `llm4s-core` and `micrometer-core`.
See [Micrometer metrics](../guide/observability/micrometer).

### For Neo4j (knowledge graph store)

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-knowledgegraph-neo4j" % llm4sVersion
```

`Neo4jGraphStore`, a graph store for `llm4s-knowledgegraph` backed by Neo4j. It depends on `llm4s-core`
and `llm4s-knowledgegraph` and brings the Neo4j driver.

### Structured output from a case class

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-schema-derivation" % llm4sVersion
libraryDependencies += "org.llm4s" %% "llm4s-schema-iron"       % llm4sVersion  // bounds from Iron refinement types
```

`SchemaOf` and `client.completeStructuredOf[A]`: the JSON schema of `completeStructured`, derived from a case class
with `derives`. It is experimental, and depends on `llm4s-core` only. See [Derived Schemas](../guide/derived-schemas).
`llm4s-schema-iron` (experimental) adds the bounds of [Iron](https://github.com/Iltotore/iron) refinement types, such
as `Int :| Interval.Closed[1, 5]`, to the derived schema and refuses a reply that breaks them; it brings Iron. See
[Iron refinements](../guide/derived-schemas#iron-refinements).

### Typed prompts

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-prompt" % llm4sVersion
```

The `prompt"..."` and `system"..."` interpolators: each value is rendered by a `Promptable` checked at compile time,
and `Untrusted` input is fenced. It is experimental, and depends on `llm4s-core` only. See
[Typed Prompts](../guide/prompts).

### Evaluation

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-eval" % llm4sVersion
```

Evaluation of prompts, agents and RAG pipelines over a dataset of cases. For now it holds the datasets:
`org.llm4s.eval.dataset` (beta), which used to ship in `llm4s-rag` and still comes with it, and `DatasetFile` and
`DatasetVersion` (experimental), which read and write a golden set as a JSONL file and version it by its content. It
depends on `llm4s-core` only. See [RFC 0013](../rfcs/0013-llm4s-eval).

### Capability-typed clients

```scala
// same version as llm4s-core
libraryDependencies += "org.llm4s" %% "llm4s-capabilities" % llm4sVersion
```

`client.requireCapabilities[Vision & Tools](provider, model)` and `Capable`: check a model's capabilities once, and passing a
client not checked for one fails to compile; `model"openai/gpt-4o"` is typed from the bundled model data at compile
time. It is experimental, and depends on `llm4s-core`; its `completeStructuredOf` also needs `llm4s-schema-derivation`
(optional). See [Capability-Typed Clients](../guide/capabilities).

### Testing your own code (the testkit)

```scala
// same version as llm4s-core; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-testkit" % llm4sVersion % Test
```

A scriptable fake `LLMClient` for the tests of code that calls llm4s: canned replies, scripted tool calls,
injected errors and recorded requests, with no network and no API key. It depends on `llm4s-core` only. See
[Testing with the Testkit](../guide/testing-with-the-testkit).

### Checking your setup (the doctor)

```scala
// same version as llm4s-core; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-doctor" % llm4sVersion % Test
```

`DoctorCli` checks your JDK, `application.conf`, default provider, provider module, API key and, with `--local` or
`--live`, the model server, and says what to fix: `sbt "Test/runMain org.llm4s.doctor.DoctorCli"`. It depends on
`llm4s-core` only. See [Doctor](../reference/doctor) for Maven, Gradle and Coursier.

### Trying llm4s in the REPL

```scala
// same version as llm4s-core; for the REPL, worksheets and scripts, not for production code
libraryDependencies += "org.llm4s" %% "llm4s-repl" % llm4sVersion
```

`ask`, `extract`, `chat()`, `history` and `lastUsage` behind one `import org.llm4s.repl.*`, with an offline session
that needs no API key. It is experimental, and depends on `llm4s-core`, `llm4s-schema-derivation` and
`llm4s-testkit`. See [Try llm4s in the REPL](repl).

### Upgrading across a breaking release (Scalafix rules)

```scala
// build.sbt, with sbt-scalafix: a build-tool dependency, never a libraryDependency.
// llm4sVersion is the release you are moving to: the rules are published from 1.0.0
ThisBuild / scalafixDependencies += "org.llm4s" %% "llm4s-scalafix" % llm4sVersion
```

`llm4s-scalafix` holds the rules that rewrite your code across llm4s's breaking changes, one umbrella rule per
version you start from: `sbt "scalafixAll Llm4sMigrateFrom_0_7"` for code on 0.7.x.
Scalafix loads it into the build, as a Scala 2.13 artifact, so it is not in the BOM and adds nothing to your application. See
[Scalafix: migration rules](../reference/scalafix#migration-rules).

### For provider authors (testing a provider module)

```scala
// same version as llm4s-core; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-provider-testkit" % llm4sVersion % Test
```

The checks a provider module's own `Llm4s<Name>ModuleSpec` makes: discovery, sole ownership of its ids,
explicit registration and the config-to-client round trip. It requires JDK 21: its interruption checks
and its local test server run on virtual threads. See
[Writing a provider](../guide/writing-a-provider#testing).

### For vector store authors (testing a `VectorStore` or `KeywordIndex`)

```scala
// same version as llm4s-rag; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-rag-testkit" % llm4sVersion % Test
```

`VectorStoreContract` and `KeywordIndexContract`, the suites every `VectorStore` and `KeywordIndex` in this
repository passes, and `MetadataFilterMatrix`, the filters they all answer alike. See
[Vector Store](../guide/vector-store#testing-a-store-with-the-contract-suites).

### For memory store authors (testing a `MemoryStore`)

```scala
// same version as llm4s-memory; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-memory-testkit" % llm4sVersion % Test
```

`MemoryStoreContract` and `TransactionalMemoryStoreContract`, the suites every `MemoryStore` in this repository
passes, and `MemoryFilterMatrix`, the filters they all answer alike. See
[Memory System](../guide/agents/memory#testing-a-store-with-the-contract-suites).

### For checkpoint store authors (testing a `Checkpointer`)

```scala
// same version as llm4s-agent; test scope only
libraryDependencies += "org.llm4s" %% "llm4s-agent-testkit" % llm4sVersion % Test
```

`CheckpointerContract`, the suite every `Checkpointer` must pass: commits, event numbering, compaction, run-claim
leases and fencing, and two runtimes contending over one store. It requires JDK 21, as `llm4s-agent` does. See
[Durable Checkpointers](../guide/agents/durable-checkpointers#testing-it-with-the-contract-suite). The module's other
suites (`RunQueueContract`, `LongTermStoreContract`, `FileBackendContract`, `FileToolsContract`, `DelegationContract`
and `ReplayContract`) are in [Store Contract Suites](../guide/agents/contract-suites).

### For Workspace (Containerized Execution)

```scala
libraryDependencies += "org.llm4s" %% "llm4s-workspace-client" % "{{ site.data.project.latest_release }}"
```

And install Docker:

```bash
# macOS
brew install docker

# Ubuntu/Debian
sudo apt-get install docker.io

# Verify
docker --version
```

`llm4s-workspace-client` brings `llm4s-workspace-shared`, the wire protocol the client and the runner image
speak, so you depend on it directly only if you implement the runner side.

---

## Provider Setup

llm4s reads provider configuration from named sections in your `application.conf`, not from
environment variables of its own. Keep secrets in environment variables and bind them into the
section with `${?VAR}`:

```hocon
# src/main/resources/application.conf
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

```bash
export OPENAI_API_KEY=sk-...
```

The section needs no `apiKey` line: `llm4s-openai` binds `OPENAI_API_KEY` to OpenAI's shared
key, which a section without a key of its own uses (see
[API keys](configuration#api-keys) for a second account). Nothing reads `LLM_MODEL`. The [Configuration guide](configuration#named-provider-sections)
shows sections for every provider, how to [switch between them](configuration#switching-providers),
and which [environment variables llm4s reads](configuration#environment-variables-llm4s-reads)
without any binding.

If you keep your variables in a `.env` file (add it to `.gitignore`!), load it before running:

```bash
source .env
sbt run
```

### Get API Keys

#### OpenAI

1. Go to [platform.openai.com](https://platform.openai.com)
2. Sign up or log in
3. Navigate to **API Keys**
4. Click **Create new secret key**
5. Copy the key (starts with `sk-`)

#### Anthropic

1. Go to [console.anthropic.com](https://console.anthropic.com)
2. Sign up or log in
3. Navigate to **API Keys**
4. Click **Create Key**
5. Copy the key (starts with `sk-ant-`)

#### Azure OpenAI

1. Create an Azure account
2. Navigate to **Azure OpenAI Service**
3. Create a resource
4. Deploy a model (e.g., gpt-4o)
5. Copy the **API Key** and **Endpoint**

#### Ollama (Local)

1. Install Ollama: [ollama.com](https://ollama.com)
2. Pull a model: `ollama pull llama3`
3. Start server: `ollama serve`
4. No API key needed!

---

## Verify Installation

Create a simple test file `VerifyInstall.scala`:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.model.ModelRegistryService

object VerifyInstall extends App {
  println("Testing LLM4S installation...")

  val result = for {
    providerConfig <- Llm4sConfig.defaultProvider()
    registry       <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry
    client   <- LLMConnect.getClient(providerConfig)
    response <- client.complete(Conversation(Seq(UserMessage("Say 'LLM4S is working!'"))))
  } yield response

  result match {
    case Right(completion) =>
      println("✅ Success!")
      println(s"Response: ${completion.content}")
    case Left(error) =>
      println("❌ Error:")
      println(error)
  }
}
```

Run it:

```bash
sbt run
```

Expected output:

```
Testing LLM4S installation...
✅ Success!
Response: LLM4S is working!
```

---

## Troubleshooting

### "missing required fields: apiKey"

**Problem**: the provider section has no API key.

**Solution**:
1. Check the vendor's variable is set in the shell that starts the JVM: `echo $OPENAI_API_KEY`
   (if you use a `.env` file, `source .env` first), and that the provider's module
   (`llm4s-openai`) is a dependency - it is what binds the variable
2. If the section sets its own `apiKey = ${?SOME_VAR}`, check that variable too
3. Check the error names the section you meant to load - only that section is validated, so
   if it names another, `llm4s.defaultProvider` points somewhere you did not expect

### "Configured provider '...' was not found" or an unknown provider id

**Problem**: `llm4s.defaultProvider` names a section that does not exist, or a section's
`provider = "..."` id is not registered.

**Solution**: make `llm4s.defaultProvider` match a section name exactly, and add the module
for the provider id (for example `llm4s-openai` for `provider = "openai"`; see
[Optional Dependencies](#optional-dependencies)). Model names go in the section's `model`
without a provider prefix: `model = "gpt-5.6-terra"` for OpenAI, not `openai/gpt-5.6-terra`.

### Compilation Errors

**Problem**: Scala version mismatch.

**Solution**:
```bash
# Clean and recompile
sbt clean
sbt compile
```

### Dependency Resolution Issues

**Problem**: Can't resolve LLM4S dependency.

**Solution**:
- Releases are on Maven Central, so no additional resolver is needed
- With Maven or Gradle, write the Scala suffix yourself: `llm4s-core_3`, not `llm4s-core` (the BOM, `llm4s-bom`,
  has none)
- No snapshots are published: to use `main`, build it locally (see [Unreleased changes](#unreleased-changes-main))

---

## Next Steps

Now that LLM4S is installed:

1. **[Write your first program →](first-example)** - Create a simple LLM application
2. **[Configure providers →](configuration)** - Set up multiple LLM providers
3. **[Explore examples →](/examples/)** - Browse the working examples

---

## Additional Resources

- **GitHub Repository**: [llm4s/llm4s](https://github.com/llm4s/llm4s)
- **Starter Kit**: [llm4s.g8](https://github.com/llm4s/llm4s.g8)
- **Discord Community**: [Join us](https://discord.gg/4uvTPn6qww)
- **API Reference**: [Core API](/api/)

---

**Installation complete!** Ready to [write your first program →](first-example)
