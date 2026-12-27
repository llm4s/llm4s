package org.llm4s.trace

import org.llm4s.llmconnect.config.LangfuseConfig
import org.llm4s.llmconnect.model.UserMessage
import org.llm4s.security.Secret
import org.llm4s.trace.LangfuseOtlp.ObservationType
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.*

/**
 * An agent run's content in Langfuse (#2950): a traced client's completion and a tool call's content, placed in the
 * run's trace, are observations under the run's `chat` and `execute_tool` spans, with their content only with
 * `captureContent`, which the OpenTelemetry convention's variable sets as it does for the other backends.
 */
class LangfuseRunContentSpec extends AnyFlatSpec with Matchers {

  private def tracing(capture: Boolean) = new LangfuseTracing(
    langfuseUrl = "https://langfuse.example.com",
    publicKey = Secret("pk-lf-test"),
    secretKey = Secret("sk-lf-test"),
    environment = "test",
    release = "v0",
    version = "1.0.0",
    restoreInterrupt = () => (),
    captureContent = capture
  )

  private val t0   = Instant.parse("2026-11-30T10:00:00Z")
  private val run  = TraceContext.rootFor("run-1")
  private val chat = run.spanFor("chat")
  private val call = run.spanFor("tool")

  private val completion = TraceEvent.CompletionReceived(
    "id-1",
    ModelName("m"),
    0,
    "secret answer",
    t0.plusSeconds(1),
    input = Seq(UserMessage("secret query")),
    span = Some(TraceSpan(chat.spanFor("content"), Some(chat), t0))
  )
  private val tool = TraceEvent.ToolExecuted(
    "probe",
    """{"text":"secret argument"}""",
    "secret result",
    1.second,
    success = true,
    t0.plusSeconds(2),
    Some(TraceSpan(call.spanFor("content"), Some(call), t0.plusSeconds(1)))
  )

  "LangfuseTracing that captures content" should "record a run's content under its chat and execute_tool spans" in {
    val t         = tracing(capture = true)
    val generated = t.observations(completion).head
    generated.parentSpanId shouldBe Some(chat.spanId)
    generated.context.traceId shouldBe run.traceId
    generated.input.map(_.render()).getOrElse("") should include("secret query")
    generated.output.map(_.render()).getOrElse("") should include("secret answer")
    val executed = t.observations(tool).head
    executed.parentSpanId shouldBe Some(call.spanId)
    executed.input.map(_.render()).getOrElse("") should include("secret argument")
    executed.output.map(_.render()).getOrElse("") should include("secret result")
    t.capturesContent shouldBe true
  }

  it should "bill an agent's model call once: its content arrives without usage, and is a span with no model" in {
    // the agent's model step leaves the usage off (TraceScope.usageAccountedElsewhere): its own generation has it
    val content = tracing(capture = true).observations(completion).head
    content.kind shouldBe ObservationType.Span
    content.usage shouldBe None
    content.model shouldBe None
  }

  it should "keep a placed call that carries its usage a billing generation: a tool's own scoped call" in {
    val withUsage = completion.withUsage(org.llm4s.llmconnect.model.TokenUsage(10, 5, 15))
    val scoped    = tracing(capture = true).observations(withUsage).head
    scoped.kind shouldBe ObservationType.Generation
    scoped.usage shouldBe defined
    scoped.model shouldBe Some("m")
    scoped.parentSpanId shouldBe Some(chat.spanId)
  }

  "LangfuseTracing" should "give a failed tool call the level ERROR, and no level to one that succeeded" in {
    def level(success: Boolean) =
      tracing(capture = false)
        .observations(TraceEvent.ToolExecuted("search", "{}", "[]", 1.second, success, t0))
        .head
        .level
    level(success = false) shouldBe Some("ERROR")
    level(success = true) shouldBe None
  }

  "LangfuseTracing that does not capture content" should "record a run's content spans without their content" in {
    val t = tracing(capture = false)
    Seq(completion, tool).flatMap(t.observations).foreach { o =>
      o.input shouldBe None
      o.output shouldBe None
      ((o.metadata.render() + o.name) should not).include("secret")
    }
    t.capturesContent shouldBe false
  }

  it should "keep the content of a completion traced on its own, outside any run, as before" in {
    val alone = TraceEvent.CompletionReceived("id-2", ModelName("m"), 0, "plain answer", t0)
    tracing(capture = false).observations(alone).head.output.map(_.render()).getOrElse("") should include(
      "plain answer"
    )
  }

  it should "withhold the content of an agent step's call from a client tracer part the agent does not reach (#3438)" in {
    val answering = new org.llm4s.llmconnect.LLMClient {
      def complete(
        conversation: org.llm4s.llmconnect.model.Conversation,
        options: org.llm4s.llmconnect.model.CompletionOptions
      ): org.llm4s.types.Result[org.llm4s.llmconnect.model.Completion] =
        Right(
          org.llm4s.llmconnect.model
            .Completion("c1", t0, ModelName("m"), org.llm4s.llmconnect.model.AssistantMessage("secret answer"))
            .withUsage(Some(org.llm4s.llmconnect.model.TokenUsage(10, 5, 15)))
        )
      def streamComplete(
        conversation: org.llm4s.llmconnect.model.Conversation,
        options: org.llm4s.llmconnect.model.CompletionOptions
      )(
        onChunk: org.llm4s.llmconnect.model.StreamedChunk => Unit
      ): org.llm4s.types.Result[org.llm4s.llmconnect.model.Completion] = complete(conversation, options)
      def contextWindow: Int     = 1000
      def reserveCompletion: Int = 100
    }
    // what the Langfuse part of the client's tracer is handed; the agent traces only to `agent`
    val handed = scala.collection.mutable.ArrayBuffer.empty[TraceEvent]
    val agent  = new Tracing { def traceEvent(event: TraceEvent) = Right(()) }
    val toLangfuse = new Tracing {
      def traceEvent(event: TraceEvent) = { handed.synchronized(handed += event); Right(()) }
    }
    val key  = "langfuse-unreached"
    val step = run.spanFor("a1")
    TraceScope.Pending.register(key)
    TraceScope.deferred(step, run, key, agent)(
      TracingLLMClient(answering, TracingComposer.combine(agent, toLangfuse))
        .complete(org.llm4s.llmconnect.model.Conversation(Seq(UserMessage("secret query"))))
    )
    TraceScope.Pending.release(key, step.spanId)
    TraceScope.Pending.deregister(key)
    val events = handed.toSeq.collect { case e: TraceEvent.CompletionReceived => e }
    // the part never receives the agent's chat span: the event is on its own, and says whose content it carries (#3459)
    events should not be empty
    events.foreach { e =>
      e.span shouldBe None
      e.agentContent shouldBe true
    }
    // with captureContent the same event's content is recorded: the request's messages and the reply
    events.flatMap(tracing(capture = true).observations).foreach { o =>
      o.input.map(_.render()).getOrElse("") should include("secret query")
      o.output.map(_.render()).getOrElse("") should include("secret answer")
    }
    val observed = events.flatMap(tracing(capture = false).observations)
    observed should not be empty
    observed.foreach { o =>
      o.parentSpanId shouldBe None
      o.kind shouldBe ObservationType.Generation
    }
    observed.foreach { o =>
      o.input shouldBe None
      o.output shouldBe None
      ((o.metadata.render() + o.name) should not).include("secret")
    }
    // the part the agent does not reach still bills the call
    observed.flatMap(_.usage) should not be empty
  }

  it should "withhold an agent run's content by the event's marker, placed or not (#3459)" in {
    val t        = tracing(capture = false)
    val unplaced = Seq(completion.withSpan(None).withAgentContent(true), tool.withSpan(None).withAgentContent(true))
    val marked   = Seq(completion.withAgentContent(true), tool.withAgentContent(true))
    (unplaced ++ marked).flatMap(t.observations).foreach { o =>
      o.input shouldBe None
      o.output shouldBe None
      ((o.metadata.render() + o.name) should not).include("secret")
    }
    // and still by placement alone: an event placed by an emitter that sets no marker, as before the marker
    completion.agentContent shouldBe false
    t.observations(completion).head.output shouldBe None
  }

  "LangfuseConfig.fromExtras" should "read captureContent, off unless it is true" in {
    LangfuseConfig.fromExtras(Map("captureContent" -> "TRUE")).captureContent shouldBe true
    LangfuseConfig.fromExtras(Map("captureContent" -> "yes")).captureContent shouldBe false
    LangfuseConfig.fromExtras(Map.empty).captureContent shouldBe false
    LangfuseTracing.from(LangfuseConfig(captureContent = true)).capturesContent shouldBe true
  }
}
