package org.llm4s.rag

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.loader.{ Document, DocumentLoaders }
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordDocument, MetadataFilter, VectorRecord }
import org.llm4s.vectorstore.redis.{ RedisConfig, RedisKeywordIndex, RedisVectorStore }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import scala.util.Try

/**
 * Hybrid RAG with both legs on one Redis: the vectors in a `RedisVectorStore`'s index, the keywords in a
 * `RedisKeywordIndex`'s own index beside it. An exact term the embedding cannot see is found through the keyword
 * leg; a metadata filter selects the same chunks in both; and a second `RAG` over the same two indexes, as after a
 * restart, still finds the term: the keyword index is the server's, not the process's (#4419).
 *
 * To run (see `RedisVectorStoreSpec` for the container):
 * {{{
 * export REDIS_TEST_URL=redis://localhost:6379
 * sbt "it/testOnly org.llm4s.rag.HybridRAGOnRedisSpec"
 * }}}
 */
@Docker
class HybridRAGOnRedisSpec extends AnyFlatSpec with Matchers {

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

  /** A vector store and a keyword index on the Redis `REDIS_TEST_URL` names, each over an index of its own. */
  private def openIndexes(run: Long): (RedisVectorStore, RedisKeywordIndex) = {
    val url = sys.env.get("REDIS_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "REDIS_TEST_URL not set")
    val uri    = new URI(url.get)
    val config = RedisConfig(host = uri.getHost, port = if (uri.getPort > 0) uri.getPort else 6379)
    (
      ok(RedisVectorStore(config.withIndex(s"llm4s-hybrid-vectors-$run"))),
      ok(RedisKeywordIndex(config.withIndex(s"llm4s-hybrid-keywords-$run")))
    )
  }

  "A RAG with both legs on one Redis" should "find an exact term through the keyword index, after a restart too" in {
    val run                 = System.nanoTime()
    val (store, keywords)   = openIndexes(run)
    val (store2, keywords2) = openIndexes(run)
    try {
      val docs = Seq(
        Document("cats", "The cat sat on the mat.", Map("team" -> "pets")),
        Document("error", "Error E4421 means the dog buried the bone.", Map("team" -> "ops"))
      )
      val rag = ok(
        RAG.buildWithClient(
          RAGConfig.default.withVectorStore(store).withKeywordIndex(keywords),
          EmbeddingClient(provider)
        )
      )
      try {
        ok(rag.sync(DocumentLoaders.fromDocuments(docs))).added shouldBe 2
        ok(keywords.count()) shouldBe ok(store.count())
        // the embedding of "E4421" is no closer to one document than the other: the keyword leg decides
        ok(keywords.search("E4421", 5)).map(_.metadata("docId")) shouldBe Seq("error")
        topDoc(rag, "E4421") shouldBe Some("error")
        topDoc(rag, "cat on a mat") shouldBe Some("cats")
        // both legs hold the same metadata tags, so one filter selects the same chunks in each
        ok(keywords.search("E4421", 5, Some(MetadataFilter.Equals("team", "pets")))) shouldBe empty
        ok(keywords.search("E4421", 5, Some(MetadataFilter.Equals("team", "ops")))).map(_.metadata("docId")) shouldBe
          Seq("error")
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

  /** The config of the Redis `REDIS_TEST_URL` names. */
  private def baseConfig: RedisConfig = {
    val url = sys.env.get("REDIS_TEST_URL").filter(_.nonEmpty)
    Tier.require(url.isDefined, "REDIS_TEST_URL not set")
    val uri = new URI(url.get)
    RedisConfig(host = uri.getHost, port = if (uri.getPort > 0) uri.getPort else 6379)
  }

  "A RedisKeywordIndex" should "never replace a vector when both legs share a keyPrefix, or one prefix covers the other's" in {
    val run    = System.nanoTime()
    val shared = baseConfig.withKeyPrefix(s"app-$run:")
    // the reviewer's two cases: the same explicit keyPrefix, and the indexes docs and docs:keywords
    val pairs = Seq(
      (shared.withIndex(s"v-$run"), shared.withIndex(s"k-$run")),
      (baseConfig.withIndex(s"docs-$run"), baseConfig.withIndex(s"docs-$run:keywords"))
    )
    pairs.foreach { case (vectorConfig, keywordConfig) =>
      val store    = ok(RedisVectorStore(vectorConfig))
      val keywords = ok(RedisKeywordIndex(keywordConfig))
      try {
        ok(store.upsert(VectorRecord("d1", Array(1f, 0f), Some("hello"))))
        ok(keywords.index(KeywordDocument("d1", "hello")))
        ok(store.search(Array(1f, 0f), 5)).map(_.record.id) shouldBe Seq("d1")
        ok(store.count()) shouldBe 1L
        ok(keywords.count()) shouldBe 1L
        ok(store.clear())
        ok(keywords.get("d1")).map(_.content) shouldBe Some("hello")
        ok(keywords.clear())
      } finally {
        Try(store.clear())
        Try(keywords.clear())
        store.close()
        keywords.close()
      }
    }
  }

  it should "refuse the vector store's own index as a keyword index" in {
    val run               = System.nanoTime()
    val (store, keywords) = openIndexes(run)
    val sameIndex         = ok(RedisKeywordIndex(store.config))
    try {
      ok(store.upsert(VectorRecord("v1", Array(1f, 0f), Some("text"))))
      sameIndex.index(KeywordDocument("k1", "text")).left.map(_.message).left.getOrElse("") should
        include("not a keyword index")
      // and no delete or clear through it touches the vector store's records or index
      Seq(sameIndex.delete("v1"), sameIndex.deleteBatch(Seq("v1")), sameIndex.deleteByPrefix("v"), sameIndex.clear())
        .foreach(_.isLeft shouldBe true)
      ok(store.get("v1")).map(_.id) shouldBe Some("v1")
      ok(store.search(Array(1f, 0f), 5)).map(_.record.id) shouldBe Seq("v1")
    } finally {
      Try(store.clear())
      Seq(store).foreach(_.close())
      Seq(keywords, sameIndex).foreach(_.close())
    }
  }
}
