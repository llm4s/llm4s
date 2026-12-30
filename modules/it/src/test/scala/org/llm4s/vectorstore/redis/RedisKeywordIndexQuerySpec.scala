package org.llm4s.vectorstore.redis

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.types.Result
import org.llm4s.vectorstore.KeywordDocument
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import scala.util.Try

/**
 * The queries the server would mishandle on its own, against a real Redis (#4598): a lone `_`, which it reads as
 * syntax, and words it leaves in their case, such as `5E3` and `INF`.
 *
 * To run (see [[RedisVectorStoreSpec]] for the container):
 * {{{
 * export REDIS_TEST_URL=redis://localhost:6379
 * sbt "it/testOnly org.llm4s.vectorstore.redis.RedisKeywordIndexQuerySpec"
 * }}}
 */
@Docker
class RedisKeywordIndexQuerySpec extends AnyFlatSpec with Matchers {

  private def ok[A](result: Result[A]): A = result.fold(e => fail(e.formatted), identity)

  private def withIndex(body: RedisKeywordIndex => Unit): Unit = {
    val url = sys.env.get("REDIS_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "REDIS_TEST_URL not set")
    val uri = new URI(url.get)
    val index = ok(
      RedisKeywordIndex(
        RedisConfig(
          host = uri.getHost,
          port = if (uri.getPort > 0) uri.getPort else 6379,
          index = s"llm4s-keyword-query-${System.nanoTime()}"
        )
      )
    )
    try body(index)
    finally {
      Try(index.clear())
      index.close()
    }
  }

  private def found(index: RedisKeywordIndex, query: String): Seq[String] = ok(index.search(query, 10)).map(_.id)

  "A RedisKeywordIndex" should "answer a query holding a lone underscore, finding its other words" in withIndex {
    index =>
      ok(index.index(KeywordDocument("code", "case class Foo, and a case _ => match")))
      found(index, "_") shouldBe empty
      found(index, "case _ =>") shouldBe Seq("code")
      found(index, "__ snake_case") shouldBe empty
  }

  it should "find a word the server leaves in its case, such as a number-like code" in withIndex { index =>
    ok(index.index(KeywordDocument("codes", "error 5E3 INF NaN 0x1F")))
    Seq("5E3", "5e3", "INF", "inf", "NaN", "0X1F").foreach(q => withClue(q)(found(index, q) shouldBe Seq("codes")))
  }

  it should "find a word with the Turkish capital İ, which Java lower-cases to another form than the server" in
    withIndex { index =>
      ok(index.index(KeywordDocument("city", "İstanbul")))
      found(index, "İstanbul") should contain("city")
    }

  it should "find Greek in capitals, whatever the sigma" in withIndex { index =>
    ok(index.index(KeywordDocument("caps", "ΣΟΦΟΣ")))
    ok(index.index(KeywordDocument("lower", "σοφος")))
    found(index, "ΣΟΦΟΣ") should contain("caps")
    found(index, "σοφοσ") should contain("caps")
  }
}
