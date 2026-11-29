package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.{ ProviderExchange, ProviderExchangeLogging, ProviderExchangeSink }
import org.llm4s.llmconnect.model.*
import org.llm4s.llmconnect.provider.BedrockTestSupport.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.testkit.LocalProviderTestServer.{ sendJsonResponse, withServer }
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable.ListBuffer

/**
 * #3128 and #3129: the Converse request for a call without tools over a tool history, Claude's sampling and
 * thinking rules, a structured-output request, a listener that throws, and the logged exchange.
 */
class BedrockClaudeRequestSpec extends AnyWordSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val Sonnet45 = "anthropic.claude-sonnet-4-5-20250929-v1:0"
  private val Sonnet55 = "us.anthropic.claude-sonnet-5-5"

  private val hi = Conversation(Seq(UserMessage("hi")))

  /** The Converse body `options` sends for `model`, and the result. */
  private def sent(
    model: String,
    options: CompletionOptions,
    conv: Conversation = hi
  ): (ujson.Value, org.llm4s.types.Result[Completion]) = {
    val seen   = new AtomicReference[ujson.Value](ujson.Null)
    val result = new AtomicReference[org.llm4s.types.Result[Completion]]()
    withServer("/") { ex =>
      seen.set(ujson.read(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)))
      sendJsonResponse(ex, 200, converseResponse("ok"))
    } { url =>
      val client = new BedrockClient(config(url, model))
      result.set(client.complete(conv, options))
      client.close()
    }
    (seen.get, result.get)
  }

  private def adjustments(result: org.llm4s.types.Result[Completion]): Seq[RequestAdjustment] =
    result.value.adjustments

  "A request without tools over a tool history" should {

    "send the calls and results as text, never as toolUse and toolResult blocks" in {
      val conv = Conversation(
        Seq(
          UserMessage("Weather?"),
          AssistantMessage(None, Seq(ToolCall(ToolCallId("tc-1"), "get_weather", ujson.Obj("city" -> "Paris")))),
          ToolMessage(toolCallId = ToolCallId("tc-1"), content = """{"temp":22}"""),
          UserMessage("Summarise the conversation.")
        )
      )
      val (body, result) = sent(Model, CompletionOptions(), conv)
      result.isRight shouldBe true
      body.obj.contains("toolConfig") shouldBe false
      val blocks = body("messages").arr.flatMap(_("content").arr)
      blocks.exists(b => b.obj.contains("toolUse") || b.obj.contains("toolResult")) shouldBe false
      val texts = blocks.flatMap(_.obj.get("text")).map(_.str)
      texts.exists(t => t.contains("get_weather") && t.contains("Paris")) shouldBe true
      texts.exists(_.contains("""{"temp":22}""")) shouldBe true
    }
  }

  "Claude's sampling rules" should {

    "drop topP beside a temperature, and report it" in {
      val (body, result) = sent(Sonnet45, CompletionOptions().withTemperature(0.7).withTopP(0.9))
      body("inferenceConfig")("temperature").num shouldBe 0.7 +- 1e-6
      body("inferenceConfig").obj.contains("topP") shouldBe false
      adjustments(result).collect { case RequestAdjustment.Dropped(option, _) => option } should contain(
        RequestOption.TopP
      )
    }

    "send both to a model that is not Claude" in {
      val (body, _) = sent(Model, CompletionOptions().withTemperature(0.7).withTopP(0.9))
      body("inferenceConfig").obj.contains("topP") shouldBe true
    }
  }

  "A structured-output request" should {

    "carry the schema as a system-prompt instruction, reported" in {
      val schema      = ujson.Obj("type" -> "object", "properties" -> ujson.Obj("a" -> ujson.Obj("type" -> "string")))
      val (body, res) = sent(Model, CompletionOptions().withResponseFormat(ResponseFormat.JsonSchema(schema)))
      body("system").arr.map(_("text").str).last should include("conforming exactly to this schema")
      adjustments(res).collect { case a: RequestAdjustment.Adjusted => a.option } should contain(
        RequestOption.ResponseFormat
      )
    }
  }

  "Extended thinking on Claude" should {

    "send a budget fitted below maxTokens, and no temperature, for a reasoning level" in {
      val (body, result) =
        sent(Sonnet45, CompletionOptions().withReasoning(ReasoningEffort.High).withTemperature(0.5).withMaxTokens(8000))
      val thinking = body("additionalModelRequestFields")("thinking")
      thinking("type").str shouldBe "enabled"
      thinking("budget_tokens").num.toInt should be < 8000
      body("inferenceConfig")("maxTokens").num shouldBe 8000
      body("inferenceConfig").obj.contains("temperature") shouldBe false
      adjustments(result).collect { case RequestAdjustment.Dropped(option, _) => option } should (contain(
        RequestOption.Temperature
      ).and(not).contain(RequestOption.Reasoning))
    }

    "set maxTokens when the caller set none, so the budget fits" in {
      val (body, _) = sent(Sonnet45, CompletionOptions().withThinking(Thinking.budget(4096).toOption.get))
      val maxTokens = body("inferenceConfig")("maxTokens").num.toInt
      body("additionalModelRequestFields")("thinking")("budget_tokens").num.toInt should be < maxTokens
    }

    "send adaptive thinking and the effort to a model that takes only that" in {
      val (body, _) = sent(Sonnet55, CompletionOptions().withReasoning(ReasoningEffort.High))
      body("additionalModelRequestFields")("thinking")("type").str shouldBe "adaptive"
      body("additionalModelRequestFields")("output_config")("effort").str shouldBe "high"
    }

    "stay unsent, and reported, for a model that is not Claude" in {
      val (body, result) = sent(Model, CompletionOptions().withReasoning(ReasoningEffort.High))
      body.obj.contains("additionalModelRequestFields") shouldBe false
      adjustments(result).collect { case RequestAdjustment.Dropped(option, _) => option } should contain(
        RequestOption.Reasoning
      )
    }
  }

  "A listener that throws" should {

    "fail the stream with an error rather than an exception" in {
      withServer("/")(sendEventStream(_, textStream("one", "two"))) { url =>
        val client = new BedrockClient(config(url))
        val result = client.streamComplete(hi, CompletionOptions())(_ => throw new IllegalStateException("listener"))
        result.isLeft shouldBe true
        client.close()
      }
    }
  }

  "The logged exchange of a non-streamed call" should {

    "record the request's options and the reply's usage" in {
      val exchanges = ListBuffer.empty[ProviderExchange]
      val sink = new ProviderExchangeSink {
        override def record(exchange: ProviderExchange): Unit = exchanges += exchange
      }
      withServer("/")(sendJsonResponse(_, 200, converseResponse("ok"))) { url =>
        val client = new BedrockClient(config(url), exchangeLogging = ProviderExchangeLogging.Enabled(sink))
        client.complete(hi, CompletionOptions().withMaxTokens(123).withTopP(0.5)).isRight shouldBe true
        client.close()
      }
      val request = ujson.read(exchanges.head.requestBody)
      request("maxTokens").num shouldBe 123
      request("topP").num shouldBe 0.5
      ujson.read(exchanges.head.responseBody.getOrElse(fail("no response")))("usage")("outputTokens").num shouldBe 8
    }
  }
}
