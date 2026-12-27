package org.llm4s.config

import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }

// scalafix:off DisableSyntax.NoConfigFactory
import org.llm4s.security.Secret
import com.typesafe.config.{ ConfigFactory, ConfigResolveOptions }
// scalafix:on DisableSyntax.NoConfigFactory
import org.llm4s.error.ConfigurationError
import org.llm4s.http.{ HttpResponse, MockHttpClient }
import org.llm4s.llmconnect.{ EmbeddingClient, EmbeddingClientOptions }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig, ModelDimensionRegistry }
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.llmconnect.provider.OpenAIEmbeddingProvider
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.model.ModelRegistryService
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import pureconfig.ConfigSource

import scala.jdk.CollectionConverters.*

/**
 * OpenAI as an embedding provider: configuration, its API key,
 * client construction and model dimensions.
 *
 * Gathered from the core specs that exercised it - `Llm4sConfigEmbeddingsSpec`,
 * `EmbeddingsConfigSpec`, `Llm4sConfigTextModelSpec`, `EmbeddingProviderSpiSpec`,
 * `EmbeddingClientFactorySpec` and `ModelDimensionRegistrySpec` - when the provider moved
 * to `llm4s-openai` (#1132). Core keeps the provider-neutral cases, using Voyage or a
 * fixture descriptor.
 *
 * Nothing here registers OpenAI by hand: every case resolves it through
 * `ProviderRegistry.default`, so these also prove that this module's
 * `META-INF/services` entry is found and its `reference.conf` block is merged.
 */
class OpenAIEmbeddingsSpec extends AnyWordSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private def withProps(props: Map[String, String])(f: => Unit): Unit = {
    val originals = props.keys.map(k => k -> Option(System.getProperty(k))).toMap
    try {
      props.foreach { case (k, v) => System.setProperty(k, v) }
      ConfigFactory.invalidateCaches()
      f
    } finally
      originals.foreach {
        case (k, Some(v)) => System.setProperty(k, v)
        case (k, None)    => System.clearProperty(k)
      }
  }

  private def load(hocon: String) =
    EmbeddingsConfigLoader.loadProvider(ConfigSource.string(hocon))

  "Llm4sConfig.embeddings" should {

    "load OpenAI embeddings config via llm4s.*" in {
      val props = Map(
        "llm4s.embeddings.model"          -> "openai/text-embedding-3-small",
        "llm4s.embeddings.openai.baseUrl" -> "https://example.com/v1",
        "llm4s.embeddings.openai.apiKey"  -> "sk-test"
      )
      withProps(props) {
        val cfg =
          Llm4sConfig.embeddings().fold(err => fail(err.toString), identity)

        cfg.providerId.asString shouldBe "openai"
        cfg.baseUrl.asUrl shouldBe "https://example.com/v1"
        cfg.model.asString shouldBe "text-embedding-3-small"
        cfg.apiKey.map(_.reveal) shouldBe Some("sk-test")
      }
    }

    "load OpenAI embeddings via unified EMBEDDING_MODEL format" in {
      val props = Map(
        "llm4s.embeddings.model" -> "openai/text-embedding-3-small",
        // No explicit baseUrl - should use default
        "llm4s.embeddings.openai.apiKey" -> "sk-test"
      )
      withProps(props) {
        val cfg =
          Llm4sConfig.embeddings().fold(err => fail(err.toString), identity)

        cfg.providerId.asString shouldBe "openai"
        cfg.model.asString shouldBe "text-embedding-3-small"
        cfg.baseUrl.asUrl shouldBe "https://api.openai.com/v1" // Default base URL
        cfg.apiKey.map(_.reveal) shouldBe Some("sk-test")
      }
    }

    "allow custom base URL with unified format" in {
      val props = Map(
        "llm4s.embeddings.model"          -> "openai/text-embedding-3-small",
        "llm4s.embeddings.openai.baseUrl" -> "https://custom.openai.com/v1",
        "llm4s.embeddings.openai.apiKey"  -> "sk-test"
      )
      withProps(props) {
        val cfg =
          Llm4sConfig.embeddings().fold(err => fail(err.toString), identity)

        cfg.providerId.asString shouldBe "openai"
        cfg.model.asString shouldBe "text-embedding-3-small"
        cfg.baseUrl.asUrl shouldBe "https://custom.openai.com/v1" // Custom base URL
      }
    }

    "load OpenAI embeddings config via llm4s.* (from EmbeddingsConfigSpec)" in {
      val props = Map(
        "llm4s.embeddings.model"          -> "openai/text-embedding-3-small",
        "llm4s.embeddings.openai.baseUrl" -> "https://example.com/v1",
        "llm4s.embeddings.openai.apiKey"  -> "sk-test"
      )
      withProps(props) {
        val cfg =
          Llm4sConfig.embeddings().fold(err => fail(err.toString), identity)
        cfg.providerId.asString shouldBe "openai"
        cfg.baseUrl.asUrl shouldBe "https://example.com/v1"
        cfg.model.asString shouldBe "text-embedding-3-small"
        cfg.apiKey.map(_.reveal) shouldBe Some("sk-test")
      }
    }
  }

  "Llm4sConfig.textEmbeddingModel" should {

    "return OpenAI text model settings with dimensions from the registry" in {
      val props = Map(
        "llm4s.embeddings.model"          -> "openai/text-embedding-3-small",
        "llm4s.embeddings.openai.baseUrl" -> "https://example.com/v1",
        "llm4s.embeddings.openai.apiKey"  -> "sk-test"
      )

      withProps(props) {
        val pure = Llm4sConfig.textEmbeddingModel().fold(err => fail(err.toString), identity)

        pure.name shouldBe ModelName("text-embedding-3-small")

        // And explicitly via the registry as an extra safety check
        val expectedDims =
          ModelDimensionRegistry
            .dimension(ProviderId("openai"), pure.name)
            .fold(err => fail(err.formatted), identity)
        pure.dimensions shouldBe expectedDims
      }
    }
  }

  "the OpenAI embeddings API key" should {

    // Every reference.conf on the classpath plus `hocon`, resolved against `env` as if it were
    // the process environment and only that, so a machine with OPENAI_API_KEY set does not
    // change the outcome.
    def withReference(hocon: String, env: Map[String, String]): ConfigSource =
      ConfigSource.fromConfig(
        ConfigFactory
          .parseString(hocon)
          .withFallback(ConfigFactory.parseResourcesAnySyntax("reference"))
          .withFallback(ConfigFactory.parseMap(env.asJava))
          .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))
      )

    val selectOpenAI = "llm4s.embeddings.model = \"openai/text-embedding-3-small\""

    "come from OPENAI_API_KEY through llm4s.credentials.openai.apiKey, with nothing in application.conf" in {
      // This module's reference.conf binds OPENAI_API_KEY to OpenAI's shared key, which the
      // embeddings block falls back to when it sets no apiKey of its own.
      val config =
        EmbeddingsConfigLoader.loadProvider(withReference(selectOpenAI, Map("OPENAI_API_KEY" -> "sk-from-env"))).value

      config.providerId.asString shouldBe "openai"
      config.apiKey.map(_.reveal) shouldBe Some("sk-from-env")
    }

    "come from the block's own apiKey over OPENAI_API_KEY" in {
      val hocon = selectOpenAI + "\nllm4s.embeddings.openai.apiKey = \"sk-embeddings\""
      EmbeddingsConfigLoader
        .loadProvider(withReference(hocon, Map("OPENAI_API_KEY" -> "sk-from-env")))
        .value
        .apiKey
        .map(_.reveal) shouldBe Some("sk-embeddings")
    }

    "not fall back to llm4s.openai.apiKey, which nothing else reads (#1132)" in {
      // The single-provider chat key that went with #903; only this fallback still read it.
      val error = load(
        """llm4s {
          |  openai { apiKey = "sk-legacy" }
          |  embeddings { model = "openai/text-embedding-3-small" }
          |}""".stripMargin
      ).left.value.message

      error should include("Missing openai embeddings apiKey")
    }

    "be reported against the variable and the block" in {
      val error = EmbeddingsConfigLoader.loadProvider(withReference(selectOpenAI, Map.empty)).left.value.message

      error.linesIterator.next() shouldBe "Missing openai embeddings apiKey: set OPENAI_API_KEY, or set apiKey under " +
        "llm4s.embeddings.openai in application.conf"
      // Not the removed legacy chat path.
      (error should not).include("llm4s.openai.apiKey")
    }
  }

  "llm4s.embeddings.openai.path" should {

    def section(path: String) =
      s"""llm4s.embeddings {
         |  model = "openai/text-embedding-3-small"
         |  openai { apiKey = "sk-test", baseUrl = "https://gateway.example/serving", $path }
         |}""".stripMargin

    "be the path a client posts to" in {
      val http = new MockHttpClient(HttpResponse(200, """{"data":[{"embedding":[1.0]}]}"""))
      val sent = for {
        config <- load(section("path = \"/embeddings\""))
        client <- EmbeddingClient.from(config, EmbeddingClientOptions.default.withHttpClient(http))
        _      <- client.embed(EmbeddingRequest(Seq("a"), EmbeddingModelConfig(config.model, 1)))
      } yield http.lastUrl

      sent.value shouldBe Some("https://gateway.example/serving/embeddings")
    }

    "be refused when it is a full URL, not valid in one or has a fragment, naming the key and not the value" in {
      Seq("https://user:pw@other.example/embeddings", "/my embeddings", "/models/{model}/embed", "/embed#x").foreach {
        path =>
          withClue(s"$path: ") {
            val error = load(section(s"path = \"$path\"")).left.value
            error shouldBe a[ConfigurationError]
            error.message should include("llm4s.embeddings.openai.path")
            (error.message should not).include(path)
          }
      }
    }

    "come from OPENAI_EMBEDDING_PATH" in {
      val merged = ConfigFactory
        .parseString("OPENAI_EMBEDDING_PATH = \"/embeddings\"")
        .withFallback(ConfigFactory.parseResourcesAnySyntax("reference"))
        .resolve()
      merged.getString("llm4s.embeddings.openai.path") shouldBe "/embeddings"
    }
  }

  "EmbeddingClient.from(cfg)" should {

    "build client for openai without throwing" in {
      val cfg = EmbeddingProviderConfig(
        providerId = ProviderId("openai"),
        baseUrl = BaseUrl("https://api.openai.com/v1"),
        model = ModelName("text-embedding-3-small"),
        apiKey = Some(Secret("sk-test"))
      )
      val res = EmbeddingClient.from(cfg.withProviderId(ProviderId("openai")))
      res.isRight shouldBe true
    }
  }

  "the OpenAI embedding provider" should {

    "declare the documented model dimensions" in {
      given ProviderRegistry = ProviderRegistry.default

      ModelDimensionRegistry.dimension(ProviderId("openai"), ModelName("text-embedding-3-small")).value shouldBe 1536
      ModelDimensionRegistry.dimension(ProviderId("openai"), ModelName("text-embedding-3-large")).value shouldBe 3072
      ModelDimensionRegistry.dimension(ProviderId("OpenAI"), ModelName("text-embedding-3-small")).value shouldBe 1536
      OpenAIEmbeddingProvider.modelDimensions should not be empty
    }

    "name the model when asked for one it does not declare" in {
      given ProviderRegistry = ProviderRegistry.default

      ModelDimensionRegistry
        .dimension(ProviderId("openai"), ModelName("gpt-4o"))
        .left
        .value
        .formatted should include(
        "Unknown model 'gpt-4o' for provider 'openai'"
      )
    }
  }
}
