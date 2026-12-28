package org.llm4s.trace

import org.llm4s.llmconnect.model.{ ServiceTier, TokenUsage, UserMessage }
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.*

/**
 * The JSON of the two events that carry message content, `CompletionReceived` and `ToolExecuted`, key for key
 * (#3459): what `toJson` wrote in 1.0, plus the placement keys #2950 added. Written before the events gained
 * `agentContent`, which is a rule for the backend an event is handed to and no part of the JSON.
 */
class TraceEventWireFormatSpec extends AnyFlatSpec with Matchers {

  private val at     = Instant.parse("2026-12-02T10:00:00Z")
  private val run    = TraceContext.rootFor("run-1")
  private val chat   = run.spanFor("chat")
  private val placed = TraceSpan(chat.spanFor("content"), Some(chat), at.minusSeconds(1))

  private val completion = TraceEvent.CompletionReceived(
    id = "id-1",
    model = ModelName("m"),
    toolCalls = 1,
    content = "answer",
    timestamp = at,
    provider = Some(ProviderId("openai")),
    serverAddress = Some("api.example.com"),
    streamed = true,
    duration = Some(250.millis),
    responseModel = Some(ModelName("m-2026")),
    finishReasons = Seq("stop"),
    usage = Some(TokenUsage(10, 5, 15)),
    input = Seq(UserMessage("query"))
  )

  private val tool = TraceEvent.ToolExecuted("probe", """{"a":1}""", "result", 150.millis, success = true, at)

  private val completionJson =
    """{"event_type":"completion_received","timestamp":"2026-12-02T10:00:00Z","completion_id":"id-1","model":"m",""" +
      """"tool_calls":1,"content":"answer","provider":"openai","server_address":"api.example.com","streamed":true,""" +
      """"duration_ms":250,"response_model":"m-2026","finish_reasons":["stop"],"prompt_tokens":10,""" +
      """"completion_tokens":5"""

  private val toolJson =
    """{"event_type":"tool_executed","timestamp":"2026-12-02T10:00:00Z","tool_name":"probe","input":"{\"a\":1}",""" +
      """"output":"result","duration_ms":"150","success":true"""

  private val placement =
    s""","trace_id":"${run.traceId}","span_id":"${placed.context.spanId}","parent_span_id":"${chat.spanId}"}"""

  "TraceEvent.CompletionReceived" should "write the JSON it wrote in 1.0" in {
    completion.toJson.render() shouldBe completionJson + "}"
  }

  it should "write fast when a completion reports the Fast tier" in {
    completion.withServedTier(ServiceTier.Fast).toJson("served_tier").str shouldBe "fast"
  }

  it should "add only its placement when placed" in {
    completion.withSpan(placed).toJson.render() shouldBe completionJson + placement
  }

  it should "write the least it can: the four fields every completion has" in {
    TraceEvent.CompletionReceived("id-2", ModelName("m"), 0, "", at).toJson.render() shouldBe
      """{"event_type":"completion_received","timestamp":"2026-12-02T10:00:00Z","completion_id":"id-2","model":"m",""" +
      """"tool_calls":0,"content":""}"""
  }

  "TraceEvent.ToolExecuted" should "write the JSON it wrote in 1.0" in {
    tool.toJson.render() shouldBe toolJson + "}"
  }

  it should "add only its placement when placed" in {
    tool.withSpan(placed).toJson.render() shouldBe toolJson + placement
  }
}
