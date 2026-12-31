package org.llm4s.vectorstore.chroma

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.llm4s.vectorstore.VectorStore
import org.llm4s.vectorstore.testkit.VectorStoreContract
import org.scalatest.funsuite.AnyFunSuite

import scala.util.Try

/**
 * `ChromaVectorStore` against a Chroma server (REST API v2) passes [[VectorStoreContract]] (#4496), except for the
 * metadata operators Chroma cannot express natively (`HasKey` and substring `Contains` on metadata). Every case has a
 * collection of its own, removed by `clear()` afterwards.
 *
 * To run:
 * {{{
 * docker run -p 8000:8000 chromadb/chroma:1.5.5
 * export CHROMA_TEST_URL=http://localhost:8000
 * sbt "it/testOnly org.llm4s.vectorstore.chroma.ChromaVectorStoreContractSpec"
 * }}}
 */
@Docker
class ChromaVectorStoreContractSpec extends AnyFunSuite with VectorStoreContract {

  protected def newStore(): VectorStore = {
    val url = sys.env.get("CHROMA_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "CHROMA_TEST_URL not set")
    val authToken = sys.env.get("CHROMA_TEST_AUTH_TOKEN").filter(_.nonEmpty).map(Secret(_))
    ChromaVectorStore(
      ChromaConfig(
        baseUrl = url.get,
        collection = s"llm4s-contract-${System.nanoTime()}",
        authToken = authToken
      )
    ).fold(e => fail(e.formatted), identity)
  }

  protected def releaseStore(store: VectorStore): Unit = {
    Try(store.clear())
    store.close()
  }

  override protected def supportsContains: Boolean = false

  override protected def unsupported: Map[String, String] = Seq(
    "upsert of an existing id replaces its embedding, content and metadata",
    "the filter matrix selects the same records in list",
    "the filter matrix selects the same records in count",
    "the filter matrix selects the same records in search",
    "the filter matrix selects the same records in deleteByFilter",
    "filters select by keys holding a dot, a space or a colon"
  ).map(
    _ -> "Chroma REST API v2 has no $exists operator for HasKey metadata filters; the store refuses them with ValidationError"
  ).toMap
}
