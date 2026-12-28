package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.llm4s.vectorstore.testkit.VectorStoreContract
import org.scalatest.funsuite.AnyFunSuite

import scala.util.Try

/**
 * `QdrantVectorStore` against a real Qdrant passes [[VectorStoreContract]] (#3000).
 * Every case has a collection of its own, removed by `clear()` afterwards.
 *
 * To run:
 * {{{
 * docker run -p 6333:6333 qdrant/qdrant
 * export QDRANT_TEST_URL=http://localhost:6333
 * sbt "it/testOnly org.llm4s.vectorstore.QdrantVectorStoreContractSpec"
 * }}}
 */
@Docker
class QdrantVectorStoreContractSpec extends AnyFunSuite with VectorStoreContract {
  override protected def foreachPageByCursor: Boolean = true

  protected def newStore(): VectorStore = {
    val url = sys.env.get("QDRANT_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "QDRANT_TEST_URL not set")
    QdrantVectorStore(
      url.get,
      s"contract_${System.nanoTime()}",
      sys.env.get("QDRANT_TEST_API_KEY").filter(_.nonEmpty).map(Secret(_))
    ).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }
}
