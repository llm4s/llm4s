package org.llm4s.vectorstore.redis

import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class RedisConfigSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def refused(config: RedisConfig): String =
    config.validate.left.value match {
      case c: ConfigurationError => c.message
      case other                 => fail(s"expected a ConfigurationError, got $other")
    }

  "RedisConfig" should "default to a local server without authentication" in {
    val config = RedisConfig()
    config.host shouldBe "localhost"
    config.port shouldBe 6379
    config.tls shouldBe false
    config.database shouldBe 0
    config.username shouldBe None
    config.password shouldBe None
    config.index shouldBe "llm4s-vectors"
    config.effectivePrefix shouldBe "llm4s-vectors:"
    config.algorithm shouldBe RedisVectorAlgorithm.Hnsw
    config.distanceMetric shouldBe RedisDistanceMetric.Cosine
    config.dimensions shouldBe None
    config.m shouldBe None
    config.efConstruction shouldBe None
    config.timeout shouldBe 10.seconds
    config.validate.value shouldBe config
  }

  it should "set every field with its with* setter" in {
    val config = RedisConfig()
      .withHost("redis.example.com")
      .withPort(6380)
      .withTls(true)
      .withDatabase(2)
      .withUsername("app")
      .withPassword(Secret("secret"))
      .withIndex("docs")
      .withKeyPrefix("d:")
      .withAlgorithm(RedisVectorAlgorithm.Flat)
      .withDistanceMetric(RedisDistanceMetric.InnerProduct)
      .withDimensions(8)
      .withTimeout(2.seconds)

    config shouldBe RedisConfig(
      "redis.example.com",
      6380,
      true,
      2,
      Some("app"),
      Some(Secret("secret")),
      "docs",
      Some("d:"),
      RedisVectorAlgorithm.Flat,
      RedisDistanceMetric.InnerProduct,
      Some(8),
      2.seconds
    )
    config.effectivePrefix shouldBe "d:"
    config.withUsername(None).withPassword(None).withKeyPrefix(None).withDimensions(None) shouldBe
      RedisConfig(
        "redis.example.com",
        6380,
        true,
        2,
        None,
        None,
        "docs",
        None,
        RedisVectorAlgorithm.Flat,
        RedisDistanceMetric.InnerProduct,
        None,
        2.seconds
      )
    config.validate.isRight shouldBe true
  }

  it should "set and clear HNSW m and efConstruction with their with* setters" in {
    val config = RedisConfig().withM(24).withEfConstruction(256)
    config.m shouldBe Some(24)
    config.efConstruction shouldBe Some(256)
    config.validate.isRight shouldBe true

    val cleared = config.withM(None).withEfConstruction(None)
    cleared.m shouldBe None
    cleared.efConstruction shouldBe None
  }

  it should "never print the password" in {
    val shown = RedisConfig(username = Some("app"), password = Some(Secret("sekrit"))).toString
    (shown should not).include("sekrit")
    shown should (include("***").and(include("app")))
    RedisConfig().toString should (include("password=none")
      .and(include("dimensions=auto"))
      .and(include("m=auto"))
      .and(include("efConstruction=auto")))
    RedisConfig(dimensions = Some(3), m = Some(24), efConstruction = Some(256)).toString should
      (include("dimensions=3").and(include("m=24")).and(include("efConstruction=256")))
  }

  it should "refuse each invalid setting, naming it" in {
    refused(RedisConfig(host = "")) should include("host")
    refused(RedisConfig(host = "a b")) should include("host")
    refused(RedisConfig(port = 0)) should include("port")
    refused(RedisConfig(port = 70000)) should include("port")
    refused(RedisConfig(database = -1)) should include("database")
    refused(RedisConfig(username = Some(""), password = Some(Secret("p")))) should include("username")
    refused(RedisConfig(username = Some("u"))) should include("without a password")
    refused(RedisConfig(password = Some(Secret("")))) should include("password")
    refused(RedisConfig(index = "")) should include("index")
    refused(RedisConfig(index = "a\tb")) should include("index")
    refused(RedisConfig(keyPrefix = Some(""))) should include("keyPrefix")
    refused(RedisConfig(dimensions = Some(0))) should include("dimensions")
    refused(RedisConfig(dimensions = Some(RedisConfig.MaxDimensions + 1))) should include("dimensions")
    refused(RedisConfig(m = Some(0))) should include("m must be at least 2")
    refused(RedisConfig(m = Some(1))) should include("m must be at least 2")
    refused(RedisConfig(efConstruction = Some(-1))) should include("efConstruction")
    refused(RedisConfig(algorithm = RedisVectorAlgorithm.Flat, m = Some(24))) should
      (include("m applies only").and(include("HNSW")).and(include("FLAT")))
    refused(RedisConfig(algorithm = RedisVectorAlgorithm.Flat, efConstruction = Some(256))) should
      (include("efConstruction").and(include("HNSW")).and(include("FLAT")))
    refused(RedisConfig(timeout = Duration.Zero)) should include("timeout")
    refused(RedisConfig(timeout = 30.days)) should include("timeout")
  }

  it should "say why a timeout is refused: not positive, or longer than Int.MaxValue milliseconds (#3935)" in {
    refused(RedisConfig(timeout = Duration.Zero)) should include("timeout must be positive")
    refused(RedisConfig(timeout = -1.second)) should include("timeout must be positive")
    refused(RedisConfig(timeout = 30.days)) should include(s"timeout must be at most ${Int.MaxValue} milliseconds")
    refused(RedisConfig(timeout = (Int.MaxValue.toLong + 1).millis)) should include("at most")
    RedisConfig(timeout = Int.MaxValue.toLong.millis).validate.isRight shouldBe true
    RedisConfig(timeout = 500.micros).validate.isRight shouldBe true
  }

  it should "accept a password without a username" in {
    RedisConfig(password = Some(Secret("p"))).validate.isRight shouldBe true
  }
}
