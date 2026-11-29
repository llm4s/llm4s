package org.llm4s.config

import org.llm4s.error.{ AuthenticationError, ConfigurationError }
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.llmconnect.config.ProviderConfig
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.testutil.{ FixtureChatConfig, FixtureChatProvider }
import org.llm4s.types.ProviderModelTypes.{ ApiKey, ProviderName }
import org.llm4s.types.{ ProviderModelTypes, Result }
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import pureconfig.ConfigSource

import java.util.concurrent.atomic.AtomicInteger

/**
 * A section loaded with an `ApiKeyProvider` given in code (#3106), and a config key holding a character no HTTP
 * header can carry (#3116).
 */
class ApiKeyProviderSectionSpec extends AnyWordSpec with Matchers with EitherValues:

  private given ProviderRegistry = ProviderRegistry.of(FixtureChatProvider)

  /** Counts its calls, and answers `answer`. */
  final private class Counting(answer: => Result[ApiKey]) extends ApiKeyProvider:
    val calls = new AtomicInteger
    override def current(): Result[ApiKey] =
      calls.incrementAndGet()
      answer

  private val StoreKey = "sk-from-the-secret-store-0001"

  private def load(hocon: String, keys: ApiKeyProvider): Result[ProviderConfig] =
    Llm4sConfig.of(ConfigSource.string(hocon)).provider(ProviderName("main"), keys)

  private def section(body: String = "") = s"llm4s.providers.main { provider = fixturechat, model = m, $body }\n"

  "provider(name, keys)" should {
    "load a section with no key anywhere, asking the provider once and setting it on the config" in {
      val keys   = new Counting(Right(ApiKey(StoreKey)))
      val config = load(section(), keys).value.asInstanceOf[FixtureChatConfig]
      config.apiKeyProvider shouldBe Some(keys)
      config.apiKey shouldBe StoreKey
      keys.calls.get shouldBe 1
    }

    "not fall back to llm4s.credentials, nor fail on an unreadable shared entry" in {
      val keys = new Counting(Right(ApiKey(StoreKey)))
      val hocon =
        section() + "llm4s.credentials.fixturechat.apiKey = \"sk-shared-key-should-not-be-used\"\n"
      load(hocon, keys).value.asInstanceOf[FixtureChatConfig].apiKey shouldBe StoreKey
      load(section() + "llm4s.credentials = 42\n", keys).isRight shouldBe true
    }

    "refuse a section that sets a key or an authentication of its own" in {
      val keys = new Counting(Right(ApiKey(StoreKey)))
      val e1   = load(section("apiKey = \"sk-inline-key-000001\""), keys).left.value
      e1 shouldBe a[ConfigurationError]
      e1.message should include("llm4s.providers.main sets apiKey")
      e1.message should include("ApiKeyProvider")
      (e1.message should not).include("sk-inline-key-000001")
      load(section("apiKeyFile = \"/no/such/file\""), keys).left.value.message should include("sets apiKeyFile")
      keys.calls.get shouldBe 0
    }

    "return the provider's own error when it cannot supply a key" in {
      val refused = AuthenticationError(ProviderModelTypes.ProviderId("vault"), "Vault refused the token")
      load(section(), new Counting(Left(refused))).left.value shouldBe refused
      val thrown = load(section(), new Counting(throw new IllegalStateException("boom"))).left.value
      thrown shouldBe a[ConfigurationError]
      thrown.message should include("IllegalStateException")
    }

    "leave provider(name) unchanged: a section with no key still fails" in {
      Llm4sConfig.of(ConfigSource.string(section())).provider(ProviderName("main")).isLeft shouldBe true
    }
  }

  "a key from configuration (#3116)" should {
    def plain(hocon: String) = Llm4sConfig.of(ConfigSource.string(hocon)).provider(ProviderName("main"))

    "drop a leading byte-order mark from an inline apiKey and from a shared key" in {
      plain(section("apiKey = \"\uFEFFsk-inline-bom-000001\"")).value
        .asInstanceOf[FixtureChatConfig]
        .apiKey shouldBe "sk-inline-bom-000001"
      plain(section() + "llm4s.credentials.fixturechat.apiKey = \" \uFEFFsk-shared-bom-000001\"\n").value
        .asInstanceOf[FixtureChatConfig]
        .apiKey shouldBe "sk-shared-bom-000001"
    }

    "refuse an inline apiKey holding a control character or a character above U+00FF, naming the path" in {
      Seq("sk-nul\u0000secret-value", "sk-wide\u2028secret-value", "sk-mid\uFEFFsecret-value").foreach { key =>
        val e = plain(section(s"apiKey = \"${key.replace("\u0000", "\\u0000")}\"")).left.value
        withClue(key.map(c => f"\\u${c.toInt}%04x").mkString) {
          e shouldBe a[ConfigurationError]
          e.message should include("llm4s.providers.main.apiKey")
          e.message should include("no HTTP header can carry")
          (e.message should not).include("secret-value")
        }
      }
    }

    "refuse a shared key holding one, naming the shared path, and only for the section that falls back to it" in {
      val hocon =
        section() + "llm4s.credentials.fixturechat.apiKey = \"sk-shared\\u0007secret-value\"\n" +
          "llm4s.providers.own { provider = fixturechat, model = m, apiKey = \"sk-own-key-000001\" }\n"
      val e = plain(hocon).left.value
      e.message should include("llm4s.credentials.fixturechat.apiKey")
      e.message should include("a control character at position 10")
      (e.message should not).include("secret-value")
      Llm4sConfig.of(ConfigSource.string(hocon)).provider(ProviderName("own")).isRight shouldBe true
    }

    "keep a tab and a Latin-1 character, which the JDK client sends" in {
      plain(section("apiKey = \"sk-caf\u00e9\\tkey-0001\"")).value
        .asInstanceOf[FixtureChatConfig]
        .apiKey shouldBe "sk-caf\u00e9\tkey-0001"
    }
  }
