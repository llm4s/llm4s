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
import org.llm4s.vectorstore.{ QdrantVectorStore, VectorStore }
import org.llm4s.vectorstore.elasticsearch.{ ElasticsearchAuth, ElasticsearchConfig, ElasticsearchVectorStore }
import org.llm4s.vectorstore.opensearch.{ OpenSearchAuth, OpenSearchConfig, OpenSearchVectorStore }
import org.llm4s.vectorstore.redis.{ RedisConfig, RedisVectorStore }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import scala.util.Try

/**
 * The RAG pipeline over each store llm4s ships outside `llm4s-rag`, through `RAGConfig.withVectorStore` (#3023):
 * ingestion, a re-ingest that replaces a document's chunks, a sync that deletes what its source dropped, search,
 * and `RAG.close()` leaving the caller's store open. The keyword index is the pipeline's own, in memory.
 */
abstract class RAGOverStoreBehaviour extends AnyFlatSpec with Matchers {

  /** A fresh store, or the suite cancelled when its server is not configured. */
  protected def openStore(): VectorStore

  private given ModelRegistryService = ModelRegistryService.default().toOption.get

  /** One dimension per word, so texts that share words point the same way. */
  private val words = Vector("cat", "mat", "dog", "bone", "scala", "jvm")
  private val provider = new EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map { text =>
        val tokens = text.toLowerCase.split("[^a-z]+").toSeq
        words.map(w => tokens.count(_ == w).toDouble + 0.01)
      }))
  }

  private def ok[A](result: Result[A]): A = result.fold(e => fail(e.formatted), identity)

  "A RAG pipeline over a supplied store" should "ingest, re-ingest, sync and search through the supplied store" in {
    val store = openStore()
    try {
      val rag = ok(RAG.buildWithClient(RAGConfig.default.withVectorStore(store), EmbeddingClient(provider)))
      try {
        val first = Seq(Document("cats", "The cat sat on the mat."), Document("dogs", "The dog chewed a bone."))
        ok(rag.sync(DocumentLoaders.fromDocuments(first))).added shouldBe 2
        ok(store.count()) shouldBe 2L
        ok(rag.query("cat mat")).headOption.map(_.metadata("docId")) shouldBe Some("cats")

        val second = Seq(Document("cats", "Scala runs on the JVM, the cat's favourite platform."))
        val stats  = ok(rag.sync(DocumentLoaders.fromDocuments(second)))
        (stats.updated, stats.deleted) shouldBe ((1, 1))
        ok(store.count()) shouldBe 1L
        ok(rag.query("scala jvm")).headOption.map(_.metadata("docId")) shouldBe Some("cats")
        rag.documentCount shouldBe 1
      } finally rag.close()
      ok(store.count()) shouldBe 1L // still open: the caller's store
    } finally {
      Try(store.clear())
      store.close()
    }
  }
}

@Docker
class RAGOverQdrantSpec extends RAGOverStoreBehaviour {
  protected def openStore(): VectorStore = {
    val url = sys.env.get("QDRANT_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "QDRANT_TEST_URL not set")
    QdrantVectorStore(
      url.get,
      s"rag_${System.nanoTime()}",
      sys.env.get("QDRANT_TEST_API_KEY").filter(_.nonEmpty).map(Secret(_))
    ).fold(e => fail(e.formatted), identity)
  }
}

@Docker
@SearchEngines
class RAGOverElasticsearchSpec extends RAGOverStoreBehaviour {
  protected def openStore(): VectorStore = {
    val url = sys.env.get("ELASTICSEARCH_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "ELASTICSEARCH_TEST_URL not set")
    val auth = sys.env
      .get("ELASTICSEARCH_TEST_API_KEY")
      .filter(_.nonEmpty)
      .fold[ElasticsearchAuth](ElasticsearchAuth.NoAuth)(k => ElasticsearchAuth.ApiKey(Secret(k)))
    ElasticsearchVectorStore(
      ElasticsearchConfig(baseUrl = url.get, index = s"llm4s-rag-${System.nanoTime()}", auth = auth)
    )
      .fold(e => fail(e.formatted), identity)
  }
}

@Docker
@SearchEngines
class RAGOverOpenSearchSpec extends RAGOverStoreBehaviour {
  protected def openStore(): VectorStore = {
    val url = sys.env.get("OPENSEARCH_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "OPENSEARCH_TEST_URL not set")
    val auth = sys.env
      .get("OPENSEARCH_TEST_USERNAME")
      .filter(_.nonEmpty)
      .fold[OpenSearchAuth](OpenSearchAuth.NoAuth)(
        OpenSearchAuth.Basic(_, Secret(sys.env.getOrElse("OPENSEARCH_TEST_PASSWORD", "")))
      )
    OpenSearchVectorStore(OpenSearchConfig(baseUrl = url.get, index = s"llm4s-rag-${System.nanoTime()}", auth = auth))
      .fold(e => fail(e.formatted), identity)
  }
}

@Docker
class RAGOverRedisSpec extends RAGOverStoreBehaviour {
  protected def openStore(): VectorStore = {
    val url = sys.env.get("REDIS_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "REDIS_TEST_URL not set")
    val uri = new URI(url.get)
    RedisVectorStore(
      RedisConfig(
        host = uri.getHost,
        port = if (uri.getPort > 0) uri.getPort else 6379,
        index = s"llm4s-rag-${System.nanoTime()}"
      )
    ).fold(e => fail(e.formatted), identity)
  }
}
