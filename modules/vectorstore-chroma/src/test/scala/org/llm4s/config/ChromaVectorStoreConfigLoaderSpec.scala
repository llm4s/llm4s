package org.llm4s.config

import org.llm4s.error.ConfigurationError
import org.llm4s.vectorstore.chroma.{ ChromaConfig, ChromaDistanceMetric }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import scala.concurrent.duration.*

class ChromaVectorStoreConfigLoaderSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def load(hocon: String) = ChromaVectorStoreConfigLoader.load(ConfigSource.string(hocon))

  "ChromaVectorStoreConfigLoader" should "return defaults when the section is absent" in {
    val cfg = load("").value
    cfg shouldBe ChromaConfig()
  }

  it should "read all settings from llm4s.vectorstore.chroma" in {
    val cfg = load(
      """
        |llm4s.vectorstore.chroma {
        |  baseUrl        = "https://api.trychroma.com"
        |  tenant         = "acme"
        |  database       = "prod"
        |  collection     = "docs"
        |  authToken      = "tok-123"
        |  distanceMetric = l2
        |  dimensions     = 768
        |  timeout        = 15 seconds
        |}
        |""".stripMargin
    ).value

    cfg.baseUrl shouldBe "https://api.trychroma.com"
    cfg.tenant shouldBe "acme"
    cfg.database shouldBe "prod"
    cfg.collection shouldBe "docs"
    cfg.authToken.map(_.reveal) shouldBe Some("tok-123")
    cfg.distanceMetric shouldBe ChromaDistanceMetric.L2
    cfg.dimensions shouldBe Some(768)
    cfg.timeout shouldBe 15.seconds
  }

  it should "treat blank optional strings as unset" in {
    val cfg = load(
      """
        |llm4s.vectorstore.chroma {
        |  baseUrl    = "   "
        |  authToken  = ""
        |  collection = "  "
        |}
        |""".stripMargin
    ).value
    cfg.baseUrl shouldBe ChromaConfig.DefaultBaseUrl
    cfg.authToken shouldBe None
    cfg.collection shouldBe ChromaConfig.DefaultCollection
  }

  it should "refuse an unknown distanceMetric or invalid config" in {
    load("""llm4s.vectorstore.chroma.distanceMetric = "manhattan"""").left.value shouldBe a[ConfigurationError]
    load("""llm4s.vectorstore.chroma.collection = "x"""").left.value shouldBe a[ConfigurationError]
  }
}
