package org.llm4s.vectorstore.elasticsearch

import org.llm4s.it.Tier
import org.llm4s.it.tags.{ Docker, SearchEngines }
import org.llm4s.security.Secret
import org.llm4s.vectorstore.KeywordIndex
import org.llm4s.vectorstore.testkit.KeywordIndexContract
import org.scalatest.funsuite.AnyFunSuite

import scala.util.Try

/**
 * `ElasticsearchKeywordIndex` against a real Elasticsearch passes [[KeywordIndexContract]] (#4421). Every case has an
 * index of its own, removed by `clear()` afterwards.
 *
 * To run (see [[ElasticsearchVectorStoreSpec]] for the container):
 * {{{
 * export ELASTICSEARCH_TEST_URL=http://localhost:9200
 * sbt "it/testOnly org.llm4s.vectorstore.elasticsearch.ElasticsearchKeywordIndexContractSpec"
 * }}}
 */
@Docker
@SearchEngines
class ElasticsearchKeywordIndexContractSpec extends AnyFunSuite with KeywordIndexContract {

  protected def newStore(): KeywordIndex = {
    val url = sys.env.get("ELASTICSEARCH_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "ELASTICSEARCH_TEST_URL not set")
    val auth = sys.env
      .get("ELASTICSEARCH_TEST_API_KEY")
      .filter(_.nonEmpty)
      .fold[ElasticsearchAuth](ElasticsearchAuth.NoAuth)(k => ElasticsearchAuth.ApiKey(Secret(k)))
    ElasticsearchKeywordIndex(
      ElasticsearchConfig(baseUrl = url.get, index = s"llm4s-keyword-contract-${System.nanoTime()}", auth = auth)
    ).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(index: KeywordIndex): Unit = {
    Try(index.clear())
    index.close()
  }
}
