package org.llm4s.llmconnect.smoke

import org.llm4s.it.Tier
import org.llm4s.it.tags.Cloud
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig, MistralConfig }
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.llmconnect.provider.MistralEmbeddingProvider
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Cloud smoke tests for Mistral embeddings (#4498).
 *
 * Requires the `MISTRAL_API_KEY` environment variable, as [[MistralSmokeSpec]] does.
 */
@Cloud
class MistralEmbeddingsSmokeSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val apiKey: Option[String] = Option(System.getenv("MISTRAL_API_KEY")).filter(_.nonEmpty)

  private def checkSize(model: String): Unit = {
    Tier.require(apiKey.isDefined, "MISTRAL_API_KEY not set")
    val name = ModelName(model)
    val size = MistralEmbeddingProvider.modelDimensions(name)
    val config =
      EmbeddingProviderConfig(ProviderId("mistral"), MistralConfig.DEFAULT_BASE_URL, name, apiKey.map(Secret(_)))
    val response = MistralEmbeddingProvider
      .fromConfig(config)
      .embed(EmbeddingRequest(Seq("The quick brown fox.", "def add(a: Int, b: Int)"), EmbeddingModelConfig(name, size)))
      .value
    response.embeddings.map(_.size) shouldBe Seq(size, size)
    response.usage.map(_.totalTokens).getOrElse(0) should be > 0
  }

  "Mistral embeddings" should "embed two texts with mistral-embed" in checkSize("mistral-embed")

  it should "embed two texts with codestral-embed" in checkSize("codestral-embed")
}
