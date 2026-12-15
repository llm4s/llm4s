package org.llm4s.agent.service

import com.typesafe.config.ConfigFactory
import org.llm4s.agent.graph.TenantId
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.security.Secret
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.Base64

/**
 * Webhook endpoints (#2447, run-completion webhooks design, Decisions 1, 5 and 6): an endpoint is an `https` URL the
 * operator chose and one or more signing secrets of 24 to 64 bytes; `http` and a private address only when it is marked
 * `allowPrivateAddresses`; never user-info in the URL. Neither its secrets nor its URL's path is ever printed. The shipped
 * resolver reads `llm4s.agent.webhooks.endpoints.<name>` from the application's `Config`.
 */
class WebhookEndpointSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with OptionValues {

  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
  private val OtherText  = "whsec_" + Base64.getEncoder.encodeToString(Array.tabulate[Byte](32)(_.toByte))
  private val secret     = Secret(SecretText)

  private def name(n: String): WebhookName = WebhookName.of(n).value

  "WebhookEndpoint.of" should "take an https URL and a secret" in {
    val endpoint = WebhookEndpoint.of("https://hooks.example.com/llm4s/orders", secret).value
    endpoint.url.toString shouldBe "https://hooks.example.com/llm4s/orders"
    endpoint.secrets shouldBe Vector(secret)
    endpoint.allowPrivateAddresses shouldBe false
  }

  it should "refuse http unless the endpoint allows private addresses" in {
    WebhookEndpoint.of("http://hooks.example.com/x", secret).left.value.message should include("https")
    WebhookEndpoint.of("http://receiver.internal:8080/x", secret, allowPrivateAddresses = true).isRight shouldBe true
  }

  it should "refuse a URL with user-info, without a host, relative, or of another scheme, never echoing it" in {
    val refused =
      Vector(
        "https://user:pass-word-1@hooks.example.com/x",
        "https:///nohost",
        "/relative/path",
        "ftp://hooks.example.com/x",
        "not a url at all"
      )
    refused.foreach { url =>
      val error = WebhookEndpoint.of(url, secret, allowPrivateAddresses = true).left.value
      (error.message should not).include(url)
      (error.message should not).include("pass-word-1")
    }
  }

  it should "refuse a secret that is not 24 to 64 bytes of base64, never echoing it" in {
    val short = Secret("whsec_" + Base64.getEncoder.encodeToString("short-secret".getBytes(StandardCharsets.UTF_8)))
    val error = WebhookEndpoint.of("https://hooks.example.com/x", short).left.value
    (error.message should not).include(short.reveal.stripPrefix("whsec_"))
    error.message should include("24")
  }

  it should "take two secrets for a rotation, and refuse none" in {
    val two = WebhookEndpoint.of("https://hooks.example.com/x", Vector(secret, Secret(OtherText)), false).value
    two.secrets.size shouldBe 2
    WebhookEndpoint.of("https://hooks.example.com/x", Vector.empty[Secret], false).isLeft shouldBe true
    WebhookEndpoint.of("https://hooks.example.com/x", secret).value.withSecret(Secret(OtherText)).value.secrets shouldBe
      Vector(secret, Secret(OtherText))
  }

  it should "print neither its secrets nor its URL's path or query" in {
    val endpoint = WebhookEndpoint.of("https://hooks.example.com/T000/B000/capability?token=abc", secret).value
    val printed  = endpoint.toString
    (printed should not).include(SecretText)
    (printed should not).include(SecretText.stripPrefix("whsec_"))
    (printed should not).include("capability")
    (printed should not).include("abc")
    printed should include("hooks.example.com")
  }

  "withSecrets" should "finish a rotation by dropping the old secret, keeping the URL and the flag (#3893)" in {
    val url     = "https://hooks.example.com/llm4s/orders"
    val newer   = Secret(OtherText)
    val both    = WebhookEndpoint.of(url, secret).value.withSecret(newer).value
    val rotated = both.withSecrets(Vector(newer)).value
    rotated.secrets shouldBe Vector(newer)
    rotated.url.toString shouldBe url
    rotated.allowPrivateAddresses shouldBe false
    rotated.toString should include("1 secret(s)")
    (rotated.toString should not).include(OtherText.stripPrefix("whsec_"))
  }

  it should "refuse no secret, and name a malformed one by its position without echoing it (#3893)" in {
    val endpoint = WebhookEndpoint.of("https://hooks.example.com/x", secret).value
    val none     = endpoint.withSecrets(Vector.empty).left.value
    none shouldBe a[ValidationError]
    none.asInstanceOf[ValidationError].field shouldBe "secrets"
    none.message should include("at least one secret")

    val short = Secret("whsec_" + Base64.getEncoder.encodeToString("short-secret".getBytes(StandardCharsets.UTF_8)))
    val bad   = endpoint.withSecrets(Vector(secret, short)).left.value
    bad shouldBe a[ValidationError]
    bad.asInstanceOf[ValidationError].field shouldBe "secrets"
    bad.message should include("secret 2")
    (bad.message should not).include(short.reveal.stripPrefix("whsec_"))
  }

  "withAllowPrivateAddresses" should "switch the flag on an https endpoint, and change nothing else (#3893)" in {
    val endpoint = WebhookEndpoint.of("https://hooks.example.com/x", Vector(secret, Secret(OtherText)), false).value
    val allowed  = endpoint.withAllowPrivateAddresses(true).value
    allowed.allowPrivateAddresses shouldBe true
    (allowed.url, allowed.secrets) shouldBe ((endpoint.url, endpoint.secrets))
    allowed.toString should include("allowPrivateAddresses = true")
    allowed.withAllowPrivateAddresses(false).value shouldBe endpoint
  }

  it should "refuse to stop allowing private addresses on an http endpoint, which would then skip the check (#3893)" in {
    val internal = WebhookEndpoint.of("http://receiver.internal:8080/x", secret, allowPrivateAddresses = true).value
    val error    = internal.withAllowPrivateAddresses(false).left.value
    error shouldBe a[ValidationError]
    error.message should include("https")
    (error.message should not).include("receiver.internal")
  }

  "WebhookEndpoints.of" should "answer the same endpoints for every tenant, and None for a name it does not know" in {
    val endpoint  = WebhookEndpoint.of("https://hooks.example.com/x", secret).value
    val endpoints = WebhookEndpoints.of(Map(name("orders") -> endpoint))
    endpoints.endpoint(None, name("orders")).value.value shouldBe endpoint
    endpoints.endpoint(Some(TenantId("acme")), name("orders")).value.value shouldBe endpoint
    endpoints.endpoint(None, name("billing")).value shouldBe None
  }

  "WebhookEndpoints.from" should "read llm4s.agent.webhooks.endpoints, with secrets inline and from a file" in {
    val file = Files.createTempFile("webhook-secret", ".txt")
    try
      Files.writeString(file, OtherText + "\n")
      val config = ConfigFactory.parseString(
        s"""llm4s.agent.webhooks.endpoints {
           |  orders { url = "https://hooks.example.com/orders", secrets = ["$SecretText"] }
           |  "billing.v2" {
           |    url = "http://billing.internal:9000/hook"
           |    secretFiles = ["${file.toString.replace("\\", "\\\\")}"]
           |    allowPrivateAddresses = true
           |  }
           |}""".stripMargin
      )
      val endpoints = WebhookEndpoints.from(config).value
      val orders    = endpoints.endpoint(None, name("orders")).value.value
      orders.secrets shouldBe Vector(secret)
      orders.allowPrivateAddresses shouldBe false
      val billing = endpoints.endpoint(Some(TenantId("acme")), name("billing.v2")).value.value
      billing.secrets shouldBe Vector(Secret(OtherText))
      billing.allowPrivateAddresses shouldBe true
    finally Files.deleteIfExists(file): Unit
  }

  it should "read no endpoints when the block is absent or empty" in {
    WebhookEndpoints.from(ConfigFactory.empty()).value.endpoint(None, name("orders")).value shouldBe None
    WebhookEndpoints
      .from(ConfigFactory.parseString("llm4s.agent.webhooks.endpoints {}"))
      .value
      .endpoint(None, name("orders"))
      .value shouldBe None
  }

  it should "drop an unset ${?VAR} secret, and refuse an endpoint left with none" in {
    val config = ConfigFactory
      .parseString(
        """llm4s.agent.webhooks.endpoints.orders {
          |  url = "https://hooks.example.com/orders"
          |  secrets = [ ${?LLM4S_TEST_WEBHOOK_SECRET_THAT_IS_NEVER_SET} ]
          |}""".stripMargin
      )
      .resolve()
    val error = WebhookEndpoints.from(config).left.value
    error shouldBe a[ConfigurationError]
    error.message should include("llm4s.agent.webhooks.endpoints.orders")
    error.message should include("secret")
  }

  it should "refuse a missing url, an unknown key, a bad name and a bad secret, naming the key and never the secret" in {
    def refused(block: String): String =
      WebhookEndpoints.from(ConfigFactory.parseString(s"llm4s.agent.webhooks.endpoints { $block }")).left.value.message

    refused(s"""orders { secrets = ["$SecretText"] }""") should include("orders.url")
    refused(s"""orders { url = "https://h.example.com/x", secrets = ["$SecretText"], secret = "x" }""") should
      include("secret")
    refused(s""""bad name!" { url = "https://h.example.com/x", secrets = ["$SecretText"] }""") should include("name")
    val tooShort = Base64.getEncoder.encodeToString("short-secret-xyz".getBytes(StandardCharsets.UTF_8))
    val message  = refused(s"""orders { url = "https://h.example.com/x", secrets = ["$tooShort"] }""")
    message should include("orders")
    (message should not).include(tooShort)
    refused("""orders = "https://h.example.com/x"""") should include("orders")
  }

  it should "refuse a secret put under secretFiles by mistake, never echoing it" in {
    val raw = Base64.getEncoder.encodeToString(Array.tabulate[Byte](32)(i => (i * 5 + 1).toByte))
    for value <- Vector(SecretText, raw) do
      val config = ConfigFactory.parseString(
        s"""llm4s.agent.webhooks.endpoints.orders {
           |  url = "https://hooks.example.com/orders"
           |  secretFiles = ["$value"]
           |}""".stripMargin
      )
      val message = WebhookEndpoints.from(config).left.value.message
      message should include("secretFiles")
      message should include("secrets")
      (message should not).include(value.stripPrefix("whsec_"))
  }

  it should "name both readings for a missing file whose path has the shape of a secret" in {
    val path = "/run/secrets/llm4s/webhooks/orders/signingKey1" // valid base64 of 34 bytes
    val config = ConfigFactory.parseString(
      s"""llm4s.agent.webhooks.endpoints.orders {
         |  url = "https://hooks.example.com/orders"
         |  secretFiles = ["$path"]
         |}""".stripMargin
    )
    val message = WebhookEndpoints.from(config).left.value.message
    message should include("names no file")
    message should include("if it is one, put it under secrets")
    (message should not).include("is a secret, not a path")
  }

  it should "refuse a secret file that cannot be read, naming the path and not the content" in {
    val config = ConfigFactory.parseString(
      """llm4s.agent.webhooks.endpoints.orders {
        |  url = "https://hooks.example.com/orders"
        |  secretFiles = ["/no/such/webhook/secret/file"]
        |}""".stripMargin
    )
    WebhookEndpoints.from(config).left.value.message should include(Path.of("/no/such/webhook/secret/file").toString)
  }
}
