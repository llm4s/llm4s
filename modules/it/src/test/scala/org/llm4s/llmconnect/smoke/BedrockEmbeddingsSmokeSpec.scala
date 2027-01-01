package org.llm4s.llmconnect.smoke

import org.llm4s.config.BedrockConfigKeys.{ DIMENSIONS_KEY, REGION_KEY }
import org.llm4s.it.Tier
import org.llm4s.it.tags.Cloud
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, InputPurpose }
import org.llm4s.llmconnect.provider.BedrockEmbeddingProvider
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Cloud smoke tests for the embedding models on AWS Bedrock (#4498).
 *
 * Requires `AWS_REGION` and AWS credentials the default credential chain can find, as [[BedrockSmokeSpec]] does, for an
 * account with access to Titan Text Embeddings V2 and Cohere Embed English v3 in that region.
 */
@Cloud
class BedrockEmbeddingsSmokeSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def env(name: String): Option[String] = Option(System.getenv(name)).filter(_.nonEmpty)

  private val region: Option[String]  = env("AWS_REGION")
  private val hasCredentials: Boolean = env("AWS_ACCESS_KEY_ID").isDefined || env("AWS_PROFILE").isDefined

  private def embed(
    model: String,
    texts: Seq[String],
    purpose: InputPurpose = InputPurpose.Document,
    extras: Map[String, String] = Map.empty
  ): Result[EmbeddingResponse] = {
    Tier.require(region.isDefined && hasCredentials, "AWS_REGION and AWS credentials are not set")
    val config = EmbeddingProviderConfig(
      ProviderId("bedrock"),
      BaseUrl(s"https://bedrock-runtime.${region.get}.amazonaws.com"),
      ModelName(model),
      extras = extras + (REGION_KEY -> region.get)
    )
    BedrockEmbeddingProvider
      .fromConfig(config)
      .flatMap(_.embed(EmbeddingRequest(texts, EmbeddingModelConfig(ModelName(model), 1024), purpose)))
  }

  private val sentences = Seq("The quick brown fox jumps over the lazy dog.", "Bedrock hosts embedding models.")

  "Titan Text Embeddings V2" should "embed two sentences and count their tokens" in {
    val response = embed("amazon.titan-embed-text-v2:0", sentences).value
    response.embeddings.map(_.size) shouldBe Seq(1024, 1024)
    response.usage.map(_.totalTokens).getOrElse(0) should be > 0
  }

  it should "return vectors of the size asked for" in {
    val response = embed("amazon.titan-embed-text-v2:0", sentences.take(1), extras = Map(DIMENSIONS_KEY -> "256")).value
    response.embeddings.map(_.size) shouldBe Seq(256)
  }

  "Cohere Embed on Bedrock" should "embed two documents and a query" in {
    embed("cohere.embed-english-v3", sentences).value.embeddings.map(_.size) shouldBe Seq(1024, 1024)
    embed("cohere.embed-english-v3", Seq("Which models?"), InputPurpose.Query).value.embeddings should have size 1
  }
}
