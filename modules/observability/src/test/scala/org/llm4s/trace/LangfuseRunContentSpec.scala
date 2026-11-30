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

  "LangfuseConfig.fromExtras" should "read captureContent, off unless it is true" in {
    LangfuseConfig.fromExtras(Map("captureContent" -> "TRUE")).captureContent shouldBe true
    LangfuseConfig.fromExtras(Map("captureContent" -> "yes")).captureContent shouldBe false
    LangfuseConfig.fromExtras(Map.empty).captureContent shouldBe false
    LangfuseTracing.from(LangfuseConfig(captureContent = true)).capturesContent shouldBe true
  }
}
