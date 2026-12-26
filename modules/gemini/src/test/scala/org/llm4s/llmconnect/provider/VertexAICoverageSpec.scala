package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.http.{ HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse, StubbedHttpCalls }
import org.llm4s.llmconnect.ProviderExchangeLogging
import org.llm4s.llmconnect.config.VertexAIConfig
import org.llm4s.llmconnect.model._
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.util.Base64
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.Result
import scala.concurrent.duration.FiniteDuration

/** Concrete AutoCloseable HTTP client used in lifecycle tests. */
private class TrackingAutoCloseableHttpClient extends Llm4sHttpClient with AutoCloseable {
  var closeCalled: Boolean = false

  private val token = """{"access_token":"tok","expires_in":3600}"""

  override def send(request: HttpRequest): Result[StreamingHttpResponse] =
    Right(HttpResponse(200, token, Map.empty).toStreaming)
  override def close(): Unit = closeCalled = true
}

/**
 * Additional coverage tests for [[VertexAIClient]] and [[VertexAIAuthProvider]].
 *
 * Covers service-account auth, request-body message types, response edge cases,
 * streaming edge cases, lifecycle management, and the apply factory methods.
 */
class VertexAICoverageSpec extends AnyFlatSpec with Matchers with MockFactory {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val testConfig = VertexAIConfig(
    projectId = "my-gcp-project",
    location = "us-central1",
    model = ModelName("gemini-2.0-flash"),
    credentialFilePath = None,
    contextWindow = 1048576,
    reserveCompletion = 8192
  )

  private val tokenBody = """{"access_token":"ya29.test-token","expires_in":3600}"""
  private val successBody =
    """|{"candidates":[{"content":{"parts":[{"text":"Hello!"}],"role":"model"},"finishReason":"STOP"}],
       | "usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":5,"totalTokenCount":15}}""".stripMargin

  private def captureBodyClient(onCompletion: String => Unit, config: VertexAIConfig = testConfig): VertexAIClient = {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).onCall {
      (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        Right {
          if (url.contains("oauth2.googleapis.com")) HttpResponse(200, tokenBody, Map.empty)
          else {
            onCompletion(body)
            HttpResponse(200, successBody, Map.empty)
          }
        }
    }
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    new VertexAIClient(config, org.llm4s.metrics.MetricsCollector.noop, ProviderExchangeLogging.Disabled, mockHttp)
  }

  // ============================================================
  // VertexAIAuthProvider — additional auth-path coverage
  // ============================================================

  "VertexAIAuthProvider" should "resolve credential file from GOOGLE_APPLICATION_CREDENTIALS env var" in {
    val credFileContent =
      """{
        |  "type": "authorized_user",
        |  "client_id": "test-client-id",
        |  "client_secret": "test-secret",
        |  "refresh_token": "test-refresh-token"
        |}""".stripMargin

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = {
        case "GOOGLE_ACCESS_TOKEN"            => None
        case "GOOGLE_APPLICATION_CREDENTIALS" => Some("/env/application_default_credentials.json")
        case _                                => None
      },
      fileReader = _ => Right(credFileContent)
    )

    val result = provider.getAccessToken()
    result.isRight shouldBe true
    result.toOption.get shouldBe "ya29.test-token"
  }

  it should "return error when credential file JSON is missing the 'type' field" in {
    val mockHttp = stub[StubbedHttpCalls]

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right("""{"client_id": "some-id"}""")
    )

    val result = provider.getAccessToken()
    result.isLeft shouldBe true
    result.left.toOption.get.message should include("missing 'type' field")
  }

  it should "fetch a token via service_account JWT-assertion flow" in {
    val kpg = KeyPairGenerator.getInstance("RSA")
    kpg.initialize(1024)
    val kp = kpg.generateKeyPair()
    val pem = "-----BEGIN PRIVATE KEY-----\n" +
      Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(kp.getPrivate.getEncoded) +
      "\n-----END PRIVATE KEY-----\n"
    val credJson = ujson
      .Obj(
        "type"         -> "service_account",
        "client_email" -> "test@my-project.iam.gserviceaccount.com",
        "private_key"  -> pem,
        "token_uri"    -> "https://oauth2.googleapis.com/token"
      )
      .render()

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/sa_creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credJson)
    )

    val result = provider.getAccessToken()
    result.isRight shouldBe true
    result.toOption.get shouldBe "ya29.test-token"
  }

  it should "build a JWT whose numeric exp/iat claims render as integers" in {
    val kpg = KeyPairGenerator.getInstance("RSA")
    kpg.initialize(1024)
    val kp = kpg.generateKeyPair()
    val pem = "-----BEGIN PRIVATE KEY-----\n" +
      Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(kp.getPrivate.getEncoded) +
      "\n-----END PRIVATE KEY-----\n"
    val credJson = ujson
      .Obj(
        "type"         -> "service_account",
        "client_email" -> "test@my-project.iam.gserviceaccount.com",
        "private_key"  -> pem,
        "token_uri"    -> "https://oauth2.googleapis.com/token"
      )
      .render()

    var capturedBody = ""
    val mockHttp     = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).onCall {
      (_: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        Right {
          capturedBody = body
          HttpResponse(200, tokenBody, Map.empty)
        }
    }

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/sa_creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credJson)
    )

    provider.getAccessToken().isRight shouldBe true

    // Request body is `grant_type=...&assertion=<url-encoded JWT>`.
    val jwt     = java.net.URLDecoder.decode(capturedBody.split("assertion=").last, StandardCharsets.UTF_8)
    val payload = new String(Base64.getUrlDecoder.decode(jwt.split("\\.")(1)), StandardCharsets.UTF_8)
    // exp/iat must be JSON integers (no decimal point, no exponent) or the token endpoint rejects them.
    (payload should include).regex(""""exp":\d+[,}]""")
    (payload should include).regex(""""iat":\d+[,}]""")
    val parsed = ujson.read(payload)
    parsed("iss").str shouldBe "test@my-project.iam.gserviceaccount.com"
    parsed("aud").str shouldBe "https://oauth2.googleapis.com/token"
  }

  it should "return AuthenticationError when JWT exchange returns non-200" in {
    val kpg = KeyPairGenerator.getInstance("RSA")
    kpg.initialize(1024)
    val kp = kpg.generateKeyPair()
    val pem = "-----BEGIN PRIVATE KEY-----\n" +
      Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(kp.getPrivate.getEncoded) +
      "\n-----END PRIVATE KEY-----\n"
    val credJson = ujson
      .Obj(
        "type"         -> "service_account",
        "client_email" -> "test@my-project.iam.gserviceaccount.com",
        "private_key"  -> pem,
        "token_uri"    -> "https://oauth2.googleapis.com/token"
      )
      .render()

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(401, "Unauthorized", Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/sa_creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credJson)
    )

    val result = provider.getAccessToken()
    result.isLeft shouldBe true
    result.left.toOption.get.message should include("JWT token exchange failed")
  }

  it should "return AuthenticationError for an invalid RSA private key in service_account credentials" in {
    val credJson = ujson
      .Obj(
        "type"         -> "service_account",
        "client_email" -> "test@my-project.iam.gserviceaccount.com",
        "private_key"  -> "-----BEGIN PRIVATE KEY-----\nYWFh\n-----END PRIVATE KEY-----\n",
        "token_uri"    -> "https://oauth2.googleapis.com/token"
      )
      .render()

    val mockHttp = stub[StubbedHttpCalls]

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/sa_creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credJson)
    )

    val result = provider.getAccessToken()
    result.isLeft shouldBe true
    result.left.toOption.get.message should include("Failed to parse private key")
  }

  // ============================================================
  // VertexAIClient — request body: message type coverage
  // ============================================================

  "VertexAIClient request body" should "include systemInstruction when a SystemMessage is present" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)
    val conv         = Conversation(Seq(SystemMessage("You are a helpful assistant."), UserMessage("Hi")))

    val result = client.complete(conv, CompletionOptions())

    result.isRight shouldBe true
    val req = ujson.read(capturedBody)
    req.obj.contains("systemInstruction") shouldBe true
    req("systemInstruction")("parts")(0)("text").str should include("helpful assistant")
  }

  it should "include functionCall parts for AssistantMessage with tool calls" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)
    val conv = Conversation(
      Seq(
        UserMessage("What is the weather?"),
        AssistantMessage(None, Seq(ToolCall(ToolCallId("tc-1"), "get_weather", ujson.Obj("location" -> "London"))))
      )
    )

    val result = client.complete(conv, CompletionOptions())

    result.isRight shouldBe true
    capturedBody should include("functionCall")
    capturedBody should include("get_weather")
  }

  it should "include functionResponse parts for ToolMessage after a tool call" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)
    val conv = Conversation(
      Seq(
        UserMessage("What is the weather?"),
        AssistantMessage(None, Seq(ToolCall(ToolCallId("tc-1"), "get_weather", ujson.Obj("location" -> "London")))),
        ToolMessage("Sunny, 22 C", ToolCallId("tc-1"))
      )
    )

    val result = client.complete(conv, CompletionOptions())

    result.isRight shouldBe true
    capturedBody should include("functionResponse")
    capturedBody should include("get_weather")
    capturedBody should include("Sunny")
  }

  it should "set maxOutputTokens when maxTokens is provided" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)

    val result = client.complete(
      Conversation(Seq(UserMessage("Hi"))),
      CompletionOptions().withMaxTokens(Some(512))
    )

    result.isRight shouldBe true
    ujson.read(capturedBody)("generationConfig")("maxOutputTokens").num.toInt shouldBe 512
  }

  it should "set responseMimeType for ResponseFormat.Json" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)

    val result = client.complete(
      Conversation(Seq(UserMessage("Hi"))),
      CompletionOptions().withResponseFormat(ResponseFormat.Json)
    )

    result.isRight shouldBe true
    ujson.read(capturedBody)("generationConfig")("responseMimeType").str shouldBe "application/json"
  }

  it should "set responseMimeType and responseSchema for ResponseFormat.JsonSchema" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)
    val schema =
      ujson.Obj("type" -> "object", "properties" -> ujson.Obj("name" -> ujson.Obj("type" -> "string")))

    val result = client.complete(
      Conversation(Seq(UserMessage("Hi"))),
      CompletionOptions().withResponseFormat(ResponseFormat.JsonSchema(schema))
    )

    result.isRight shouldBe true
    val genCfg = ujson.read(capturedBody)("generationConfig")
    genCfg("responseMimeType").str shouldBe "application/json"
    genCfg.obj.contains("responseSchema") shouldBe true
  }

  it should "ask for a schema with an exclusive bound as responseJsonSchema, which responseSchema cannot hold" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)
    val schema = org.llm4s.toolapi.Schema
      .`object`[Any]("A person")
      .withRequiredField("age", org.llm4s.toolapi.Schema.integer("Their age").withExclusiveMinimum(0))
      .toJsonSchema(strict = true)

    client
      .complete(
        Conversation(Seq(UserMessage("Hi"))),
        CompletionOptions().withResponseFormat(ResponseFormat.JsonSchema(schema))
      )
      .isRight shouldBe true
    val genCfg = ujson.read(capturedBody)("generationConfig")
    genCfg.obj.contains("responseSchema") shouldBe false
    genCfg("responseJsonSchema") shouldBe schema
  }

  it should "send the googleSearch tool only when the config enables it (#1216)" in {
    var plain = ""
    captureBodyClient(plain = _)
      .complete(Conversation(Seq(UserMessage("Hi"))), CompletionOptions())
      .isRight shouldBe true
    ujson.read(plain).obj.contains("tools") shouldBe false

    var grounded = ""
    captureBodyClient(grounded = _, testConfig.withGoogleSearch(true))
      .complete(Conversation(Seq(UserMessage("Hi"))), CompletionOptions())
      .isRight shouldBe true
    ujson.read(grounded)("tools") shouldBe ujson.Arr(ujson.Obj("googleSearch" -> ujson.Obj()))
  }

  it should "include functionDeclarations when tools are passed in CompletionOptions" in {
    import org.llm4s.toolapi.{ Schema, ToolBuilder }
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _)
    val schema       = Schema.`object`[Map[String, Any]]("In").withProperty(Schema.property("q", Schema.string("q")))

    ToolBuilder[String]("search", "Search tool", schema)
      .withHandler(_ => Right("ok"))
      .build() match {
      case Right(tool) =>
        val result = client.complete(
          Conversation(Seq(UserMessage("Hi"))),
          CompletionOptions().withTools(Seq(tool))
        )
        result.isRight shouldBe true
        ujson.read(capturedBody)("tools")(0)("functionDeclarations")(0)("name").str shouldBe "search"
      case Left(err) => fail(s"Tool build failed: ${err.message}")
    }
  }

  // ============================================================
  // VertexAIClient.stripAdditionalProperties
  // ============================================================

  "VertexAIClient.stripAdditionalProperties" should "remove additionalProperties from anyOf sub-schemas" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )

    val schema = ujson.Obj(
      "type" -> "object",
      "anyOf" -> ujson.Arr(
        ujson.Obj("type" -> "string", "additionalProperties"  -> false),
        ujson.Obj("type" -> "integer", "additionalProperties" -> false)
      )
    )
    client.stripAdditionalProperties(schema)

    schema("anyOf")(0).obj.contains("additionalProperties") shouldBe false
    schema("anyOf")(1).obj.contains("additionalProperties") shouldBe false
  }

  it should "remove additionalProperties from oneOf sub-schemas" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )

    val schema = ujson.Obj(
      "oneOf" -> ujson.Arr(
        ujson.Obj("type" -> "string", "additionalProperties" -> ujson.Bool(true))
      )
    )
    client.stripAdditionalProperties(schema)

    schema("oneOf")(0).obj.contains("additionalProperties") shouldBe false
  }

  it should "remove additionalProperties from allOf sub-schemas" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )

    val schema = ujson.Obj(
      "allOf" -> ujson.Arr(
        ujson.Obj("type" -> "object", "additionalProperties" -> ujson.Obj())
      )
    )
    client.stripAdditionalProperties(schema)

    schema("allOf")(0).obj.contains("additionalProperties") shouldBe false
  }

  it should "be a no-op for non-object JSON values" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )

    noException should be thrownBy {
      client.stripAdditionalProperties(ujson.Str("a string value"))
      client.stripAdditionalProperties(ujson.Num(42))
      client.stripAdditionalProperties(ujson.True)
    }
  }

  // ============================================================
  // VertexAIClient — response parsing edge cases
  // ============================================================

  "VertexAIClient.complete()" should "return a ValidationError when candidates array is empty" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).onCall {
      (url: String, _: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
        Right {
          if (url.contains("oauth2.googleapis.com")) HttpResponse(200, tokenBody, Map.empty)
          else HttpResponse(200, """{"candidates":[]}""", Map.empty)
        }
    }
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )

    val result = client.complete(Conversation(Seq(UserMessage("Hi"))), CompletionOptions())

    result.isLeft shouldBe true
    result.left.toOption.get.message should include("No candidates")
  }

  // ============================================================
  // VertexAIClient — streaming edge cases
  // ============================================================

  "VertexAIClient.streamComplete()" should "emit a tool-call chunk for functionCall SSE data" in {
    val sseData =
      "data: {\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":" +
        "{\"name\":\"get_weather\",\"args\":{\"location\":\"London\"}}}]},\"finishReason\":\"STOP\"}]}\n"
    val inputStream = new ByteArrayInputStream(sseData.getBytes(StandardCharsets.UTF_8))

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onPostStream _).when(*, *, *, *).returns(Right(StreamingHttpResponse(200, inputStream)))

    val chunks = scala.collection.mutable.Buffer[StreamedChunk]()
    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )
    val result = client.streamComplete(
      Conversation(Seq(UserMessage("What is the weather?"))),
      CompletionOptions()
    )(chunk => chunks += chunk)

    result.isRight shouldBe true
    chunks should have size 1
    chunks.head.toolCallDelta should not be empty
    chunks.head.toolCallDelta.get.name shouldBe "get_weather"
  }

  it should "skip non-data SSE lines (comment and event lines)" in {
    val sseData =
      ": keep-alive\n" +
        "event: content\n" +
        "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hello\"}]},\"finishReason\":\"STOP\"}]," +
        "\"usageMetadata\":{\"promptTokenCount\":2,\"candidatesTokenCount\":1,\"totalTokenCount\":3}}\n"
    val inputStream = new ByteArrayInputStream(sseData.getBytes(StandardCharsets.UTF_8))

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onPostStream _).when(*, *, *, *).returns(Right(StreamingHttpResponse(200, inputStream)))

    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )
    val result = client.streamComplete(Conversation(Seq(UserMessage("Hi"))), CompletionOptions())(_ => ())

    result.isRight shouldBe true
    result.toOption.get.content shouldBe "Hello"
  }

  it should "handle a data line with empty candidates gracefully" in {
    val sseData =
      "data: {\"candidates\":[]," +
        "\"usageMetadata\":{\"promptTokenCount\":2,\"candidatesTokenCount\":0,\"totalTokenCount\":2}}\n" +
        "data: {\"candidates\":[{\"content\":{\"role\":\"model\"},\"finishReason\":\"STOP\"}]}\n"
    val inputStream = new ByteArrayInputStream(sseData.getBytes(StandardCharsets.UTF_8))

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onPostStream _).when(*, *, *, *).returns(Right(StreamingHttpResponse(200, inputStream)))

    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )
    val result = client.streamComplete(Conversation(Seq(UserMessage("Hi"))), CompletionOptions())(_ => ())

    result.isRight shouldBe true
  }

  // ============================================================
  // VertexAIClient — lifecycle: releaseResources
  // ============================================================

  "VertexAIClient" should "leave a supplied httpClient open when it is closed: the caller owns it (#2341)" in {
    val trackingHttp = new TrackingAutoCloseableHttpClient()
    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      trackingHttp
    )
    client.close()

    trackingHttp.closeCalled shouldBe false
  }

  // ============================================================
  // VertexAIClient.apply — factory method coverage
  // ============================================================

  "VertexAIClient.apply" should "construct a client using the single-argument overload" in {
    val result = VertexAIClient(testConfig)
    result.isRight shouldBe true
  }

  it should "construct a client with options" in {
    val options = org.llm4s.llmconnect.LlmClientOptions(
      metrics = org.llm4s.metrics.MetricsCollector.noop,
      exchangeLogging = ProviderExchangeLogging.Disabled
    )
    VertexAIClient(testConfig, options).isRight shouldBe true
  }

  it should "return a recoverable NetworkError when the stream fails mid-read" in {
    val resetting = new java.io.InputStream {
      override def read(): Int = throw new java.io.IOException("Connection reset")
    }
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onPostStream _).when(*, *, *, *).returns(Right(StreamingHttpResponse(200, resetting)))

    val client = new VertexAIClient(
      testConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )
    client.streamComplete(Conversation(Seq(UserMessage("Hi"))), CompletionOptions())(_ => ()) match {
      case Left(e: org.llm4s.error.NetworkError) => e.isRetryable shouldBe true
      case other                                 => fail(s"expected a NetworkError, got $other")
    }
  }

  "VertexAIClient" should "send thinking as generationConfig.thinkingConfig, as the Gemini API client does" in {
    var capturedBody = ""
    val client       = captureBodyClient(capturedBody = _, testConfig.withModel(ModelName("gemini-2.5-pro")))
    val result = client.complete(
      Conversation(Seq(UserMessage("Hi"))),
      CompletionOptions().withThinking(Thinking.Adaptive)
    )
    result.isRight shouldBe true
    ujson.read(capturedBody)("generationConfig")("thinkingConfig") shouldBe
      ujson.Obj("thinkingBudget" -> -1, "includeThoughts" -> true)
    result.toOption.get.adjustments shouldBe Nil
  }

  // ---- #3126: a refused token is retried once, and user credentials name their quota project ----

  /**
   * A client on an `authorized_user` file with a quota project, whose token endpoint hands out `tok-1`, `tok-2`, ...
   * and whose model endpoint refuses `tok-1` with a 401. Returns the client and the Authorization and
   * x-goog-user-project headers of each model call.
   */
  private def refusingFirstTokenClient()
    : (VertexAIClient, java.util.concurrent.ConcurrentLinkedQueue[(String, String)]) = {
    val file = java.nio.file.Files.createTempFile("vertex-user", ".json")
    file.toFile.deleteOnExit()
    java.nio.file.Files.writeString(
      file,
      """{"type":"authorized_user","client_id":"id","client_secret":"s","refresh_token":"r","quota_project_id":"bill-me"}"""
    )
    val issued = new java.util.concurrent.atomic.AtomicInteger(0)
    val calls  = new java.util.concurrent.ConcurrentLinkedQueue[(String, String)]()
    def answer(headers: Map[String, String]): Int = {
      val auth = headers.getOrElse("Authorization", "")
      calls.add(auth -> headers.getOrElse("x-goog-user-project", ""))
      if (auth == "Bearer tok-1") 401 else 200
    }
    val sse      = "data: " + successBody.replace("\n", "") + "\n\n"
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).onCall {
      (url: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
        Right {
          if (url.contains("oauth2.googleapis.com"))
            HttpResponse(200, s"""{"access_token":"tok-${issued.incrementAndGet()}","expires_in":3600}""", Map.empty)
          else if (answer(headers) == 401)
            HttpResponse(401, """{"error":{"code":401,"message":"revoked"}}""", Map.empty)
          else HttpResponse(200, successBody, Map.empty)
        }
    }
    (mockHttp.onPostStream _).when(*, *, *, *).onCall {
      (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
        val status = answer(headers)
        val body   = if (status == 401) """{"error":{"code":401,"message":"revoked"}}""" else sse
        Right(StreamingHttpResponse(status, new java.io.ByteArrayInputStream(body.getBytes("UTF-8"))))
    }
    val config = testConfig.withCredentialFilePath(Some(file.toString))
    (
      new VertexAIClient(config, org.llm4s.metrics.MetricsCollector.noop, ProviderExchangeLogging.Disabled, mockHttp),
      calls
    )
  }

  import scala.jdk.CollectionConverters.*

  "VertexAIClient" should "drop a token refused with a 401 and retry once with a fresh one, on complete (#3126)" in {
    val (client, calls) = refusingFirstTokenClient()
    client.complete(Conversation(Seq(UserMessage("hi")))).isRight shouldBe true
    calls.asScala.toSeq shouldBe Seq("Bearer tok-1" -> "bill-me", "Bearer tok-2" -> "bill-me")
    client.close()
  }

  it should "drop a token refused with a 401 and retry once with a fresh one, on a stream (#3126)" in {
    val (client, calls) = refusingFirstTokenClient()
    client.streamComplete(Conversation(Seq(UserMessage("hi"))))(_ => ()).isRight shouldBe true
    calls.asScala.toSeq.map(_._1) shouldBe Seq("Bearer tok-1", "Bearer tok-2")
    client.close()
  }
}
