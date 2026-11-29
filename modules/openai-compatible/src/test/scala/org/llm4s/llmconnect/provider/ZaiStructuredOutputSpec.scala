package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.config.ZaiConfig
import org.llm4s.llmconnect.model.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.testkit.LocalProviderTestServer.*
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/**
 * #3066: Z.ai documents only `text` and `json_object` for `response_format`, so `ResponseFormat.JsonSchema` goes out
 * as `json_object` with the schema in a system message, reported `Adjusted`, on every GLM model.
 */
class ZaiStructuredOutputSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val schema = ujson.Obj(
    "type"       -> "object",
    "properties" -> ujson.Obj("color" -> ujson.Obj("type" -> "string"), "count" -> ujson.Obj("type" -> "integer")),
    "required"   -> ujson.Arr("color", "count")
  )

  private val schemaFormat = CompletionOptions().withResponseFormat(ResponseFormat.JsonSchema(schema))

  private val question = UserMessage("Report the colour blue and the count 3.")

  /** The request body `complete` sends to `model`, and the completion it returns. */
  private def sent(model: String, conversation: Conversation, options: CompletionOptions): (ujson.Value, Completion) = {
    val body       = new AtomicReference[String]()
    val completion = new AtomicReference[Completion]()
    withServer("/chat/completions") { exchange =>
      body.set(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
      sendJsonResponse(exchange, 200, openAICompletion("""{"color":"blue","count":3}""", model))
    } { baseUrl =>
      new ZaiClient(
        ZaiConfig(
          apiKey = Secret("test-key"),
          model = ModelName(model),
          baseUrl = BaseUrl(baseUrl),
          contextWindow = 128000,
          reserveCompletion = 4096
        )
      ).complete(conversation, options).map(completion.set).value
    }
    (ujson.read(body.get), completion.get)
  }

  private def text(message: ujson.Value): String =
    ZaiDialect.decodeContent(message("content")).getOrElse("")

  private def formatReports(completion: Completion): Seq[RequestAdjustment] =
    completion.adjustments.filter(_.option == RequestOption.ResponseFormat)

  "Z.ai" should "send a JSON schema as json_object with the schema in a new system message, on every family" in {
    Seq("glm-4.5-flash", "glm-4.6", "glm-5.2", "glm-5.3", "glm-5.3-flash", "glm-4-32b-0414-128k").foreach { model =>
      withClue(model) {
        val (body, completion) = sent(model, Conversation(Seq(question)), schemaFormat)
        body("response_format") shouldBe ujson.Obj("type" -> "json_object")
        val messages = body("messages").arr
        messages should have size 2
        messages.head("role").str shouldBe "system"
        // Z.ai's content is an array of text parts, the system message's too
        messages.head("content").arr.head("type").str shouldBe "text"
        text(messages.head) should include(schema.render())
        text(messages.head) should include("JSON")
        text(messages(1)) shouldBe question.content
        formatReports(completion) should matchPattern {
          case Seq(RequestAdjustment.Adjusted(RequestOption.ResponseFormat, "JsonSchema", _, _)) =>
        }
      }
    }
  }

  it should "append the schema to the conversation's own system message, keeping its text" in {
    val (body, _) = sent("glm-5.2", Conversation(Seq(SystemMessage("Be terse."), question)), schemaFormat)
    val messages  = body("messages").arr
    messages should have size 2
    messages.head("role").str shouldBe "system"
    text(messages.head) should startWith("Be terse.\n\n")
    text(messages.head) should include(schema.render())
  }

  it should "add a system message before the first message when that is not a system message" in {
    val (body, _) =
      sent("glm-5.2", Conversation(Seq(question, AssistantMessage("Noted."), SystemMessage("late"))), schemaFormat)
    body("messages").arr.map(_("role").str).toList shouldBe List("system", "user", "assistant", "system")
    text(body("messages")(3)) shouldBe "late"
  }

  it should "send ResponseFormat.Json as json_object, unchanged and unreported" in {
    val (body, completion) =
      sent("glm-4.6", Conversation(Seq(question)), CompletionOptions().withResponseFormat(ResponseFormat.Json))
    body("response_format") shouldBe ujson.Obj("type" -> "json_object")
    body("messages").arr should have size 1
    formatReports(completion) shouldBe empty
  }

  it should "send no response format and no instruction when none is asked for" in {
    val (body, completion) = sent("glm-4.6", Conversation(Seq(question)), CompletionOptions())
    body.obj.contains("response_format") shouldBe false
    body("messages").arr should have size 1
    formatReports(completion) shouldBe empty
  }

  "The standard dialect" should "send OpenAI's json_schema shape, unreported" in {
    val body = ujson.Obj("messages" -> ujson.Arr())
    OpenAICompatibleDialect.Standard.addResponseFormat(body, ModelName("m"), ResponseFormat.JsonSchema(schema)) shouldBe
      empty
    body("response_format")("type").str shouldBe "json_schema"
    body("messages").arr shouldBe empty
  }

  it should "report a format its encodeResponseFormat does not send as Dropped" in {
    object NoFormat extends OpenAICompatibleDialect {
      override def encodeResponseFormat(format: ResponseFormat): Option[ujson.Value] = None
    }
    val body = ujson.Obj()
    NoFormat.addResponseFormat(body, ModelName("m"), ResponseFormat.Json) should matchPattern {
      case Seq(RequestAdjustment.Dropped(RequestOption.ResponseFormat, _)) =>
    }
    body.obj.contains("response_format") shouldBe false
  }
}
