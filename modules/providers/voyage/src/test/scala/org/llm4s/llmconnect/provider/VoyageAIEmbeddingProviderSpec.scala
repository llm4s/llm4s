package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.security.Secret
import ch.qos.logback.classic.{ Level, Logger => LBLogger }
import org.llm4s.error.RateLimitError
import org.llm4s.http.{ HttpResponse, MockHttpClient, StubbedHttpCalls }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingUsage }
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.Outcome
import org.slf4j.LoggerFactory
import org.llm4s.testutil.EchoedCredentials

import scala.concurrent.duration.DurationInt

class VoyageAIEmbeddingProviderSpec extends AnyFlatSpec with Matchers with MockFactory {

  override def withFixture(test: NoArgTest): Outcome = {
    val logger = LoggerFactory
      .getLogger("org.llm4s.llmconnect.provider.VoyageAIEmbeddingProvider$$anon$1")
      .asInstanceOf[LBLogger]
    val previous = logger.getLevel
    logger.setLevel(Level.OFF)
    try super.withFixture(test)
    finally logger.setLevel(previous)
  }

  private val cfg = EmbeddingProviderConfig(
    providerId = ProviderId("voyage"),
    baseUrl = BaseUrl("http://voyage-test"),
    model = ModelName("voyage-3"),
    apiKey = Some(Secret("test-key"))
  )
  private val modelCfg = EmbeddingModelConfig(ModelName("voyage-3"), 1024)
  private val req      = EmbeddingRequest(Seq("hello", "world"), modelCfg)

  private def httpOk(body: String): HttpResponse               = HttpResponse(200, body, Map.empty)
  private def httpErr(status: Int, body: String): HttpResponse = HttpResponse(status, body, Map.empty)

  "VoyageAIEmbeddingProvider" should "parse a successful embedding response with two vectors" in {
    val mockHttp = stub[StubbedHttpCalls]
    val body =
      """{"data":[{"embedding":[0.1,0.2,0.3]},{"embedding":[0.4,0.5,0.6]}]}"""
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpOk(body)))

    val provider = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp)
    val result   = provider.embed(req)

    result.isRight shouldBe true
    val resp = result.toOption.get
    resp.embeddings should have size 2
    resp.embeddings(0) shouldBe Vector(0.1, 0.2, 0.3)
    resp.embeddings(1) shouldBe Vector(0.4, 0.5, 0.6)
  }

  it should "post to <baseUrl>/embeddings, as the default base URL already ends in /v1" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _)
      .when(*, *, *, *)
      .returns(Right(httpOk("""{"data":[{"embedding":[0.1]},{"embedding":[0.2]}]}""")))

    val provider = VoyageAIEmbeddingProvider.forTest(cfg.withBaseUrl(BaseUrl("https://api.voyageai.com/v1")), mockHttp)
    provider.embed(req).map(_.embeddings) shouldBe Right(Seq(Vector(0.1), Vector(0.2)))

    (mockHttp.onPost _).verify("https://api.voyageai.com/v1/embeddings", *, *, *).once()
  }

  it should "return embeddings in the correct order for multiple inputs" in {
    val mockHttp = stub[StubbedHttpCalls]
    val body =
      """{"data":[{"embedding":[1.0]},{"embedding":[2.0]},{"embedding":[3.0]}]}"""
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpOk(body)))

    val multiReq = EmbeddingRequest(Seq("a", "b", "c"), modelCfg)
    val provider = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp)
    val result   = provider.embed(multiReq)

    result.isRight shouldBe true
    val resp = result.toOption.get
    resp.embeddings(0)(0) shouldBe 1.0
    resp.embeddings(1)(0) shouldBe 2.0
    resp.embeddings(2)(0) shouldBe 3.0
  }

  it should "include model metadata in the response" in {
    val mockHttp = stub[StubbedHttpCalls]
    val body     = """{"data":[{"embedding":[0.1]},{"embedding":[0.2]}]}"""
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpOk(body)))

    val provider = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp)
    val result   = provider.embed(req)

    result.isRight shouldBe true
    result.toOption.get.metadata("provider") shouldBe "voyage"
    result.toOption.get.metadata("model") shouldBe "voyage-3"
  }

  it should "return EmbeddingError with code '401' on HTTP 401" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpErr(401, "Unauthorized")))

    val provider = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp)
    val result   = provider.embed(req)

    result.isLeft shouldBe true
    result.left.toOption.get.code shouldBe Some("401")
    result.left.toOption.get.context.get("provider") shouldBe Some("voyage")
  }

  it should "return EmbeddingError with code '500' on HTTP 500" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpErr(500, "Internal Server Error")))

    val provider = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp)
    val result   = provider.embed(req)

    result.isLeft shouldBe true
    result.left.toOption.get.code shouldBe Some("500")
  }

  it should "return EmbeddingError on malformed JSON response" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpOk("not-json{{{")))

    val provider = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp)
    val result   = provider.embed(req)

    result.isLeft shouldBe true
    result.left.toOption.get.context.get("provider") shouldBe Some("voyage")
  }

  it should "return EmbeddingError on missing 'data' field in JSON" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpOk("""{"result": []}""")))

    val provider = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp)
    val result   = provider.embed(req)

    result.isLeft shouldBe true
  }

  it should "return the HTTP client's NetworkError, not throw, when the provider cannot be reached (#1781)" in {
    val refused  = org.llm4s.error.NetworkError("connection refused", None, "http://voyage-test/embeddings")
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Left(refused))

    VoyageAIEmbeddingProvider.forTest(cfg, mockHttp).embed(req) shouldBe Left(refused)
  }

  it should "return a timeout as it is, and any other transport failure as an EmbeddingError" in {
    val late     = org.llm4s.error.TimeoutError("POST voyage: request timed out", 1.second, "http.POST")
    val timesOut = stub[StubbedHttpCalls]
    (timesOut.onPost _).when(*, *, *, *).returns(Left(late))
    VoyageAIEmbeddingProvider.forTest(cfg, timesOut).embed(req) shouldBe Left(late)

    val invalid = stub[StubbedHttpCalls]
    (invalid.onPost _).when(*, *, *, *).returns(Left(org.llm4s.error.ValidationError("request", "bad URL")))
    val result = VoyageAIEmbeddingProvider.forTest(cfg, invalid).embed(req)
    result.left.toOption.get.message should include("HTTP request failed")
    result.left.toOption.get.context.get("provider") shouldBe Some("voyage")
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
        VoyageAIEmbeddingProvider.forTest(cfg, http).embed(req) match {
          case Left(error: RateLimitError) =>
            error.provider shouldBe ProviderId("voyage")
            error.isRetryable shouldBe true
            error.retryAfter shouldBe delay
          case other => fail(s"expected a RateLimitError, got $other")
        }
      }
    }
  }

  "VoyageAIEmbeddingProvider" should "redact credentials echoed in an error body before putting it into the error (#1674)" in {
    Seq(EchoedCredentials.Text, EchoedCredentials.JsonError).foreach { reply =>
      val mockHttp = stub[StubbedHttpCalls]
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpErr(500, reply)))

      val error = VoyageAIEmbeddingProvider.forTest(cfg, mockHttp).embed(req).left.toOption.get
      error.message should include("[REDACTED]")
      EchoedCredentials.leaked(error.message) shouldBe empty
    }
  }

  "usage" should "report total_tokens as both prompt and total tokens" in {
    val body =
      """{"data":[{"embedding":[0.1,0.2]},{"embedding":[0.3,0.4]}],"model":"voyage-3","usage":{"total_tokens":12}}"""
    val resp = VoyageAIEmbeddingProvider.forTest(cfg, new MockHttpClient(httpOk(body))).embed(req).toOption.get
    resp.embeddings shouldBe Seq(Vector(0.1, 0.2), Vector(0.3, 0.4))
    resp.usage shouldBe Some(EmbeddingUsage(promptTokens = 12, totalTokens = 12))
  }

  it should "be None and still return vectors when usage is missing or malformed" in {
    val bodies = Seq(
      """{"data":[{"embedding":[0.1]},{"embedding":[0.2]}]}""",
      """{"data":[{"embedding":[0.1]},{"embedding":[0.2]}],"usage":"x"}""",
      """{"data":[{"embedding":[0.1]},{"embedding":[0.2]}],"usage":{"total_tokens":"x"}}""",
      """{"data":[{"embedding":[0.1]},{"embedding":[0.2]}],"usage":{}}"""
    )
    bodies.foreach { body =>
      val resp = VoyageAIEmbeddingProvider.forTest(cfg, new MockHttpClient(httpOk(body))).embed(req).toOption.get
      withClue(body) {
        resp.embeddings shouldBe Seq(Vector(0.1), Vector(0.2))
        resp.usage shouldBe None
      }
    }
  }
}
