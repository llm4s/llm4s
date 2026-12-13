package org.llm4s.llmconnect.provider

import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.llmconnect.model.*
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

class GeminiBlockedSpec extends AnyFlatSpec with Matchers {

  private val gemini = ProviderId("gemini")

  private val filterReasons = Seq(
    "SAFETY",
    "RECITATION",
    "LANGUAGE",
    "BLOCKLIST",
    "PROHIBITED_CONTENT",
    "SPII",
    "IMAGE_SAFETY",
    "IMAGE_PROHIBITED_CONTENT",
    "IMAGE_RECITATION",
    "ESCALATION"
  )

  private val otherReasons = Seq("STOP", "MAX_TOKENS", "OTHER", "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL")

  /** A response whose first candidate ended `reason`, with the given parts. */
  private def ended(reason: String, parts: ujson.Value*): ujson.Value =
    ujson.Obj(
      "candidates" -> ujson.Arr(
        ujson.Obj("content" -> ujson.Obj("parts" -> ujson.Arr(parts*)), "finishReason" -> reason)
      )
    )

  private def reply(message: AssistantMessage): Completion =
    Completion(id = "reply-1", created = Instant.EPOCH, model = ModelName("gemini-test"), message = message)

  private val emptyReply = reply(AssistantMessage(None, Seq.empty))
  private val textReply  = reply(AssistantMessage("partial answer"))
  private val callReply =
    reply(AssistantMessage(None, Seq(ToolCall(ToolCallId("call-1"), "lookup", ujson.Obj("q" -> "x")))))

  "GeminiBlocked.filtered" should "turn every content-filter finishReason into a reply error" in {
    filterReasons.foreach { reason =>
      withClue(s"$reason: ") {
        val error = GeminiBlocked.filtered(ended(reason), gemini)
        error.map(_.reason) shouldBe Some(reason)
        error.map(_.promptBlocked) shouldBe Some(false)
        error.map(_.provider) shouldBe Some(gemini)
        error.map(_.message) shouldBe Some(s"gemini returned no content: finishReason $reason")
      }
    }
  }

  it should "leave every other finishReason alone" in {
    otherReasons.foreach { reason =>
      withClue(s"$reason: ") {
        GeminiBlocked.filtered(ended(reason, ujson.Obj("text" -> "hi")), gemini) shouldBe None
      }
    }
  }

  it should "report a blocked prompt when there is no candidate but a blockReason" in {
    val json  = ujson.Obj("promptFeedback" -> ujson.Obj("blockReason" -> "SAFETY"))
    val error = GeminiBlocked.filtered(json, gemini)
    error.map(_.promptBlocked) shouldBe Some(true)
    error.map(_.reason) shouldBe Some("SAFETY")
    error.map(_.message) shouldBe Some("gemini blocked the prompt: blockReason SAFETY")
  }

  it should "return None when there is no candidate and no blockReason" in {
    GeminiBlocked.filtered(ujson.Obj("promptFeedback" -> ujson.Obj()), gemini) shouldBe None
    GeminiBlocked.filtered(ujson.Obj(), gemini) shouldBe None
  }

  it should "count the earlier stream text and the candidate's answer text, but not its thoughts" in {
    val json = ended(
      "SAFETY",
      ujson.Obj("text" -> "abcd"),
      ujson.Obj("text" -> "thinking hard", "thought" -> true),
      ujson.Obj("text" -> "ef")
    )
    GeminiBlocked.filtered(json, gemini, priorText = 10).map(_.message) shouldBe
      Some("gemini stopped the reply after 16 characters of text: finishReason SAFETY")
  }

  it should "count a part marked thought false as answer text" in {
    val json = ended("RECITATION", ujson.Obj("text" -> "abc", "thought" -> false))
    GeminiBlocked.filtered(json, gemini).map(_.message) shouldBe
      Some("gemini stopped the reply after 3 characters of text: finishReason RECITATION")
  }

  it should "use the no-content wording when only thoughts came before the filter" in {
    val json = ended("SAFETY", ujson.Obj("text" -> "thinking", "thought" -> true))
    GeminiBlocked.filtered(json, gemini).map(_.message) shouldBe
      Some("gemini returned no content: finishReason SAFETY")
  }

  it should "carry the usage the response reported" in {
    val json = ujson.Obj(
      "candidates"    -> ujson.Arr(ujson.Obj("finishReason" -> "SAFETY")),
      "usageMetadata" -> ujson.Obj("promptTokenCount" -> 7, "candidatesTokenCount" -> 3, "totalTokenCount" -> 10)
    )
    GeminiBlocked.filtered(json, gemini).flatMap(_.usage).map(u => (u.promptTokens, u.completionTokens)) shouldBe
      Some((7, 3))
  }

  "GeminiBlocked.mapped" should "map STOP to ToolCalls or Stop by whether the reply has calls" in {
    GeminiBlocked.mapped(Some("STOP"), hasCalls = true) shouldBe FinishReason.ToolCalls
    GeminiBlocked.mapped(Some("STOP"), hasCalls = false) shouldBe FinishReason.Stop
  }

  it should "map MAX_TOKENS to Length whether or not the reply has calls" in {
    GeminiBlocked.mapped(Some("MAX_TOKENS"), hasCalls = false) shouldBe FinishReason.Length
    GeminiBlocked.mapped(Some("MAX_TOKENS"), hasCalls = true) shouldBe FinishReason.Length
  }

  it should "read an empty or missing finishReason as Unknown" in {
    GeminiBlocked.mapped(Some(""), hasCalls = false) shouldBe FinishReason.Unknown
    GeminiBlocked.mapped(None, hasCalls = true) shouldBe FinishReason.Unknown
  }

  it should "keep any other finishReason as Other" in {
    GeminiBlocked.mapped(Some("CONTINUATION"), hasCalls = false) shouldBe FinishReason.Other("CONTINUATION")
    GeminiBlocked.mapped(Some("OTHER"), hasCalls = true) shouldBe FinishReason.Other("OTHER")
  }

  "GeminiBlocked.finishReason" should "read the first candidate's finishReason" in {
    GeminiBlocked.finishReason(ended("MAX_TOKENS")) shouldBe Some("MAX_TOKENS")
    GeminiBlocked.finishReason(ujson.Obj("candidates" -> ujson.Arr(ujson.Obj()))) shouldBe None
    GeminiBlocked.finishReason(ujson.Obj("candidates" -> ujson.Arr())) shouldBe None
  }

  it should "read only the first candidate when there are several" in {
    val stopThenSafety = ujson.Obj(
      "candidates" -> ujson.Arr(ujson.Obj("finishReason" -> "STOP"), ujson.Obj("finishReason" -> "SAFETY"))
    )
    val safetyThenStop = ujson.Obj(
      "candidates" -> ujson.Arr(ujson.Obj("finishReason" -> "SAFETY"), ujson.Obj("finishReason" -> "STOP"))
    )
    GeminiBlocked.finishReason(stopThenSafety) shouldBe Some("STOP")
    GeminiBlocked.filtered(stopThenSafety, gemini) shouldBe None
    GeminiBlocked.filtered(safetyThenStop, gemini).map(_.reason) shouldBe Some("SAFETY")
  }

  "GeminiBlocked.unanswered" should "name an abnormal finishReason when the reply is empty" in {
    GeminiBlocked.unanswered(Some("UNEXPECTED_TOOL_CALL"), emptyReply, "Gemini") shouldBe
      Some(ValidationError("response", "Gemini returned no content: finishReason UNEXPECTED_TOOL_CALL"))
    GeminiBlocked.unanswered(Some("OTHER"), emptyReply, "Vertex AI").map(_.message) shouldBe
      Some("Invalid response: Vertex AI returned no content: finishReason OTHER")
  }

  it should "leave an empty reply alone when it ended as asked or by a filter" in {
    (Seq("STOP", "MAX_TOKENS", "CONTINUATION") ++ filterReasons).foreach { reason =>
      withClue(s"$reason: ") {
        GeminiBlocked.unanswered(Some(reason), emptyReply, "Gemini") shouldBe None
      }
    }
    GeminiBlocked.unanswered(None, emptyReply, "Gemini") shouldBe None
  }

  it should "leave a reply with text or a tool call alone" in {
    GeminiBlocked.unanswered(Some("UNEXPECTED_TOOL_CALL"), textReply, "Gemini") shouldBe None
    GeminiBlocked.unanswered(Some("UNEXPECTED_TOOL_CALL"), callReply, "Gemini") shouldBe None
  }

  "GeminiBlocked.malformedCall" should "be the malformed-tool-call error for MALFORMED_FUNCTION_CALL" in {
    val error = GeminiBlocked.malformedCall(Some("MALFORMED_FUNCTION_CALL"), "Gemini")
    error shouldBe Some(
      ProcessingError(
        "tool-calls",
        "malformed tool call: Gemini ended the reply MALFORMED_FUNCTION_CALL: the model's function call was invalid"
      )
    )
    error.map(_.message).getOrElse("") should include("malformed tool call")
  }

  it should "be None for any other finishReason" in {
    (otherReasons.filterNot(_ == "MALFORMED_FUNCTION_CALL") ++ Seq("SAFETY")).foreach { reason =>
      withClue(s"$reason: ") {
        GeminiBlocked.malformedCall(Some(reason), "Gemini") shouldBe None
      }
    }
    GeminiBlocked.malformedCall(None, "Gemini") shouldBe None
  }
}
