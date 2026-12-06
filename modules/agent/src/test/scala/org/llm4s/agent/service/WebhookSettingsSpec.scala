package org.llm4s.agent.service

import com.typesafe.config.ConfigFactory
import org.llm4s.config.WebhookConfigLoader
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.EitherValues
import pureconfig.ConfigSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/**
 * How a webhook dispatcher runs (#2447, run-completion webhooks design, Decisions 2, 5 and 7): the design's defaults,
 * the backoff it states (doubling from `initialBackoff`, capped at `maxBackoff`, up to 20% jitter), the lease ttl of
 * the attempt timeout plus 20 seconds, and the loader of `llm4s.agent.webhooks`.
 */
class WebhookSettingsSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues {

  "WebhookSettings" should "default to the design's values" in {
    val s = WebhookSettings.default
    s.concurrency shouldBe 4
    s.pollInterval shouldBe 1.second
    s.attemptTimeout shouldBe 10.seconds
    s.initialBackoff shouldBe 10.seconds
    s.maxBackoff shouldBe 1.hour
    s.retryFor shouldBe 24.hours
    s.deliveryLifetime shouldBe 7.days
  }

  it should "lease an attempt for its timeout plus 20 seconds" in {
    WebhookSettings.default.leaseTtl shouldBe 30.seconds
    WebhookSettings.default.withAttemptTimeout(5.seconds).leaseTtl shouldBe 25.seconds
  }

  it should "back off 10 seconds, doubling, capped at an hour, less up to 20% jitter" in {
    val s = WebhookSettings.default
    (1 to 4).map(s.backoff(_, 0.0)) shouldBe Vector(10.seconds, 20.seconds, 40.seconds, 80.seconds)
    s.backoff(9, 0.0) shouldBe 2560.seconds
    s.backoff(10, 0.0) shouldBe 1.hour
    s.backoff(10000, 0.0) shouldBe 1.hour
    s.backoff(1, 1.0) shouldBe 8.seconds
    s.backoff(10, 1.0) shouldBe 48.minutes
  }

  it should "refuse settings that make no sense, as a ValidationError from of and an exception from apply" in {
    WebhookSettings.of(concurrency = 0).isLeft shouldBe true
    WebhookSettings.of(pollInterval = Duration.Zero).isLeft shouldBe true
    WebhookSettings.of(attemptTimeout = -1.second).isLeft shouldBe true
    WebhookSettings.of(initialBackoff = 2.hours).left.value.message should include("maxBackoff")
    WebhookSettings.of(retryFor = Duration.Zero).isLeft shouldBe true
    WebhookSettings.of(deliveryLifetime = Duration.Zero).isLeft shouldBe true
    an[IllegalArgumentException] should be thrownBy WebhookSettings(concurrency = 0)
    an[IllegalArgumentException] should be thrownBy WebhookSettings.default.withMaxBackoff(1.second)
  }

  "WebhookConfigLoader" should "read the defaults from reference.conf" in {
    // reference.conf binds llm4s.http to environment variables (HTTPS_PROXY, ...), so the network part depends on the
    // machine: check it is what core reads from the same source, and every other setting against the defaults
    val sources = Vector(ConfigSource.default, ConfigSource.fromConfig(ConfigFactory.defaultReference()))
    sources.foreach { source =>
      val loaded = WebhookConfigLoader.load(source).value
      loaded.network shouldBe org.llm4s.config.Llm4sConfig.httpNetwork(source).value
      loaded.withNetwork(WebhookSettings.default.network) shouldBe WebhookSettings.default
    }
  }

  it should "read an application's overrides from its Config, and refuse an invalid value naming the path" in {
    val overridden = ConfigFactory
      .parseString("""llm4s.agent.webhooks { concurrency = 8, backoff.initial = 5 seconds, retryFor = 2 hours }""")
      .withFallback(ConfigFactory.defaultReference())
    val s = WebhookConfigLoader.load(overridden).value
    (s.concurrency, s.initialBackoff, s.retryFor) shouldBe ((8, 5.seconds, 2.hours))

    val invalid =
      ConfigFactory.parseString("llm4s.agent.webhooks.concurrency = 0").withFallback(ConfigFactory.defaultReference())
    WebhookConfigLoader.load(invalid).left.value.message should include("llm4s.agent.webhooks")
    val mistyped = ConfigFactory
      .parseString("llm4s.agent.webhooks.retryFor = soon")
      .withFallback(ConfigFactory.defaultReference())
    WebhookConfigLoader.load(mistyped).left.value.message should include("llm4s.agent.webhooks.retryFor")
  }

  it should "read the application's llm4s.http proxy into the network settings" in {
    val config = ConfigFactory
      .parseString("llm4s.http.proxy.url = \"http://proxy.internal:3128\"")
      .withFallback(ConfigFactory.defaultReference())
    val proxy = WebhookConfigLoader.load(config).value.network.proxy
    proxy.map(p => (p.host, p.port)) shouldBe Some(("proxy.internal", 3128))
  }

  it should "refuse a key it does not know, as the endpoints loader does, and accept the endpoints block" in {
    def load(text: String) =
      WebhookConfigLoader.load(ConfigFactory.parseString(text).withFallback(ConfigFactory.defaultReference()))

    load("llm4s.agent.webhooks.concurency = 8").left.value.message should include("concurency")
    load("llm4s.agent.webhooks.backoff.maximum = 2 hours").left.value.message should include("backoff.maximum")
    load("""llm4s.agent.webhooks.endpoints.orders { url = "https://h.example.com/x" }""").isRight shouldBe true
  }
}
