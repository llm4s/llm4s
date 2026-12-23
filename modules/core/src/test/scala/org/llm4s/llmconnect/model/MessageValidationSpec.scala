package org.llm4s.llmconnect.model

import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.error.{ LLMError, ValidationError }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Every message validation names the field it rejects, and gives the reason as the violation (#2796). */
class MessageValidationSpec extends AnyFlatSpec with Matchers {

  private def rejected(result: Either[LLMError, ?]): ValidationError =
    result match {
      case Left(e: ValidationError) => e
      case other                    => fail(s"expected a ValidationError, got $other")
    }

  private def assertRejects(result: Either[LLMError, ?], field: String, reason: String) = {
    val error = rejected(result)
    error.field shouldBe field
    error.violations shouldBe List(reason)
    error.message shouldBe s"Invalid $field: $reason"
  }

  "Message.system" should "reject blank content, naming the content field" in {
    assertRejects(Message.system(" "), "content", "System message content cannot be empty")
  }

  "Message.user" should "reject blank content, naming the content field" in {
    assertRejects(Message.user(""), "content", "User message content cannot be empty")
  }

  "Message.assistant" should "reject a message with neither content nor tool calls, naming the content field" in {
    assertRejects(Message.assistant(" "), "content", "Assistant message must have either content or tool calls")
  }

  "Message.tool" should "reject blank content, naming the content field" in {
    assertRejects(Message.tool(" ", ToolCallId("call-1")), "content", "Tool message content cannot be empty")
  }

  it should "reject a blank tool call id, naming the toolCallId field" in {
    assertRejects(Message.tool("ok", ToolCallId(" ")), "toolCallId", "Tool call ID cannot be empty")
  }

  "Message.validate" should "reject a blank system message, naming the content field" in {
    assertRejects(SystemMessage(" ").validate, "content", "system message content cannot be empty")
  }

  "AssistantMessage.validate" should "reject a message with neither content nor tool calls, naming the content field" in {
    assertRejects(
      AssistantMessage(" ").validate,
      "content",
      "Assistant message must have either content or tool calls"
    )
  }

  "ToolMessage.validate" should "reject blank content and a blank call id together, naming the toolMessage field" in {
    val error = rejected(ToolMessage(Vector.empty, ToolCallId(" ")).validate)
    error.field shouldBe "toolMessage"
    error.violations shouldBe List("Tool message content cannot be empty", "Tool call ID cannot be empty")
    error.message shouldBe "Invalid toolMessage: Tool message content cannot be empty, Tool call ID cannot be empty"
  }

  it should "reject a blank call id alone, naming the toolMessage field" in {
    assertRejects(ToolMessage("ok", ToolCallId(" ")).validate, "toolMessage", "Tool call ID cannot be empty")
  }

  "Message.validateConversation" should "name the conversation field and list each violation once" in {
    val error =
      rejected(Message.validateConversation(List(UserMessage("hi"), ToolMessage("orphan", ToolCallId("call-9")))))
    error.field shouldBe "conversation"
    error.violations should not be empty
    error.violations should not contain "conversation"
    error.message shouldBe s"Invalid conversation: ${error.violations.mkString(", ")}"
  }

  // #2809: the name of a call that is not in the history was the sentinel "unknown-tool"
  "ToolMessage.findToolCallName" should "be the name of the call it answers, and None when that call is not there" in {
    val history = Seq[Message](
      UserMessage("weather?"),
      AssistantMessage(None, Seq(ToolCall(ToolCallId("call-1"), "get_weather", ujson.Obj())))
    )

    ToolMessage("sunny", ToolCallId("call-1")).findToolCallName(history) shouldBe Some("get_weather")
    ToolMessage("sunny", ToolCallId("call-2")).findToolCallName(history) shouldBe None
    ToolMessage("sunny", ToolCallId("call-1")).findToolCallName(Seq.empty) shouldBe None
  }

  it should "find a call in an earlier assistant message when a later one has other calls" in {
    val history = Seq[Message](
      UserMessage("weather and time?"),
      AssistantMessage(None, Seq(ToolCall(ToolCallId("call-1"), "get_weather", ujson.Obj()))),
      ToolMessage("sunny", ToolCallId("call-1")),
      AssistantMessage(None, Seq(ToolCall(ToolCallId("call-2"), "get_time", ujson.Obj())))
    )

    ToolMessage("sunny", ToolCallId("call-1")).findToolCallName(history) shouldBe Some("get_weather")
    ToolMessage("noon", ToolCallId("call-2")).findToolCallName(history) shouldBe Some("get_time")
  }

  it should "pick the call with the matching id among several calls of one message" in {
    val history = Seq[Message](
      AssistantMessage(
        None,
        Seq(
          ToolCall(ToolCallId("call-1"), "get_weather", ujson.Obj()),
          ToolCall(ToolCallId("call-2"), "get_time", ujson.Obj()),
          ToolCall(ToolCallId("call-3"), "get_news", ujson.Obj())
        )
      )
    )

    ToolMessage("noon", ToolCallId("call-2")).findToolCallName(history) shouldBe Some("get_time")
    ToolMessage("quiet", ToolCallId("call-3")).findToolCallName(history) shouldBe Some("get_news")
  }

  it should "look only at assistant messages: a user or tool message naming the id is not a call" in {
    val history = Seq[Message](
      SystemMessage("call-1"),
      UserMessage("call-1"),
      ToolMessage("sunny", ToolCallId("call-1")),
      AssistantMessage("no calls here")
    )

    ToolMessage("sunny", ToolCallId("call-1")).findToolCallName(history) shouldBe None
  }

  "Message.validateConversation" should "accept several system messages that all lead, as a prompt and history digests" in {
    val conversation = Seq[Message](
      SystemMessage("You are a helpful assistant."),
      SystemMessage("[HISTORY_SUMMARY] The user asked about the order earlier."),
      SystemMessage("[HISTORY_SUMMARY] The order shipped on Monday."),
      UserMessage("When does it arrive?")
    )

    Message.validateConversation(conversation) shouldBe Right(())
  }

  it should "still refuse a second system message after the conversation has begun" in {
    val conversation =
      Seq[Message](SystemMessage("You are a helpful assistant."), UserMessage("Hi"), SystemMessage("Be brief."))

    rejected(Message.validateConversation(conversation)).violations shouldBe List(
      "System message at index 2 follows a non-system message - system messages belong at the start"
    )
  }

  it should "refuse two tool responses to one call" in {
    val conversation = Seq[Message](
      UserMessage("What is the weather?"),
      AssistantMessage(None, Seq(ToolCall(ToolCallId("call-1"), "get_weather", ujson.Obj()))),
      ToolMessage("sunny", ToolCallId("call-1")),
      ToolMessage("raining", ToolCallId("call-1"))
    )

    rejected(Message.validateConversation(conversation)).violations shouldBe List(
      "Tool call 'call-1' at 1 has 2 tool responses, at messages 2, 3; it must have exactly one"
    )
  }

  it should "accept a call id a later message reuses, each call with its own response" in {
    val call = ToolCall(ToolCallId("call-1"), "get_weather", ujson.Obj())
    val conversation = Seq[Message](
      UserMessage("Weather in Paris?"),
      AssistantMessage(None, Seq(call)),
      ToolMessage("sunny", ToolCallId("call-1")),
      AssistantMessage("Sunny in Paris."),
      UserMessage("And in Rome?"),
      AssistantMessage(None, Seq(call)),
      ToolMessage("raining", ToolCallId("call-1"))
    )

    Message.validateConversation(conversation) shouldBe Right(())
  }
}
