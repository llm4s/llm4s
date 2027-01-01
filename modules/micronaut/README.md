# llm4s-micronaut

Micronaut 4 beans for LLM4S (Experimental), in Java over `llm4s-java-api` and configured under `llm4s.*`, in the Spring
Boot starter's spelling.

```kotlin
implementation("org.llm4s:llm4s-micronaut_3:$llm4sVersion")
runtimeOnly("org.llm4s:llm4s-ollama_3:$llm4sVersion") // the providers application.yml names
```

 - `JLlmClient`: the default section of `llm4s.providers`, and each section `@Named` after it.
 - `JEmbeddingClient`, with `llm4s.embeddings.model`, and `JAgent`, with `llm4s.agent.enabled=true`.
 - An `llm4s` entry in `/health` and `/health/readiness`, with `micronaut-management`.
 - Metrics in the application's `MeterRegistry`, with `llm4s-observability-micrometer`.
 - In tests, a `FakeLlmClient` bean answers for every client.

The module's sources are Java because Micronaut's bean definitions are written by a javac annotation processor, which
sees no Scala class. The jar holds the definitions, so an application needs the processor only for its own beans.

See the [guide](../../docs/guide/micronaut.md), and the [sample](../samples/micronaut-java).
