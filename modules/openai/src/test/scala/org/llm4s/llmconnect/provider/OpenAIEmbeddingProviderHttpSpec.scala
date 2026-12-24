package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.llmconnect.spi.EmbeddingBuildContext
import org.llm4s.security.Secret
import com.sun.net.httpserver.HttpExchange
import org.llm4s.error.{ ConfigurationError, EmbeddingError, RateLimitError }
import org.llm4s.http.{ HttpResponse, MockHttpClient }
import org.llm4s.llmconnect.EmbeddingClientOptions
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage }
import org.llm4s.testkit.LocalProviderTestServer.{ sendJsonResponse, withServer }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import org.llm4s.testutil.EchoedCredentials
import scala.concurrent.duration.DurationInt

/** `OpenAIEmbeddingProvider` against a local server: the request it sends and every way the reply can go. */
class OpenAIEmbeddingProviderHttpSpec extends AnyFlatSpec with Matchers {

  private val request = EmbeddingRequest(Seq("a", "b"), EmbeddingModelConfig(ModelName("text-embedding-3-small"), 2))

  private def config(baseUrl: String) =
    EmbeddingProviderConfig(
      ProviderId("openai"),
      BaseUrl(baseUrl),
      ModelName("text-embedding-3-small"),
      Some(Secret("key"))
    )

  private def provider(baseUrl: String) = OpenAIEmbeddingProvider.fromConfig(config(baseUrl))

  /** A local port nothing is listening on, so connecting is refused at once. */
  private def closedPort(): Int = {
    val socket = new java.net.ServerSocket(0)
    val port   = socket.getLocalPort
    socket.close()
    port
  }

  private def embeddingError(result: Either[?, EmbeddingResponse]): EmbeddingError = result match {
    case Left(e: EmbeddingError) => e
    case other                   => fail(s"expected an EmbeddingError, got $other")
  }

  "OpenAIEmbeddingProvider" should "send the inputs and parse the vectors and usage" in {
    val seen = new AtomicReference[(String, ujson.Value)]()
    val reply =
      """{"data":[{"embedding":[0.1,0.2]},{"embedding":[0.3,0.4]}],"usage":{"prompt_tokens":4,"total_tokens":4}}"""
    withServer("/v1/embeddings") { (ex: HttpExchange) =>
      seen.set(
        ex.getRequestHeaders.getFirst("Authorization") ->
          ujson.read(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
      )
      sendJsonResponse(ex, 200, reply)
    } { baseUrl =>
      val response = provider(baseUrl).embed(request)
      response.map(_.embeddings) shouldBe Right(Seq(Vector(0.1, 0.2), Vector(0.3, 0.4)))
      response.map(_.usage) shouldBe Right(Some(EmbeddingUsage(promptTokens = 4, totalTokens = 4)))
    }
    val (auth, body) = seen.get
    auth shouldBe "Bearer key"
    body("input").arr.map(_.str) shouldBe Seq("a", "b")
  }

  it should "refuse a blank apiKey, from build and before any request, rather than send an empty bearer" in {
    val requests = new java.util.concurrent.atomic.AtomicInteger()
    withServer("/v1/embeddings") { (ex: HttpExchange) =>
      requests.incrementAndGet()
      sendJsonResponse(ex, 200, """{"data":[{"embedding":[1.0]}]}""")
    } { baseUrl =>
      for key <- Seq("", "  ") do
        val config = EmbeddingProviderConfig(
          ProviderId("openai"),
          BaseUrl(baseUrl),
          ModelName("text-embedding-3-small"),
          Some(Secret(key))
        )
        OpenAIEmbeddingProvider.build(config, EmbeddingBuildContext()).left.toOption.get shouldBe a[ConfigurationError]
        OpenAIEmbeddingProvider.fromConfig(config).embed(request).left.toOption.get shouldBe a[ConfigurationError]
    }
    requests.get shouldBe 0
  }

  it should "post to <baseUrl>/embeddings when the base URL is the versioned root, as the default is" in {
    OpenAIEmbeddingProvider.configSpec.defaultBaseUrl shouldBe Some("https://api.openai.com/v1")
    // one vector per input: `request` has two
    val reply = """{"data":[{"embedding":[1.0]},{"embedding":[2.0]}]}"""
    Seq("/v1", "/v1/").foreach { suffix =>
      withServer("/v1/embeddings")(ex => sendJsonResponse(ex, 200, reply)) { baseUrl =>
        provider(baseUrl + suffix).embed(request).map(_.embeddings) shouldBe Right(Seq(Vector(1.0), Vector(2.0)))
      }
    }
  }

  "OpenAIEmbeddingProvider.embeddingsUrl" should "add /v1 only to a base URL without it" in {
    OpenAIEmbeddingProvider.embeddingsUrl("https://api.openai.com/v1") shouldBe "https://api.openai.com/v1/embeddings"
    OpenAIEmbeddingProvider.embeddingsUrl("https://api.openai.com/v1/") shouldBe "https://api.openai.com/v1/embeddings"
    OpenAIEmbeddingProvider.embeddingsUrl("https://api.openai.com") shouldBe "https://api.openai.com/v1/embeddings"
    OpenAIEmbeddingProvider.embeddingsUrl("https://proxy.example/openai/") shouldBe
      "https://proxy.example/openai/v1/embeddings"
  }

  "OpenAIEmbeddingProvider" should "post to the configured path under the base URL, adding no /v1 of its own" in {
    val cases = Seq(
      ("https://gateway.example/serving", "/embeddings", "https://gateway.example/serving/embeddings"),
      ("https://gateway.example/serving/", "embeddings", "https://gateway.example/serving/embeddings"),
      ("https://gateway.example/v1", "/models/e5/embed", "https://gateway.example/v1/models/e5/embed"),
      ("https://gateway.example", "/embed?version=2", "https://gateway.example/embed?version=2"),
      ("https://gateway.example", " ", "https://gateway.example/v1/embeddings")
    )
    cases.foreach { case (baseUrl, path, url) =>
      val http = new MockHttpClient(HttpResponse(200, """{"data":[{"embedding":[1.0]},{"embedding":[2.0]}]}"""))
      val result = OpenAIEmbeddingProvider
        .build(
          config(baseUrl).withExtras(Map("path" -> path)),
          EmbeddingBuildContext(EmbeddingClientOptions.default.withHttpClient(http))
        )
        .flatMap(_.embed(request))
      withClue(s"$baseUrl and '$path': ") {
        result.map(_.embeddings) shouldBe Right(Seq(Vector(1.0), Vector(2.0)))
        http.lastUrl shouldBe Some(url)
      }
    }
  }

  it should "leave usage empty when the reply has none" in {
    val reply = """{"data":[{"embedding":[1.0]},{"embedding":[2.0]}]}"""
    withServer("/v1/embeddings")(ex => sendJsonResponse(ex, 200, reply)) { baseUrl =>
      provider(baseUrl).embed(request).map(_.usage) shouldBe Right(None)
    }
  }

  it should "report an unparseable 200 as a parsing error" in {
    withServer("/v1/embeddings")(ex => sendJsonResponse(ex, 200, """{"nope":1}""")) { baseUrl =>
      val error = embeddingError(provider(baseUrl).embed(request))
      error.code shouldBe None
      error.message should startWith("Parsing error")
    }
  }

  it should "report a non-200 with its status and body" in {
    withServer("/v1/embeddings")(ex => sendJsonResponse(ex, 401, """{"error":"bad key"}""")) { baseUrl =>
      val error = embeddingError(provider(baseUrl).embed(request))
      error.code shouldBe Some("401")
      error.message should include("bad key")
    }
  }

  it should "return a retryable RateLimitError with a valid Retry-After delay on HTTP 429" in {
    val cases = Seq(
      Map("Retry-After" -> Seq("30"))   -> Some(30.seconds),
      Map.empty[String, Seq[String]]    -> None,
      Map("Retry-After" -> Seq("soon")) -> None
    )
    cases.foreach { case (headers, delay) =>
      val http = new MockHttpClient(HttpResponse(429, "slow down", headers))
      withClue(s"$headers: ") {
        OpenAIEmbeddingProvider
          .build(
            config("http://openai-test"),
            EmbeddingBuildContext(EmbeddingClientOptions.default.withHttpClient(http))
          )
          .flatMap(_.embed(request)) match {
          case Left(error: RateLimitError) =>
            error.provider shouldBe ProviderId("openai")
            error.isRetryable shouldBe true
            error.retryAfter shouldBe delay
          case other => fail(s"expected a RateLimitError, got $other")
        }
      }
    }
  }

  it should "report a refused connection as the HTTP client's NetworkError, so it reads as a network failure (#1781)" in {
    val port = closedPort()
    provider(s"http://localhost:$port").embed(request) match {
      case Left(e: org.llm4s.error.NetworkError) => e.endpoint should include(s"localhost:$port")
      case other                                 => fail(s"expected a NetworkError, got $other")
    }
  }

  it should "report a request the HTTP client cannot send, a malformed base URL, as an EmbeddingError with no status" in {
    val error = embeddingError(provider("http://local host:1").embed(request))
    error.code shouldBe None
    error.provider shouldBe ProviderId("openai")
    error.message should startWith("HTTP request failed")
  }

  it should "return a failure for an interrupted caller and keep its interrupt flag" in {
    val p = provider(s"http://localhost:${closedPort()}")
    Thread.currentThread().interrupt()
    val result = p.embed(request)
    Thread.interrupted() shouldBe true
    result.isLeft shouldBe true
  }

  "OpenAIEmbeddingProvider" should "redact credentials echoed in an error body before truncating it, in its error and its log (#1674)" in {
    Seq(EchoedCredentials.Text, EchoedCredentials.JsonError).foreach { reply =>
      withServer("/v1/embeddings")(ex => sendJsonResponse(ex, 500, reply)) { baseUrl =>
        val (result, lines) = EchoedCredentials.logged(provider(baseUrl).embed(request))
        val error           = embeddingError(result)
        error.message should include("[REDACTED]")
        EchoedCredentials.leaked(error.message) shouldBe empty
        val errorLines = lines.filter(_.contains("[OpenAIEmbeddingProvider] HTTP error"))
        errorLines should not be empty
        errorLines.foreach(_ should include("[REDACTED]"))
        lines.flatMap(EchoedCredentials.leaked) shouldBe empty
      }
    }
  }
}
