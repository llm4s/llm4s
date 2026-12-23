package org.llm4s.llmconnect.provider

import org.llm4s.error.ConfigurationError
import org.llm4s.http.{ HttpNetworkSettings, HttpProxy }
import org.llm4s.types.ProviderModelTypes.{ ApiKey, ModelName }
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.llmconnect.config.{ JlamaConfig, ProviderTimeouts }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.Paths
import scala.concurrent.duration.*

/**
 * [[JlamaConfig]]: its validation, and the default model directory under the user's home - a path built with the
 * platform's separators, so this suite runs on Windows too (`PlatformTests.suites`).
 */
class JlamaConfigSpec extends AnyWordSpec with Matchers:

  "JlamaConfig.fromValues" should {

    "accept a Hugging Face id, trimmed, with the defaults" in {
      val config =
        JlamaConfig.fromValues(ModelName("  tjake/Llama-3.2-1B-Instruct-JQ4 ")).fold(e => fail(e.message), identity)
      config.model.asString shouldBe "tjake/Llama-3.2-1B-Instruct-JQ4"
      config.providerId.asString shouldBe "jlama"
      config.modelDir shouldBe JlamaConfig.defaultModelDir
      config.threads shouldBe None
      config.contextWindow shouldBe JlamaConfig.DEFAULT_CONTEXT_WINDOW
      config.reserveCompletion shouldBe JlamaConfig.DEFAULT_RESERVE_COMPLETION
    }

    "refuse a model that is not owner/name" in {
      Seq("", "llama3", "/name", "owner/", "a/b/c").foreach { model =>
        JlamaConfig.fromValues(ModelName(model)).isLeft shouldBe true
      }
    }

    "refuse a thread count below 1" in {
      JlamaConfig.fromValues(ModelName("tjake/x"), threads = Some(0)).isLeft shouldBe true
      JlamaConfig.fromValues(ModelName("tjake/x"), threads = Some(3)).map(_.threads) shouldBe Right(Some(3))
    }
  }

  "a JlamaConfig" should {

    "change its model, directory and threads through its setters" in {
      val config = JlamaConfig.fromValues(ModelName("tjake/x")).fold(e => fail(e.message), identity)
      val dir    = Paths.get("elsewhere")
      config.withModel(ModelName("tjake/y")).model.asString shouldBe "tjake/y"
      config.withModelDir(dir).modelDir shouldBe dir
      config.withThreads(4).threads shouldBe Some(4)
      config.withThreads(None).threads shouldBe None
    }
  }

  "a JlamaConfig as a ProviderConfig" should {

    def config: JlamaConfig = JlamaConfig.fromValues(ModelName("tjake/x")).fold(e => fail(e.message), identity)

    "keep the default timeouts, whatever withTimeouts is given" in {
      val c = config
      c.withTimeouts(ProviderTimeouts.default.withRequest(5.seconds)) shouldBe theSameInstanceAs(c)
      c.timeouts shouldBe ProviderTimeouts.default
    }

    "keep the default network settings, whatever withNetwork is given" in {
      val c = config
      c.withNetwork(HttpNetworkSettings.default.withProxy(HttpProxy("proxy.example.com", 3128))) shouldBe
        theSameInstanceAs(c)
      c.network shouldBe HttpNetworkSettings.default
    }

    "have no ApiKeyProvider and refuse one" in {
      val c = config
      c.apiKeyProvider shouldBe None
      c.withApiKeyProvider(ApiKeyProvider.static(ApiKey("k"))) match
        case Left(e: ConfigurationError) =>
          e.message should include("provider 'jlama'")
          e.missingKeys should contain("apiKeyProvider")
        case other => fail(s"expected a ConfigurationError, got $other")
    }

    "be the jlama provider, with no endpoint" in {
      config.providerId.asString shouldBe "jlama"
      config.endpointUrl shouldBe None
    }
  }

  "JlamaConfig.defaultModelDir" should {

    "be .cache/llm4s/jlama under the user's home" in {
      val home = Paths.get(System.getProperty("user.home"))
      JlamaConfig.defaultModelDir shouldBe home.resolve(".cache").resolve("llm4s").resolve("jlama")
      JlamaConfig.defaultModelDir.startsWith(home) shouldBe true
    }
  }
