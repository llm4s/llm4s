package org.llm4s.agent.service

import org.llm4s.security.Secret
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Webhook signatures (#2447, run-completion webhooks design, Decision 5): Standard Webhooks' symmetric `v1` scheme, so
 * a receiver verifies a delivery with any Standard Webhooks library.
 *
 * The vector is Standard Webhooks' own, not one made here: `test_sign_function` in
 * https://github.com/standard-webhooks/standard-webhooks/blob/d897a9ffdcbb694d8b7fcfbbe18aba43fe0dbddf/libraries/python/tests/test_webhooks.py
 * (lines 252-261), repeated by the Go library's `TestWebhookSign` in `libraries/go/webhook_test.go` (lines 233-238) at the
 * same commit, d897a9ffdcbb694d8b7fcfbbe18aba43fe0dbddf (2026-12-04). The signed content `msg_id.timestamp.payload`,
 * the space-separated `v1,<base64>` list and the `whsec_`-prefixed base64 secret of 24 to 64 bytes are from the spec,
 * `spec/standard-webhooks.md` at that commit, "Signature scheme".
 */
class WebhookSigningSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues {

  // Standard Webhooks' published test vector (see the class doc)
  private val VectorSecret    = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
  private val VectorId        = "msg_p5jXN8AQM9LWM0D4loKWxJek"
  private val VectorTimestamp = 1614265330L
  private val VectorPayload   = """{"test": 2432232314}"""
  private val VectorSignature = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE="

  /** HMAC-SHA-256 of `content` under `key`, base64: the receiver's side, written apart from the code under test. */
  private def hmac(key: Array[Byte], content: String): String =
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(key, "HmacSHA256"))
    Base64.getEncoder.encodeToString(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)))

  "A webhook signature" should "match Standard Webhooks' published test vector" in {
    WebhookSigning
      .sign(VectorId, VectorTimestamp, VectorPayload, Secret(VectorSecret))
      .value shouldBe VectorSignature
  }

  it should "read a secret without the whsec_ prefix as the same key, as the reference libraries do" in {
    WebhookSigning
      .sign(VectorId, VectorTimestamp, VectorPayload, Secret(VectorSecret.stripPrefix("whsec_")))
      .value shouldBe VectorSignature
  }

  it should "carry one signature per secret, space separated, each verifying on its own" in {
    val second = Base64.getEncoder.encodeToString(Array.tabulate[Byte](32)(i => (i * 7 + 3).toByte))
    val header = WebhookSigning
      .header(VectorId, VectorTimestamp, VectorPayload, Vector(Secret(VectorSecret), Secret(s"whsec_$second")))
      .value
    val content = s"$VectorId.$VectorTimestamp.$VectorPayload"
    header shouldBe s"$VectorSignature v1,${hmac(Base64.getDecoder.decode(second), content)}"
  }

  it should "change with the id, the timestamp and the body" in {
    val secret = Secret(VectorSecret)
    val other = Vector(
      WebhookSigning.sign("msg_other", VectorTimestamp, VectorPayload, secret).value,
      WebhookSigning.sign(VectorId, VectorTimestamp + 1, VectorPayload, secret).value,
      WebhookSigning.sign(VectorId, VectorTimestamp, VectorPayload + " ", secret).value
    )
    other.foreach(_ should not be VectorSignature)
  }

  "A webhook secret" should "be accepted from 24 to 64 bytes" in {
    WebhookSigning.key(Secret(VectorSecret)).value.length shouldBe 24
    val b64 = Base64.getEncoder
    WebhookSigning.key(Secret(b64.encodeToString(new Array[Byte](64)))).value.length shouldBe 64
  }

  it should "be refused shorter than 24 bytes, longer than 64, or not base64, never echoing it" in {
    val b64 = Base64.getEncoder
    val refused = Vector(
      "whsec_" + b64.encodeToString("twenty-three-bytes-long".getBytes(StandardCharsets.UTF_8)),
      b64.encodeToString(new Array[Byte](65)),
      "whsec_not*base64*at*all*but*long*enough",
      "",
      "whsec_"
    )
    refused.foreach { value =>
      val error = WebhookSigning.key(Secret(value)).left.value
      val body  = value.stripPrefix("whsec_")
      if body.nonEmpty then (error.message should not).include(body)
    }
  }
}
