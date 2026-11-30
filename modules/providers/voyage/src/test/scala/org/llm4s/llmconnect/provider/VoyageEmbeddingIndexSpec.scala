package org.llm4s.llmconnect.provider

import org.llm4s.error.EmbeddingError
import org.llm4s.http.{ HttpResponse, StubbedHttpCalls }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Voyage tags each vector with the `index` of its input; `EmbeddingResponse` promises "One vector per input
 * text/chunk", so the provider pairs by index and refuses a reply whose count does not match.
 */
class VoyageEmbeddingIndexSpec extends AnyFlatSpec with Matchers with MockFactory {

  private val cfg = EmbeddingProviderConfig(
    providerId = ProviderId("voyage"),
    baseUrl = BaseUrl("http://voyage-test"),
    model = ModelName("voyage-3"),
    apiKey = Some(Secret("test-key"))
  )
  private val req = EmbeddingRequest(Seq("hello", "world"), EmbeddingModelConfig(ModelName("voyage-3"), 2))

  private def provider(body: String) = {
    val http = stub[StubbedHttpCalls]
    (http.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, body, Map.empty)))
    VoyageAIEmbeddingProvider.forTest(cfg, http)
  }

  "VoyageAIEmbeddingProvider" should "pair each vector with its input by index, not by array position" in {
    val body = """{"data":[{"index":1,"embedding":[0.3,0.4]},{"index":0,"embedding":[0.1,0.2]}]}"""
    provider(body).embed(req).map(_.embeddings) shouldBe Right(Seq(Vector(0.1, 0.2), Vector(0.3, 0.4)))
  }

  it should "refuse a reply with fewer vectors than inputs" in {
    provider("""{"data":[{"index":0,"embedding":[0.1,0.2]}]}""").embed(req) match {
      case Left(_: EmbeddingError) => succeed
      case other                   => fail(s"expected an EmbeddingError for 1 vector for 2 inputs, got $other")
    }
  }
}
