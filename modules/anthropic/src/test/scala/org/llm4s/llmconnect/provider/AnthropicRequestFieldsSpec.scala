package org.llm4s.llmconnect.provider

import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.config.AnthropicConfig
import org.llm4s.llmconnect.model.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.testkit.LocalProviderTestServer.{ sendJsonResponse, sendSseResponse, withServer }
import org.llm4s.toolapi.Schema
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/**
 * #3133: `responseFormat` goes as `output_config.format` to a model that takes it, the section's `headers` are sent,
 * a stream names the model the service served and has no overall limit unless the section sets one.
 */
class AnthropicRequestFieldsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val hi = Conversation(Seq(UserMessage("Hi")))

  private def config(baseUrl: String, model: String) =
    AnthropicConfig(
      apiKey = Secret("test-key"),
      model = ModelName(model),
      baseUrl = BaseUrl(baseUrl),
      contextWindow = 200000,
      reserveCompletion = 4096
    )

  private def reply(model: String): String =
    s"""{"id":"msg_1","type":"message","role":"assistant","model":"$model",
       |"content":[{"type":"text","text":"{}"}],"stop_reason":"end_turn","stop_sequence":null,
       |"usage":{"input_tokens":9,"output_tokens":4}}""".stripMargin

  /** The request body and headers `call` sends, and its result. */
  private def captured(model: String, configured: AnthropicConfig => AnthropicConfig = identity)(
    call: AnthropicClient => Result[Completion]
  ): (ujson.Value, Map[String, String], Result[Completion]) = {
    val body    = new AtomicReference[ujson.Value](ujson.Null)
    val headers = new AtomicReference[Map[String, String]](Map.empty)
    val result  = new AtomicReference[Result[Completion]]()
    withServer("/v1/messages") { exchange =>
      body.set(ujson.read(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)))
      import scala.jdk.CollectionConverters.*
      headers.set(exchange.getRequestHeaders.asScala.map((k, v) => k.toLowerCase -> v.asScala.mkString(",")).toMap)
      sendJsonResponse(exchange, 200, reply(model))
    }(baseUrl => result.set(call(new AnthropicClient(configured(config(baseUrl, model))))))
    (body.get, headers.get, result.get)
  }

  private val schema = ResponseFormat.JsonSchema(
    ujson.Obj(
      "type" -> "object",
      "properties" -> ujson.Obj(
        "name"    -> ujson.Obj("type" -> "string", "maxLength" -> 20),
        "minimum" -> ujson.Obj("type" -> "integer", "minimum" -> 1),
        "tags"    -> ujson.Obj("type" -> "array", "minItems" -> 2, "items" -> ujson.Obj("type" -> "string"))
      ),
      "required" -> ujson.Arr("name", "minimum", "tags")
    )
  )

  "A JsonSchema" should "go as output_config.format, fitted, to a model that takes structured outputs" in {
    val (body, _, result) =
      captured("claude-sonnet-4-5")(_.complete(hi, CompletionOptions().withResponseFormat(schema)))
    val sent = body("output_config")("format")
    sent("type").str shouldBe "json_schema"
    sent("schema")("additionalProperties") shouldBe ujson.False
    // a property named like a keyword stays; the keywords themselves go
    sent("schema")("properties").obj.keySet shouldBe Set("name", "minimum", "tags")
    sent("schema")("properties")("name").obj.contains("maxLength") shouldBe false
    sent("schema")("properties")("minimum").obj.contains("minimum") shouldBe false
    sent("schema")("properties")("tags").obj.contains("minItems") shouldBe false
    // the instruction is not also in the system prompt
    body.obj.contains("system") shouldBe false
    result.value.adjustments.collect { case a: RequestAdjustment.Adjusted => a.option } should contain(
      RequestOption.ResponseFormat
    )
  }

  it should "sit beside the effort in output_config" in {
    val options      = CompletionOptions().withResponseFormat(schema).withReasoning(ReasoningEffort.High)
    val (body, _, _) = captured("claude-sonnet-5-5")(_.complete(hi, options))
    body("output_config")("format")("type").str shouldBe "json_schema"
    body("output_config")("effort").str shouldBe "high"
  }

  it should "stay a system-prompt instruction, reported, for a model without structured outputs" in {
    val (body, _, result) =
      captured("claude-3-5-haiku-20241022")(_.complete(hi, CompletionOptions().withResponseFormat(schema)))
    body.obj.contains("output_config") shouldBe false
    body("system").toString should include("conforming exactly to this schema")
    result.value.adjustments should contain(
      RequestAdjustment.Adjusted(
        RequestOption.ResponseFormat,
        "JsonSchema",
        "a system-prompt instruction",
        "claude-3-5-haiku-20241022 takes no output_config.format; nothing enforces the schema"
      )
    )
  }

  "AnthropicStructuredOutput.fitted" should "remove uniqueItems and the other array constraints, reporting them" in {
    val unique = ujson.Obj(
      "type" -> "object",
      "properties" -> ujson.Obj(
        "ids" -> ujson.Obj(
          "type"        -> "array",
          "uniqueItems" -> true,
          "contains"    -> ujson.Obj("type" -> "string"),
          "minItems"    -> 1,
          "items"       -> ujson.Obj("type" -> "string", "pattern" -> "^[a-z]+$")
        )
      )
    )
    val (fitted, removed) = AnthropicStructuredOutput.fitted(unique)
    removed shouldBe Set("uniqueItems", "contains")
    val ids = fitted("properties")("ids")
    ids.obj.keySet should contain noneOf ("uniqueItems", "contains")
    ids("minItems").num shouldBe 1
    ids("items")("pattern").str shouldBe "^[a-z]+$"
  }

  it should "leave a schema it accepts unchanged apart from additionalProperties" in {
    val derived           = Schema.`object`[AnyRef]("Invoice").withRequiredField("vendor", Schema.string("Vendor"))
    val (fitted, removed) = AnthropicStructuredOutput.fitted(derived.toJsonSchema(strict = true))
    removed shouldBe empty
    fitted("additionalProperties") shouldBe ujson.False
  }

  "The section's headers" should "be sent on every request" in {
    val (_, headers, _) = captured("claude-sonnet-4-5", _.withHeaders(Map("X-Gateway-Route" -> "eu-1")))(
      _.complete(hi, CompletionOptions())
    )
    headers.get("x-gateway-route") shouldBe Some("eu-1")
    headers.get("x-api-key") shouldBe Some("test-key")
  }

  they should "refuse a header that carries the credential, and keep their values out of toString" in {
    val refused =
      AnthropicConfig.validate(config("https://api.anthropic.com", "m").withHeaders(Map("X-Api-Key" -> "k")))
    refused.left.value shouldBe a[ConfigurationError]
    refused.left.value.message should include("X-Api-Key")
    config("https://api.anthropic.com", "m").withHeaders(Map("X-Route" -> "secret-value")).toString should
      (include("X-Route").and(not).include("secret-value"))
  }

  "A stream" should "name the model message_start reports, as complete names the reply's" in {
    val events = Seq(
      "message_start" ->
        """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","content":[],"model":"claude-sonnet-4-5-20250929","stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":9,"output_tokens":0}}}""",
      "content_block_start" -> """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
      "content_block_delta" -> """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
      "content_block_stop"  -> """{"type":"content_block_stop","index":0}""",
      "message_delta" ->
        """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":4}}""",
      "message_stop" -> """{"type":"message_stop"}"""
    ).map((event, data) => s"event: $event\ndata: $data\n\n").mkString
    withServer("/v1/messages")(sendSseResponse(_, events)) { baseUrl =>
      new AnthropicClient(config(baseUrl, "claude-sonnet-4-5"))
        .streamComplete(hi)(_ => ())
        .map(_.model) shouldBe Right(ModelName("claude-sonnet-4-5-20250929"))
    }
  }

  it should "have no overall limit when the section sets no timeouts.stream, only the SDK's idle limit" in {
    val timeout = AnthropicClient.UnboundedStream.getTimeout
    timeout.request() shouldBe java.time.Duration.ZERO
    timeout.read() shouldBe com.anthropic.core.Timeout.default().read()
  }
}
