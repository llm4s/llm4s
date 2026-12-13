package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.security.Secret
import org.llm4s.error.{ AuthenticationError, RateLimitError, ServiceError }
import org.llm4s.llmconnect.{ ProviderExchange, ProviderExchangeLogging, ProviderExchangeSink }
import org.llm4s.llmconnect.config.DeepSeekConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, StreamedChunk, UserMessage }
import org.llm4s.testkit.LocalProviderTestServer._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.OptionValues._
import scala.collection.mutable.ListBuffer
import org.llm4s.model.ModelRegistryService
import scala.concurrent.duration._

/**
 * Local HTTP server tests for DeepSeekClient (Tier 1).
 *
 * Verifies the complete HTTP request→response cycle against a deterministic
 * local server. Catches serialization, parsing, streaming, and error mapping bugs.
 * No API keys or external services required — runs unconditionally as part of `sbt test`.
 */
class DeepSeekClientHttpSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private def localConfig(baseUrl: String): DeepSeekConfig =
    DeepSeekConfig(
      apiKey = Secret("test-key"),
      model = ModelName("deepseek-chat"),
      baseUrl = BaseUrl(baseUrl),
      contextWindow = 128000,
      reserveCompletion = 8192
    )

  private def conversation: Conversation = Conversation(Seq(UserMessage("hello")))

  // ==========================================================================
  // complete() — success
  // ==========================================================================

  "DeepSeekClient.complete" should "parse a successful response" in
    withServer("/chat/completions") { exchange =>
      sendJsonResponse(exchange, 200, openAICompletion("Hello from DeepSeek!", "deepseek-chat"))
    } { baseUrl =>
      val client = new DeepSeekClient(localConfig(baseUrl))
      val result = client.complete(conversation, CompletionOptions())

      result.isRight shouldBe true
      val completion = result.toOption.get
      completion.content shouldBe "Hello from DeepSeek!"
      completion.model shouldBe ModelName("deepseek-chat")
      completion.id shouldBe "chatcmpl-test"
      completion.usage shouldBe defined
      completion.usage.get.promptTokens shouldBe 10
      completion.usage.get.completionTokens shouldBe 5
      completion.usage.get.totalTokens shouldBe 15
    }

  it should "post to /chat/completions when the base URL ends in a slash" in {
    val paths = ListBuffer.empty[String]
    withServer("/") { exchange =>
      paths.synchronized(paths += exchange.getRequestURI.getPath)
      sendJsonResponse(exchange, 200, openAICompletion("Hello from DeepSeek!", "deepseek-chat"))
    } { baseUrl =>
      val client = new DeepSeekClient(localConfig(baseUrl + "/"))
      val result = client.complete(conversation, CompletionOptions())

      result.map(_.content) shouldBe Right("Hello from DeepSeek!")
      paths.synchronized(paths.toList) shouldBe List("/chat/completions")
    }
  }

  "DeepSeekClient.validate" should "send its GET to /models when the base URL ends in a slash" in {
    val paths = ListBuffer.empty[String]
    withServer("/") { exchange =>
      paths.synchronized(paths += exchange.getRequestURI.getPath)
      sendJsonResponse(exchange, 200, """{"object":"list","data":[]}""")
    } { baseUrl =>
      val client = new DeepSeekClient(localConfig(baseUrl + "/"))

      client.validate() shouldBe Right(())
      paths.synchronized(paths.toList) shouldBe List("/models")
    }
  }

  "DeepSeekClient.complete" should "record a provider exchange when logging is enabled" in
    withServer("/chat/completions") { exchange =>
      sendJsonResponse(exchange, 200, openAICompletion("DeepSeek logged response", "deepseek-chat"))
    } { baseUrl =>
      val recorded = ListBuffer.empty[ProviderExchange]
      val sink = new ProviderExchangeSink:
        override def record(exchange: ProviderExchange): Unit =
          recorded += exchange

      val client = new DeepSeekClient(
        localConfig(baseUrl),
        exchangeLogging = ProviderExchangeLogging.Enabled(sink)
      )
      val result = client.complete(conversation, CompletionOptions())

      result.isRight shouldBe true
      recorded should have size 1

      val exchange = recorded.head
      exchange.provider.asString shouldBe "deepseek"
      exchange.model shouldBe Some("deepseek-chat")
      exchange.requestBody should include("\"messages\"")
      exchange.requestBody should include("hello")
      exchange.responseBody shouldBe defined
      exchange.responseBody.get should include("chatcmpl-test")
      exchange.responseBody.get should include("DeepSeek logged response")
      exchange.errorMessage shouldBe empty
      exchange.duration should be >= Duration.Zero
    }

  // ==========================================================================
  // complete() — error handling
  // ==========================================================================

  it should "map HTTP 401 to AuthenticationError" in
    withServer("/chat/completions")(exchange => sendJsonResponse(exchange, 401, """{"error":"Unauthorized"}""")) {
      baseUrl =>
        val client = new DeepSeekClient(localConfig(baseUrl))
        val result = client.complete(conversation, CompletionOptions())

        result.isLeft shouldBe true
        result.swap.toOption.get shouldBe an[AuthenticationError]
    }

  it should "map HTTP 429 to RateLimitError" in
    withServer("/chat/completions") { exchange =>
      sendJsonResponse(exchange, 429, """{"error":"Rate limit exceeded"}""")
    } { baseUrl =>
      val client = new DeepSeekClient(localConfig(baseUrl))
      val result = client.complete(conversation, CompletionOptions())

      result.isLeft shouldBe true
      result.swap.toOption.get shouldBe a[RateLimitError]
    }

  it should "carry a 429's Retry-After into the RateLimitError" in
    withServer("/chat/completions") { exchange =>
      exchange.getResponseHeaders.add("Retry-After", "5")
      sendJsonResponse(exchange, 429, """{"error":"Rate limit exceeded"}""")
    } { baseUrl =>
      new DeepSeekClient(localConfig(baseUrl)).complete(conversation, CompletionOptions()) match {
        case Left(err: RateLimitError) => err.retryAfter shouldBe Some(5.seconds)
        case other                     => fail(s"Expected RateLimitError, got: $other")
      }
    }

  it should "carry a streamed 429's Retry-After into the RateLimitError" in
    withServer("/chat/completions") { exchange =>
      exchange.getResponseHeaders.add("retry-after", "7")
      sendJsonResponse(exchange, 429, """{"error":"Rate limit exceeded"}""")
    } { baseUrl =>
      new DeepSeekClient(localConfig(baseUrl)).streamComplete(conversation, CompletionOptions())(_ => ()) match {
        case Left(err: RateLimitError) => err.retryAfter shouldBe Some(7.seconds)
        case other                     => fail(s"Expected RateLimitError, got: $other")
      }
    }

  it should "map HTTP 500 to ServiceError" in
    withServer("/chat/completions") { exchange =>
      sendJsonResponse(exchange, 500, """{"error":"Internal server error"}""")
    } { baseUrl =>
      val client = new DeepSeekClient(localConfig(baseUrl))
      val result = client.complete(conversation, CompletionOptions())

      result.isLeft shouldBe true
      result.swap.toOption.get shouldBe a[ServiceError]
    }

  // ==========================================================================
  // streamComplete() — success
  // ==========================================================================

  "DeepSeekClient.streamComplete" should "parse SSE events and accumulate content" in
    withServer("/chat/completions") { exchange =>
      sendSseResponse(exchange, openAISseBody(Seq("Hello", " world"), "deepseek-chat"))
    } { baseUrl =>
      val client = new DeepSeekClient(localConfig(baseUrl))
      val chunks = scala.collection.mutable.ListBuffer.empty[StreamedChunk]
      val result = client.streamComplete(conversation, CompletionOptions())(c => chunks += c)

      result.isRight shouldBe true
      val completion = result.toOption.get
      completion.content shouldBe "Hello world"
      chunks should not be empty
    }

  it should "complete streaming successfully and produce correct content" in
    withServer("/chat/completions") { exchange =>
      sendSseResponse(exchange, openAISseBody(Seq("test"), "deepseek-chat"))
    } { baseUrl =>
      val client = new DeepSeekClient(localConfig(baseUrl))
      val result = client.streamComplete(conversation, CompletionOptions())(_ => ())

      result.isRight shouldBe true
      val completion = result.toOption.get
      completion.content shouldBe "test"
      completion.model shouldBe ModelName("deepseek-chat")
    }

  it should "record provider exchanges for streaming responses when logging is enabled" in
    withServer("/chat/completions") { exchange =>
      sendSseResponse(exchange, openAISseBody(Seq("Hello", " world"), "deepseek-chat"))
    } { baseUrl =>
      val recorded = ListBuffer.empty[ProviderExchange]
      val sink = new ProviderExchangeSink:
        override def record(exchange: ProviderExchange): Unit =
          recorded += exchange

      val client = new DeepSeekClient(
        localConfig(baseUrl),
        exchangeLogging = ProviderExchangeLogging.Enabled(sink)
      )
      val result = client.streamComplete(conversation, CompletionOptions())(_ => ())

      result.isRight shouldBe true
      recorded should have size 1
      recorded.head.provider.asString shouldBe "deepseek"
      recorded.head.requestBody should include("\"stream\":true")
      recorded.head.responseBody.value should include("data:")
      recorded.head.responseBody.value should include("Hello")
      recorded.head.responseBody.value should include("[DONE]")
      recorded.head.errorMessage shouldBe empty
    }

  // ==========================================================================
  // streamComplete() — error handling
  // ==========================================================================

  it should "map error status codes to typed errors" in
    withServer("/chat/completions")(exchange => sendJsonResponse(exchange, 401, """{"error":"Invalid API key"}""")) {
      baseUrl =>
        val client = new DeepSeekClient(localConfig(baseUrl))
        val result = client.streamComplete(conversation, CompletionOptions())(_ => ())

        result.isLeft shouldBe true
        result.swap.toOption.get shouldBe an[AuthenticationError]
    }

  it should "handle [DONE] termination signal without error" in
    withServer("/chat/completions") { exchange =>
      // Only [DONE] with no content chunks — edge case
      val body = "data: [DONE]\n\n"
      sendSseResponse(exchange, body)
    } { baseUrl =>
      val client     = new DeepSeekClient(localConfig(baseUrl))
      var chunkCount = 0
      val result     = client.streamComplete(conversation, CompletionOptions())(_ => chunkCount += 1)

      result.isRight shouldBe true
      chunkCount shouldBe 0
    }
}
