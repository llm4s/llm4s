---
layout: page
title: In-Process Trace Collection
description: "Collect LLM4S traces in the JVM with TraceCollectorTracing and InMemoryTraceStore: query spans, analyse them and test agents deterministically."
search_title: "In-process LLM trace collection in Scala"
nav_order: 2
parent: Monitoring
grand_parent: Production
type: guide
module: llm4s-observability
---

# In-Process Trace Collection
{: .no_toc }

A queryable trace store that runs inside the JVM, for tests and in-process analytics.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

`TraceCollectorTracing` + `InMemoryTraceStore` provide a fully queryable trace store
that runs entirely within the JVM — no external service required. They ship in
`llm4s-observability` (`org.llm4s.trace`, `org.llm4s.trace.store`, `org.llm4s.trace.model`). Recorded spans can be
filtered, paginated, and serialized to JSON.

This is the primary backend for **unit testing** and for **in-process analytics** (latency
breakdowns, cache hit rates, token cost per span kind).

## Quick Start

```scala
import org.llm4s.trace._
import org.llm4s.trace.store._
import org.llm4s.trace.model._

val store  = InMemoryTraceStore()
// apply returns Result[TraceCollectorTracing]; InMemoryTraceStore never fails
val tracer = TraceCollectorTracing(store).getOrElse(sys.error("tracing init failed"))

// give the tracer to the agent: every run it makes is traced
val result = for {
  agent  <- Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
  result <- agent.run("query")
} yield result

// the run's spans, named `custom:graph.run_started`, `custom:graph.task_completed`, ...
val spans = result.map { run =>
  store.queryTraces(TraceQuery.empty).traces
    .map(t => store.getSpans(t.traceId))
    .filter(_.exists(_.attributes.get("run_id").flatMap(_.asString).contains(run.runId.value)))
    .flatten
}
```

An agent run's spans are stored under the run's own trace, not under `tracer.traceId`.
`queryTraces` returns up to 50 traces a page; follow `nextCursor` if the store holds more.

## Querying Traces

`TraceStore.queryTraces` accepts a `TraceQuery` with optional filters and cursor-based
pagination. All filters combine with AND semantics.

```scala
import java.time.Instant

// recent traces
val page = store.queryTraces(
  TraceQuery.withTimeRange(Instant.now.minusSeconds(3600), Instant.now)
)

// by metadata tag (e.g. experiment grouping)
val traceIds = store.searchByMetadata("experiment", "v2")

// combined filter with pagination
val q = TraceQuery(
  startTimeFrom = Some(Instant.now.minusSeconds(3600)),
  metadata      = Map("experiment" -> "v2"),
  limit         = 10
)
val first = store.queryTraces(q)
if (first.hasNext) {
  val second = store.queryTraces(q.copy(cursor = first.nextCursor))
}
```

`TraceCollectorTracing` records failures on individual spans and leaves the trace status at
`SpanStatus.Running`. To find failures, filter the spans for the trace ID you want to inspect.

```scala
val failedSpans = store.getSpans(traceId).filter(_.status.isInstanceOf[SpanStatus.Error])
```

`TraceQuery.withStatus` matches the whole trace status, including the message in `SpanStatus.Error`.
To query by a trace-level failure status, set it with `trace.withStatus(...)` and save the returned trace.

## Span Analytics

Every `Span` carries `startTime`, `endTime`, `kind`, `status`, and typed `attributes`,
making it straightforward to compute aggregates without an external system.

```scala
// `spans` from the Quick Start, unwrapped from its Result
val allSpans = spans.getOrElse(Nil)

// total milliseconds spent in the run's model calls
val llmMs = allSpans
  .filter(_.name == "custom:agent.model_call_completed")
  .flatMap(s => s.endTime.map(e => e.toEpochMilli - s.startTime.toEpochMilli))
  .sum

// prompt tokens across the run
val promptTokens = allSpans
  .filter(_.name == "token_usage_recorded")
  .flatMap(_.attributes.get("prompt_tokens").flatMap(_.asLong))
  .sum

// semantic cache hit rate, from cache events traced to the collector outside an agent run
val cacheSpans = store.getSpans(tracer.traceId).filter(_.kind == SpanKind.Cache)
val hitRate = if (cacheSpans.isEmpty) 0.0
  else cacheSpans.count(
    _.attributes.get("hit").flatMap(_.asBoolean).contains(true)
  ).toDouble / cacheSpans.size
```

## Deterministic Agent Testing

Wire `TraceCollectorTracing` in ScalaTest specs to assert on recorded spans without
mocking external services or parsing console output.

```scala
import org.llm4s.trace.store.{ InMemoryTraceStore, TraceQuery }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.BeforeAndAfterEach

class AgentBehaviourSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  val store  = InMemoryTraceStore()
  val tracer = TraceCollectorTracing(store).getOrElse(fail("tracing init failed"))

  override def afterEach(): Unit = store.clear()

  // built once per spec, with a scripted client and the tracer
  def agent = Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
    .getOrElse(fail("agent build failed"))

  /** One span per graph task the agent's `call-tool` node completed: one per tool call. */
  def runSpans = store.queryTraces(TraceQuery.empty).traces.flatMap(t => store.getSpans(t.traceId))

  def toolCalls = runSpans.filter { s =>
    s.name == "custom:graph.task_completed" &&
    s.attributes.get("nodeId").flatMap(_.asString).exists(_.endsWith("/call-tool"))
  }

  "agent" should "call a tool exactly once" in {
    agent.run("what is 6 * 7?") shouldBe a[Right[_, _]]

    toolCalls should have size 1
  }

  "agent" should "record no failed task on a valid query" in {
    agent.run("hello") shouldBe a[Right[_, _]]

    runSpans.map(_.name) should not contain "custom:graph.task_failed"
  }
}
```

## Composing with External Backends

`TracingComposer.combine()` fans events out to multiple backends simultaneously.
Use this to keep a local in-process snapshot while also forwarding to Langfuse or OpenTelemetry.

```scala
val store     = InMemoryTraceStore()
val collector = TraceCollectorTracing(store).getOrElse(sys.error("tracing init failed"))
// LangfuseConfigLoader reads llm4s.tracing.langfuse whatever TRACING_MODE selects
val langfuse  = LangfuseTracing.from(LangfuseConfigLoader.default().getOrElse(sys.error("bad langfuse config")))

val tracer = TracingComposer.combine(collector, langfuse)
val agent  = Agent.builder("assistant", client).withTools(tools).withTracing(tracer).build()
agent.flatMap(_.run("query"))

// local span queries still work
val graphSpans = store.queryTraces(TraceQuery.empty).traces
  .flatMap(t => store.getSpans(t.traceId))
  .filter(_.name.startsWith("custom:graph."))
```

## Span JSON Round-Trip

`TraceModelJson` serialises and deserialises every span type losslessly via `ujson`.
Use this to write spans to disk, ship them to a custom HTTP endpoint, or reload them
for offline analysis.

```scala
import org.llm4s.trace.model.TraceModelJson._

val json   = span.toJson                      // ujson.Value
val parsed = TraceModelJson.parseSpan(json)   // Result[Span]

parsed match {
  case Right(s)    => println(s.name)
  case Left(error) => println(s"Parse error: ${error.formatted}")
}
```
