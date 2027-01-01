package org.llm4s.vectorstore.chroma

import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class ChromaConfigSpec extends AnyFlatSpec with Matchers with EitherValues {

  "ChromaConfig defaults" should "point at a local server with default tenant and database and validate" in {
    val cfg = ChromaConfig().validate.value
    cfg.baseUrl shouldBe "http://localhost:8000"
    cfg.tenant shouldBe "default_tenant"
    cfg.database shouldBe "default_database"
    cfg.collection shouldBe "llm4s-vectors"
    cfg.authToken shouldBe None
    cfg.distanceMetric shouldBe ChromaDistanceMetric.Cosine
    cfg.dimensions shouldBe None
    cfg.timeout shouldBe 30.seconds
  }

  "ChromaConfig.validate" should "accept http for loopback hosts with an auth token and https for remote hosts" in {
    ChromaConfig(baseUrl = "http://localhost:8000", authToken = Some(Secret("tok"))).validate.isRight shouldBe true
    ChromaConfig(baseUrl = "http://127.0.0.1:8000", authToken = Some(Secret("tok"))).validate.isRight shouldBe true
    ChromaConfig(baseUrl = "http://[::1]:8000", authToken = Some(Secret("tok"))).validate.isRight shouldBe true
    ChromaConfig(
      baseUrl = "https://api.trychroma.com",
      authToken = Some(Secret("tok"))
    ).validate.isRight shouldBe true
  }

  it should "refuse plain http with an auth token for a non-loopback host" in {
    val err = ChromaConfig(baseUrl = "http://chroma.internal:8000", authToken = Some(Secret("tok"))).validate.left.value
    err shouldBe a[ConfigurationError]
    err.message should include("https")
  }

  it should "refuse invalid base URLs" in {
    Seq(
      "not a url",
      "ftp://localhost:8000",
      "http://user:pass@localhost:8000",
      "http://localhost:8000?a=1",
      "http://localhost:8000#frag",
      "/relative"
    ).foreach { url =>
      withClue(s"url=$url: ") {
        ChromaConfig(baseUrl = url).validate.left.value shouldBe a[ConfigurationError]
      }
    }
  }

  it should "refuse blank or whitespace tenant and database names" in {
    ChromaConfig(tenant = "").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(tenant = "bad tenant").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(database = "").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(database = "bad\ndb").validate.left.value shouldBe a[ConfigurationError]
  }

  it should "enforce Chroma collection naming rules" in {
    ChromaConfig(collection = "valid-col_1.0").validate.isRight shouldBe true
    ChromaConfig(collection = "ab").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(collection = "a" * 513).validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(collection = "-leading").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(collection = "trailing-").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(collection = "two..dots").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(collection = "bad space").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(collection = "UpperCase").validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(collection = "192.168.0.1").validate.left.value shouldBe a[ConfigurationError]
  }

  it should "refuse an empty or whitespace authToken" in {
    ChromaConfig(authToken = Some(Secret(""))).validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(authToken = Some(Secret("has space"))).validate.left.value shouldBe a[ConfigurationError]
  }

  it should "refuse out-of-range dimensions and non-positive timeout" in {
    ChromaConfig(dimensions = Some(0)).validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(dimensions = Some(ChromaConfig.MaxDimensions + 1)).validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(timeout = 0.seconds).validate.left.value shouldBe a[ConfigurationError]
    ChromaConfig(timeout = -1.second).validate.left.value shouldBe a[ConfigurationError]
  }

  "ChromaConfig.toString" should "never print the authToken" in {
    val cfg = ChromaConfig()
      .withBaseUrl("https://api.trychroma.com")
      .withTenant("acme")
      .withDatabase("prod")
      .withCollection("docs")
      .withAuthToken(Secret("super-secret-chroma-token"))
      .withDistanceMetric(ChromaDistanceMetric.L2)
      .withDimensions(384)
      .withTimeout(15.seconds)
    val text = cfg.toString
    (text should not).include("super-secret-chroma-token")
    text should include("***")
    text should include("acme")
    text should include("prod")
    text should include("docs")
  }

  "ChromaConfig with* setters" should "update every field cleanly" in {
    val cfg = ChromaConfig()
      .withBaseUrl("https://chroma.example.com/")
      .withTenant("t1")
      .withDatabase("d1")
      .withCollection("c1")
      .withAuthToken(Some(Secret("tok")))
      .withDistanceMetric(ChromaDistanceMetric.InnerProduct)
      .withDimensions(Some(128))
      .withTimeout(5.seconds)
    cfg.baseUrl shouldBe "https://chroma.example.com/"
    cfg.tenant shouldBe "t1"
    cfg.database shouldBe "d1"
    cfg.collection shouldBe "c1"
    cfg.authToken.map(_.reveal) shouldBe Some("tok")
    cfg.distanceMetric shouldBe ChromaDistanceMetric.InnerProduct
    cfg.dimensions shouldBe Some(128)
    cfg.timeout shouldBe 5.seconds
  }

  "ChromaDistanceMetric.fromString" should "parse case-insensitively and reject unknown values" in {
    ChromaDistanceMetric.fromString("cosine") shouldBe Some(ChromaDistanceMetric.Cosine)
    ChromaDistanceMetric.fromString("COSINE") shouldBe Some(ChromaDistanceMetric.Cosine)
    ChromaDistanceMetric.fromString("l2") shouldBe Some(ChromaDistanceMetric.L2)
    ChromaDistanceMetric.fromString("ip") shouldBe Some(ChromaDistanceMetric.InnerProduct)
    ChromaDistanceMetric.fromString("innerproduct") shouldBe Some(ChromaDistanceMetric.InnerProduct)
    ChromaDistanceMetric.fromString("manhattan") shouldBe None
  }
}
