package org.llm4s.reranker

import com.sun.net.httpserver.HttpExchange
import org.llm4s.error.CancelledError
import org.llm4s.testkit.LocalProviderTestServer.{ holdOpen, sendJsonResponse, withServer }
import org.llm4s.testkit.ProviderModuleChecks
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import org.llm4s.testutil.EchoedCredentials

/** `CohereReranker` against a local server: the request it sends and every way the reply can go. */
class CohereRerankerHttpSpec extends AnyFlatSpec with Matchers {

  private val request = RerankRequest(query = "scala", documents = Seq("about java", "about scala"), topK = Some(1))

  /** A local port nothing is listening on, so connecting is refused at once. */
  private def closedPort(): Int = {
    val socket = new java.net.ServerSocket(0)
    val port   = socket.getLocalPort
    socket.close()
    port
  }

  private def rerankError(result: org.llm4s.types.Result[RerankResponse]): RerankError = result match {
    case Left(e: RerankError) => e
    case other                => fail(s"expected a RerankError, got $other")
  }

  "CohereReranker" should "send the query and parse the ranked results" in {
    val seen = new AtomicReference[(String, ujson.Value)]()
    val reply =
      """{"results":[{"index":1,"relevance_score":0.9,"document":{"text":"about scala"}}]}"""
    withServer("/v1/rerank") { (ex: HttpExchange) =>
      seen.set(
        ex.getRequestHeaders.getFirst("Authorization") ->
          ujson.read(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
      )
      sendJsonResponse(ex, 200, reply)
    } { baseUrl =>
      val response = CohereReranker(apiKey = "key", model = "rerank-v3", baseUrl = baseUrl).rerank(request)
      response.map(_.results) shouldBe Right(Seq(RerankResult(index = 1, score = 0.9, document = "about scala")))
      response.map(_.metadata("top_n")) shouldBe Right("1")
    }
    val (auth, body) = seen.get
    auth shouldBe "Bearer key"
    body("model").str shouldBe "rerank-v3"
    body("top_n").num shouldBe 1
  }

  it should "send the key its ApiKeyProvider holds at each request, so a rotated apiKeyFile is used (#2478)" in {
    val held = new AtomicReference("co-key-first")
    val keys = new org.llm4s.llmconnect.auth.ApiKeyProvider {
      def current(): org.llm4s.types.Result[org.llm4s.types.ProviderModelTypes.ApiKey] =
        Right(org.llm4s.types.ProviderModelTypes.ApiKey(held.get()))
    }
    val seen = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    withServer("/v1/rerank") { (ex: HttpExchange) =>
      seen.add(ex.getRequestHeaders.getFirst("Authorization"))
      sendJsonResponse(ex, 200, """{"results":[{"index":0,"relevance_score":0.4,"document":{"text":"about java"}}]}""")
    } { baseUrl =>
      val reranker =
        CohereReranker(RerankProviderConfig(baseUrl, org.llm4s.security.Secret("co-key-first"), "m", Some(keys)))
      reranker.rerank(request).isRight shouldBe true
      held.set("co-key-second")
      reranker.rerank(request).isRight shouldBe true
    }
    seen.toArray.toSeq shouldBe Seq("Bearer co-key-first", "Bearer co-key-second")
  }

  it should "return the key provider's failure without sending a request" in {
    val failing = new org.llm4s.llmconnect.auth.ApiKeyProvider {
      def current(): org.llm4s.types.Result[org.llm4s.types.ProviderModelTypes.ApiKey] =
        Left(org.llm4s.error.ConfigurationError("API key file /x is empty"))
    }
    val reranker = CohereReranker(
      RerankProviderConfig(s"http://127.0.0.1:${closedPort()}", org.llm4s.security.Secret("k"), "m", Some(failing))
    )
    reranker.rerank(request).left.map(_.message).swap.getOrElse("") should include("API key file /x is empty")
  }

  it should "return a Left, not throw, when its key provider throws" in {
    val throwing = new org.llm4s.llmconnect.auth.ApiKeyProvider {
      def current(): org.llm4s.types.Result[org.llm4s.types.ProviderModelTypes.ApiKey] =
        throw new IllegalStateException("vault unreachable")
    }
    val config =
      RerankProviderConfig(s"http://127.0.0.1:${closedPort()}", org.llm4s.security.Secret("k"), "m")
        .withApiKeyProvider(Some(throwing))
    config.currentApiKey().isLeft shouldBe true
    val result = CohereReranker(config).rerank(request)
    result.isLeft shouldBe true
    result.left.map(_.message).swap.getOrElse("") should include("IllegalStateException")
  }

  "RerankProviderConfig" should "change each field with its with* setter" in {
    val keys = org.llm4s.llmconnect.auth.ApiKeyProvider.static(org.llm4s.types.ProviderModelTypes.ApiKey("k2"))
    val config = RerankProviderConfig("https://a", org.llm4s.security.Secret("k1"), "m1")
      .withBaseUrl("https://b")
      .withApiKey(org.llm4s.security.Secret("k3"))
      .withModel("m2")
      .withApiKeyProvider(Some(keys))
    (config.baseUrl, config.apiKey.reveal, config.model) shouldBe (("https://b", "k3", "m2"))
    config.currentApiKey().map(_.reveal) shouldBe Right("k2")
    config.withApiKeyProvider(None).currentApiKey().map(_.reveal) shouldBe Right("k3")
  }

  "CohereReranker" should "take the document text from the request when not returning documents" in {
    withServer("/v1/rerank")(ex => sendJsonResponse(ex, 200, """{"results":[{"index":0,"relevance_score":0.4}]}""")) {
      baseUrl =>
        CohereReranker(apiKey = "k", baseUrl = baseUrl)
          .rerank(request.copy(returnDocuments = false))
          .map(_.results.map(_.document)) shouldBe Right(Seq("about java"))
    }
  }

  it should "report an unparseable 200 as a parsing error" in {
    withServer("/v1/rerank")(ex => sendJsonResponse(ex, 200, """{"unexpected":true}""")) { baseUrl =>
      val error = rerankError(CohereReranker(apiKey = "k", baseUrl = baseUrl).rerank(request))
      error.code shouldBe None
      error.message should startWith("Parsing error")
    }
  }

  it should "map a non-200 to the typed error its status stands for (#3008)" in {
    withServer("/v1/rerank")(ex => sendJsonResponse(ex, 429, """{"message":"slow down"}""")) { baseUrl =>
      CohereReranker(apiKey = "k", baseUrl = baseUrl).rerank(request).left.toOption.get shouldBe
        a[org.llm4s.error.RateLimitError]
    }
    withServer("/v1/rerank")(ex => sendJsonResponse(ex, 401, """{"message":"bad key"}""")) { baseUrl =>
      CohereReranker(apiKey = "k", baseUrl = baseUrl).rerank(request).left.toOption.get shouldBe
        a[org.llm4s.error.AuthenticationError]
    }
  }

  it should "send no request for no documents or a topK below 1, and strip a trailing slash (#3008)" in {
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val reply = """{"results":[{"index":0,"relevance_score":0.5,"document":{"text":"about java"}}]}"""
    withServer("/v1/rerank") { (ex: HttpExchange) =>
      calls.incrementAndGet(); sendJsonResponse(ex, 200, reply)
    } { baseUrl =>
      val reranker = CohereReranker(apiKey = "k", baseUrl = baseUrl + "/")
      reranker.rerank(RerankRequest("q", Seq.empty)).map(_.results) shouldBe Right(Seq.empty)
      reranker.rerank(request.copy(topK = Some(0))).map(_.results) shouldBe Right(Seq.empty)
      calls.get shouldBe 0
      reranker.rerank(request).isRight shouldBe true
      calls.get shouldBe 1
      reranker.close()
    }
  }

  it should "report a refused connection as a RerankError with no status code" in {
    val error = rerankError(CohereReranker(apiKey = "k", baseUrl = s"http://localhost:${closedPort()}").rerank(request))
    error.code shouldBe None
    error.message should startWith("HTTP request failed")
  }

  it should "return a failure for an interrupted caller and keep its interrupt flag" in {
    val reranker = CohereReranker(apiKey = "k", baseUrl = s"http://localhost:${closedPort()}")
    Thread.currentThread().interrupt()
    val result = reranker.rerank(request)
    Thread.interrupted() shouldBe true
    result.left.toOption.get shouldBe a[CancelledError]
  }

  it should "return CancelledError, with the interrupt flag set, when its thread is interrupted mid-request" in {
    withServer("/v1/rerank")(holdOpen) { baseUrl =>
      val reranker = CohereReranker(apiKey = "k", baseUrl = baseUrl)
      ProviderModuleChecks.assertCallCancelsWhenInterrupted("rerank")(reranker.rerank(request))
    }
  }

  "CohereReranker" should "redact credentials echoed in an error body before truncating it, in its error and its log (#1674)" in {
    Seq(EchoedCredentials.Text, EchoedCredentials.JsonError).foreach { reply =>
      withServer("/v1/rerank")(ex => sendJsonResponse(ex, 500, reply)) { baseUrl =>
        val (result, lines) = EchoedCredentials.logged(CohereReranker(apiKey = "k", baseUrl = baseUrl).rerank(request))
        val error           = result.left.toOption.get
        error shouldBe a[org.llm4s.error.ServiceError]
        EchoedCredentials.leaked(error.message) shouldBe empty
        val errorLines = lines.filter(_.contains("[CohereReranker] HTTP error"))
        errorLines should not be empty
        errorLines.foreach(_ should include("[REDACTED]"))
        lines.flatMap(EchoedCredentials.leaked) shouldBe empty
      }
    }
  }
}
