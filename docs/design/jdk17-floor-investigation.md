# Running the Java, Kotlin, and Spring Boot artifacts on JDK 17

- **Issue:** [llm4s#4505](https://github.com/llm4s/llm4s/issues/4505)
- **Date:** 2026-12-31
- **Status:** Investigation (no code, build, or CI changes)

## Question

Can the artifacts that a Java, Kotlin, or Spring Boot user pulls run on JDK 17?

The requested artifact set is:

| sbt / Gradle project | Published Maven artifact (`org.llm4s`) | Notes |
|---|---|---|
| `media` | `llm4s-media_3` | `core` depends on it |
| `core` | `llm4s-core_3` | Frozen (MiMa) |
| `openai` | `llm4s-openai_3` | Frozen (MiMa) |
| `openaiCompatible` | `llm4s-openai-compatible_3` | Frozen (MiMa) |
| `anthropic` | `llm4s-anthropic_3` | Frozen (MiMa) |
| `gemini` | `llm4s-gemini_3` | Frozen (MiMa) |
| `ollama` | `llm4s-ollama_3` | Frozen (MiMa) |
| `voyage` | `llm4s-voyage_3` | Provider module |
| `bedrock` | `llm4s-bedrock_3` | Provider module |
| `jina` | `llm4s-jina_3` | Provider module |
| `jev` | `llm4s-jev_3` | Provider module |
| `cohere` | `llm4s-cohere_3` | Provider module |
| `watsonx` | `llm4s-watsonx_3` | Provider module |
| `perplexity` | `llm4s-perplexity_3` | Provider module |
| `jlama` | `llm4s-jlama_3` | Local inference provider |
| `azureIdentity` | `llm4s-azure-identity_3` | Azure Entra ID auth module |
| `agent` | `llm4s-agent_3` | Frozen (MiMa); depends on Ox |
| `javaApi` | `llm4s-java-api_3` | Depends on `core` and `agent` (providers optional) |
| `springBootStarter` | `llm4s-spring-boot-starter_3` | Depends on `javaApi` (`boot4` subproject is unpublished) |
| `modules/kotlin-api` (Gradle) | `llm4s-kotlin-api` | No `_3` suffix; depends on `llm4s-java-api_3` |

## Recommendation

**No** for the full Java, Kotlin, and Spring Boot artifact set today.

Every Java, Kotlin, and Spring Boot entry point (`llm4s-java-api_3`, `llm4s-spring-boot-starter_3`, and `llm4s-kotlin-api`) depends unconditionally on `llm4s-agent_3`. Three facts drive the decision:

1. **`llm4s-agent_3` is hard-blocked on Ox and Jox JDK 21 bytecode.** `com.softwaremill.ox:core_3:1.0.9` and its transitive dependency `com.softwaremill.jox:channels:1.1.2` are both class-file major version 65 (JDK 21), and `modules/agent/src/main` contains 28 virtual-thread call sites, 5 `Thread.join(Duration)` (JDK 19) call sites, and 4 Ox call sites.
2. **Even below `agent`, there are Java 21 virtual-thread calls in `core`, `openai`, `java-api`, and `kotlin-api`.** In `src/main` across the target modules there are **38** virtual-thread call sites, **5** `Thread.join(Duration)` call sites, and **4** Ox call sites (47 total), plus **91** virtual-thread call sites, **20** `Thread.join(Duration)` call sites, and **1** Ox reference in `src/test`.
3. **The repository explicitly promises virtual-thread behaviour and already rejected a split floor.** [docs/guide/java-threading-and-cancellation.md](../guide/java-threading-and-cancellation.md) documents virtual threads and non-pinning behaviour verified on JDK 21 (checked by `ThreadingModelSpec`), and [docs/reference/v1-scope.md](../reference/v1-scope.md) records the prior rejection in [#1493](https://github.com/llm4s/llm4s/issues/1493).

A narrower **chat-only subset** (`media`, `core`, and every provider module except `jlama`) has only **3** virtual-thread call sites in `src/main` and no Ox dependency. That subset is technically feasible at medium effort, but it does **not** help `java-api`, `spring-boot-starter`, or `kotlin-api` users unless `llm4s-java-api_3` is split into a chat-only artifact without `llm4s-agent_3`.

## What needs JDK 21 today

Only `src/main` sources in the target modules are listed in the table below. Comments were stripped before counting.

| Finding | Where | Count (`src/main`) | Load-bearing? |
|---|---|---|---|
| `Executors.newVirtualThreadPerTaskExecutor()` | [Llm4sHttpClient.scala:1345](../../modules/core/src/main/scala/org/llm4s/http/Llm4sHttpClient.scala) | 1 (`core`) | Yes — core HTTP head-timeout cancellation path (`awaitHead`) |
| `Thread.ofVirtual()` | [ToolExecutor.scala:126](../../modules/core/src/main/scala/org/llm4s/toolapi/ToolExecutor.scala) | 1 (`core`) | Yes — dedicated per-call thread for safe interrupt/timeout handling |
| `Thread.ofVirtual()` | [OpenAIClient.scala:1715](../../modules/openai/src/main/scala/org/llm4s/llmconnect/provider/OpenAIClient.scala) | 1 (`openai`) | Incidental — identity-token file read executor |
| `Thread.ofVirtual()` | `modules/agent/src/main/scala/org/llm4s/agent/graph/` (`EventHub.scala`: 2, `GraphBuilder.scala`: 1, `GraphRuntime.scala`: 4, `InMemoryLiveRelay.scala`: 1, `RelayPublisher.scala`: 3, `RunHandle.scala`: 4) and `service/` (`AgentWorker.scala`: 6, `RunScheduler.scala`: 1, `RunSubmitter.scala`: 2, `WebhookDispatcher.scala`: 4) | 28 (`agent`) | Yes — core run loop, task execution, claim heartbeats, relay, worker, scheduler, and webhook dispatch |
| `Thread.join(Duration)` (JDK 19) | [EventHub.scala:1098](../../modules/agent/src/main/scala/org/llm4s/agent/graph/EventHub.scala), [GraphRuntime.scala:2514](../../modules/agent/src/main/scala/org/llm4s/agent/graph/GraphRuntime.scala), [AgentWorker.scala:203](../../modules/agent/src/main/scala/org/llm4s/agent/service/AgentWorker.scala), [RunScheduler.scala:206](../../modules/agent/src/main/scala/org/llm4s/agent/service/RunScheduler.scala), [WebhookDispatcher.scala:150](../../modules/agent/src/main/scala/org/llm4s/agent/service/WebhookDispatcher.scala) | 5 (`agent`) | No — straightforward to replace with `Thread.join(millis)` (as [ToolExecutor.scala:150](../../modules/core/src/main/scala/org/llm4s/toolapi/ToolExecutor.scala) already does) |
| Ox structured concurrency (`ox.parLimit`, `ox.supervised`, `ox.forkCancellable`, `ox.timeoutOption`) | [GraphBuilder.scala:272](../../modules/agent/src/main/scala/org/llm4s/agent/graph/GraphBuilder.scala), [ToolLoop.scala:3147-3150](../../modules/agent/src/main/scala/org/llm4s/agent/graph/toolloop/ToolLoop.scala) | 4 (`agent`) | Yes — bounded parallel tasks and tool timeouts, plus Ox/Jox JDK 21 bytecode |
| `Thread.ofVirtual()` and `Executors.newThreadPerTaskExecutor(...)` | [AgentStream.scala:39](../../modules/java-api/src/main/scala/org/llm4s/javaapi/AgentStream.scala), [CompletionPublisher.scala:33](../../modules/java-api/src/main/scala/org/llm4s/javaapi/CompletionPublisher.scala), [CompletionStream.scala:127](../../modules/java-api/src/main/scala/org/llm4s/javaapi/CompletionStream.scala), [FacadeAsync.scala:23](../../modules/java-api/src/main/scala/org/llm4s/javaapi/FacadeAsync.scala), [FacadeAsync.scala:30](../../modules/java-api/src/main/scala/org/llm4s/javaapi/FacadeAsync.scala) | 5 (`java-api`) | Yes — default `*Async`, streaming, and `Flow.Publisher` executors documented in the Java guide |
| `Thread.ofVirtual()` | [AgentKt.kt:271](../../modules/kotlin-api/src/main/kotlin/org/llm4s/kotlin/AgentKt.kt), [RagKt.kt:154](../../modules/kotlin-api/src/main/kotlin/org/llm4s/kotlin/RagKt.kt) | 2 (`kotlin-api`) | Incidental — stream-end cleanup thread closing channels on fatal listener failure |
| `jlama-core:0.8.4` + Vector API | [JlamaProvider.scala:33-34](../../modules/providers/jlama/src/main/scala/org/llm4s/llmconnect/provider/JlamaProvider.scala), `project/Dependencies.scala:51` | 0 direct calls in Scala; dependency bytecode major 64 (JDK 20) | Yes for `llm4s-jlama_3` only — not pulled by `java-api` or `spring-boot-starter` |

Modules with **0** Java 21 API hits in `src/main`: `media`, `openai-compatible`, `anthropic`, `gemini`, `ollama`, `voyage`, `bedrock`, `jina`, `jev`, `cohere`, `watsonx`, `perplexity`, `azure-identity`, and `spring-boot-starter`. Note that [Llm4sAutoConfiguration.scala:32](../../modules/spring-boot-starter/src/main/scala/org/llm4s/spring/Llm4sAutoConfiguration.scala) already uses a bounded daemon `ThreadPoolExecutor` rather than virtual threads.

### Checked and not blockers

- **`java.net.http.HttpClient.close()` (Java 21):** [Llm4sHttpClient.scala:1303-1309](../../modules/core/src/main/scala/org/llm4s/http/Llm4sHttpClient.scala) already guards this at runtime with `case c: AutoCloseable => c.close()`. The other `client.close()` / `http.close()` hits found in `jev`, `perplexity`, and `agent` call `Llm4sHttpClient.close()`, and those in `openai` and `anthropic` call their vendor SDK clients.
- **`SequencedCollection`, `SequencedSet`, `SequencedMap`, and other post-17 stdlib additions checked:** 0 matches in target `src/main` aside from the 5 `Thread.join(Duration)` calls listed above (`Math.clamp` in `SearchScores.scala:63` is a private helper; `java.util.HexFormat` in `Hex.scala:8` is Java 17; `ToolExecutor.scala:150` uses the JDK 1.0 `join(long)` overload via `DurationRounding.ceilMillis`).
- **Java 21 language features (pattern matching for switch, record patterns, preview string templates, Foreign Function & Memory API, Vector API in llm4s sources):** 0 matches in target `src/main` (`JAgentStatus.java:115` is a Java 14 switch expression on an enum; `ChatTurn.java:15` is a Java 16 record).

### Separate counts: tests and samples

Tests in the target modules would also need changes (or JDK 21-only test gating) to compile and pass on JDK 17:

- `src/test` virtual-thread calls (91 total): `agent` (63), `core` (15), `java-api` (7), `openai` (1), `openai-compatible` (1), `anthropic` (1), `bedrock` (1), `watsonx` (1), `kotlin-api` (1).
- `src/test` `Thread.join(Duration.of*)` calls (20 total): `agent` (14), `java-api` (3), `openai` (2), `kotlin-api` (1).
- `src/test` Ox references (1 total): `agent` (1).
- `modules/samples` (outside the target artifacts): `src/main` has 4 Ox references; `src/test` has 3 virtual-thread calls.

## Dependencies

Class-file major versions were inspected directly from JARs in the local Coursier cache where present (`52` = Java 8, `53` = Java 9, `55` = Java 11, `61` = Java 17, `64` = Java 20, `65` = Java 21). Versions come from [project/Dependencies.scala](../../project/Dependencies.scala) and [modules/kotlin-api/build.gradle.kts](../../modules/kotlin-api/build.gradle.kts).

| Dependency | Version | Minimum JDK | Evidence |
|---|---|---|---|
| `org.scala-lang:scala3-library_3` | `3.7.1` | 8 | Cached JAR base major `52` |
| `com.lihaoyi:upickle_3` / `upickle-core_3` / `upickle-implicits_3` | `4.4.3` | 8 | Cached JAR base major `52` |
| `com.lihaoyi:ujson_3` | `4.4.3` | 11 | Cached JAR base majors `52`, `55` (5 classes in `ujson/*ToDecimal*` and `MathUtils` are major `55`) |
| `org.slf4j:slf4j-api` | `2.0.17` | 8 (MR 9) | Cached JAR base major `52`; `META-INF/versions/9` major `53` |
| `com.typesafe:config` | `1.4.9` | 8 | Cached JAR base major `52` |
| `com.github.pureconfig:pureconfig-core_3` | `0.17.10` | 8 | Cached JAR base major `52` |
| `com.knuddels:jtokkit` | `1.1.0` | 8 | Cached JAR base major `52` |
| `org.typelevel:cats-core_3` | `2.13.0` | 8 | Cached JAR base major `52` |
| `com.lihaoyi:fansi_3` | `0.5.1` | 8 | Cached JAR base major `52` |
| `com.softwaremill.ox:core_3` | `1.0.9` | **21** | Cached JAR base major `65` (all 413 classes); upstream Ox requires JDK 21 |
| `com.softwaremill.jox:channels` (transitive from Ox) | `1.1.2` | **21** | Cached JAR base major `65` |
| `com.openai:openai-java-core` | `4.69.3` | 8 | Cached JAR base major `52` (32,201 classes); `openai-java-client-okhttp` also `52` |
| `com.anthropic:anthropic-java-core` | `2.65.0` | 8 (MR 9) | Cached JAR base major `52` (12,497 classes); MR `9` major `53` |
| `software.amazon.awssdk:bedrockruntime` / `aws-core` / `sdk-core` | `2.46.14` | 8 | Cached JAR base major `52` |
| `com.azure:azure-identity` | `1.18.7` | 8 | Cached JAR base major `52` |
| `com.github.tjake:jlama-core` | `0.8.4` | **20 / 21** | Cached JAR base major `64` (137 classes); upstream docs require JDK 21 + Vector API flags (`jinjava` `2.7.7` is `49`/`52`, MR `11`; `guava` `33.8.0-jre` is `52`) |
| `org.springframework.boot:spring-boot-*` (Boot 3) | `3.3.6` (CI also tests `3.5.16`) | 17 | Not cached locally; Spring Boot 3.3 system requirements state Java 17+ |
| `org.springframework:spring-webmvc` | `6.1.15` | 17 | Not cached locally; managed by Spring Boot 3.3 (Spring Framework 6.1 requires Java 17+) |
| `org.springframework.boot:spring-boot-health` (Boot 4, provided) | `4.0.8` (CI also tests `4.1.1`) | 17 | Not cached locally; Spring Boot 4.0 requires Java 17+ |
| `org.jetbrains.kotlin:kotlin-stdlib` | `2.0.21` | 8 | Not cached locally; Kotlin 2.0 JVM minimum target is 8 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | `1.9.0` | 8 (MR 9) | Cached JAR base major `52`; `META-INF/versions/9` major `53` |
| `io.projectreactor:reactor-core` (optional neighbor) | `3.8.8` | 8 | Not cached locally; Reactor 3.8 docs state Java 8+ |
| `org.springframework.ai:spring-ai-model` (separate module) | `2.0.0` | 17 | Not cached locally; Spring AI 2.0 (Boot 4) requires Java 17+ |

Only **three** runtime dependencies in the target set exceed JDK 17: `ox-core` (major `65`), its transitive `jox/channels` (major `65`), and `jlama-core` (major `64`, optional provider).

## Bytecode and CI today

- **Build tools:** Scala `3.7.1` (`project/Dependencies.scala:420`), sbt `2.1.2` (`project/build.properties:1`), Gradle `9.9.4` and Kotlin `2.0.21` for `llm4s-kotlin-api` (`.github/workflows/publish-kotlin.yml:119`, `modules/kotlin-api/build.gradle.kts:2`).
- **Bytecode setting:** `Common.javaRelease = "21"` (`project/Dependencies.scala:434`) drives:
  - Scala `-java-output-version 21` (`project/Dependencies.scala:437-438`, `build.sbt:222-223`)
  - Java `javacOptions ++= Seq("--release", javaRelease)` (`build.sbt:226`)
  - Kotlin `JvmTarget.JVM_21` and Java `options.release.set(21)` (`modules/kotlin-api/build.gradle.kts:29-36`)
- **Verified bytecode output:** compiling `core` with `sbt -batch "core/compile"` (on Red Hat OpenJDK `25.0.5`) produced **1,139** `.class` files in `target/out/jvm/scala-3.7.1/llm4s-core/classes`, all at **major version `65` (JDK 21)**, minor version `0`. Spot-checked with `javap -v`:
  - `org/llm4s/toolapi/ToolRegistry.class` (Scala): `major version: 65`
  - `org/llm4s/annotation/Stable.class` (Java): `major version: 65`
- **Automated guards:**
  - `JavaReleaseSpec` in `core`, `agent`, and `java-api` asserts compiled classes are JDK 21 bytecode (and `agent`'s spec asserts `ox.Fork` is JDK 21 bytecode).
  - [scripts/check-doc-support.sh](../../scripts/check-doc-support.sh) enforces that every Scala/Java/Gradle module targets the oldest JDK in `.github/workflows/ci.yml` and that docs match it.
- **CI JDKs:** [.github/workflows/ci.yml:1714](../../.github/workflows/ci.yml) sets `java: [21]`. There is **no** JDK 17 CI leg. `publish-kotlin.yml`, `scala-cli-quickstart.yml`, and `flink-sample.yml` also use JDK `21`. [docs/_data/tested-versions.yml](../../docs/_data/tested-versions.yml) records `jdk_minimum: "21"` and `jdk_ci: ["21"]`.

## JDK 17 compile check

No JDK 17 is installed on this machine (`/usr/lib/jvm` contains only `java-25-openjdk`, OpenJDK `25.0.5`), and `gradle` is not installed locally. However, JDK 25 can compile against the JDK 17 API surface using `-java-output-version 17` (Scala) and `--release 17` (Java).

Each of the 19 sbt target modules was compiled with those two options overridden only on the module under test while leaving its dependencies compiled on JDK 21 (using an isolated `LLM4S_SBT_CACHE` so sbt 2 cached failures could not leak across modules):

| Module | Result with `-java-output-version 17` and `--release 17` |
|---|---|
| `media`, `openaiCompatible`, `anthropic`, `gemini`, `ollama`, `voyage`, `bedrock`, `jina`, `jev`, `cohere`, `watsonx`, `perplexity`, `jlama`, `azureIdentity`, `springBootStarter` | **Compile**, 0 errors (`jlama` still depends on major-64 `jlama-core:0.8.4` bytecode, which JDK 17 cannot load at runtime) |
| `core` | **2 errors**: `Llm4sHttpClient.scala:1345` (`Executors.newVirtualThreadPerTaskExecutor`), `ToolExecutor.scala:126` (`Thread.ofVirtual`) |
| `openai` | **1 error**: `OpenAIClient.scala:1715` (`Thread.ofVirtual`) |
| `javaApi` | **6 errors** (5 call sites): `AgentStream.scala:39`, `CompletionPublisher.scala:33`, `CompletionStream.scala:127`, `FacadeAsync.scala:23` (`Executors.newThreadPerTaskExecutor` and `Thread.ofVirtual` — 2 errors on one line), `FacadeAsync.scala:30` |
| `agent` | **34 errors**: 28 `Thread.ofVirtual`, 5 `Thread.join(Duration)` (`EventHub.scala:1098`, `GraphRuntime.scala:2514`, `AgentWorker.scala:203`, `RunScheduler.scala:206`, `WebhookDispatcher.scala:150`), and 1 cascade error (`GraphBuilder.scala:290`: `Not found: other` after line 283 failed to typecheck) |
| `kotlin-api` (Gradle) | Not compiled (`gradle` is not installed locally) |

This checks compile-time JDK stdlib API usage only. Running the test suites and verifying runtime class loading on a real JDK 17 JVM has **not** been done.

## Cost of a JDK 17 floor

### Path 1: Full Java, Kotlin, and Spring Boot set (including `agent`)

| Item | Work required | Size |
|---|---|---|
| Bytecode flags & guards | Change `Common.javaRelease` (or make it per-project), update `modules/kotlin-api/build.gradle.kts`, update `JavaReleaseSpec` (3 modules), and relax `scripts/check-doc-support.sh` from a single repo-wide floor | Medium |
| Remove or replace Ox in `agent` | Replace `ox.parLimit`, `ox.supervised`, `ox.forkCancellable`, and `ox.timeoutOption` (2 files) and drop `Deps.ox` so major-65 `ox`/`jox` JARs leave `agent`'s classpath | Large |
| Replace or gate virtual threads and `Thread.join(Duration)` in `src/main` | Abstract 38 virtual-thread call sites across `core` (2), `openai` (1), `agent` (28), `java-api` (5), and `kotlin-api` (2), using platform/daemon executors on JDK 17 and optionally virtual threads on JDK 21+ via multi-release JAR or reflective helper; replace the 5 `Thread.join(Duration)` calls in `agent` with `join(millis)` (trivial, does not change the size) | Large |
| Update tests | Update or gate 91 virtual-thread call sites, 20 `Thread.join(Duration.of*)` calls, and 1 Ox reference across target `src/test` suites, plus `ThreadingModelSpec` assertions about virtual threads | Medium–Large |
| CI leg | Add a JDK 17 compile/test matrix leg in `ci.yml` and `publish-kotlin.yml`, and verify `sbt` 2.1.2 and Gradle 9.9.4 run cleanly on JDK 17 | Medium |
| Docs & user promise | Rewrite [docs/guide/java-threading-and-cancellation.md](../guide/java-threading-and-cancellation.md) and JDK statements in `v1-scope.md`, `java.md`, `spring-boot.md`, `kotlin.md`, and `comparison.md` | Medium |
| **Total (Path 1)** | | **Large** |

**Cost to JDK 21 users:** virtual threads would no longer be the guaranteed default without maintaining two runtime paths (for example, a multi-release JAR or an opt-in JDK 21 executor). The cancellation and non-pinning semantics currently tested in `ThreadingModelSpec` would diverge between JDK 17 and JDK 21.

### Path 2: Chat-only subset (`media`, `core`, non-`jlama` providers only)

- Replace/gate **3** `src/main` virtual-thread calls (`core`: 2, `openai`: 1) and **20** `src/test` calls (`core`: 15, providers: 5).
- No dependency downgrades required (`jlama` stays JDK 21).
- Still needs per-project `javaRelease`, relaxed `check-doc-support.sh`, a JDK 17 CI leg, and updated docs.
- **Total (Path 2):** **Medium**, but **does not unblock** `llm4s-java-api_3`, `llm4s-spring-boot-starter_3`, or `llm4s-kotlin-api` without a separate **Large** split of `java-api` into chat-only and agent artifacts.

## If maintainers decide to proceed anyway

No follow-up issues are filed by this investigation. If maintainers choose to support JDK 17 (either path), the work breaks down into these issues:

1. Decide the scope: full Java/Kotlin/Spring chain (remove Ox from `agent`) vs. chat-only subset (plus optional split of `llm4s-java-api_3`).
2. Add a small JDK-portable thread factory / executor abstraction (platform daemon threads on 17, virtual threads on 21+ via multi-release JAR or runtime dispatch) and migrate `core`, `openai`, `java-api`, and `kotlin-api` (and `agent` if in scope).
3. Replace `ox.parLimit`, `ox.supervised`, `ox.forkCancellable`, and `ox.timeoutOption` in `modules/agent` and drop `Deps.ox` from `agent` (if `agent` is in scope).
4. Split `Common.javaRelease` per module (keeping `llm4s-jlama_3` and non-target modules on 21 if desired), update `JavaReleaseSpec`, and update `scripts/check-doc-support.sh` to support per-artifact floors.
5. Add a JDK 17 CI job for the targeted modules (sbt and Gradle) and verify cancellation/timeout behaviour on JDK 17.
6. Update `docs/guide/java-threading-and-cancellation.md`, `docs/reference/v1-scope.md`, `docs/guide/comparison.md`, and the Java/Kotlin/Spring guides to document JDK 17 vs. JDK 21 behaviour accurately.

## What could not be verified

- Running the test suites and verifying runtime class loading on a real JDK 17 JVM (no JDK 17 is installed locally; only the compile-time `-java-output-version 17` / `--release 17` check was run on OpenJDK `25.0.5`).
- Compiling `modules/kotlin-api` against JDK 17 (`gradle` is not installed locally).
- Class-file major versions of dependencies not present in the local Coursier cache (`spring-boot-*`, `spring-webmvc`, `spring-ai-model`, `kotlin-stdlib`, `reactor-core`); their minimums above come from upstream documentation/system requirements.
- Exact `samples/main` Java pattern check beyond the 4 Ox references (samples are outside the target artifact set).
