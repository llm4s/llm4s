# Calling llm4s from Micronaut

A standalone Micronaut 4 application that answers `POST /chat` (and streams the reply at `POST /chat/stream`) through
[`llm4s-micronaut`](../../micronaut), which makes the client and its health check beans. The walk-through, including
the pitfalls, is [docs/guide/micronaut.md](../../../docs/guide/micronaut.md).

It needs JDK 21 or newer and Gradle 8.11 or newer.

## Run it

The build uses `0.1.0-SNAPSHOT`, the code in this checkout, which you publish to your local Maven repository first. The
default provider is a local [Ollama](https://ollama.com) server at `http://localhost:11434`, which needs no key. From
the root of this repository:

```bash
sbt 'set ThisBuild / version := "0.1.0-SNAPSHOT"; publishM2'
ollama pull llama3.2
cd modules/samples/micronaut-java
gradle run
curl -X POST -H 'Content-Type: text/plain' -d 'What is Micronaut, in one sentence?' http://localhost:8080/chat
```

Run `curl` in a second terminal. `-Pllm4sVersion=` builds against a release, from 1.2.0 on, which is the first with
`llm4s-micronaut`.

`gradle build` runs the tests, which use a `FakeLlmClient` or a stub server and need no model and no key. CI
runs it against that snapshot on every pull request, and `scripts/check-framework-guide-snippets.sh` checks that the
guide's snippets are excerpts of this sample.
