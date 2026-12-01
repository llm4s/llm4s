package org.llm4s.agent.delegation

import org.llm4s.testutil.TestTimeLimit

import org.llm4s.agent.{ AgentTraceSpans, CompletionFixture }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.{
  AgentMiddleware,
  ApprovalMiddleware,
  MiddlewareId,
  ModelContext,
  ModelRequest,
  ModelResponse
}
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolOutcome, ToolSet }
import org.llm4s.trace.{ TraceEvent, TraceScope, Tracing, TracingLLMClient }
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * An agent run's content in its own trace (#2950), with content capture on: each model call's messages, from a
 * `TracingLLMClient`, under the attempt's `chat` span, and each tool call's arguments and result under its
 * `execute_tool` span. Durable events still carry no content, and with capture off no content is traced at all.
 */
class ContentTracingSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement {
  import DelegationSpec.*

  final private class Recording(capture: Boolean) extends Tracing {
    private val recorded                            = new ConcurrentLinkedQueue[TraceEvent]()
    def events: Vector[TraceEvent]                  = recorded.asScala.toVector
    def traceEvent(event: TraceEvent): Result[Unit] = { recorded.add(event); Right(()) }
    override def capturesContent: Boolean           = capture
  }

  private val probe =
    AgentTool(SpecText.spec("probe"))((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("secret result"))))

  private def model = RoutingClient {
    case Lead(messages) if toolResults(messages).isEmpty =>
      Right(calling(call("c1", "probe", ujson.Obj("text" -> "secret argument"))))
    case Lead(_) => Right(CompletionFixture.simple("secret answer"))
  }

  private def runWith(tracing: Recording) = {
    // the agent's client traced, as an application that wants its model calls' content wraps it
    val agent = lead(TracingLLMClient(model, tracing))
      .withTracing(tracing)
      .withToolSet(ToolSet.of(probe).value)
      .build()
      .value
    agent.run(ThreadId("t1"), "secret query").value
    tracing
  }

  private def custom(tracing: Recording, name: String) =
    tracing.events.collect { case e: TraceEvent.CustomEvent if e.name == name => e }

  "an agent run that captures content" should "place each model call's content under that attempt's chat span" in {
    val tracing = runWith(new Recording(capture = true))
    val chats   = custom(tracing, "agent.model_call_completed")
    val content = tracing.events.collect { case e: TraceEvent.CompletionReceived => e }
    chats should have size 2
    content should have size 2
    content.map(_.span.value.parent.value) should contain theSameElementsAs chats.map(_.span.value.context)
    content.map(_.content) should contain("secret answer")
    // the run's chat span reports each call's usage: the traced client's copy leaves it off, so it is billed once
    content.foreach(_.usage shouldBe None)
    // the request's messages travel with it, for a backend that records them
    content.flatMap(_.input.map(_.content)) should contain("secret query")
  }

  it should "place each tool call's arguments and result under its execute_tool span" in {
    val tracing = runWith(new Recording(capture = true))
    val call    = custom(tracing, "agent.tool_executed").loneElement
    val tool    = tracing.events.collect { case e: TraceEvent.ToolExecuted => e }.loneElement
    tool.span.value.parent.value shouldBe call.span.value.context
    tool.name shouldBe "probe"
    tool.input should include("secret argument")
    tool.output should include("secret result")
    tool.success shouldBe true
  }

  it should "keep the durable events free of content" in {
    val tracing = runWith(new Recording(capture = true))
    tracing.events.collect { case e: TraceEvent.CustomEvent => e.data.render() }.foreach { data =>
      (data should not).include("secret argument")
      (data should not).include("secret result")
      (data should not).include("secret answer")
    }
  }

  it should "leave no orphan span when a model attempt fails and a wrapper retries it" in {
    val tracing = new Recording(capture = true)
    val failed  = new java.util.concurrent.atomic.AtomicBoolean(false)
    val flaky = RoutingClient {
      case Lead(_) if failed.compareAndSet(false, true) => Left(org.llm4s.error.SimpleError("provider down"))
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "probe", ujson.Obj("text" -> "secret argument"))))
      case Lead(_) => Right(CompletionFixture.simple("secret answer"))
    }
    val retry = new AgentMiddleware {
      val id: MiddlewareId = MiddlewareId("retry")
      override def wrapModelCall(request: ModelRequest, context: ModelContext)(
        next: ModelRequest => Result[ModelResponse]
      ): Result[ModelResponse] = next(request).left.flatMap(_ => next(request))
    }
    lead(TracingLLMClient(flaky, tracing))
      .withTracing(tracing)
      .withToolSet(ToolSet.of(probe).value)
      .withMiddleware(retry)
      .build()
      .value
      .run(ThreadId("t1"), "secret query")
      .value

    val errors = tracing.events.collect { case e: TraceEvent.ErrorOccurred if e.operation.isDefined => e }
    errors should have size 1
    val run = tracing.events.collect { case e: TraceEvent.AgentRunEnded => e }.loneElement.span.value
    // the failed call's error is under the run's span, which exists whatever the call did
    errors.loneElement.span.value.parent shouldBe Some(run.context)
    // and every placed event's parent is a span the run emitted, or the run's own (none here)
    val emitted = tracing.events.flatMap(_.span).map(_.context).toSet
    tracing.events.flatMap(_.span).flatMap(_.parent).foreach(parent => emitted should contain(parent))
  }

  /** Every placed event's parent is an emitted span, or a run's own parent. */
  private def noOrphans(tracing: Recording) = {
    val emitted = tracing.events.flatMap(_.span).map(_.context).toSet
    tracing.events
      .flatMap(_.span)
      .filterNot(s =>
        tracing.events.exists {
          case e: TraceEvent.AgentRunEnded => e.span.contains(s)
          case _                           => false
        }
      )
      .flatMap(_.parent)
      .foreach(parent => emitted should contain(parent))
  }

  /** Each provider call's usage once: on its committed chat span, or else on its content, never both. */
  private def billedOnce(tracing: Recording, providerCalls: Int) = {
    val chats   = custom(tracing, "agent.model_call_completed").map(_.span.value.context).toSet
    val content = tracing.events.collect { case e: TraceEvent.CompletionReceived => e }
    content should have size providerCalls.toLong
    content.foreach { c =>
      val underChat = c.span.flatMap(_.parent).exists(chats.contains)
      if (underChat) c.usage shouldBe None else c.usage shouldBe defined
    }
    chats.size + content.count(_.usage.isDefined) shouldBe providerCalls
  }

  it should "bill a completed call whose step a wrapper then failed, under the run, with no orphan" in {
    val tracing = new Recording(capture = true)
    val failing = new AgentMiddleware {
      val id: MiddlewareId = MiddlewareId("fails-after")
      override def wrapModelCall(request: ModelRequest, context: ModelContext)(
        next: ModelRequest => Result[ModelResponse]
      ): Result[ModelResponse] = next(request).flatMap(_ => Left(org.llm4s.error.SimpleError("wrapper refused")))
    }
    val result = lead(TracingLLMClient(model, tracing))
      .withTracing(tracing)
      .withMiddleware(failing)
      .build()
      .value
      .run(ThreadId("t1"), "secret query")
    result.isLeft shouldBe true
    custom(tracing, "agent.model_call_completed") shouldBe empty
    val run     = tracing.events.collect { case e: TraceEvent.AgentRunEnded => e }.loneElement.span.value
    val content = tracing.events.collect { case e: TraceEvent.CompletionReceived => e }.loneElement
    content.span.value.parent shouldBe Some(run.context)
    billedOnce(tracing, providerCalls = 1)
    noOrphans(tracing)
  }

  it should "bill a call whose answer the loop refused, and its retry by recover, each once" in {
    val tracing = new Recording(capture = true)
    val calls   = new java.util.concurrent.atomic.AtomicInteger(0)
    val client = RoutingClient { case Lead(_) =>
      // a blank answer is refused before it is stored, failing the step; recover asks again
      if calls.incrementAndGet() == 1 then Right(CompletionFixture.simple(" "))
      else Right(CompletionFixture.simple("secret answer"))
    }
    val agent = lead(TracingLLMClient(client, tracing)).withTracing(tracing).build().value
    agent.run(ThreadId("t1"), "secret query").isLeft shouldBe true
    agent.recover(ThreadId("t1")).value.answer shouldBe Some("secret answer")
    billedOnce(tracing, providerCalls = 2)
    noOrphans(tracing)
  }

  it should "trace an edited call's content with the arguments it ran with" in {
    val tracing = new Recording(capture = true)
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "probe", ujson.Obj("text" -> "proposed"))))
      case Lead(_) => Right(CompletionFixture.simple("done"))
    }
    val agent = lead(client)
      .withTracing(tracing)
      .withToolSet(ToolSet.of(probe).value)
      .withMiddleware(new ApprovalMiddleware(_ => Some("reviewed")))
      .build()
      .value
    val parked = agent.run(ThreadId("t1"), "go").value
    val id = parked.status match
      case org.llm4s.agent.AgentStatus.Suspended(s) => s.approvals.head._1
      case other                                    => fail(s"expected a suspension, got $other")
    agent.resume(ThreadId("t1"), Map(parked.edit(id, ujson.Obj("text" -> "edited")))).value
    val tool = tracing.events.collect { case e: TraceEvent.ToolExecuted => e }.loneElement
    tool.input should include("edited")
    (tool.input should not).include("proposed")
  }

  "an agent run that does not capture content" should "trace no tool content" in {
    val tracing = runWith(new Recording(capture = false))
    tracing.events.collect { case e: TraceEvent.ToolExecuted => e } shouldBe empty
    // the traced client's events are still placed in the run (a backend without capture records no content)
    tracing.events.collect { case e: TraceEvent.CompletionReceived => e }.foreach(_.span shouldBe defined)
  }

  "an agent built without withTracing" should "leave a traced client's events as they were: unplaced, usage kept" in {
    val tracing = new Recording(capture = true)
    lead(TracingLLMClient(model, tracing))
      .withToolSet(ToolSet.of(probe).value)
      .build()
      .value
      .run(ThreadId("t1"), "secret query")
      .value
    val completions = tracing.events.collect { case e: TraceEvent.CompletionReceived => e }
    completions should have size 2
    completions.foreach(_.span shouldBe None)
    // the fixture's answer reports usage, which an untraced agent leaves on the traced client's event
    completions.find(_.content == "secret answer").flatMap(_.usage) shouldBe defined
    tracing.events.collect { case e: TraceEvent.ToolExecuted => e } shouldBe empty
  }

  "ToolContext.traceContext" should "be the call's execute_tool span, for a tool's own traced work" in {
    val tracing = new Recording(capture = true)
    val seen    = new java.util.concurrent.atomic.AtomicReference[Option[org.llm4s.trace.TraceContext]](None)
    val probing = AgentTool(SpecText.spec("probe")) { (_, context) =>
      seen.set(context.traceContext)
      ToolOutcome.success(ToolContent.Json(ujson.Str("ok")))
    }
    lead(model)
      .withTracing(tracing)
      .withToolSet(ToolSet.of(probing).value)
      .build()
      .value
      .run(ThreadId("t1"), "go")
      .value
    seen.get shouldBe Some(custom(tracing, "agent.tool_executed").loneElement.span.value.context)
  }

  "TraceScope" should "be set only for the model call, and restored after" in {
    TraceScope.current shouldBe None
    runWith(new Recording(capture = true))
    TraceScope.current shouldBe None
  }

  "AgentTraceSpans.modelCall" should "name each attempt of each task apart" in {
    val run = AgentTraceSpans.run(ThreadId("t"), RunId("r"), None, None)
    val a1  = AgentTraceSpans.modelCall(run, "task-1", 1)
    a1 should not be AgentTraceSpans.modelCall(run, "task-1", 2)
    a1 should not be AgentTraceSpans.modelCall(run, "task-2", 1)
    a1 shouldBe AgentTraceSpans.modelCall(run, "task-1", 1)
  }
}
