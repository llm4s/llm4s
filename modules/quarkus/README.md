# quarkus-llm4s

The Quarkus extension for llm4s ([#2280](https://github.com/llm4s/llm4s/issues/2280)): `JLlmClient` and
`JEmbeddingClient` beans configured in `application.properties`, checked when the application is built, with a
readiness check, a local Dev UI prompt form and, with Micrometer, metrics. The guide is
[docs/guide/quarkus.md](../../docs/guide/quarkus.md). The sample is [modules/samples/quarkus-java](../samples/quarkus-java).

Built and tested against Quarkus 3.40.1, JVM mode only. Not yet published.

| Module | Artifact | What it holds |
|---|---|---|
| `runtime` | `org.llm4s:quarkus-llm4s` | the recorder that builds the clients, the readiness check, `Llm4sHealthConfig`, the Micrometer metrics producer |
| `deployment` | `org.llm4s:quarkus-llm4s-deployment` | the build steps: the configuration check, the beans, the health and metrics registration; the tests |

The configuration is read and checked through `org.llm4s.javaapi.FrameworkConfig` in `llm4s-java-api` (Scala, tested
by `FrameworkConfigSpec`), so the Maven build holds Quarkus code only.

## Build and test

A Quarkus extension is built by Maven with Quarkus's own plugins, not by sbt. It consumes the llm4s modules from the
local Maven repository, so publish them first. From the root of the repository:

```bash
sbt 'set ThisBuild / version := "0.1.0-SNAPSHOT"; publishM2'
cd modules/quarkus
mvn install
```

The default suite uses `QuarkusExtensionTest` and `QuarkusDevModeTest` applications with `llm4s-ollama` and a stub
Ollama server on a loopback port.
CI's `Kotlin, Java and framework consumers` job runs that suite, then builds and tests the sample against the extension.
The same job runs the Ollama Dev Services tests nightly and on manual CI runs with `tier=ollama` or `tier=all`.
One test pulls a small model and checks a completion and readiness against a real Ollama container. The other
checks that a stalled model pull times out. Pull requests skip these downloads. To run both tests locally,
start Docker or Podman and run this from `modules/quarkus` after publishing the llm4s modules:

```bash
mvn -Dllm4s.test.ollama-dev-services=true -Dtest=OllamaDevServicesTest,OllamaDevServicesTimeoutTest -Dsurefire.failIfNoSpecifiedTests=false test
```

If the first image download times out, run `docker pull ollama/ollama:0.13.5` and retry the test.
