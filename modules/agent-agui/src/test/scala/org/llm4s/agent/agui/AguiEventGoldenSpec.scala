package org.llm4s.agent.agui

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Each event's wire JSON, pinned. The expected JSON is written by hand from AG-UI's published 1.0 schema
 * (https://github.com/ag-ui-protocol/ag-ui/blob/release/2026-12-03/docs/spec/1.0/schema.json, the `*Event`,
 * `Interrupt`, `RunFinished*Outcome` and `TokenUsage` definitions), never from the code under test, and every fixture
 * is also validated against that schema ([[AguiSchema]]).
 */
class AguiEventGoldenSpec extends AnyFlatSpec with Matchers:

  private def golden(event: AguiEvent, expected: String) =
    val json = event.toJson
    json shouldBe ujson.read(expected)
    AguiSchema.errors(json) shouldBe Nil

  private val interrupt = AguiInterrupt(
    "i1",
    "tool_call",
    message = Some("needs approval"),
    toolCallId = Some("c1"),
    responseSchema = Some(AguiInterrupt.approvalSchema),
    metadata = ujson.Obj("ag-ui:tool-execution" -> "server", "llm4s" -> ujson.Obj("tool" -> "rm"))
  )

  "RUN_STARTED" should "carry threadId, runId, protocolVersion 1.0 and the llm4s run in metadata" in {
    golden(
      AguiEvent.RunStarted("t1", "run-a", Some("r1")),
      """{"type":"RUN_STARTED","threadId":"t1","runId":"run-a","protocolVersion":"1.0",
         "metadata":{"llm4s":{"runId":"r1"}}}"""
    )
  }

  it should "leave out metadata when no llm4s run starts" in {
    golden(
      AguiEvent.RunStarted("t1", "run-a", None),
      """{"type":"RUN_STARTED","threadId":"t1","runId":"run-a","protocolVersion":"1.0"}"""
    )
  }

  "RUN_FINISHED" should "carry a success outcome, the result and the usage" in {
    val usage = ujson.Obj("model" -> "m", "inputTokens" -> 3, "outputTokens" -> 4, "totalTokens" -> 7)
    golden(
      AguiEvent.RunFinished("t1", "run-a", Some(ujson.Str("hi")), AguiOutcome.Success, Vector(usage)),
      """{"type":"RUN_FINISHED","threadId":"t1","runId":"run-a","result":"hi","outcome":{"type":"success"},
         "usage":[{"model":"m","inputTokens":3,"outputTokens":4,"totalTokens":7}]}"""
    )
  }

  it should "leave out a missing or null result (the schema forbids null) and empty usage" in {
    val expected = """{"type":"RUN_FINISHED","threadId":"t1","runId":"run-a","outcome":{"type":"cancelled"}}"""
    golden(AguiEvent.RunFinished("t1", "run-a", None, AguiOutcome.Cancelled, Vector.empty), expected)
    golden(AguiEvent.RunFinished("t1", "run-a", Some(ujson.Null), AguiOutcome.Cancelled, Vector.empty), expected)
  }

  it should "carry an interrupt outcome with its interrupts" in {
    golden(
      AguiEvent.RunFinished("t1", "run-a", None, AguiOutcome.Interrupt(Vector(interrupt)), Vector.empty),
      """{"type":"RUN_FINISHED","threadId":"t1","runId":"run-a","outcome":{"type":"interrupt","interrupts":[
           {"id":"i1","reason":"tool_call","message":"needs approval","toolCallId":"c1",
            "responseSchema":{"type":"object","properties":{"approved":{"type":"boolean"},
              "editedArgs":{"type":"object"},"reason":{"type":"string"}},"required":["approved"]},
            "metadata":{"ag-ui:tool-execution":"server","llm4s":{"tool":"rm"}}}]}}"""
    )
  }

  it should "name the client's pending calls in a success, and in the metadata of an interrupt" in {
    golden(
      AguiEvent
        .RunFinished("t1", "run-a", None, AguiOutcome.ClientTools(Vector("c1", "c2"), Vector.empty), Vector.empty),
      """{"type":"RUN_FINISHED","threadId":"t1","runId":"run-a",
         "outcome":{"type":"success","pendingToolCallIds":["c1","c2"]}}"""
    )
    val approval = AguiInterrupt("i1", "tool_call")
    golden(
      AguiEvent.RunFinished("t1", "run-a", None, AguiOutcome.ClientTools(Vector("c1"), Vector(approval)), Vector.empty),
      """{"type":"RUN_FINISHED","threadId":"t1","runId":"run-a",
         "outcome":{"type":"interrupt","interrupts":[{"id":"i1","reason":"tool_call"}]},
         "metadata":{"llm4s":{"pendingToolCallIds":["c1"]}}}"""
    )
  }

  "An Interrupt" should "carry subagentRunId and leave out what it does not have" in {
    golden(
      AguiEvent.RunFinished(
        "t1",
        "run-a",
        None,
        AguiOutcome.Interrupt(Vector(AguiInterrupt("p~c", "input_required", subagentRunId = Some("child-run")))),
        Vector.empty
      ),
      """{"type":"RUN_FINISHED","threadId":"t1","runId":"run-a","outcome":{"type":"interrupt","interrupts":[
           {"id":"p~c","reason":"input_required","subagentRunId":"child-run"}]}}"""
    )
  }

  "RUN_ERROR" should "carry the message and code" in {
    golden(
      AguiEvent.RunError("the run failed", Some("llm4s:failed")),
      """{"type":"RUN_ERROR","message":"the run failed","code":"llm4s:failed"}"""
    )
  }

  "The text message events" should "carry messageId, role assistant and delta" in {
    golden(AguiEvent.TextMessageStart("m"), """{"type":"TEXT_MESSAGE_START","messageId":"m","role":"assistant"}""")
    golden(
      AguiEvent.TextMessageContent("m", "hi\nthere"),
      """{"type":"TEXT_MESSAGE_CONTENT","messageId":"m","delta":"hi\nthere"}"""
    )
    golden(AguiEvent.TextMessageEnd("m"), """{"type":"TEXT_MESSAGE_END","messageId":"m"}""")
  }

  "The reasoning events" should "carry messageId, role reasoning and delta" in {
    golden(AguiEvent.ReasoningStart("m"), """{"type":"REASONING_START","messageId":"m"}""")
    golden(
      AguiEvent.ReasoningMessageStart("m"),
      """{"type":"REASONING_MESSAGE_START","messageId":"m","role":"reasoning"}"""
    )
    golden(
      AguiEvent.ReasoningMessageContent("m", "hmm"),
      """{"type":"REASONING_MESSAGE_CONTENT","messageId":"m","delta":"hmm"}"""
    )
    golden(AguiEvent.ReasoningMessageEnd("m"), """{"type":"REASONING_MESSAGE_END","messageId":"m"}""")
    golden(AguiEvent.ReasoningEnd("m"), """{"type":"REASONING_END","messageId":"m"}""")
  }

  "The tool call events" should "carry toolCallId, toolCallName, parentMessageId and the arguments as a string" in {
    golden(
      AguiEvent.ToolCallStart("c1", "search", Some("m")),
      """{"type":"TOOL_CALL_START","toolCallId":"c1","toolCallName":"search","parentMessageId":"m"}"""
    )
    golden(
      AguiEvent.ToolCallStart("c1", "search", None),
      """{"type":"TOOL_CALL_START","toolCallId":"c1","toolCallName":"search"}"""
    )
    golden(
      AguiEvent.ToolCallArgs("c1", """{"q":"x"}"""),
      """{"type":"TOOL_CALL_ARGS","toolCallId":"c1","delta":"{\"q\":\"x\"}"}"""
    )
    golden(AguiEvent.ToolCallEnd("c1"), """{"type":"TOOL_CALL_END","toolCallId":"c1"}""")
  }

  "TOOL_CALL_RESULT" should "carry messageId, toolCallId, content, role tool and isError in metadata" in {
    golden(
      AguiEvent.ToolCallResult("r.c1.result", "c1", "found", isError = true),
      """{"type":"TOOL_CALL_RESULT","messageId":"r.c1.result","toolCallId":"c1","content":"found","role":"tool",
         "metadata":{"llm4s":{"isError":true}}}"""
    )
  }

  "The state and messages events" should "carry snapshot, delta and messages" in {
    golden(AguiEvent.StateSnapshot(ujson.Obj()), """{"type":"STATE_SNAPSHOT","snapshot":{}}""")
    golden(
      AguiEvent.StateDelta(Vector(ujson.Obj("op" -> "add", "path" -> "/a", "value" -> 1))),
      """{"type":"STATE_DELTA","delta":[{"op":"add","path":"/a","value":1}]}"""
    )
    golden(
      AguiEvent.MessagesSnapshot(
        Vector(
          ujson.Obj("id" -> "t1.0", "role" -> "user", "content" -> "hi"),
          ujson.Obj(
            "id"   -> "t1.1",
            "role" -> "assistant",
            "toolCalls" -> ujson.Arr(
              ujson.Obj(
                "id"       -> "c1",
                "type"     -> "function",
                "function" -> ujson.Obj("name" -> "search", "arguments" -> "{}")
              )
            )
          ),
          ujson.Obj("id" -> "t1.2", "role" -> "tool", "content" -> "found", "toolCallId" -> "c1")
        )
      ),
      """{"type":"MESSAGES_SNAPSHOT","messages":[
           {"id":"t1.0","role":"user","content":"hi"},
           {"id":"t1.1","role":"assistant","toolCalls":[{"id":"c1","type":"function",
             "function":{"name":"search","arguments":"{}"}}]},
           {"id":"t1.2","role":"tool","content":"found","toolCallId":"c1"}]}"""
    )
  }

  "CUSTOM and RAW" should "carry name and value, and event with source llm4s" in {
    golden(
      AguiEvent.Custom("llm4s.live_gap", ujson.Obj("dropped" -> 2, "lagging" -> false)),
      """{"type":"CUSTOM","name":"llm4s.live_gap","value":{"dropped":2,"lagging":false}}"""
    )
    golden(
      AguiEvent.Raw(ujson.Obj("seq" -> 1)),
      """{"type":"RAW","event":{"seq":1},"source":"llm4s"}"""
    )
  }

  "toJson" should "copy the values it holds, so changing the JSON leaves the event alone" in {
    val value = ujson.Obj("a" -> 1)
    val event = AguiEvent.Custom("n", value)
    event.toJson("value")("a") = 2
    value("a").num shouldBe 1
    event.toJson("value")("a").num shouldBe 1
  }

  "The schema check" should "refuse what the schema forbids, so a passing check means something" in {
    AguiSchema.errors(
      ujson.read("""{"type":"RUN_FINISHED","threadId":"t","runId":"r","result":null}""")
    ) should not be empty
    AguiSchema.errors(ujson.read("""{"type":"TEXT_MESSAGE_START","messageId":"m","extra":1}""")) should not be empty
    AguiSchema.errors(ujson.read("""{"type":"RUN_FINISHED","threadId":"t","runId":"r",
      "outcome":{"type":"interrupt","interrupts":[]}}""")) should not be empty
    AguiSchema.errors(ujson.read("""{"type":"REASONING_MESSAGE_START","messageId":"m"}""")) should not be empty
  }

  "AguiSse.frame" should "write one data line ended by a blank line, with no event or id line" in {
    val frame = AguiSse.frame(AguiEvent.TextMessageContent("m", "a\nb"))
    frame shouldBe "data: {\"type\":\"TEXT_MESSAGE_CONTENT\",\"messageId\":\"m\",\"delta\":\"a\\nb\"}\n\n"
    (frame.dropRight(2) should not).include("\n")
    AguiSse.ContentType shouldBe "text/event-stream"
  }
