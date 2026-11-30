package org.llm4s.llmconnect.provider

import com.sun.net.httpserver.HttpExchange
import org.llm4s.error.EmbeddingError
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.security.Secret
import org.llm4s.testkit.LocalProviderTestServer.{ sendJsonResponse, withServer }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The embeddings API tags each vector with the `index` of the input it embeds. `EmbeddingResponse` promises "One
 * vector per input text/chunk", so the vectors come back in input order and their count matches the inputs.
 */
class OpenAIEmbeddingIndexSpec extends AnyFlatSpec with Matchers {

  private val request = EmbeddingRequest(Seq("a", "b"), EmbeddingModelConfig(ModelName("text-embedding-3-small"), 2))

  private def provider(baseUrl: String) =
    OpenAIEmbeddingProvider.fromConfig(
      EmbeddingProviderConfig(
        ProviderId("openai"),
        BaseUrl(baseUrl),
        ModelName("text-embedding-3-small"),
        Some(Secret("key"))
      )
    )

  /** Runs `check` on what the provider makes of `reply`, served from a local embeddings endpoint. */
  private def embedded(reply: String)(check: Result[EmbeddingResponse] => Any): Unit =
    withServer("/v1/embeddings")((ex: HttpExchange) => sendJsonResponse(ex, 200, reply)) { baseUrl =>
      check(provider(baseUrl).embed(request)): Unit
    }

  private def refused(result: Result[EmbeddingResponse]) = result match {
    case Left(_: EmbeddingError) => succeed
    case other                   => fail(s"expected an EmbeddingError, got $other")
  }

  "OpenAIEmbeddingProvider" should "pair each vector with its input by index, not by array position" in {
    embedded("""{"data":[{"index":1,"embedding":[0.3,0.4]},{"index":0,"embedding":[0.1,0.2]}]}""") {
      _.map(_.embeddings) shouldBe Right(Seq(Vector(0.1, 0.2), Vector(0.3, 0.4)))
    }
  }

  it should "refuse a reply with fewer vectors than inputs rather than return a short list" in {
    embedded("""{"data":[{"index":0,"embedding":[0.1,0.2]}]}""")(refused)
  }

  it should "refuse a reply whose indices repeat one input and miss another" in {
    embedded("""{"data":[{"index":0,"embedding":[0.1,0.2]},{"index":0,"embedding":[0.3,0.4]}]}""")(refused)
  }
}
