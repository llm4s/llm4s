package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.llm4s.vectorstore.testkit.VectorStoreContract
import org.scalatest.funsuite.AnyFunSuite

import scala.util.Try

/**
 * `QdrantVectorStore` against a real Qdrant passes [[VectorStoreContract]] (#3000), but for the known failures below.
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

  override protected def knownFailures: Map[String, String] = Map(
    "filters select by keys holding a dot, a space or a colon"   -> "llm4s/llm4s#3167: a key with '.' is a nested path",
    "Equals matches metadata values exactly, whatever they hold" -> "llm4s/llm4s#3167: a key with '.' is a nested path",
    "list returns records in insertion order"                    -> "llm4s/llm4s#3025: list is in point-id order",
    "upsertBatch takes a batch larger than one request" -> "llm4s/llm4s#3025: the whole batch goes in one request"
  )
}
