package org.llm4s.rag

import org.llm4s.it.Tier
import org.llm4s.it.tags.{ Docker, SearchEngines }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.loader.{ Document, DocumentLoaders }
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordIndex, VectorStore }
import org.llm4s.vectorstore.elasticsearch.{
  ElasticsearchAuth,
  ElasticsearchConfig,
  ElasticsearchKeywordIndex,
  ElasticsearchVectorStore
}
import org.llm4s.vectorstore.opensearch.{
  OpenSearchAuth,
  OpenSearchConfig,
  OpenSearchKeywordIndex,
  OpenSearchVectorStore
}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Try

/**
 * Hybrid RAG with both legs on one search cluster (#4421): the vectors in a vector store's index, the keywords in a
 * keyword index's own index beside it. An exact term the embedding cannot see is found through the keyword leg, and a
 * second `RAG` over the same two indexes, as after a restart, still finds it: the keyword index is the cluster's, not
 * the process's (#4419).
 */
abstract class HybridRAGOnOneClusterBehaviour extends AnyFlatSpec with Matchers {

  /** A fresh vector store and keyword index on the same cluster, each over an index of its own. */
  protected def openIndexes(run: Long): (VectorStore, KeywordIndex)

  private given ModelRegistryService = ModelRegistryService.default().toOption.get

  /** One dimension per word, so texts that share words point the same way; `E4421` is none of them. */
  private val words = Vector("cat", "mat", "dog", "bone")
  private val provider = new EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map { text =>
        val tokens = text.toLowerCase.split("[^a-z]+").toSeq
        words.map(w => tokens.count(_ == w).toDouble + 0.01)
      }))
  }

  private def ok[A](result: Result[A]): A = result.fold(e => fail(e.formatted), identity)

  private def topDoc(rag: RAG, query: String): Option[String] =
    ok(rag.query(query)).headOption.map(_.metadata("docId"))

  "A RAG with both legs on one cluster" should "find an exact term through the keyword index, after a restart too" in {
    val run                 = System.nanoTime()
    val (store, keywords)   = openIndexes(run)
    val (store2, keywords2) = openIndexes(run)
    try {
      val docs = Seq(
        Document("cats", "The cat sat on the mat."),
        Document("error", "Error E4421 means the dog buried the bone.")
      )
      val config = RAGConfig.default.withVectorStore(store).withKeywordIndex(keywords)
      val rag    = ok(RAG.buildWithClient(config, EmbeddingClient(provider)))
      try {
        ok(rag.sync(DocumentLoaders.fromDocuments(docs))).added shouldBe 2
        ok(keywords.count()) shouldBe ok(store.count())
        // the embedding of "E4421" is no closer to one document than the other: the keyword leg decides
        ok(keywords.search("E4421", 5)).map(_.metadata("docId")) shouldBe Seq("error")
        topDoc(rag, "E4421") shouldBe Some("error")
        topDoc(rag, "cat on a mat") shouldBe Some("cats")
      } finally rag.close()

      // as after a restart: new objects over the same two indexes, nothing re-ingested
      val restarted = ok(
        RAG.buildWithClient(
          RAGConfig.default.withVectorStore(store2).withKeywordIndex(keywords2),
          EmbeddingClient(provider)
        )
      )
      try topDoc(restarted, "E4421") shouldBe Some("error")
      finally restarted.close()
    } finally {
      Try(store.clear())
      Try(keywords.clear())
      Seq(store, store2).foreach(_.close())
      Seq(keywords, keywords2).foreach(_.close())
    }
  }
}

@Docker
@SearchEngines
class HybridRAGOnElasticsearchSpec extends HybridRAGOnOneClusterBehaviour {
  protected def openIndexes(run: Long): (VectorStore, KeywordIndex) = {
    val url = sys.env.get("ELASTICSEARCH_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "ELASTICSEARCH_TEST_URL not set")
    val auth = sys.env
      .get("ELASTICSEARCH_TEST_API_KEY")
      .filter(_.nonEmpty)
      .fold[ElasticsearchAuth](ElasticsearchAuth.NoAuth)(k => ElasticsearchAuth.ApiKey(Secret(k)))
    val config = ElasticsearchConfig(baseUrl = url.get, index = s"llm4s-hybrid-vectors-$run", auth = auth)
    (
      ElasticsearchVectorStore(config).fold(e => fail(e.formatted), identity),
      ElasticsearchKeywordIndex(config.withIndex(s"llm4s-hybrid-keywords-$run")).fold(e => fail(e.formatted), identity)
    )
  }
}

@Docker
@SearchEngines
class HybridRAGOnOpenSearchSpec extends HybridRAGOnOneClusterBehaviour {
  protected def openIndexes(run: Long): (VectorStore, KeywordIndex) = {
    val url = sys.env.get("OPENSEARCH_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "OPENSEARCH_TEST_URL not set")
    val auth = sys.env
      .get("OPENSEARCH_TEST_USERNAME")
      .filter(_.nonEmpty)
      .fold[OpenSearchAuth](OpenSearchAuth.NoAuth)(
        OpenSearchAuth.Basic(_, Secret(sys.env.getOrElse("OPENSEARCH_TEST_PASSWORD", "")))
      )
    val config = OpenSearchConfig(baseUrl = url.get, index = s"llm4s-hybrid-vectors-$run", auth = auth)
    (
      OpenSearchVectorStore(config).fold(e => fail(e.formatted), identity),
      OpenSearchKeywordIndex(config.withIndex(s"llm4s-hybrid-keywords-$run")).fold(e => fail(e.formatted), identity)
    )
  }
}
