package org.llm4s.llmconnect.provider

import com.sun.net.httpserver.HttpExchange
import org.llm4s.llmconnect.{ LlmClientOptions, ProviderExchange, ProviderExchangeLogging, ProviderExchangeSink }
import org.llm4s.llmconnect.config.{ ContextWindowResolver, OpenAIApi, OpenAIConfig, OpenAIReasoningSummary }
import org.llm4s.error.{
  ContentFilteredError,
  LLMError,
  ProcessingError,
  RateLimitError,
  ServiceError,
  UnsupportedContentPartError,
  ValidationError
}
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  CompletionOptions,
  FinishReason,
  ContentPart,
  Conversation,
  ReasoningEffort,
  RequestAdjustment,
  RequestOption,
  ResponseFormat,
  ServiceTier,
  SystemMessage,
  ThinkingBlock,
  ToolCall,
  ToolCallId,
  ToolMessage,
  UserMessage
}
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.llm4s.testkit.LocalProviderTestServer
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }

/** `OpenAIClient` on the Responses API over the real `openai-java` transport, against a local HTTP server. */
final class OpenAIResponsesWireSpec extends AnyFlatSpec with Matchers with EitherValues:
  import OpenAIResponsesFixtures.{
    functionCall,
    messageOf,
    reasoningItem,
    refusal,
    refusalPart,
    reply,
    textPart,
    message => outputMessage
  }

  private given mrs: ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()
  private given ContextWindowResolver     = ContextWindowResolver(mrs)

  final private case class Seen(method: String, path: String, authorization: Option[String], body: ujson.Value)

  private def capture(into: AtomicReference[Seen], exchange: HttpExchange): Unit =
    val body = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
    into.set(
      Seen(
        exchange.getRequestMethod,
        exchange.getRequestURI.getPath,
        Option(exchange.getRequestHeaders.getFirst("Authorization")),
        ujson.read(body)
      )
    )

  private val hello = Conversation(Seq(UserMessage("hello")))

  private def configFor(baseUrl: String, model: String): OpenAIConfig =
    OpenAIConfig.fromValues(ModelName(model), Secret("sk-test"), BaseUrl(s"$baseUrl/v1")).value

  private def responsesClient(
    baseUrl: String,
    model: String = "gpt-4o",
    summary: Option[OpenAIReasoningSummary] = None,
    keepReasoning: Boolean = true
  ): OpenAIClient =
    val config = configFor(baseUrl, model).withApi(OpenAIApi.Responses).withKeepReasoning(keepReasoning)
    OpenAIClient(summary.fold(config)(config.withReasoningSummary)).value

  "OpenAIClient on the Responses API" should "post to <baseUrl>/responses with store false and read the reply" in {
    val seen = new AtomicReference[Seen]()
    LocalProviderTestServer.withServer("/") { exchange =>
      capture(seen, exchange)
      LocalProviderTestServer.sendJsonResponse(exchange, 200, reply(outputMessage("hi")))
    } { baseUrl =>
      val client = responsesClient(baseUrl)
      val result = client.complete(hello, CompletionOptions(maxTokens = Some(64)))
      client.close()

      val completion = result.value
      completion.content shouldBe "hi"
      completion.created shouldBe Instant.ofEpochSecond(1700000000L)
      completion.usage.map(_.promptTokens) shouldBe Some(9)
      completion.usage.map(_.completionTokens) shouldBe Some(4) // 6 output less 2 reasoning
      completion.usage.flatMap(_.thinkingTokens) shouldBe Some(2)
      completion.usage.map(_.totalTokens) shouldBe Some(15)

      val request = seen.get()
      request.method shouldBe "POST"
      request.path shouldBe "/v1/responses"
      request.authorization shouldBe Some("Bearer sk-test")
      request.body("model").str shouldBe "gpt-4o"
      request.body("store").bool shouldBe false
      request.body("max_output_tokens").num shouldBe 64
      request.body("input")(0)("role").str shouldBe "user"
      request.body("input")(0)("content").str shouldBe "hello"
      request.body.obj.keySet should contain noneOf ("messages", "max_tokens", "previous_response_id", "include")
    }
  }

  it should "post to /chat/completions when api is unset or chat-completions" in {
    List(None, Some(OpenAIApi.ChatCompletions)).foreach { api =>
      val seen = new AtomicReference[Seen]()
      LocalProviderTestServer.withServer("/") { exchange =>
        capture(seen, exchange)
        LocalProviderTestServer.sendJsonResponse(
          exchange,
          200,
          LocalProviderTestServer.openAICompletion("hi", "gpt-4o")
        )
      } { baseUrl =>
        val client = OpenAIClient(configFor(baseUrl, "gpt-4o").withApi(api)).value
        val result = client.complete(hello, CompletionOptions())
        client.close()

        result.value.content shouldBe "hi"
        seen.get().path shouldBe "/v1/chat/completions"
      }
    }
  }

  it should "post a responses-only model to /responses on any base URL when api is unset" in {
    val seen = new AtomicReference[Seen]()
    LocalProviderTestServer.withServer("/") { exchange =>
      capture(seen, exchange)
      LocalProviderTestServer.sendJsonResponse(exchange, 200, reply(outputMessage("hi")))
    } { baseUrl =>
      val client = OpenAIClient(configFor(baseUrl, "o1-pro")).value
      val result = client.complete(hello, CompletionOptions())
      client.close()

      result.value.content shouldBe "hi"
      seen.get().path shouldBe "/v1/responses"
      seen.get().body("model").str shouldBe "o1-pro"
    }
  }

  it should "report a 404 from a gateway without /responses as the provider's service error" in {
    val requests = new AtomicInteger(0)
    LocalProviderTestServer.withServer("/") { exchange =>
      exchange.getRequestBody.readAllBytes(): Unit
      requests.incrementAndGet(): Unit
      LocalProviderTestServer.sendJsonResponse(
        exchange,
        404,
        """{"error":{"message":"Not found","type":"invalid_request_error"}}"""
      )
    } { baseUrl =>
      val client = responsesClient(baseUrl)
      val error  = client.complete(hello, CompletionOptions()).left.value
      client.close()

      error shouldBe a[ServiceError]
      error.asInstanceOf[ServiceError].status shouldBe 404
      error.asInstanceOf[ServiceError].provider shouldBe ProviderId("openai")
      requests.get() shouldBe 1
    }
  }

  // ---- the whole request ----

  final private case class Sent(result: Either[LLMError, org.llm4s.llmconnect.model.Completion], seen: Option[Seen]):
    def body: ujson.Value                                 = seen.getOrElse(fail("no request reached the server")).body
    def completion: org.llm4s.llmconnect.model.Completion = result.value

  private def send(
    conversation: Conversation,
    options: CompletionOptions = CompletionOptions(),
    model: String = "gpt-4o",
    summary: Option[OpenAIReasoningSummary] = None,
    keepReasoning: Boolean = true
  ): Sent =
    val seen = new AtomicReference[Seen]()
    var out  = Option.empty[Sent]
    LocalProviderTestServer.withServer("/") { exchange =>
      capture(seen, exchange)
      LocalProviderTestServer.sendJsonResponse(exchange, 200, reply(outputMessage("ok")))
    } { baseUrl =>
      val client = responsesClient(baseUrl, model, summary, keepReasoning)
      val result = client.complete(conversation, options)
      client.close()
      out = Some(Sent(result, Option(seen.get())))
    }
    out.get

  private lazy val bytes = IArray[Byte](1, 2, 3)

  private lazy val weatherTool =
    org.llm4s.toolapi
      .ToolBuilder[String](
        "get_weather",
        "Weather of a city",
        org.llm4s.toolapi.Schema.`object`[Map[String, Any]]("No parameters")
      )
      .withHandler(_ => Right("ok"))
      .build()
      .fold(e => fail(e.formatted), identity)

  it should "send a system message as an input message with role system, in its position" in {
    val sent = send(Conversation(Seq(UserMessage("a"), SystemMessage("be brief"), UserMessage("b"))))
    sent.body("input").arr.map(_("role").str).toSeq shouldBe Seq("user", "system", "user")
    sent.body("input")(1)("content").str shouldBe "be brief"
    sent.body.obj.keySet should not contain "instructions"
  }

  it should "send an image by URL and inline, and a PDF inline and by file id" in {
    val parts = Vector(
      ContentPart.Text("look"),
      ContentPart.image(MediaSource.Url(URI.create("https://example.com/cat.png")), MediaType.Png).value,
      ContentPart.image(MediaSource.Inline(bytes), MediaType.Png).value,
      ContentPart.document(MediaSource.Inline(bytes), MediaType.Pdf).value,
      ContentPart.document(MediaSource.ProviderFile("openai", "file-1"), MediaType.Pdf).value
    )
    val sent      = send(Conversation(Seq(UserMessage(parts))))
    val sentParts = sent.body("input")(0)("content").arr
    sentParts.map(_("type").str).toSeq shouldBe
      Seq("input_text", "input_image", "input_image", "input_file", "input_file")
    sentParts(0)("text").str shouldBe "look"
    sentParts(1)("image_url").str shouldBe "https://example.com/cat.png"
    sentParts(2)("image_url").str should startWith("data:image/png;base64,")
    sentParts(3)("file_data").str should startWith("data:application/pdf;base64,")
    sentParts(3)("filename").str shouldBe "document.pdf"
    sentParts(4)("file_id").str shouldBe "file-1"
  }

  it should "refuse a part it cannot send with an UnsupportedContentPartError, before any request" in {
    val pdfUrl = ContentPart.document(MediaSource.Url(URI.create("https://x.example/r.pdf")), MediaType.Pdf).value
    val sent   = send(Conversation(Seq(UserMessage(Vector(pdfUrl)))))
    sent.result.left.value shouldBe UnsupportedContentPartError(ProviderId("openai"), pdfUrl.kind, "user")
    sent.seen shouldBe None
  }

  it should "refuse audio, which the Responses API takes no part for, before any request (#3154)" in {
    val wav  = ContentPart.audio(MediaSource.Inline(bytes), MediaType.Wav).value
    val sent = send(Conversation(Seq(UserMessage(Vector(ContentPart.Text("listen"), wav)))))
    sent.result.left.value shouldBe UnsupportedContentPartError(ProviderId("openai"), wav.kind, "user")
    sent.seen shouldBe None
  }

  private lazy val call1 = ToolCall(ToolCallId("call_1"), "get_weather", ujson.Obj("city" -> "Paris"))
  private lazy val call2 = ToolCall(ToolCallId("call_2"), "get_time", ujson.Obj("zone" -> "CET"))

  private def kind(item: ujson.Value): String = item.obj.get("type").map(_.str).getOrElse(item("role").str)

  it should "send an assistant turn as its text, then one function_call per tool call, and a tool result as function_call_output" in {
    val sent = send(
      Conversation(
        Seq(
          UserMessage("go"),
          AssistantMessage(Some("checking"), Seq(call1, call2)),
          ToolMessage("18C", ToolCallId("call_1")),
          ToolMessage("12:00", ToolCallId("call_2")),
          UserMessage("thanks")
        )
      )
    )
    val input = sent.body("input").arr
    input.map(kind).toSeq shouldBe
      Seq("user", "assistant", "function_call", "function_call", "function_call_output", "function_call_output", "user")
    input(1)("content").str shouldBe "checking"
    input(2)("call_id").str shouldBe "call_1"
    input(2)("name").str shouldBe "get_weather"
    input(2)("arguments").str shouldBe """{"city":"Paris"}"""
    input(2).obj.keySet should not contain "id"
    input(4)("call_id").str shouldBe "call_1"
    input(4)("output").str shouldBe "18C"
    input(5)("call_id").str shouldBe "call_2"
    input(5).obj.keySet should not contain "id"
  }

  it should "send an assistant turn with tool calls and no text as its function_calls alone" in {
    val sent = send(
      Conversation(
        Seq(UserMessage("go"), AssistantMessage(None, Seq(call1)), ToolMessage("18C", ToolCallId("call_1")))
      )
    )
    sent.body("input").arr.map(kind).toSeq shouldBe Seq("user", "function_call", "function_call_output")
  }

  it should "send nothing for an assistant turn with no text and no tool calls" in {
    val sent = send(Conversation(Seq(UserMessage("a"), AssistantMessage(None, Seq.empty), UserMessage("b"))))
    sent.result.isRight shouldBe true
    sent.body("input").arr.map(kind).toSeq shouldBe Seq("user", "user")
  }

  it should "never send an assistant turn's thinking, sealed or not" in {
    val thinking = Seq(ThinkingBlock.Text("hm", Some("sig")), ThinkingBlock.Opaque(ProviderId("openai"), "blob"))
    val sent =
      send(Conversation(Seq(UserMessage("a"), AssistantMessage(Some("hi"), Seq.empty, thinking), UserMessage("b"))))
    sent.body("input").arr.map(kind).toSeq shouldBe Seq("user", "assistant", "user")
    (sent.body("input").render() should not).include("reasoning")
  }

  it should "send tools in the flat function shape" in {
    val sent = send(hello, CompletionOptions().withTools(Seq(weatherTool)))
    val tool = sent.body("tools")(0)
    tool("type").str shouldBe "function"
    tool("name").str shouldBe "get_weather"
    tool("description").str shouldBe "Weather of a city"
    tool("strict").bool shouldBe true
    tool("parameters")("type").str shouldBe "object"
    tool.obj.keySet should not contain "function"
  }

  it should "send a JSON response format as text.format" in {
    send(hello, CompletionOptions().withResponseFormat(ResponseFormat.Json)).body("text")("format")("type").str shouldBe
      "json_object"

    val schema = ujson.Obj("type" -> "object", "properties" -> ujson.Obj("a" -> ujson.Obj("type" -> "string")))
    val format =
      send(hello, CompletionOptions().withResponseFormat(ResponseFormat.JsonSchema(schema, "answer", strict = false)))
        .body("text")("format")
    format("type").str shouldBe "json_schema"
    format("name").str shouldBe "answer"
    format("strict").bool shouldBe false
    format("schema")("properties")("a")("type").str shouldBe "string"
    format.obj.keySet should not contain "json_schema"
  }

  it should "send the reasoning effort as reasoning.effort, with tools, as asked" in {
    val sent = send(
      hello,
      CompletionOptions().withTools(Seq(weatherTool)).withReasoning(ReasoningEffort.Low),
      model = "gpt-6.1-terra"
    )
    sent.body("reasoning")("effort").str shouldBe "low"
    sent.completion.adjustments shouldBe empty
  }

  it should "ask for encrypted reasoning from a reasoning model" in {
    val sent = send(hello, model = "gpt-6.1-terra")
    sent.body("include").arr.map(_.str).toSeq shouldBe Seq("reasoning.encrypted_content")
    sent.body("store").bool shouldBe false
  }

  it should "not ask for encrypted reasoning when keepReasoning is false" in {
    val sent = send(hello, model = "gpt-6.1-terra", keepReasoning = false)
    sent.body.obj.keySet should not contain "include"
  }

  it should "still send the effort and the summary setting when keepReasoning is false" in {
    val low = CompletionOptions().withReasoning(ReasoningEffort.Low)
    val sent =
      send(hello, low, model = "gpt-6.1-terra", summary = Some(OpenAIReasoningSummary.Auto), keepReasoning = false)
    sent.body("reasoning")("effort").str shouldBe "low"
    sent.body("reasoning")("summary").str shouldBe "auto"
    sent.body.obj.keySet should not contain "include"
  }

  it should "not ask a non-reasoning model for encrypted reasoning" in {
    val sent = send(hello, summary = Some(OpenAIReasoningSummary.Auto))
    sent.body.obj.keySet should not contain "include"
    sent.body.obj.keySet should not contain "reasoning"
  }

  it should "send the configured reasoning summary beside the effort" in {
    val low  = CompletionOptions().withReasoning(ReasoningEffort.Low)
    val sent = send(hello, low, model = "gpt-6.1-terra", summary = Some(OpenAIReasoningSummary.Auto))
    sent.body("reasoning")("summary").str shouldBe "auto"
    sent.body("reasoning")("effort").str shouldBe "low"
    List(
      OpenAIReasoningSummary.Auto     -> "auto",
      OpenAIReasoningSummary.Concise  -> "concise",
      OpenAIReasoningSummary.Detailed -> "detailed"
    )
      .foreach { case (summary, wire) =>
        send(hello, low, model = "gpt-6.1-terra", summary = Some(summary))
          .body("reasoning")("summary")
          .str shouldBe wire
        val alone = send(hello, model = "gpt-6.1-terra", summary = Some(summary)).body("reasoning")
        alone.obj.keySet shouldBe Set("summary")
        alone("summary").str shouldBe wire
      }
  }

  it should "send no reasoning summary unless one is configured, and none to a non-reasoning model" in {
    send(hello, model = "gpt-6.1-terra").body.obj.keySet should not contain "reasoning"
    val low = CompletionOptions().withReasoning(ReasoningEffort.Low)
    send(hello, low, model = "gpt-6.1-terra").body("reasoning").obj.keySet should not contain "summary"
    send(hello, summary = Some(OpenAIReasoningSummary.Auto)).body.obj.keySet should not contain "reasoning"
  }

  it should "send the service tier, and none when unset" in {
    send(hello, CompletionOptions().withServiceTier(ServiceTier.Flex)).body("service_tier").str shouldBe "flex"
    send(hello, CompletionOptions().withServiceTier(ServiceTier.Priority)).body("service_tier").str shouldBe "priority"
    send(hello).body.obj.keySet should not contain "service_tier"
  }

  it should "not send presence_penalty or frequency_penalty, and report each as Dropped when set" in {
    val sent =
      send(hello, CompletionOptions().withPresencePenalty(0.5).withFrequencyPenalty(0.25))
    sent.body.obj.keySet should not contain "presence_penalty"
    sent.body.obj.keySet should not contain "frequency_penalty"
    sent.completion.adjustments.collect { case RequestAdjustment.Dropped(option, _) =>
      option
    } should contain theSameElementsAs
      Seq(RequestOption.PresencePenalty, RequestOption.FrequencyPenalty)
    send(hello).completion.adjustments shouldBe empty
  }

  it should "send neither temperature nor top_p to a reasoning model that restricts sampling, and report them once" in {
    val options = CompletionOptions().withTemperature(0.3).withTopP(0.9).withPresencePenalty(0.5)
    val sent    = send(hello, options, model = "gpt-6.1-terra")
    sent.body.obj.keySet should not contain "temperature"
    sent.body.obj.keySet should not contain "top_p"
    sent.completion.adjustments.collect { case RequestAdjustment.Dropped(option, _) =>
      option
    } should contain theSameElementsAs
      Seq(RequestOption.Temperature, RequestOption.TopP, RequestOption.PresencePenalty)
  }

  it should "send temperature and top_p as asked to a model that takes sampling, with no adjustment" in {
    val sent = send(hello, CompletionOptions().withTemperature(0.3).withTopP(0.9))
    sent.body("temperature").num shouldBe 0.3
    sent.body("top_p").num shouldBe 0.9
    sent.completion.adjustments shouldBe empty
  }

  it should "raise a max_output_tokens below 16 to 16 and report it, and send 16 as asked" in {
    val raised = send(hello, CompletionOptions(maxTokens = Some(15)))
    raised.body("max_output_tokens").num shouldBe 16
    raised.completion.adjustments.collect { case RequestAdjustment.Adjusted(option, asked, sent, _) =>
      (option, asked, sent)
    } shouldBe Seq((RequestOption.MaxTokens, "15", "16"))

    val exact = send(hello, CompletionOptions(maxTokens = Some(16)))
    exact.body("max_output_tokens").num shouldBe 16
    exact.completion.adjustments shouldBe empty
  }

  // ---- the whole reply ----

  private def answer(body: String): Either[LLMError, org.llm4s.llmconnect.model.Completion] =
    var out = Option.empty[Either[LLMError, org.llm4s.llmconnect.model.Completion]]
    LocalProviderTestServer.withServer("/") { exchange =>
      capture(new AtomicReference[Seen](), exchange)
      LocalProviderTestServer.sendJsonResponse(exchange, 200, body)
    } { baseUrl =>
      val client = responsesClient(baseUrl)
      out = Some(client.complete(hello, CompletionOptions()))
      client.close()
    }
    out.get

  it should "read function_call items as tool calls, in output order" in {
    val completion = answer(
      reply(
        functionCall("call_1", "get_weather", """{"city":"Paris"}""") + "," +
          functionCall("call_2", "get_time", """{"zone":"CET"}""")
      )
    ).value
    completion.toolCalls.map(_.id.asString) shouldBe Seq("call_1", "call_2")
    completion.toolCalls.map(_.name) shouldBe Seq("get_weather", "get_time")
    completion.toolCalls.map(_.arguments.render()) shouldBe Seq("""{"city":"Paris"}""", """{"zone":"CET"}""")
    completion.finishReason shouldBe FinishReason.ToolCalls
  }

  it should "fail on function_call arguments that are not JSON as the Chat Completions path does" in {
    val error = answer(reply(functionCall("call_1", "get_weather", "{not json"))).left.value
    error shouldBe a[ProcessingError]
    error.message should include("malformed tool call 'get_weather'")
  }

  it should "ignore reasoning items and item types it does not map" in {
    val completion = answer(
      reply(
        Seq(
          reasoningItem("rs_1"),
          """{"type":"web_search_call","id":"ws_1","status":"completed"}""",
          """{"type":"not_a_real_item"}""",
          outputMessage("hi")
        ).mkString(",")
      )
    ).value
    completion.content shouldBe "hi"
    completion.message.thinking.map(_.getClass) shouldBe Seq(classOf[ThinkingBlock.Opaque])
    completion.finishReason shouldBe FinishReason.Stop
  }

  it should "carry a reply's reasoning on the assistant message, bound to this provider and model" in {
    var out = Option.empty[org.llm4s.llmconnect.model.Completion]
    LocalProviderTestServer.withServer("/") { exchange =>
      LocalProviderTestServer.sendJsonResponse(
        exchange,
        200,
        reply(
          reasoningItem("rs_1", summary = Seq("Thinking it through.")) + "," +
            functionCall("call_1", "get_weather", """{"city":"Paris"}""")
        )
      )
    } { baseUrl =>
      val client = responsesClient(baseUrl, model = "gpt-6.1-terra")
      out = client.complete(hello, CompletionOptions()).toOption
      client.close()
    }
    val completion = out.get
    completion.thinking shouldBe Some("Thinking it through.")
    completion.message.hasSealedThinking shouldBe true
    completion.message.thinkingBinding shouldBe defined
    completion.toolCalls.map(_.name) shouldBe Seq("get_weather")
  }

  it should "report no thinking for a reply without reasoning items" in {
    val completion = answer(reply(outputMessage("hi"))).value
    completion.message.thinking shouldBe empty
    completion.message.thinkingBinding shouldBe None
  }

  it should "deliver a refusal's text as the content" in {
    val completion = answer(reply(refusal("I can't help with that."))).value
    completion.content shouldBe "I can't help with that."
    completion.finishReason shouldBe FinishReason.Stop
  }

  it should "report an incomplete reply at max_output_tokens as Length, with the text so far" in {
    val completion = answer(
      reply(
        outputMessage("so far"),
        status = "incomplete",
        extra = """"incomplete_details":{"reason":"max_output_tokens"}"""
      )
    ).value
    completion.finishReason shouldBe FinishReason.Length
    completion.content shouldBe "so far"
  }

  it should "report an incomplete reply at the content filter as a ContentFilteredError carrying the usage" in {
    val error = answer(
      reply(outputMessage("cut"), status = "incomplete", extra = """"incomplete_details":{"reason":"content_filter"}""")
    ).left.value
    error shouldBe a[ContentFilteredError]
    error.asInstanceOf[ContentFilteredError].usage.map(_.totalTokens) shouldBe Some(15)
  }

  it should "report a failed reply as its mapped error" in {
    val error = answer(
      reply("", status = "failed", extra = """"error":{"code":"server_error","message":"boom"}""")
    ).left.value
    error shouldBe a[ServiceError]
    error.asInstanceOf[ServiceError].status shouldBe 502
    error.message should include("boom")
  }

  it should "report a failed reply with rate_limit_exceeded as a RateLimitError, keeping the message" in {
    val error = answer(
      reply("", status = "failed", extra = """"error":{"code":"rate_limit_exceeded","message":"slow down"}""")
    ).left.value
    error shouldBe a[RateLimitError]
    error.message should include("slow down")
  }

  it should "report a failed reply with no error object as the default message" in {
    val error = answer(reply("", status = "failed")).left.value
    error shouldBe a[ServiceError]
    error.message should include("the response failed")
  }

  it should "report a failed reply whose error is not an object as a service error, not a throw" in {
    val error = answer(reply("", status = "failed", extra = """"error":"boom"""")).left.value
    error shouldBe a[ServiceError]
    error.message should include("the response failed")
  }

  it should "report a failed reply whose error has a code and no message with the code in the message" in {
    val error = answer(reply("", status = "failed", extra = """"error":{"code":"invalid_prompt"}""")).left.value
    error shouldBe a[ValidationError]
    error.message should include("invalid_prompt")
  }

  private def failedWith(code: String): LLMError =
    answer(reply("", status = "failed", extra = s""""error":{"code":"$code","message":"msg for $code"}""")).left.value

  private def requestFaults = Seq(
    "invalid_prompt",
    "data_residency_mismatch",
    "invalid_image",
    "invalid_image_format",
    "invalid_base64_image",
    "invalid_image_url",
    "image_too_large",
    "image_too_small",
    "image_parse_error",
    "invalid_image_mode",
    "image_file_too_large",
    "unsupported_image_media_type",
    "empty_image_file",
    "failed_to_download_image",
    "image_file_not_found",
    "invalid_encrypted_content"
  )

  it should "report a failed reply the request can never satisfy as a 400-class error, not a 502" in {
    requestFaults.foreach { code =>
      val error = failedWith(code)
      withClue(code) {
        error shouldBe a[ValidationError]
        error.isRetryable shouldBe false
        error.message should include(s"msg for $code")
      }
    }
  }

  it should "report a failed reply with a policy code as a non-retryable ContentFilteredError naming the code" in {
    Seq("bio_policy", "misalignment_policy_violation", "image_content_policy_violation").foreach { code =>
      val error = failedWith(code)
      withClue(code) {
        error shouldBe a[ContentFilteredError]
        error.isRetryable shouldBe false
        error.message should include(code)
      }
    }
  }

  it should "attach the reply's usage to a policy refusal, and none when the reply reports none" in {
    val body      = reply("", status = "failed", extra = """"error":{"code":"bio_policy","message":"refused"}""")
    val withUsage = answer(body).left.value
    withUsage shouldBe a[ContentFilteredError]
    withUsage.asInstanceOf[ContentFilteredError].usage.map(_.totalTokens) shouldBe Some(15)

    val json = ujson.read(body)
    json.obj.remove("usage")
    val noUsage = answer(json.render()).left.value
    noUsage shouldBe a[ContentFilteredError]
    noUsage.asInstanceOf[ContentFilteredError].usage shouldBe None
  }

  it should "keep a failed reply about the service itself a retryable 502 ServiceError" in {
    Seq(
      "server_error",
      "vector_store_timeout"
    )
      .foreach { code =>
        val error = failedWith(code)
        withClue(code) {
          error shouldBe a[ServiceError]
          error.asInstanceOf[ServiceError].status shouldBe 502
          error.isRetryable shouldBe true
        }
      }
  }

  private def recordedOnComplete(
    body: String
  ): (Either[LLMError, org.llm4s.llmconnect.model.Completion], Seq[ProviderExchange]) =
    val recorded = scala.collection.mutable.ListBuffer.empty[ProviderExchange]
    val sink = new ProviderExchangeSink:
      override def record(exchange: ProviderExchange): Unit = recorded += exchange
    var out = Option.empty[Either[LLMError, org.llm4s.llmconnect.model.Completion]]
    LocalProviderTestServer.withServer("/") { exchange =>
      capture(new AtomicReference[Seen](), exchange)
      LocalProviderTestServer.sendJsonResponse(exchange, 200, body)
    } { baseUrl =>
      val config = configFor(baseUrl, "gpt-4o").withApi(OpenAIApi.Responses)
      val client =
        OpenAIClient(config, LlmClientOptions().withExchangeLogging(ProviderExchangeLogging.Enabled(sink))).value
      out = Some(client.complete(hello, CompletionOptions()))
      client.close()
    }
    (out.get, recorded.toSeq)

  it should "record the request and the reply for a 200 reply that maps to an error" in {
    val replies = Seq(
      "failed" -> reply("", status = "failed", extra = """"error":{"code":"server_error","message":"boom"}"""),
      "content filter" -> reply(
        outputMessage("cut"),
        status = "incomplete",
        extra = """"incomplete_details":{"reason":"content_filter"}"""
      ),
      "bad arguments" -> reply(functionCall("call_1", "get_weather", "{not json"))
    )
    replies.foreach { case (label, body) =>
      val (result, recorded) = recordedOnComplete(body)
      withClue(label) {
        result.isLeft shouldBe true
        recorded should have size 1
        recorded.head.requestBody should include("hello")
        recorded.head.responseBody.getOrElse("") should include("resp_")
        recorded.head.errorMessage should not be empty
      }
    }
  }

  it should "read an incomplete reply whose incomplete_details is not an object as an Unknown finish" in {
    val completion =
      answer(reply(outputMessage("cut"), status = "incomplete", extra = """"incomplete_details":"odd"""")).value
    completion.content shouldBe "cut"
    completion.finishReason shouldBe FinishReason.Unknown
  }

  it should "report a reply whose status is not a string as an error, not a throw" in {
    val body = reply(outputMessage("hi")).replace(""""status":"completed","model"""", """"status":7,"model"""")
    body should include(""""status":7""")
    answer(body).isLeft shouldBe true
  }

  it should "read the served tier and price the call" in {
    val completion = answer(reply(outputMessage("hi"), extra = """"service_tier":"default"""")).value
    completion.servedTier shouldBe Some(ServiceTier.Default)
    completion.estimatedCost shouldBe defined
  }

  it should "read url_citation annotations as citations" in {
    val item =
      """{"type":"message","id":"msg_1","status":"completed","role":"assistant","content":[{"type":"output_text",""" +
        """"text":"hi","annotations":[{"type":"url_citation","url":"https://example.com","title":"Example",""" +
        """"start_index":0,"end_index":2},{"type":"url_citation","url":"","title":"none","start_index":0,""" +
        """"end_index":1}]}]}"""
    val completion = answer(reply(item)).value
    completion.citations.map(_.url) shouldBe Seq("https://example.com")
    completion.citations.map(_.title) shouldBe Seq(Some("Example"))
    completion.citations.map(c => (c.startIndex, c.endIndex)) shouldBe Seq((Some(0), Some(2)))
  }

  it should "locate a citation in the concatenated text of a message's output_text parts" in {
    val item       = messageOf(textPart("First part. "), textPart("Second [1].", Seq((7, 10))))
    val completion = answer(reply(item)).value
    completion.content shouldBe "First part. Second [1]."
    completion.citations.map(c => (c.startIndex, c.endIndex)) shouldBe Seq((Some(19), Some(22)))
    completion.content.substring(19, 22) shouldBe "[1]"
  }

  it should "offset a citation by the text of the output messages before it" in {
    val first      = messageOf(textPart("Alpha [1].", Seq((6, 9))))
    val second     = messageOf(textPart("Beta [2].", Seq((5, 8))))
    val completion = answer(reply(s"$first,$second")).value
    completion.content shouldBe "Alpha [1].Beta [2]."
    completion.citations.map(c => (c.startIndex, c.endIndex)) shouldBe Seq((Some(6), Some(9)), Some(15) -> Some(18))
    completion.content.substring(15, 18) shouldBe "[2]"
  }

  it should "count a refusal part's text in a later citation's offset" in {
    val item       = messageOf(refusalPart("No. "), textPart("See [1].", Seq((4, 7))))
    val completion = answer(reply(item)).value
    completion.content shouldBe "No. See [1]."
    completion.citations.map(c => (c.startIndex, c.endIndex)) shouldBe Seq((Some(8), Some(11)))
    completion.content.substring(8, 11) shouldBe "[1]"
  }

  it should "report the cached input tokens" in {
    val body = reply(outputMessage("hi")).replace(""""cached_tokens":0""", """"cached_tokens":5""")
    answer(body).value.usage.flatMap(_.cachedTokens) shouldBe Some(5)
  }

  it should "fall back to the configured model when the reply omits model" in {
    val body = ujson.read(reply(outputMessage("hi")))
    body.obj.remove("model")
    answer(body.render()).value.model shouldBe ModelName("gpt-4o")
  }

  it should "send a tool result of several text parts as the parts joined as ToolMessage.content joins them" in {
    val tool = ToolMessage(Seq(ContentPart.Text("a"), ContentPart.Text("b")), ToolCallId("call_1"))
    val sent = send(
      Conversation(Seq(UserMessage("go"), AssistantMessage(None, Seq(call1)), tool))
    )
    sent.body("input")(2)("output").str shouldBe tool.content
    sent.body("input")(2)("output").str should not be "ab"
  }
