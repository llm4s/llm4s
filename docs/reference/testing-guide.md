---
layout: page
title: Contributor Testing Guide
description: "How contributors write, run and reason about tests in LLM4S: unit, integration and end-to-end tests, directory structure and effective test design."
nav_order: 3
parent: Contribute
permalink: /contribute/testing-guide
redirect_from:
  - /reference/testing-guide
  - /reference/testing-guide.html
type: project
---

# Contributor Testing Guide

For testing an application built on LLM4S, see [Testing LLM Code](../guide/testing-with-the-testkit) in the user guide.

This guide explains **how contributors should write, run, and reason about tests in LLM4S**. It is intended for contributors adding new features, fixing bugs, or refactoring existing code.

> This guide focuses on *test design and contributor practices*. For coverage tooling, thresholds, and CI enforcement, see the [Test Coverage (scoverage)](test-coverage) guide.

---

## 1. Scope and Philosophy

This document describes **testing expectations for contributors**. It does **not** define coverage thresholds, sbt configuration, or CI enforcement.

## 2. Testing Philosophy in LLM4S

LLM4S prioritizes:

* **Determinism** – tests must be repeatable and not depend on external LLM APIs
* **Fast feedback** – unit tests should run quickly during development
* **Clear intent** – tests should document *expected behavior*, not implementation details
* **Layered confidence** – different test types exist for different guarantees

---

## 3. Types of Tests

### Unit Tests

**Purpose:** Verify small, isolated pieces of logic

* No network calls
* No real LLM providers
* Use mocks or fakes for providers
* Fast (< milliseconds per test)

**Typical use cases:**

* Prompt construction
* Request/response parsing
* Configuration handling
* Error mapping and retries

### Integration Tests

**Purpose:** Validate interaction between multiple components

* May involve provider abstractions
* Still deterministic
* Often use mocked HTTP or in-memory providers

**Typical use cases:**

* End-to-end request pipelines
* Streaming response handling
* Async workflows

### E2E Tests (Limited)

**Purpose:** Sanity-check real-world behavior

* Used sparingly
* May require environment variables
* Not required for most PRs

> Contributors are **not expected** to add new E2E tests unless explicitly requested by maintainers.

---

## 4. Test Directory Structure

Tests generally mirror the source layout:

```
llm4s/
  modules/
    <module-name>/
      src/
        main/
          scala/
            <package>/
              ...
        test/
          scala/
            <package>/*Spec.scala
```

Conventions:

* Use `*Spec.scala` or `*Test.scala` suffix (prefer `*Spec.scala` for new tests)
* One primary behavior per spec file
* Group related tests using the ScalaTest styles used in this project: `AnyFlatSpec` with `'ClassName' should 'behavior'` / `it should 'behavior'`, and `AnyFunSuite` with `test("behavior") { ... }` blocks

---

## 5. Writing Effective Tests

### Prefer Behavior Over Implementation

Good:

* "returns a structured error when provider times out"

Avoid:

* "calls method X before method Y"

### Keep Tests Focused

* One assertion intent per test
* Avoid large, multi-purpose tests

### Use `Result[A]` for Assertions

LLM4S uses `Result[A]` (an alias for `Either[LLMError, A]`) for error handling. When testing functions that return `Result`:

```scala
result shouldBe Right(expected)           // Success case
result shouldBe a[Left[_, _]]             // Failure case
result.left.value shouldBe a[SomeError]   // Specific error type
```

### Name Tests Clearly

Test names should read like documentation:

```
"fails fast when API key is missing"
```

---

## 6. Mocking LLM Providers

**Never call real LLM APIs in unit or integration tests.**

Recommended approaches:

* Fake provider implementations
* Stubbed responses with fixed outputs
* Deterministic streaming sequences

Mocked providers should:

* Return predictable tokens
* Simulate error cases (timeouts, invalid responses)
* Be cheap to construct

---

## 7. Testing Async and Streaming Code

When testing async logic:

* Await results explicitly
* Avoid sleeps or timing-based assertions
* Prefer futures/promises that complete deterministically

For streaming responses:

* Collect emitted tokens
* Assert on sequence and completion
* Test cancellation and early termination

---

## 8. Running Tests Locally

The project provides a handful of sbt commands that contributors use frequently. The table below summarizes the most common ones and when to use them.

| Task                       | Command                     | When to use it                                                 |
|----------------------------|-----------------------------|----------------------------------------------------------------|
| Compile (current version)  | `sbt compile`               | Quick compile during development or before starting tests      |
| Run tests for a module     | `sbt core/test`             | Execute tests only in a specific sub‑module, e.g. `core`       |
| Run all tests              | `sbt test`                  | Default; runs tests for the current Scala version              |
| Full CI‑like pipeline      | `sbt buildAll`              | Compiles and tests every aggregated module for the current build |
| Format code                | `sbt scalafmtAll`           | Apply project‑wide formatting (required before PRs)            |
| Run an integration tier    | `sbt testIntegration`       | Suites in `modules/it` that need a real service — see section 9 |
| Run the performance tier   | `sbt testPerformance`       | Tests tagged `PerformanceTest` (scaling checks) — see below    |
| Run what Windows CI runs   | `sbt testPlatform`          | Only the platform-sensitive tests — see below                  |

### Using the table

* **Single-module work:** run `sbt <module>/test` while iterating on that code.
* **Scala compatibility:** the current supported build is Scala 3.7.1.
* **CI sanity check:** `buildAll` mirrors the local compile/test pipeline and is handy when touching many modules.
* **Formatting:** `scalafmtAll` is cheap and keeps your changes tidy; the pre‑commit hook runs it automatically.

The following commands are still handy in day‑to‑day development:

```bash
sbt "testOnly *MySpec"   # run one suite
sbt ~test                # continuous feedback as you code
```

### Performance tests (`sbt testPerformance`)

Some tests check how an operation's cost grows with its input rather than what it returns: that
`Redaction.redact`, a guardrail's PII pattern or the error mapper's status patterns take linear
time on adversarial input, never quadratic (a ReDoS). They use
`org.llm4s.testutil.LinearTime.assertLinear`, which compares the thread CPU time of an input with
that of one four times its size; its Scaladoc explains the noise model.

Such a test is tagged `PerformanceTest` (`org.llm4s.testutil.PerformanceTest`):

```scala
import org.llm4s.testutil.{ LinearTime, PerformanceTest }

it should "read values in time linear in the input" taggedAs PerformanceTest in {
  LinearTime.assertLinear("unit", build(2500), build(10000))(Redaction.redact(_))
}
```

`sbt test` and the coverage run exclude the tag: an algorithm's growth is the same on every
platform, so running these tests on Windows and under coverage instrumentation multiplied their
cost - most of each CI test job's time - without adding a signal. `sbt testPerformance` runs only
the tagged tests, in the modules that have them (`performanceTestProjects` in `build.sbt`: core, agent and rag-core;
`scripts/check-performance-tests.sh` fails Quick Checks when a test elsewhere uses the tag); CI runs it in the ubuntu-only `Performance tests` job, in parallel with
the other test jobs, on a pull request whose change reaches core's, agent's or rag-core's tests, or that changes the build
(`scripts/ci-changes.sh`), and in CI's nightly run on main. `sbt "testPerformanceOnly agent"` runs only the named
projects' tagged tests, as that job does for the ones a pull request reaches.
`sbt "core/testOnly *RedactionShapesSpec"` runs a whole suite, tagged tests included: the
exclusion applies to `test`, not to a suite named explicitly.

Each spec whose scaling tests are tagged keeps one ordinary test that pushes a single ~1 MB
worst-case input through the same operation under a generous wall-clock hang guard
(`LinearTime.timed(label, hangGuard = ...)`), so `sbt test` still fails on a catastrophic
regression without a bound tight enough to flake on a slow runner.

### Platform tests (`sbt testPlatform`)

On Linux, CI runs every module's tests once: in its coverage leg, or in `Test (other modules)` for the
modules no leg measures. The `Test (Windows)` job runs `sbt testPlatform`: only the tests of
behaviour that differs between platforms, because pure JVM logic runs on the same JVM on both and a
second run of it on Windows cost some 15 minutes a pull request without adding a signal. What
differs: file paths, separators, permissions and links; deleting or moving a file that is still open
(Windows refuses); spawning a process and how its arguments are parsed; SQLite files and their locks;
line endings written to a file; temporary files; the user's home and the environment.

`project/PlatformTests.scala` lists those tests in two ways:

* `wholeModules` - modules whose job is platform-facing (the workspace runner and client, the
  filesystem and shell tools, the SQLite stores, speech's external processes, rag's and image's file
  handling). Every suite in them runs, so a new suite there needs no decision.
* `suites` - the platform-facing suites of modules that are otherwise pure logic, by name or glob
  (`"agent" -> Seq("org.llm4s.assistant.*")`). `sbt testPlatform` fails when a name matches no suite,
  so a renamed suite cannot drop out silently.

`sbt "testPlatform rag core"` runs only the named projects' entries. On a pull request the Windows job
passes the listed projects that its platform-sensitive files (a whole module's files, a listed
source, a named suite) reach in the project graph, so a rag change runs rag's suites and those of
the listed projects that depend on rag, not the workspace's, speech's or image's. The nightly run
and a build-file change run every entry.

**The rule:** a test of platform-sensitive behaviour must run on Windows - put it in a whole module,
or add its suite to `suites`. `scripts/check-platform-tests.sh`, in Quick Checks, enforces it for
code: a main source that calls a platform-sensitive API (`ProcessBuilder`, `File.separator`,
`Files.delete`, `createTempFile`, `jdbc:sqlite`, `System.lineSeparator`, `os.name`, ...; the script's
`PATTERN`) outside the whole modules must be listed in `scripts/platform-sensitive-sources.txt` with
the suite that tests it, and a test that checks which OS it runs on must itself run on Windows.

> **Scala version note:** LLM4S currently builds on Scala 3.7.1. Historical design notes may mention older cross-building plans, but contributors should follow the current `build.sbt` and CI matrix.

---

## 9. Integration Test Tiers (`modules/it`)

Suites that need something the machine may not have - a database, a container image, a local
model server, a paid API key - live in `modules/it`, not in the module they exercise. That
module is deliberately outside the default `sbt test` dependency-free tier, so each suite has
to say which tier does run it.

**A suite declares its tier by annotating the class**, with exactly one tag from
`org.llm4s.it.tags`:

| Tag | Needs | Command | CI |
|---|---|---|---|
| `@Local` | nothing external | `sbt test` | every PR |
| `@Docker` | Postgres/pgvector, Qdrant or Neo4j | `sbt testIntegration` | every PR (service containers) |
| `@Workspace` | Docker + a built `workspace-runner` image | `sbt testWorkspace` | pushes to `main`, PRs that change the workspace, and manual `workflow_dispatch` with `tier=workspace` |
| `@McpReference` | the MCP reference server at `MCP_SERVER_URL` | `sbt testMcpReference` | pushes to `main`, pull requests that change what it exercises, and manual `workflow_dispatch` with `tier=mcp-reference` (a container started in a CI step) |
| `@Ollama` | a local Ollama with `qwen2.5:0.5b` pulled | `sbt testOllama` | pushes to `main` and manual `workflow_dispatch` with `tier=ollama` (the `ollama/ollama` image as a service container) |
| `@Cloud` | live provider API keys (real money) | `sbt testSmoke` | manual `workflow_dispatch` with `tier=cloud-smoke` |

```scala
import org.llm4s.it.tags.Docker

@Docker
class PgVectorStoreSpec extends AnyWordSpec with Matchers {
```

Tiers are tags rather than name patterns in a `testOnly` argument because a name pattern
fails silently: a suite matching no pattern is run by nothing and reports nothing. `sbt
it/itTierCheck` - run in CI before `modules/it`'s tests, in `Test (other modules)` and every tier - fails the build when a suite declares no tier
or more than one.

### Service groups and the search tag

`modules/it`'s suites run in one forked JVM per service group (`project/ItGroups.scala`): Elasticsearch, OpenSearch,
the agent's and memory's Postgres suites, rag's and the vector stores' pgvector suites, and the rest. With
`LLM4S_TEST_FORKS=5`, as Integration Tests sets, the groups run side by side; inside a group the suites still run one
after another. A new suite that shares Postgres tables with another group's suites belongs in that group.

A `@Docker` suite that needs Elasticsearch or OpenSearch also carries `@SearchEngines` (not a tier). On a pull request
whose change reaches neither `llm4s-vectorstore-elasticsearch` nor `llm4s-rag-testkit` and touches no `modules/it` file
those suites could use, CI starts neither service and leaves the tagged suites out. `it/itTierCheck` fails a suite that
reads `ELASTICSEARCH_TEST_URL` or `OPENSEARCH_TEST_URL` without the tag.

### Skipping is a local convenience, not a CI outcome

A suite whose dependency is missing cancels its tests, which ScalaTest reports as skipped.
That is right on a laptop and wrong in the CI job that exists to provide that dependency:
there, a skip is indistinguishable from a pass.

So each tier's CI job sets `LLM4S_IT_STRICT=true`, and `Tier.require` turns "not available"
into a failure instead of a cancellation:

```scala
import org.llm4s.it.Tier

Tier.require(pgUrl.isDefined, "PGVECTOR_TEST_URL not set")
```

Use `Tier.require` in place of `assume(...)` for anything the tier's job is meant to supply.
It is also worth running strictly by hand once the services are up locally, to confirm a suite
really executes:

```bash
docker run -d -p 5432:5432 -e POSTGRES_PASSWORD=postgres pgvector/pgvector:pg16
docker run -d -p 6333:6333 qdrant/qdrant
docker run -d -p 9200:9200 -e discovery.type=single-node -e xpack.security.enabled=false docker.elastic.co/elasticsearch/elasticsearch:8.15.3
docker run -d -p 9201:9200 -e discovery.type=single-node -e DISABLE_SECURITY_PLUGIN=true -e DISABLE_INSTALL_DEMO_CONFIG=true opensearchproject/opensearch:2.19.1
docker run -d -p 6379:6379 redis/redis-stack-server:7.4.0-v8
docker run -d -p 6380:6379 valkey/valkey-bundle:9.0.6
docker run -d -p 9092:9092 apache/kafka:3.9.1
docker run -d -p 7687:7687 -e NEO4J_AUTH=neo4j/llm4stest neo4j:5

export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
export PGVECTOR_USER=postgres PGVECTOR_PASSWORD=postgres
export PGVECTOR_TEST_USER=postgres PGVECTOR_TEST_PASSWORD=postgres
export POSTGRES_TEST_ENABLED=true POSTGRES_PASSWORD=postgres
export QDRANT_TEST_URL=http://localhost:6333
export ELASTICSEARCH_TEST_URL=http://localhost:9200
export OPENSEARCH_TEST_URL=http://localhost:9201
export REDIS_TEST_URL=redis://localhost:6379 VALKEY_TEST_URL=redis://localhost:6380
export KAFKA_TEST_BOOTSTRAP=localhost:9092
export NEO4J_URI=bolt://localhost:7687 NEO4J_USER=neo4j NEO4J_PASSWORD=llm4stest
export LLM4S_IT_STRICT=true

sbt testIntegration
```

The `@McpReference` tier runs the MCP client against the official MCP reference server
(`@modelcontextprotocol/server-everything`, pinned with its whole dependency tree in
`modules/it/mcp-reference-server/`). Starting it pulls the `node` image from Docker Hub and the
server from npm, so CI runs this tier on pushes to `main`, on manual `workflow_dispatch`
(`gh workflow run ci.yml --ref <branch> -f tier=mcp-reference`) and on the pull requests that change what it exercises
(`modules/mcp` main sources, the agent's tool-schema checks in `org.llm4s.agent.graph.tool`, the suite and the pinned
server; `MCP_REFERENCE` in `scripts/ci-changes.sh`), rather than on every PR, where an outage of either service would
fail unrelated changes:

```bash
docker run -d -p 3001:3001 -v "$PWD/modules/it/mcp-reference-server:/src:ro" \
  node:22-alpine@sha256:0a7108bf6c7bf5de370ffb1a3ed6be93d405b43ff159f681a8d18c0e2bc2e402 sh /src/run.sh

export MCP_SERVER_URL=http://localhost:3001/mcp
export LLM4S_IT_STRICT=true

sbt testMcpReference
```

### A2A clients llm4s did not write

The A2A server's own specs write both sides of the protocol, so a misreading that both sides share passes them.
`.github/workflows/a2a-clients.yml` runs the A2A JavaScript SDK and Google ADK against the example service's A2A routes,
over a scripted agent: no model and no key. It needs npm and PyPI, so it runs every night, on the pull requests that
change the A2A code and on manual `workflow_dispatch`, and it is not one of the tiers above. Both clients are pinned with
their whole dependency trees in `modules/deploy-service/a2a-clients/`; `A2aClientsServer`'s ScalaDoc has the commands to
run them locally.

---

## 10. Tests in CI

* All PRs must pass the full test suite
* Flaky tests will be rejected
* Avoid tests that depend on:

  * Network
  * Time
  * Randomness (unless seeded)

If your test fails in CI but not locally, it is usually a **non-determinism issue**.

The jobs of `.github/workflows/ci.yml` start together once the few-second `Changes` job has decided what a pull
request needs; none waits for another. `Quick Checks` (formatting, scalafix, compile and the build's policy checks)
runs beside the four `Code Coverage (<leg>)` jobs, which run each measured module's tests, `Test (other modules)`,
which runs the tests of the modules no leg measures (each module's tests run in exactly one of them,
`scripts/check-coverage-legs.sh`), `Test (Windows)`, `Performance tests` and the rest, and `All Tests Pass`, the check a
merge needs, waits for all of them. Coverage floors are enforced per module in the coverage legs; see
[Test Coverage](test-coverage#what-ci-runs).

Not every event runs every job. A draft pull request runs none, and `All Tests Pass` fails it: mark it ready. On a pull
request the `Changes` job (`scripts/ci-changes.sh`, which lists the paths behind each decision) skips what the change
cannot affect: the coverage legs and `Test (other modules)` need a change to code (anything but docs/, the top-level
markdown, other workflows and scripts/), `Test (Windows)` a change to what `PlatformTests` runs, `Integration Tests`
a change to modules/it or a module its `@Docker` suites reach, the consumer and Spring jobs a change to the Java,
Kotlin, Spring or Quarkus modules or what they build on, and `Performance tests` a change to core, agent, rag-core or what they build on.
Each coverage leg then tests only the modules the change reaches over the project graph (`.github/ci-graph.json`,
`sbt generateCiGraph`): a module whose main code changed and everything that depends on it, a module whose tests
changed and those whose tests depend on its tests (`test->test`), and a leg with none is left out; the `Changes` log
says why each module was selected. A merge group selects the same way, by its diff against main. A change to a build
file (build.sbt, project/, ci.yml, ...), a path in no module, or the `ci:full` label on the pull request (add it, then
push) runs everything, as do a push to main, the nightly run, a manual run and a release. A change with docs and only
some modules selected also runs `Docs tests`. A docs-only change runs Quick Checks,
`ScalaDoc` and `Docs tests`: the suites that read docs/, which carry the class annotation `@org.llm4s.tags.DocsSpec`
and run with `sbt testDocs`. A suite that reads docs/ must carry it: `scripts/check-docs-tests.sh` (Quick Checks) fails
otherwise, and a module with tagged suites joins `docsTestProjects` in build.sbt.
A push to main runs what main's own results need - Quick Checks, the coverage legs (Codecov compares pull requests
with main), the other modules' tests and the integration tiers - and leaves `Test (Windows)`, `Performance tests`,
`ScalaDoc` and the consumer and Spring jobs, which each pull request already ran, to a nightly run of the whole
workflow on main. To run every job on a branch, dispatch it: `gh workflow run ci.yml --ref <branch> -f tier=none`.
The agent coverage leg and `Test (other modules)` restore the target directories the nightly run saved
(`compiled-v1-<kind>` caches; compiled-cache.yml keeps one per kind), so they recompile only what changed since.

---

## 11. When to Add or Update Tests

You should add or update tests when:

* Fixing a bug
* Adding a new feature
* Changing public behavior
* Refactoring critical logic

You usually do **not** need new tests for:

* Documentation-only changes
* Pure formatting or refactors with no behavior change

---

## 12. Getting Help

If you're unsure how to test something:

* Ask in the issue or PR
* Mention maintainers
* Look for similar tests in the codebase

Clear tests help reviewers help you faster.

---

*This document is contributor-focused and intentionally practical. Suggestions for improvement are welcome.*
