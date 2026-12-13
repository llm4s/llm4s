package org.llm4s.config

import org.llm4s.llmconnect.model.ReasoningEffort
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.model.{ ModelMode, ModelMetadata, ModelRegistryTestSupport }
import org.llm4s.testutil.{ FixtureChatProvider, FixtureEmbeddingProvider }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import java.util.Locale
import scala.util.Try

/**
 * Identifier parsing must not depend on the default locale (#3487): under tr-TR a
 * bare toLowerCase folds the capital I to a dotless 'ı', so "MINIMAL" stops matching
 * "minimal" and "OPENAI" lowercases to "openaı". The same shape as ProviderIdSpec's
 * locale test: Try runs the body, then the locale is restored before .get rethrows
 * (no finally, scalafix NoKeywordFinally), so the other suites in this JVM keep
 * their default locale even when an assertion here fails.
 */
class LocaleIndependenceSpec extends AnyFlatSpec with Matchers with EitherValues:

  private given ProviderRegistry =
    ProviderRegistry.of(FixtureChatProvider).withEmbeddingProvider(FixtureEmbeddingProvider)

  private def underTurkishLocale[A](body: => A): A =
    val previous = Locale.getDefault
    val outcome = Try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"))
      body
    }
    Locale.setDefault(previous)
    outcome.get

  "ReasoningEffort.fromString" should "parse upper-case efforts under a Turkish locale" in {
    underTurkishLocale {
      ReasoningEffort.fromString("MINIMAL") shouldBe Some(ReasoningEffort.Minimal)
      ReasoningEffort.fromString("MEDIUM") shouldBe Some(ReasoningEffort.Medium)
      ReasoningEffort.fromString("HIGH") shouldBe Some(ReasoningEffort.High)
      ReasoningEffort.fromString("XHIGH") shouldBe Some(ReasoningEffort.XHigh)
    }
  }

  "ModelMode.fromString" should "parse upper-case modes under a Turkish locale" in {
    underTurkishLocale {
      ModelMode.fromString("EMBEDDING") shouldBe ModelMode.Embedding
      ModelMode.fromString("IMAGE_GENERATION") shouldBe ModelMode.ImageGeneration
    }
  }

  "ModelMetadata.supports" should "match an upper-case capability under a Turkish locale" in {
    underTurkishLocale {
      val metadata = ModelMetadata
        .fromJson(
          ModelName("fixture-model"),
          ujson.Obj(
            "litellm_provider"  -> "openai",
            "mode"              -> "chat",
            "max_input_tokens"  -> 128000,
            "max_output_tokens" -> 16384,
            "supports_vision"   -> true
          )
        )
        .value
      metadata.supports("VISION") shouldBe true
    }
  }

  "ModelRegistryService.search" should "find a provider by an upper-case query under a Turkish locale" in {
    underTurkishLocale {
      val registry = ModelRegistryTestSupport.defaultService()
      registry.search("OPENAI") should not be empty
    }
  }

  "EmbeddingsConfigLoader" should "lower-case the provider half of EMBEDDING_MODEL under a Turkish locale" in {
    underTurkishLocale {
      val hocon =
        """
          |llm4s {
          |  embeddings {
          |    model = "FIXTUREEMBEDDING/fixture-embed-large"
          |    fixtureembedding {
          |      apiKey = "vk-test-key"
          |    }
          |  }
          |}
          |""".stripMargin

      val cfg = EmbeddingsConfigLoader.loadProvider(ConfigSource.string(hocon)).value
      cfg.providerId.asString shouldBe "fixtureembedding"
      cfg.model.asString shouldBe "fixture-embed-large"
    }
  }
