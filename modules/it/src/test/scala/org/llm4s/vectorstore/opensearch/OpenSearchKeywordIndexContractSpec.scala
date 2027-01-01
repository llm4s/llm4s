package org.llm4s.vectorstore.opensearch

import org.llm4s.it.Tier
import org.llm4s.it.tags.{ Docker, SearchEngines }
import org.llm4s.security.Secret
import org.llm4s.vectorstore.KeywordIndex
import org.llm4s.vectorstore.testkit.KeywordIndexContract
import org.scalatest.funsuite.AnyFunSuite

import scala.util.Try

/**
 * `OpenSearchKeywordIndex` against a real OpenSearch passes [[KeywordIndexContract]] (#4421). Every case has an index
 * of its own, removed by `clear()` afterwards.
 *
 * To run (see [[OpenSearchVectorStoreSpec]] for the container):
 * {{{
 * export OPENSEARCH_TEST_URL=http://localhost:9201
 * sbt "it/testOnly org.llm4s.vectorstore.opensearch.OpenSearchKeywordIndexContractSpec"
 * }}}
 */
@Docker
@SearchEngines
class OpenSearchKeywordIndexContractSpec extends AnyFunSuite with KeywordIndexContract {

  protected def newStore(): KeywordIndex = {
    val url = sys.env.get("OPENSEARCH_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "OPENSEARCH_TEST_URL not set")
    val auth = sys.env
      .get("OPENSEARCH_TEST_USERNAME")
      .filter(_.nonEmpty)
      .fold[OpenSearchAuth](OpenSearchAuth.NoAuth)(
        OpenSearchAuth.Basic(_, Secret(sys.env.getOrElse("OPENSEARCH_TEST_PASSWORD", "")))
      )
    OpenSearchKeywordIndex(
      OpenSearchConfig(baseUrl = url.get, index = s"llm4s-keyword-contract-${System.nanoTime()}", auth = auth)
    ).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(index: KeywordIndex): Unit = {
    Try(index.clear())
    index.close()
  }
}
