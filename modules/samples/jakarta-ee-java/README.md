# Calling llm4s from Jakarta EE and MicroProfile

A Jakarta EE 10 application on Open Liberty that answers `POST /api/chat` (and streams the reply at
`POST /api/chat/stream`) through [`llm4s-java-api`](../../java-api), with the client produced by CDI from
MicroProfile Config and an `llm4s` readiness check at `/health/ready`. The walk-through, including the pitfalls, is
[docs/guide/jakarta-ee.md](../../../docs/guide/jakarta-ee.md).

It needs JDK 21 or newer and Maven 3.9 or newer. Maven downloads Open Liberty itself.

## Run it

The default provider is a local [Ollama](https://ollama.com) server at `http://localhost:11434`, which needs no key.
Against a release:

```bash
ollama pull llama3.2
cd modules/samples/jakarta-ee-java
mvn liberty:dev -Dllm4s.version=1.0.0
curl -X POST -H 'Content-Type: text/plain' -d 'What is Jakarta EE, in one sentence?' http://localhost:9080/api/chat
```

Without `-Dllm4s.version` the build uses `0.1.0-SNAPSHOT`, the code in this checkout, which you publish to your
local Maven repository first. From the root of this repository:

```bash
sbt 'set ThisBuild / version := "0.1.0-SNAPSHOT"; publishM2'
cd modules/samples/jakarta-ee-java
mvn verify -Pit
```

`mvn verify` runs the unit tests, which use a `FakeLlmClient`. `-Pit` also starts Open Liberty with the application
and runs the integration tests against it, with the client calling a stub Ollama server the tests start: no model
and no key. They use ports 9080 and 18434 (`-Dhttp.port=` and `-Dstub.port=` change them). CI runs them against
that snapshot, and `scripts/check-framework-guide-snippets.sh` checks that the guide's snippets are excerpts of this
sample.
