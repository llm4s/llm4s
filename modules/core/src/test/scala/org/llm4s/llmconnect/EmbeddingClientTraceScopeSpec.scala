package org.llm4s.llmconnect

import org.llm4s.error.ProcessingError
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.trace.{ TraceContext, TraceEvent, TraceScope, TracingComposer, Tracing }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.LoneElement
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** An embedding call made inside a `TraceScope` is placed in the scope's trace (#4416). */
class EmbeddingClientTraceScopeSpec extends AnyFlatSpec with Matchers with LoneElement {

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  private class Recording extends Tracing {
    val events                                      = new ConcurrentLinkedQueue[TraceEvent]()
    def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }
    def all: Seq[TraceEvent]                        = events.asScala.toSeq
  }

  // a priced model, so the call's cost is traced too
  private val model   = EmbeddingModelConfig(ModelName("text-embedding-3-small"), 2)
  private val request = EmbeddingRequest(input = Seq("a", "b"), model = model)
  private val usage   = EmbeddingUsage(promptTokens = 1000, totalTokens = 1000)

  private val answering = new EmbeddingProvider {
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(request.input.map(_ => Seq(1.0, 0.0))).withUsage(usage))
  }
  private val failing = new EmbeddingProvider {
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = Left(ProcessingError("embed", "refused"))
  }

  private val stage = TraceContext.rootFor("query").spanFor("rag.embedding")
  private val root  = TraceContext.rootFor("query")

  // an agent's model step (#2950): its chat span is emitted only if the step commits
  private val run  = TraceContext.rootFor("agent-run")
  private val step = run.spanFor("chat")

  private def inModelStep(client: EmbeddingClient, agent: Tracing): Unit =
    TraceScope.deferred(step, run, "run-embed", agent)(client.embed(request)): Unit

  private def traced(provider: EmbeddingProvider)(call: EmbeddingClient => Unit): Seq[TraceEvent] = {
    val tracing = new Recording
    call(EmbeddingClient(provider).withTracing(tracing))
    tracing.all
  }

  "EmbeddingClient" should "place a call made inside a TraceScope as a child of the scope's span" in {
    val events   = traced(answering)(client => TraceScope.under(stage)(client.embed(request)): Unit)
    val embedded = events.collect { case e: TraceEvent.EmbeddingUsageRecorded => e }
    embedded should have size 1
    val span = embedded.head.span.get
    span.parent shouldBe Some(stage)
    span.context.traceId shouldBe stage.traceId
    span.context.spanId should not be stage.spanId
    // the span starts at the call's start: its end less its duration
    span.startedAt shouldBe embedded.head.timestamp.minusNanos(embedded.head.duration.get.toNanos)
    embedded.head.toJson("parent_span_id").str shouldBe stage.spanId
  }

  it should "place the call's cost under the call" in {
    val events   = traced(answering)(client => TraceScope.under(stage)(client.embed(request)): Unit)
    val call     = events.collectFirst { case e: TraceEvent.EmbeddingUsageRecorded => e }.get.span.get
    val cost     = events.collectFirst { case e: TraceEvent.CostRecorded => e }
    val costSpan = cost.flatMap(_.span).get
    costSpan.parent shouldBe Some(call.context)
    costSpan.context.traceId shouldBe stage.traceId
    cost.get.costType shouldBe "embedding"
  }

  it should "place a failed call under the scope's failure parent" in {
    val events = traced(failing)(client =>
      TraceScope.under(stage, root, usageAccountedElsewhere = false)(client.embed(request)): Unit
    )
    val error = events.collect { case e: TraceEvent.ErrorOccurred => e }
    error should have size 1
    error.head.span.flatMap(_.parent) shouldBe Some(root)
  }

  it should "leave a call made outside any scope unplaced, as before" in {
    val events = traced(answering)(client => client.embed(request): Unit)
    events.collect { case e: TraceEvent.EmbeddingUsageRecorded => e }.map(_.span) shouldBe Seq(None)
    events.collect { case e: TraceEvent.CostRecorded => e }.map(_.span) shouldBe Seq(None)
    val failed = traced(failing)(client => client.embed(request): Unit)
    failed.collect { case e: TraceEvent.ErrorOccurred => e }.map(_.span) shouldBe Seq(None)
  }

  it should "give two calls in one scope two spans" in {
    val events = traced(answering) { client =>
      TraceScope.under(stage) { client.embed(request); client.embed(request) }: Unit
    }
    val spans = events.collect { case e: TraceEvent.EmbeddingUsageRecorded => e.span.get.context.spanId }
    spans.distinct should have size 2
  }

  it should "place a call inside an agent's model step under the run, with its usage, at once" in {
    val tracing = new Recording
    inModelStep(EmbeddingClient(answering).withTracing(tracing), tracing)
    // nothing is held: the call is in the trace whether or not the step commits
    val embedded = tracing.all.collect { case e: TraceEvent.EmbeddingUsageRecorded => e }.loneElement
    embedded.span.flatMap(_.parent) shouldBe Some(run)
    // the step's chat span reports the model call's tokens, never the embedding's
    embedded.usage shouldBe usage
    val cost = tracing.all.collect { case e: TraceEvent.CostRecorded => e }.loneElement
    cost.span.flatMap(_.parent) shouldBe embedded.span.map(_.context)
  }

  it should "place a failed call inside an agent's model step under the run" in {
    val tracing = new Recording
    inModelStep(EmbeddingClient(failing).withTracing(tracing), tracing)
    tracing.all.collect { case e: TraceEvent.ErrorOccurred => e }.loneElement.span.flatMap(_.parent) shouldBe Some(run)
  }

  it should "send a part the agent's tracer does not reach the call unplaced, as a traced chat client does" in {
    val agent = new Recording
    val other = new Recording
    val both  = TracingComposer.combine(agent, other)
    inModelStep(EmbeddingClient(answering).withTracing(both), agent)
    // the agent's own backend has the run's span: the call is placed under it
    agent.all.collect { case e: TraceEvent.EmbeddingUsageRecorded => e }.loneElement.span.flatMap(_.parent) shouldBe
      Some(run)
    agent.all.collect { case e: TraceEvent.CostRecorded => e }.loneElement.span should not be empty
    // a second backend never receives the run's span: unplaced, with the usage, which nothing else reports
    val unplaced = other.all.collect { case e: TraceEvent.EmbeddingUsageRecorded => e }.loneElement
    unplaced.span shouldBe None
    unplaced.usage shouldBe usage
    other.all.collect { case e: TraceEvent.CostRecorded => e }.loneElement.span shouldBe None

    val failedAgent = new Recording
    val failedOther = new Recording
    inModelStep(
      EmbeddingClient(failing).withTracing(TracingComposer.combine(failedAgent, failedOther)),
      failedAgent
    )
    failedAgent.all.collect { case e: TraceEvent.ErrorOccurred => e }.loneElement.span should not be empty
    failedOther.all.collect { case e: TraceEvent.ErrorOccurred => e }.loneElement.span shouldBe None
  }
}
