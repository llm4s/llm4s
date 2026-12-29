package org.llm4s.vectorstore.redis

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.vectorstore.KeywordIndex
import org.llm4s.vectorstore.testkit.KeywordIndexContract
import org.scalatest.funsuite.AnyFunSuite

import java.net.URI
import scala.util.Try

/**
 * `RedisKeywordIndex` against Redis with the Redis Query Engine passes [[KeywordIndexContract]] (#3000), each case
 * over a fresh index, removed by `clear()` after it.
 *
 * To run (see [[RedisVectorStoreSpec]] for the container):
 * {{{
 * export REDIS_TEST_URL=redis://localhost:6379
 * sbt "it/testOnly org.llm4s.vectorstore.redis.RedisKeywordIndexContractSpec"
 * }}}
 */
@Docker
class RedisKeywordIndexContractSpec extends AnyFunSuite with KeywordIndexContract {

  protected def newStore(): KeywordIndex = {
    val url = sys.env.get("REDIS_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "REDIS_TEST_URL not set")
    val uri = new URI(url.get)
    val config = RedisConfig(
      host = uri.getHost,
      port = if (uri.getPort > 0) uri.getPort else 6379,
      index = s"llm4s-keyword-contract-${System.nanoTime()}"
    )
    RedisKeywordIndex(config).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(index: KeywordIndex): Unit = {
    Try(index.clear())
    index.close()
  }
}
