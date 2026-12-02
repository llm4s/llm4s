package org.llm4s.trace

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.ThreadId
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ macroRW, ReadWriter }

import java.time.Instant
import java.util.concurrent.{ ConcurrentLinkedQueue, CopyOnWriteArrayList }
import scala.jdk.CollectionConverters._

/**
 * An agent run's model calls billed once per backend, end to end (#3438, #3459): an `Agent` built with
 * `withTracing(a)` whose client is a `TracingLLMClient` traced to another backend `b`, or to
 * `TracingComposer.combine(a, b)`, run through the tool loop's model step.
 *
 * `a` reports each call's usage on the run's `chat` span and its `TokenUsageRecorded`, so the client's completion
 * reaches `a` without its usage, under that span. `b`, which the agent does not trace to, gets the completion with its
 * usage - and '''placed''' under the same `chat` span, which `b` never receives. #3454 tried handing `b` the event
 * unplaced and reverted it: placement is what tells a backend the event is an agent's content (Langfuse withholds a
 * placed completion's content unless it captures content; `LangfuseRunContentSpec` pins that).
 */
class AgentUsageAccountingSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  final private class Recording extends Tracing {
    private val events                              = new ConcurrentLinkedQueue[TraceEvent]()
    def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }

    def all: Vector[TraceEvent]                            = events.asScala.toVector
    def completions: Vector[TraceEvent.CompletionReceived] = all.collect { case e: TraceEvent.CompletionReceived => e }
    def recordedUsage: Vector[TokenUsage] = all.collect { case e: TraceEvent.TokenUsageRecorded => e.usage }

    /** The run's `chat` spans: one per committed model call. */
    def chatSpans: Vector[TraceContext] =
      all
        .collect { case e: TraceEvent.CustomEvent if e.name == "agent.model_call_completed" => e.span }
        .flatten
        .map(_.context)
  }

  /** Answers call N with `responses(N)`. */
  final private class Scripted(responses: Completion*) extends LLMClient {
    private val sent = new CopyOnWriteArrayList[Conversation]()
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      val index = sent.size
      sent.add(conversation)
      Right(responses(index))
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 1024
  }

  private val toolUsage   = TokenUsage(promptTokens = 20, completionTokens = 10, totalTokens = 30)
  private val answerUsage = TokenUsage(promptTokens = 45, completionTokens = 7, totalTokens = 52)

  // two model steps: a tool call, then the answer - each with a usage of its own
  private def model = new Scripted(
    Completion(
      "turn-1",
      Instant.EPOCH,
      ModelName("test-model"),
      AssistantMessage(None, Seq(ToolCall(ToolCallId("call-1"), "echo", ujson.Obj("message" -> "hello")))),
      Some(toolUsage)
    ),
    Completion("turn-2", Instant.EPOCH, ModelName("test-model"), AssistantMessage("done"), usage = Some(answerUsage))
  )

  private case class EchoResult(echo: String)
  private object EchoResult {
    implicit val rw: ReadWriter[EchoResult] = macroRW
  }

  private def echoTool = ToolBuilder[EchoResult](
    "echo",
    "Echoes the supplied message back",
    Schema.`object`[Map[String, Any]]("Echo parameters").withRequiredField("message", Schema.string("The message"))
  ).withHandler(_.getString("message").map(EchoResult(_))).build().fold(e => fail(e.formatted), identity)

  /** Runs an agent traced to `agentTracing` whose client is traced to `clientTracing`, to its answer. */
  private def run(agentTracing: Tracing, clientTracing: Tracing): Unit = {
    val agent = Agent
      .builder("assistant", TracingLLMClient(model, clientTracing))
      .withTools(ToolRegistry.of(Seq(echoTool)).fold(e => fail(e.message), identity))
      .withTracing(agentTracing)
      .build()
      .fold(e => fail(e.message), identity)
    val result = agent.run(ThreadId(s"usage-${System.nanoTime()}"), "go").fold(e => fail(e.message), identity)
    result.answer shouldBe Some("done")
  }

  /** `a` reported both calls' usage itself: a `chat` span and a `TokenUsageRecorded` each. */
  private def assertAgentReportedUsage(a: Recording): Unit = {
    a.chatSpans should have size 2
    a.chatSpans.distinct should have size 2
    a.recordedUsage should contain theSameElementsAs Seq(toolUsage, answerUsage)
  }

  /** `b` got each call's completion with its usage, placed under the `chat` spans of `a`, none of which it holds. */
  private def assertSecondBackendBilled(a: Recording, b: Recording): Unit = {
    b.completions.map(c => c.id -> c.usage) should contain theSameElementsAs
      Seq("turn-1" -> Some(toolUsage), "turn-2" -> Some(answerUsage))
    // placed, not unplaced: under the agent's chat spans, in the run's trace
    b.completions.flatMap(_.span.flatMap(_.parent)) should contain theSameElementsAs a.chatSpans
    b.completions.flatMap(_.span.map(_.context.traceId)).toSet shouldBe a.chatSpans.map(_.traceId).toSet
    // the client's tracer is all that reaches b: no chat span, no usage record, nothing else of the run
    b.all.filterNot(_.isInstanceOf[TraceEvent.CompletionReceived]) shouldBe empty
  }

  "An agent whose client traces to a second backend" should "bill each model call once on each backend" in {
    val a = new Recording
    val b = new Recording
    run(agentTracing = a, clientTracing = b)

    assertAgentReportedUsage(a)
    // the client does not trace to a: the call's content is not there, and the usage only on a's own records
    a.completions shouldBe empty
    assertSecondBackendBilled(a, b)
  }

  "An agent whose client traces to its own backend and a second one" should
    "leave the usage off the completion on its own backend, under the chat span" in {
      val a = new Recording
      val b = new Recording
      run(agentTracing = a, clientTracing = TracingComposer.combine(a, b))

      assertAgentReportedUsage(a)
      a.completions.map(_.id) should contain theSameElementsAs Seq("turn-1", "turn-2")
      // the chat span reports the usage on a: the completion there carries none, and the call is billed once
      a.completions.foreach(_.usage shouldBe None)
      a.completions.flatMap(_.span.flatMap(_.parent)) should contain theSameElementsAs a.chatSpans
    }

  it should "keep the usage on the completion the second backend gets, placed under the same span" in {
    val a = new Recording
    val b = new Recording
    run(agentTracing = a, clientTracing = TracingComposer.combine(a, b))

    assertSecondBackendBilled(a, b)
    // one event, two deliveries: the same span on both backends, the usage on b's only
    b.completions.map(c => c.id -> c.span) should contain theSameElementsAs a.completions.map(c => c.id -> c.span)
  }

  "An agent that composes the backend its client traces to" should "leave the usage off the client's completion" in {
    val a = new Recording
    val b = new Recording
    // the agent traces to both; the client to b alone, which the agent's tracer reaches
    run(agentTracing = TracingComposer.combine(a, b), clientTracing = b)

    assertAgentReportedUsage(a)
    assertAgentReportedUsage(b)
    a.completions shouldBe empty
    b.completions.map(_.id) should contain theSameElementsAs Seq("turn-1", "turn-2")
    b.completions.foreach(_.usage shouldBe None)
    b.completions.flatMap(_.span.flatMap(_.parent)) should contain theSameElementsAs b.chatSpans
  }
}
