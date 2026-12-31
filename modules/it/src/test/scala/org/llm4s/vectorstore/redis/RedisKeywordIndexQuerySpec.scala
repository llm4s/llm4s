package org.llm4s.vectorstore.redis

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.KeywordDocument
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import java.util.concurrent.{ CompletableFuture, TimeUnit }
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

  private def withIndex(body: RedisKeywordIndex => Unit): Unit = withConfigured((_, index) => body(index))

  private def withConfigured(body: (RedisConfig, RedisKeywordIndex) => Unit): Unit = {
    val url = sys.env.get("REDIS_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "REDIS_TEST_URL not set")
    val uri = new URI(url.get)
    val config = RedisConfig(
      host = uri.getHost,
      port = if (uri.getPort > 0) uri.getPort else 6379,
      index = s"llm4s-keyword-query-${System.nanoTime()}"
    )
    val index = ok(RedisKeywordIndex(config))
    try body(config, index)
    finally {
      Try(index.clear())
      index.close()
    }
  }

  private def found(index: RedisKeywordIndex, query: String): Seq[String] = ok(index.search(query, 10)).map(_.id)

  "Re-indexing a document" should "show only whole documents while two writers replace one (#4437)" in withIndex {
    index =>
      val one = KeywordDocument("d1", "the first text", Map("lang" -> "en"))
      val two = KeywordDocument("d1", "another text altogether", Map("lang" -> "fr"))
      ok(index.index(one))
      def seen = index.get(one.id).map(_.map(d => (d.content, d.metadata)))
      val whole = Set[Either[Any, Option[(String, Map[String, String])]]](
        Right(Some((one.content, one.metadata))),
        Right(Some((two.content, two.metadata)))
      )

      // batches too large for one read of the server, which serves other clients between its reads
      val writers = Seq(one, two).map { doc =>
        CompletableFuture.supplyAsync(() => (1 to 20).map(_ => index.indexBatch(Seq.fill(500)(doc))).filter(_.isLeft))
      }
      val found = Iterator.continually(seen).takeWhile(_ => !writers.forall(_.isDone)).toList

      writers.foreach(_.get(1, TimeUnit.MINUTES) shouldBe empty)
      found should not be empty
      found.filterNot(whole.contains).distinct shouldBe empty
      whole should contain(seen)
  }

  it should "keep the old document when the new one is refused (#4437)" in withConfigured { (config, index) =>
    val user     = s"llm4s-it-${System.nanoTime()}"
    val password = "llm4s-it-password"
    val admin    = ok(JedisConnection(config))
    try {
      // may do anything but write a hash: a DEL would be allowed, the HSET is not
      admin
        .execute(RedisVectorStore.command("ACL", "SETUSER", user, "on", s">$password", "~*", "&*", "+@all", "-hset"))
        .map(_.text) shouldBe Right(Some("OK"))
      val old = KeywordDocument("d1", "the old text", Map("lang" -> "en"))
      ok(index.index(old))

      val limited = ok(RedisKeywordIndex(config.withUsername(user).withPassword(Secret(password))))
      try limited.index(old.copy(content = "the new text")).isLeft shouldBe true
      finally limited.close()

      ok(index.get("d1")).map(_.content) shouldBe Some("the old text")
      found(index, "old") shouldBe Seq("d1")
    } finally {
      admin.execute(RedisVectorStore.command("ACL", "DELUSER", user)): Unit
      admin.close()
    }
  }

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
