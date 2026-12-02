package org.llm4s.agent

import org.llm4s.agent.graph.{ RunConfig, ThreadId }
import org.llm4s.agent.graph.toolloop.AgentInput
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.trace.{ TraceEvent, TraceScope, Tracing, TracingLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._

/**
 * A run whose thread finishes its model calls before the run's tracing has attached (#3459). An agent starts a run
 * and only then builds its tracing, which registers the run for its model calls' content; a call that completed in
 * between was traced at once, as a run's that no one traces - under the run's span, with its usage, which the `chat`
 * span then reported a second time. The agent now registers the run before it starts it ([[Agent.holdingContent]]).
 *
 * The spec takes the race out: it starts the run as the agent does, waits for it to end, and only then attaches the
 * tracing.
 */
class LateTracingAttachSpec extends AnyFlatSpec with TestTimeLimit with Matchers with org.scalatest.LoneElement {

  final private class Recording extends Tracing {
    private val events                              = new ConcurrentLinkedQueue[TraceEvent]()
    def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }

    def completions: Vector[TraceEvent.CompletionReceived] =
      events.asScala.toVector.collect { case e: TraceEvent.CompletionReceived => e }
    def chatSpans: Vector[org.llm4s.trace.TraceContext] = events.asScala.toVector
      .collect {
        case e: TraceEvent.CustomEvent if e.name == "agent.model_call_completed" => e.span
      }
      .flatten
      .map(_.context)
    def recordedUsage: Vector[TokenUsage] =
      events.asScala.toVector.collect { case e: TraceEvent.TokenUsageRecorded => e.usage }
  }

  private val usage = TokenUsage(promptTokens = 20, completionTokens = 10, totalTokens = 30)

  private val answering = new LLMClient {
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(Completion("turn-1", Instant.EPOCH, ModelName("test-model"), AssistantMessage("done"), usage = Some(usage)))
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 4096
    def reserveCompletion: Int = 1024
  }

  private def ok[A](result: Result[A]): A = result.fold(e => fail(e.message), identity)

  "A run whose tracing attaches after its model call completed" should
    "hold the call's completion for that tracing: under the chat span, billed once" in {
      val tracing  = new Recording
      val agent    = ok(Agent.builder("assistant", TracingLLMClient(answering, tracing)).withTracing(tracing).build())
      val threadId = ThreadId(s"late-${System.nanoTime()}")
      val config   = RunConfig()

      val result = agent.holdingContent(threadId, config) {
        val handle = ok(agent.runtime.start(threadId, agent.loop.graph, AgentInput("go"), agent.configured(config)))
        // the run's thread is done before any tracing exists: the worst the race can do
        handle.await()
        tracing.completions shouldBe empty
        val run = agent.agentRun(handle, None, drain = false)
        ok(Agent.awaitBlocking(run))
      }
      result.answer shouldBe Some("done")

      val chat       = tracing.chatSpans.loneElement
      val completion = tracing.completions.loneElement
      completion.span.flatMap(_.parent) shouldBe Some(chat)
      // the chat span's usage record is the call's one bill on this backend
      completion.usage shouldBe None
      tracing.recordedUsage shouldBe Vector(usage)
      TraceScope.Pending.tracks(AgentTraceSpans.pendingKey(threadId, config.runId)) shouldBe false
    }

  "An agent that does not trace" should "register nothing for its runs" in {
    val agent    = ok(Agent.builder("assistant", answering).build())
    val threadId = ThreadId(s"untraced-${System.nanoTime()}")
    val config   = RunConfig()
    agent.holdingContent(threadId, config) {
      TraceScope.Pending.tracks(AgentTraceSpans.pendingKey(threadId, config.runId)) shouldBe false
    }
  }

  "A traced agent" should "end its registration of a run that did not start" in {
    val agent    = ok(Agent.builder("assistant", answering).withTracing(new Recording).build())
    val threadId = ThreadId(s"refused-${System.nanoTime()}")
    val config   = RunConfig()
    val key      = AgentTraceSpans.pendingKey(threadId, config.runId)
    agent.holdingContent(threadId, config) {
      TraceScope.Pending.tracks(key) shouldBe true
      Left(org.llm4s.error.SimpleError("refused"))
    } shouldBe a[Left[_, _]]
    TraceScope.Pending.tracks(key) shouldBe false
    // and of one whose start threw
    an[IllegalStateException] should be thrownBy agent.holdingContent(threadId, config)(throw new IllegalStateException)
    TraceScope.Pending.tracks(key) shouldBe false
  }
}
