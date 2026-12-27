package org.llm4s.rag

import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.loader.{ Document, DocumentLoaders }
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordIndex, SQLiteKeywordIndex, VectorStore, VectorStoreFactory }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files

/**
 * `RAGConfig.withVectorStore` and `withKeywordIndex` (#3023): a pipeline over stores the caller built - as a Qdrant,
 * Elasticsearch, OpenSearch or Redis store would be - ingests, syncs, re-ingests and searches through them, and
 * `RAG.close()` leaves them open. The Docker-backed stores run the same pipeline in `modules/it`
 * (`RAGOverExternalStoresSpec`).
 */
class RAGSuppliedStoresSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val words = Vector("cat", "mat", "dog", "bone", "scala", "jvm")
  private val provider = new EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map { text =>
        val tokens = text.toLowerCase.split("[^a-z]+").toSeq
        words.map(w => tokens.count(_ == w).toDouble + 0.01)
      }))
  }

  private def build(config: RAGConfig): Result[RAG] = RAG.buildWithClient(config, EmbeddingClient(provider))

  private def sqliteStores(): (VectorStore, KeywordIndex) = {
    val dir = Files.createTempDirectory("rag-supplied-")
    dir.toFile.deleteOnExit()
    val vectors  = VectorStoreFactory.sqlite(dir.resolve("v.db").toString).fold(e => fail(e.formatted), identity)
    val keywords = SQLiteKeywordIndex(dir.resolve("k.db").toString).fold(e => fail(e.formatted), identity)
    (vectors, keywords)
  }

  "A pipeline over supplied stores" should "ingest, sync, re-ingest and search through them" in {
    val (vectors, keywords) = sqliteStores()
    try {
      val rag = build(RAGConfig.default.withVectorStore(vectors).withKeywordIndex(keywords))
        .fold(e => fail(e.formatted), identity)
      try {
        val docs = Seq(Document("cats", "The cat sat on the mat."), Document("dogs", "The dog chewed a bone."))
        rag.sync(DocumentLoaders.fromDocuments(docs)).map(_.added) shouldBe Right(2)
        vectors.count() shouldBe Right(2L)
        keywords.count() shouldBe Right(2L)

        rag.query("cat mat").map(_.headOption.map(_.metadata("docId"))) shouldBe Right(Some("cats"))

        // a re-ingest replaces the document's chunks; a sync deletes what the source dropped
        val changed = Seq(Document("cats", "Scala runs on the JVM. Scala is a cat of a language."))
        rag.sync(DocumentLoaders.fromDocuments(changed)).map(s => (s.updated, s.deleted)) shouldBe Right((1, 1))
        vectors.count() shouldBe Right(1L)
        keywords.count() shouldBe Right(1L)
        rag.query("scala jvm").map(_.headOption.map(_.metadata("docId"))) shouldBe Right(Some("cats"))
      } finally rag.close()

      // the caller's stores stay open after the pipeline closes
      vectors.count() shouldBe Right(1L)
      keywords.count() shouldBe Right(1L)
    } finally {
      vectors.close()
      keywords.close()
    }
  }

  it should "build the other store from the settings when only one is supplied" in {
    val (vectors, keywords) = sqliteStores()
    try {
      val onlyVectors = build(RAGConfig.default.withVectorStore(vectors)).fold(e => fail(e.formatted), identity)
      try {
        onlyVectors.ingestText("The dog chewed a bone.", "dogs").isRight shouldBe true
        vectors.count() shouldBe Right(1L)
        onlyVectors.query("dog bone").map(_.map(_.metadata("docId"))) shouldBe Right(Seq("dogs"))
      } finally onlyVectors.close()
      vectors.count() shouldBe Right(1L)

      val onlyKeywords = build(RAGConfig.default.withKeywordIndex(keywords)).fold(e => fail(e.formatted), identity)
      try {
        onlyKeywords.ingestText("The cat sat on the mat.", "cats").isRight shouldBe true
        keywords.count() shouldBe Right(1L)
      } finally onlyKeywords.close()
      keywords.count() shouldBe Right(1L)
    } finally {
      vectors.close()
      keywords.close()
    }
  }

  "RAGConfig.withVectorStore" should "replace the storage settings, and a later storage setting replace it" in {
    val (vectors, keywords) = sqliteStores()
    try {
      val pg       = RAGConfig.default.withPgHybrid("jdbc:postgresql://nowhere:1/db", "u", Secret("p"))
      val supplied = pg.withVectorStore(vectors)
      (supplied.pgVectorConnectionString, supplied.pgKeywordTableName, supplied.vectorStore) shouldBe
        ((None, None, Some(vectors)))
      // builds without reaching Postgres: the keyword index is in memory
      build(supplied).map(_.close()) shouldBe Right(())

      val replaced = RAGConfig.default.withVectorStore(vectors).withKeywordIndex(keywords).withSQLite("x.db")
      (replaced.vectorStore, replaced.keywordIndex) shouldBe ((None, None))
      RAGConfig.default.withVectorStore(vectors).inMemory.vectorStore shouldBe None
      RAGConfig.default.withKeywordIndex(keywords).withPgHybridLocal().keywordIndex shouldBe None
    } finally {
      vectors.close()
      keywords.close()
    }
  }

  it should "refuse a Postgres keyword table beside a supplied store" in {
    val (vectors, keywords) = sqliteStores()
    try {
      val config = RAGConfig.default.withVectorStore(vectors).copy(pgKeywordTableName = Some("documents"))
      build(config).left.map(_.getClass) shouldBe Left(classOf[ConfigurationError])
      vectors.count() shouldBe Right(0L) // and leaves the caller's store open
    } finally {
      vectors.close()
      keywords.close()
    }
  }
}
