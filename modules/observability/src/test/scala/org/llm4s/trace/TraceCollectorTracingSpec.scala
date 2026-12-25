package org.llm4s.trace

import org.llm4s.types.ProviderModelTypes.ModelName
import cats.Id
import org.llm4s.llmconnect.model.{ AssistantMessage, TokenUsage, ToolCallId, UsageSummary, UserMessage }
import org.llm4s.trace.model.{ SpanKind, SpanStatus, TraceId }
import org.llm4s.trace.store.InMemoryTraceStore
import org.scalatest.{ BeforeAndAfterEach, LoneElement }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.duration.*

class TraceCollectorTracingSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach with LoneElement {

  private var store: InMemoryTraceStore            = _
  private var collector: TraceCollectorTracing[Id] = _

  override def beforeEach(): Unit = {
    store = InMemoryTraceStore()
    collector = TraceCollectorTracing(store).getOrElse(fail("could not create TraceCollectorTracing"))
  }

  "TraceCollectorTracing" should "keep a placed event's trace, span, parent and start (design 4.58)" in {
    val trace  = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
    val run    = trace.spanFor("run")
    val start  = java.time.Instant.parse("2026-10-21T10:00:00Z")
    val end    = start.plusSeconds(2)
    val placed = TraceSpan(run.spanFor("tool"), Some(run), start)
    collector.traceEvent(TraceEvent.CustomEvent("agent.tool_executed", ujson.Obj(), end, Some(placed))) shouldBe Right(
      ()
    )
    collector.traceEvent(
      TraceEvent.AgentRunEnded(
        "t",
        "r",
        "a",
        TraceEvent.RunStatus.Completed,
        Nil,
        org.llm4s.llmconnect.model.UsageSummary(),
        end,
        span = Some(TraceSpan(run, None, start))
      )
    ) shouldBe Right(())

    store.getSpans(collector.traceId) shouldBe empty
    val spans = store.getSpans(org.llm4s.trace.model.TraceId(trace.traceId)).map(s => s.spanId.value -> s).toMap
    spans.keySet shouldBe Set(run.spanId, placed.context.spanId)
    val tool = spans(placed.context.spanId)
    tool.parentSpanId.map(_.value) shouldBe Some(run.spanId)
    tool.startTime shouldBe start
    tool.endTime shouldBe Some(end)
    spans(run.spanId).parentSpanId shouldBe None

    // the placed trace is registered, with the root run as its root span, so it can be found and deleted
    val registered =
      store.getTrace(org.llm4s.trace.model.TraceId(trace.traceId)).getOrElse(fail("trace not registered"))
    registered.rootSpanId.map(_.value) shouldBe Some(run.spanId)
    registered.startTime shouldBe start
    store.getTrace(collector.traceId) should not be empty
  }

  it should "start a placed trace at its earliest start, and at its root's, whatever order the events arrive in" in {
    val trace = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
    val run   = trace.spanFor("run")
    val t0    = java.time.Instant.parse("2026-10-21T10:00:00Z")
    def event(key: String, start: java.time.Instant) =
      TraceEvent.CustomEvent(key, ujson.Obj(), start, Some(TraceSpan(run.spanFor(key), Some(run), start)))
    def stored = store.getTrace(org.llm4s.trace.model.TraceId(trace.traceId)).getOrElse(fail("trace not registered"))

    collector.traceEvent(event("late", t0.plusSeconds(5))) shouldBe Right(())
    stored.startTime shouldBe t0.plusSeconds(5)
    collector.traceEvent(event("earlier", t0.plusSeconds(2))) shouldBe Right(())
    stored.startTime shouldBe t0.plusSeconds(2)
    collector.traceEvent(event("later", t0.plusSeconds(9))) shouldBe Right(())
    stored.startTime shouldBe t0.plusSeconds(2)
    // the run's own span, traced last, is the root and sets the start
    collector.traceEvent(
      TraceEvent.AgentRunEnded(
        "t",
        "r",
        "a",
        TraceEvent.RunStatus.Completed,
        Nil,
        org.llm4s.llmconnect.model.UsageSummary(),
        t0.plusSeconds(10),
        span = Some(TraceSpan(run, None, t0))
      )
    ) shouldBe Right(())
    stored.startTime shouldBe t0
    stored.rootSpanId.map(_.value) shouldBe Some(run.spanId)
  }

  it should "register a placed trace again after a failed registration" in {
    import scala.util.{ Failure, Success, Try }
    val inner = InMemoryTraceStore()
    var down  = false
    val flaky = new org.llm4s.trace.store.TraceStore[Try] {
      private def guarded[A](a: => A): Try[A] = if (down) Failure(new RuntimeException("down")) else Success(a)
      def saveTrace(trace: org.llm4s.trace.model.Trace)        = guarded(inner.saveTrace(trace))
      def getTrace(id: org.llm4s.trace.model.TraceId)          = guarded(inner.getTrace(id))
      def saveSpan(span: org.llm4s.trace.model.Span)           = Success(inner.saveSpan(span))
      def getSpans(id: org.llm4s.trace.model.TraceId)          = Success(inner.getSpans(id))
      def queryTraces(query: org.llm4s.trace.store.TraceQuery) = Success(inner.queryTraces(query))
      def searchByMetadata(key: String, value: String)         = Success(inner.searchByMetadata(key, value))
      def deleteTrace(id: org.llm4s.trace.model.TraceId)       = Success(inner.deleteTrace(id))
      def clear()                                              = Success(inner.clear())
    }
    val tracing = TraceCollectorTracing(flaky).getOrElse(fail("could not create the collector"))
    val trace   = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
    val at      = java.time.Instant.parse("2026-10-21T10:00:00Z")
    def placed(key: String) =
      TraceEvent.CustomEvent(key, ujson.Obj(), at, Some(TraceSpan(trace.spanFor(key), Some(trace), at)))

    down = true
    tracing.traceEvent(placed("a")).isLeft shouldBe true
    down = false
    tracing.traceEvent(placed("b")) shouldBe Right(())
    inner.getTrace(org.llm4s.trace.model.TraceId(trace.traceId)) should not be empty
  }

  private def placedAt = java.time.Instant.parse("2026-10-21T10:00:00Z")

  // a non-root placed event in trace number `i`; `key` names its span
  private def placedIn(i: Int, key: String): TraceEvent = {
    val trace = TraceContext(f"$i%032x", "00f067aa0ba902b7")
    TraceEvent.CustomEvent(key, ujson.Obj(), placedAt, Some(TraceSpan(trace.spanFor(key), Some(trace), placedAt)))
  }
  private def traceIdOf(i: Int): TraceId = TraceId(f"$i%032x")

  it should "remember at most maxPlacedTraces placed traces (#3998)" in {
    val bounded = new TraceCollectorTracing[Id](store, None, 3)
    (1 to 10).foreach(i => bounded.traceEvent(placedIn(i, s"e$i")) shouldBe Right(()))
    bounded.placedTraceCount shouldBe 3
    (1 to 10).foreach(i => store.getTrace(traceIdOf(i)) should not be empty)
  }

  it should "register a placed trace again once the collector has dropped it after the store lost it (#3998)" in {
    val bounded = new TraceCollectorTracing[Id](store, None, 2)
    bounded.traceEvent(placedIn(1, "first")) shouldBe Right(())
    store.getTrace(traceIdOf(1)) should not be empty
    store.deleteTrace(traceIdOf(1)) shouldBe true

    // traces 2 and 3 push trace 1 out of the collector's memory, so its next event reads the store again
    bounded.traceEvent(placedIn(2, "second")) shouldBe Right(())
    bounded.traceEvent(placedIn(3, "third")) shouldBe Right(())
    bounded.traceEvent(placedIn(1, "again")) shouldBe Right(())

    store.getTrace(traceIdOf(1)) should not be empty
  }

  it should "convert ToolExecuted event to ToolCall span" in {
    val event = TraceEvent.ToolExecuted("test-tool", ToolCallId("input").asString, "output", 100.millis, true)
    collector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    val span = spans.head
    span.kind shouldBe SpanKind.ToolCall
    span.attributes("tool_name").asString shouldBe Some("test-tool")
    span.attributes("input").asString shouldBe Some("input")
    span.attributes("output").asString shouldBe Some("output")
    span.attributes("duration_ms").asLong shouldBe Some(100L)
    span.attributes("success").asBoolean shouldBe Some(true)
    span.status shouldBe SpanStatus.Ok
  }

  it should "find a failed tool execution by filtering the trace spans" in {
    val successful = TraceEvent.ToolExecuted("search", "input", "output", 100.millis, success = true)
    val failed     = TraceEvent.ToolExecuted("lookup", "input", "failure", 100.millis, success = false)
    collector.traceEvent(successful) shouldBe Right(())
    collector.traceEvent(failed) shouldBe Right(())

    val failedSpans = store.getSpans(collector.traceId).filter(_.status.isInstanceOf[SpanStatus.Error])
    failedSpans.loneElement.status shouldBe SpanStatus.Error("Tool lookup failed")
    store.getTrace(collector.traceId).map(_.status) shouldBe Some(SpanStatus.Running)
  }

  it should "convert ErrorOccurred event to Error status span" in {
    val error = new RuntimeException("test error")
    val event = TraceEvent.ErrorOccurred.of(error, "test-context")
    collector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    val span = spans.head
    span.kind shouldBe SpanKind.Internal
    span.status shouldBe a[SpanStatus.Error]
    span.attributes("error_type").asString shouldBe Some("RuntimeException")
    span.attributes("error_message").asString shouldBe Some("test error")
    span.attributes("context").asString shouldBe Some("test-context")
    span.attributes.contains("prompt_tokens") shouldBe false
  }

  it should "put a failed call's billed usage on its error span (#2676)" in {
    val event =
      TraceEvent.ErrorOccurred("filtered", "ContentFilteredError", "chat", usage = Some(TokenUsage(7, 4, 11)))
    collector.traceEvent(event) shouldBe Right(())

    val span = store.getSpans(collector.traceId).loneElement
    span.attributes("prompt_tokens").asLong shouldBe Some(7L)
    span.attributes("completion_tokens").asLong shouldBe Some(4L)
    span.attributes("output_tokens").asLong shouldBe Some(4L)
    span.attributes("total_tokens").asLong shouldBe Some(11L)
  }

  it should "convert TokenUsageRecorded event to span with token attributes" in {
    import org.llm4s.llmconnect.model.TokenUsage
    val usage = TokenUsage(10, 20, 30)
    val event = TraceEvent.TokenUsageRecorded(usage, ModelName("gpt-4"), "completion")
    collector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    val span = spans.head
    span.attributes("model").asString shouldBe Some("gpt-4")
    span.attributes("operation").asString shouldBe Some("completion")
    span.attributes("prompt_tokens").asLong shouldBe Some(10L)
    span.attributes("completion_tokens").asLong shouldBe Some(20L)
    span.attributes("total_tokens").asLong shouldBe Some(30L)
  }

  it should "convert EmbeddingUsageRecorded to Embedding span" in {
    import org.llm4s.llmconnect.model.EmbeddingUsage
    val usage = EmbeddingUsage(100, 100)
    val event = TraceEvent.EmbeddingUsageRecorded(usage, ModelName("text-embedding-3-small"), "indexing", 5)
    collector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    val span = spans.head
    span.kind shouldBe SpanKind.Embedding
    span.attributes("model").asString shouldBe Some("text-embedding-3-small")
    span.attributes("operation").asString shouldBe Some("indexing")
    span.attributes("input_count").asLong shouldBe Some(5L)
  }

  it should "record a token usage's thinking and its output as billed beside the raw completion count" in {
    import org.llm4s.llmconnect.model.TokenUsage
    val usage = TokenUsage(81, 18, 145, thinkingTokens = Some(46))
    collector.traceEvent(TraceEvent.TokenUsageRecorded(usage, ModelName("o3"), "completion")) shouldBe Right(())
    collector.traceTokenUsage(usage, ModelName("o3"), "direct") shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 2
    spans.foreach { span =>
      span.attributes("completion_tokens").asLong shouldBe Some(18L)
      span.attributes("thinking_tokens").asLong shouldBe Some(46L)
      span.attributes("output_tokens").asLong shouldBe Some(64L)
    }
  }

  it should "convert RAGOperationCompleted to Rag span" in {
    val event = TraceEvent
      .RAGOperationCompleted("search", 500.millis, Some(100), Some(50), Some(20), Some(0.01))
      .withStageDurations(Map("search" -> 40.millis))
    collector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    val span = spans.head
    span.kind shouldBe SpanKind.Rag
    span.attributes("operation").asString shouldBe Some("search")
    span.attributes("duration_ms").asLong shouldBe Some(500L)
    span.attributes("embedding_tokens").asLong shouldBe Some(100L)
    span.attributes("llm_prompt_tokens").asLong shouldBe Some(50L)
    span.attributes("llm_completion_tokens").asLong shouldBe Some(20L)
    span.attributes("total_cost_usd").asDouble shouldBe Some(0.01)
    span.attributes("stage_search_ms").asLong shouldBe Some(40L)
  }

  it should "convert CacheHit to Cache span" in {
    val event = TraceEvent.CacheHit(0.95, 0.8)
    collector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    val span = spans.head
    span.kind shouldBe SpanKind.Cache
    span.attributes("similarity").asDouble shouldBe Some(0.95)
    span.attributes("threshold").asDouble shouldBe Some(0.8)
    span.attributes("hit").asBoolean shouldBe Some(true)
  }

  it should "convert CacheMiss to Cache span" in {
    val event = TraceEvent.CacheMiss(TraceEvent.CacheMissReason.LowSimilarity)
    collector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    val span = spans.head
    span.kind shouldBe SpanKind.Cache
    span.attributes("reason").asString shouldBe Some("low_similarity")
    span.attributes("hit").asBoolean shouldBe Some(false)
  }

  it should "convert AgentRunEnded to an AgentCall span" in {
    val endEvent = TraceEvent.AgentRunEnded("t", "r", "a", TraceEvent.RunStatus.Completed, Seq.empty, UsageSummary())
    collector.traceEvent(endEvent) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    spans.foreach(_.kind shouldBe SpanKind.AgentCall)
  }

  it should "mark the span of a run that failed, was cancelled or timed out as an error, and no other" in {
    val expected = Map[TraceEvent.RunStatus, SpanStatus](
      TraceEvent.RunStatus.Failed    -> SpanStatus.Error("Agent run failed"),
      TraceEvent.RunStatus.Cancelled -> SpanStatus.Error("Agent run cancelled"),
      TraceEvent.RunStatus.TimedOut  -> SpanStatus.Error("Agent run timed_out")
    ).withDefaultValue(SpanStatus.Ok)

    TraceEvent.RunStatus.values.foreach { status =>
      store.clear()
      collector.traceEvent(TraceEvent.AgentRunEnded("t", "r", "a", status, Nil, UsageSummary())) shouldBe Right(())
      withClue(status.name)(store.getSpans(collector.traceId).loneElement.status shouldBe expected(status))
    }
  }

  it should "mark an agent's tool call that errored as an error, not one that was denied or waits" in {
    def status(name: String, outcome: String): SpanStatus = {
      store.clear()
      val data = ujson.Obj("payload" -> ujson.Obj("tool" -> "lookup", "outcome" -> outcome))
      collector.traceEvent(TraceEvent.CustomEvent(name, data)) shouldBe Right(())
      store.getSpans(collector.traceId).loneElement.status
    }
    status("agent.tool_executed", "Errored") shouldBe SpanStatus.Error("Tool lookup failed")
    Seq("Succeeded", "Denied", "Rejected", "NeedsApproval", "Asked").foreach { outcome =>
      withClue(outcome)(status("agent.tool_executed", outcome) shouldBe SpanStatus.Ok)
    }
    // an application's own event may carry the same words
    status("my-event", "Errored") shouldBe SpanStatus.Ok
  }

  it should "name the agent run span after its event type and carry the run summary" in {
    val usage = UsageSummary().add(ModelName("m"), TokenUsage(10, 5, 15), None)
    val event = TraceEvent.AgentRunEnded(
      "thread-1",
      "run-1",
      "assistant",
      TraceEvent.RunStatus.Completed,
      Seq(UserMessage("hi"), AssistantMessage("hello")),
      usage
    )
    collector.traceEvent(event) shouldBe Right(())

    val span = store.getSpans(collector.traceId).loneElement
    span.kind shouldBe SpanKind.AgentCall
    span.name shouldBe "agent_run_ended"
    span.attributes("thread_id").asString shouldBe Some("thread-1")
    span.attributes("run_id").asString shouldBe Some("run-1")
    span.attributes("agent").asString shouldBe Some("assistant")
    span.attributes("status").asString shouldBe Some("completed")
    span.attributes("message_count").asLong shouldBe Some(2L)
    span.attributes("input_tokens").asLong shouldBe Some(10L)
    span.attributes("output_tokens").asLong shouldBe Some(5L)
  }

  it should "convert CustomEvent and CostRecorded to Internal spans" in {
    val customEvent = TraceEvent.CustomEvent("my-event", ujson.Obj("key" -> "value"))
    val costEvent   = TraceEvent.CostRecorded(0.05, ModelName("gpt-4"), "completion", 1000, "total")
    collector.traceEvent(customEvent) shouldBe Right(())
    collector.traceEvent(costEvent) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 2
    spans.foreach(_.kind shouldBe SpanKind.Internal)
  }

  it should "not throw when a CustomEvent array contains non-string elements" in {
    val event = TraceEvent.CustomEvent(
      "mixed-array",
      ujson.Obj("values" -> ujson.Arr(ujson.Str("ok"), ujson.Num(1.0), ujson.Bool(true)))
    )
    collector.traceEvent(event) shouldBe Right(())
    val span = store.getSpans(collector.traceId).head
    span.attributes("values").asStringList shouldBe Some(List("ok"))
  }

  it should "be composable with ConsoleTracing via TracingComposer.combine()" in {
    val console  = new ConsoleTracing()
    val combined = TracingComposer.combine(collector, console)

    val event = TraceEvent.ToolExecuted("composite-tool", ToolCallId("in").asString, "out", 50.millis, true)
    combined.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    spans.head.attributes("tool_name").asString shouldBe Some("composite-tool")
  }

  it should "be composable with filtered tracing" in {
    val filteredCollector = TracingComposer.filter(collector)(_.eventType == "tool_executed")

    val toolEvent  = TraceEvent.ToolExecuted("tool", ToolCallId("in").asString, "out", 10.millis, true)
    val otherEvent = TraceEvent.CacheHit(0.9, 0.8)

    filteredCollector.traceEvent(toolEvent) shouldBe Right(())
    filteredCollector.traceEvent(otherEvent) shouldBe Right(())

    val spans = store.getSpans(collector.traceId)
    spans should have size 1
    spans.head.attributes("tool_name").asString shouldBe Some("tool")
  }

  it should "use custom traceId when provided" in {
    val customTraceId = org.llm4s.trace.model.TraceId("custom-trace-123")
    val customCollector =
      TraceCollectorTracing(store, customTraceId).getOrElse(fail("could not create custom collector"))

    val event = TraceEvent.ToolExecuted("tool", ToolCallId("in").asString, "out", 10.millis, true)
    customCollector.traceEvent(event) shouldBe Right(())

    val spans = store.getSpans(customTraceId)
    spans should have size 1
  }

  it should "produce a span with the given spanId, deterministically for the same event" in {
    import org.llm4s.trace.model.SpanId

    val event  = TraceEvent.ToolExecuted("tool", ToolCallId("in").asString, "out", 10.millis, true)
    val spanId = SpanId.generate()

    val span1 = collector.eventToSpan(event, spanId)
    val span2 = collector.eventToSpan(event, spanId)

    span1.spanId shouldBe spanId
    span1 shouldBe span2
  }

  it should "keep a completion's served tier as its span's service_tier (#2750)" in {
    import org.llm4s.llmconnect.model.{ Completion, ServiceTier }
    import org.llm4s.trace.model.SpanValue
    val completion = Completion("c-1", java.time.Instant.EPOCH, ModelName("m"), AssistantMessage("hi"))
    collector.traceEvent(
      TraceEvent.CompletionReceived("c-1", ModelName("m"), 0, "hi", servedTier = Some(ServiceTier.Flex))
    ) shouldBe Right(())
    collector.traceEvent(TraceEvent.CompletionReceived("c-2", ModelName("m"), 0, "hi")) shouldBe Right(())
    collector.traceCompletion(completion.withServedTier(ServiceTier.Other("scale")), ModelName("m")) shouldBe Right(())
    collector.traceCompletion(completion, ModelName("m")) shouldBe Right(())
    store.getSpans(collector.traceId).map(_.attributes.get("service_tier")) should contain theSameElementsAs Seq(
      Some(SpanValue.StringValue("flex")),
      None,
      Some(SpanValue.StringValue("scale")),
      None
    )
  }
}
