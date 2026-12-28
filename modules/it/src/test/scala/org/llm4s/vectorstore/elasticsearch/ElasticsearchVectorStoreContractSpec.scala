package org.llm4s.vectorstore.elasticsearch

import org.llm4s.it.Tier
import org.llm4s.it.tags.{ Docker, SearchEngines }
import org.llm4s.security.Secret
import org.llm4s.vectorstore.VectorStore
import org.llm4s.vectorstore.testkit.VectorStoreContract
import org.scalatest.funsuite.AnyFunSuite

import scala.util.Try

/**
 * `ElasticsearchVectorStore` against a real Elasticsearch passes [[VectorStoreContract]] (#3000), an opposite vector
 * scoring `0.5` on its default quantised index. Every case has an index of its own, removed by `clear()` afterwards.
 *
 * To run (see [[ElasticsearchVectorStoreSpec]] for the container):
 * {{{
 * export ELASTICSEARCH_TEST_URL=http://localhost:9200
 * sbt "it/testOnly org.llm4s.vectorstore.elasticsearch.ElasticsearchVectorStoreContractSpec"
 * }}}
 */
@Docker
@SearchEngines
class ElasticsearchVectorStoreContractSpec extends AnyFunSuite with VectorStoreContract {
  override protected def foreachPageByCursor: Boolean = true

  protected def newStore(): VectorStore = {
    val url = sys.env.get("ELASTICSEARCH_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "ELASTICSEARCH_TEST_URL not set")
    val auth = sys.env
      .get("ELASTICSEARCH_TEST_API_KEY")
      .filter(_.nonEmpty)
      .fold[ElasticsearchAuth](ElasticsearchAuth.NoAuth)(k => ElasticsearchAuth.ApiKey(Secret(k)))
    ElasticsearchVectorStore(
      ElasticsearchConfig(baseUrl = url.get, index = s"llm4s-contract-${System.nanoTime()}", auth = auth)
    )
      .fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }

  // The default int8_hnsw index quantises vectors, and its score never falls below 0.5 (#3351, ElasticsearchSimilarity).
  override protected def oppositeVectorScore: Double = 0.5
}
