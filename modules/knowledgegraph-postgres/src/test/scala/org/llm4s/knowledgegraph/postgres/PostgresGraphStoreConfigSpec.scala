package org.llm4s.knowledgegraph.postgres

import org.llm4s.error.ValidationError
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

class PostgresGraphStoreConfigSpec extends AnyFunSuite with Matchers {

  test("the defaults: schema llm4s, 30 s calls, 5 s connections, a pool of 10") {
    val c = PostgresGraphStoreConfig.default
    c.schema shouldBe "llm4s"
    c.callTimeout shouldBe 30.seconds
    c.connectionTimeout shouldBe 5.seconds
    c.maxPoolSize shouldBe 10
  }

  test("each setter changes its own setting only") {
    val c = PostgresGraphStoreConfig.default
      .withSchema("graph_1")
      .withCallTimeout(2.seconds)
      .withConnectionTimeout(300.millis)
      .withMaxPoolSize(3)
    (c.schema, c.callTimeout, c.connectionTimeout, c.maxPoolSize) shouldBe (("graph_1", 2.seconds, 300.millis, 3))
  }

  test("a schema that is not a lower-case identifier is refused, so it can be quoted into SQL safely") {
    Seq("", "Graph", "1graph", "a-b", "a\"; DROP SCHEMA x; --", "x" * 64).foreach { name =>
      an[IllegalArgumentException] should be thrownBy PostgresGraphStoreConfig(schema = name)
      PostgresGraphStoreConfig.of(schema = name) shouldBe a[Left[_, _]]
    }
    PostgresGraphStoreConfig(schema = "_g" + "x" * 61).schema.length shouldBe 63
  }

  test("timeouts and pool sizes out of range are refused, every problem named at once") {
    an[IllegalArgumentException] should be thrownBy PostgresGraphStoreConfig.default.withCallTimeout(Duration.Zero)
    an[IllegalArgumentException] should be thrownBy PostgresGraphStoreConfig.default.withCallTimeout(30.days)
    an[IllegalArgumentException] should be thrownBy PostgresGraphStoreConfig.default.withConnectionTimeout(100.millis)
    an[IllegalArgumentException] should be thrownBy PostgresGraphStoreConfig.default.withConnectionTimeout(30.days)
    an[IllegalArgumentException] should be thrownBy PostgresGraphStoreConfig.default.withMaxPoolSize(0)
    an[IllegalArgumentException] should be thrownBy PostgresGraphStoreConfig.default.withMaxPoolSize(1001)

    val refused = PostgresGraphStoreConfig.of("Bad", -1.second, 1.milli, 0)
    refused match {
      case Left(e: ValidationError) =>
        e.message should (include("schema")
          .and(include("callTimeout"))
          .and(include("connectionTimeout"))
          .and(include("maxPoolSize")))
      case other => fail(s"expected a ValidationError, got $other")
    }
  }

  test("of returns a valid configuration as a Right") {
    PostgresGraphStoreConfig.of(schema = "kg").map(_.schema) shouldBe Right("kg")
  }
}
