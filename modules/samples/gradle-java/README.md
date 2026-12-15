# Calling llm4s from Java

A standalone Gradle project: a Java `main` that asks a model two questions through
[`llm4s-java-api`](../../java-api), the Java-friendly layer over llm4s. Every call returns an `LlmResult`, so
there is no Scala `Either`, `Option` or `Nil$.MODULE$` in the code: a failure is a value you check, and the
sample shows both ways to read one. An agent turn's `JAgentResult` is read with JDK types only: `answer()` is
an `Optional<String>`, `messages()` a `java.util.List`, and `status().kind()` a Java enum.

| File | What it shows |
|---|---|
| [`HelloLLM4S.java`](src/main/java/org/llm4s/samples/HelloLLM4S.java) | create a client, one question read as a `JCompletion` (the text, the model and the token usage), a conversation with a system message sent with `JCompletionOptions` (temperature and a token limit), an agent turn whose text streams to a lambda listener, its result read with a `switch` over `status().kind()`, approving what a suspended turn waits for (`status().pending()`, `Answer.approve`, `resume`), error handling with `getKind()` and `isRecoverable()`, closing the client, then two sentences embedded with `JEmbeddingClient` and compared with `JEmbeddings.cosineSimilarity` |
| [`AsyncCalls.java`](src/main/java/org/llm4s/samples/AsyncCalls.java) | the `*Async` calls: `completeAsync` fanned out with `allOf`, `JAgent.runAsync`, a failure read from the future's `LlmException`, and `withAsyncExecutor` with `orTimeout`. It answers from `FakeLlmClient`, so `gradle runAsyncCalls` needs no API key |
| [`application.conf`](src/main/resources/application.conf) | the provider, as a named section, and the embedding model |
| [`build.gradle.kts`](build.gradle.kts) | the one dependency: `org.llm4s:llm4s-java-api_3` |

It needs JDK 21 or newer and [Gradle](https://gradle.org/install/) 8 or newer. No Gradle wrapper is
committed (a wrapper jar is a binary); run `gradle wrapper` once if you want one.

## Run it

`llm4s-java-api` is on Maven Central from 0.5.0. With a provider key in the environment (the sample's default is
OpenAI), run the sample against a release:

```bash
cd modules/samples/gradle-java
OPENAI_API_KEY=sk-... gradle run -Pllm4sVersion=1.0.0
```

Without `-Pllm4sVersion` the build uses `0.1.0-SNAPSHOT`, the code in this checkout, which you publish to your
local Maven repository first. From the root of this repository:

```bash
sbt 'set ThisBuild / version := "0.1.0-SNAPSHOT"; publishM2'
cd modules/samples/gradle-java
OPENAI_API_KEY=sk-... gradle run
```

### Another provider, or another model

The provider is the default section of [`application.conf`](src/main/resources/application.conf): edit it, or
override a key with a system property. `gradle run` does not forward `-D` options, so build the launcher and
pass them through `JAVA_OPTS`:

```bash
gradle installDist
JAVA_OPTS="-Dllm4s.providers.openai-main.model=gpt-5.6-terra" build/install/hello-llm4s/bin/hello-llm4s
```

A provider's key comes from its own environment variable (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, ...); see the
[configuration guide](https://llm4s.org/1.1/getting-started/configuration/). With no key the sample says which
variable to set and exits with status 1, as it does when a call fails.

The embedding model is separate, `llm4s.embeddings.model` in the same file (or `EMBEDDING_MODEL`), because not every
chat provider has one: with Anthropic for chat, point it at another, such as `ollama/nomic-embed-text`.

## Why `llm4s-java-api` and not `llm4s-core`

`llm4s-core` is the Scala API. From Java it works, but you meet Scala's types directly: you unwrap an `Either`,
build `CompletionOptions` with `Option.empty()` and `Nil$.MODULE$`, and pass the model registry around yourself.
`llm4s-java-api` hides all of that behind `Llm4s`, `JLlmClient`, `ConversationBuilder`, `JCompletionOptions` and
`LlmResult`, and its
POM brings `llm4s-core`, `llm4s-agent` and the Scala 3 library at the right version, so this project pins none of them.
It brings no provider module: `build.gradle.kts` declares `llm4s-openai`, the provider `application.conf` names. With
another provider, swap it for that provider's module (`llm4s-ollama`, `llm4s-anthropic`, ...), so the OpenAI SDK and
its OkHttp, Jackson and Kotlin standard library stay off the classpath
([#1496](https://github.com/llm4s/llm4s/issues/1496)).

CI builds this project against the library on every pull request (the `Kotlin, Java and framework consumers` job does both), so it does
not drift from the API it demonstrates.
