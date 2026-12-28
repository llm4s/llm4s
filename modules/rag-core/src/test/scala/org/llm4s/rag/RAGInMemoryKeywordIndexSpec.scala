package org.llm4s.rag

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.core.read.ListAppender
import org.llm4s.error.{ ConfigurationError, ProcessingError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.loader.{ Document, DocumentLoaders }
import org.llm4s.rag.permissions._
import org.llm4s.types.Result
import org.llm4s.vectorstore._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.nio.file.Files
import scala.jdk.CollectionConverters._

/**
 * A keyword index kept in memory beside a vector store that outlives the process (#4419): the build warns, naming the
 * store and the ways to keep the keyword index, and `rebuildKeywordIndex` refills it from the vector store.
 */
class RAGInMemoryKeywordIndexSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val words = Vector("cat", "mat", "dog", "bone", "scala", "jvm")
  private val provider = new EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map { text =>
        val tokens = text.toLowerCase.split("[^a-z]+").toSeq
        words.map(w => tokens.count(_ == w).toDouble + 0.01)
      }))
  }

  private def build(config: RAGConfig): RAG =
    RAG.buildWithClient(config, EmbeddingClient(provider)).fold(e => fail(e.formatted), identity)

  private def ok[A](result: Result[A]): A = result.fold(e => fail(e.formatted), identity)

  private def tempDir() = {
    val dir = Files.createTempDirectory("rag-kw-memory-")
    dir.toFile.deleteOnExit()
    dir
  }

  /** A vector store on disk: one that outlives the process, as pgvector or a cluster does. */
  private def durableStore(): VectorStore = ok(VectorStoreFactory.sqlite(tempDir().resolve("v.db").toString))

  private def searcher(vectors: VectorStore, keywords: KeywordIndex, fusion: FusionStrategy = FusionStrategy.default) =
    HybridSearcher(vectors, keywords, fusion)

  private object NoIndex extends SearchIndex {
    def principals: PrincipalStore   = throw new UnsupportedOperationException("not used")
    def collections: CollectionStore = throw new UnsupportedOperationException("not used")
    def query(
      auth: UserAuthorization,
      collectionPattern: CollectionPattern,
      queryVector: Array[Float],
      topK: Int,
      additionalFilter: Option[MetadataFilter]
    ): Result[Seq[ScoredRecord]] = Right(Seq.empty)
    def ingest(
      collectionPath: CollectionPath,
      documentId: String,
      chunks: Seq[ChunkWithEmbedding],
      metadata: Map[String, String],
      readableBy: Set[PrincipalId]
    ): Result[Seq[String]] = Right(Seq.empty)
    def deleteDocument(collectionPath: CollectionPath, documentId: String): Result[Long] = Right(0L)
    def clearCollection(collectionPath: CollectionPath): Result[Long]                    = Right(0L)
    def initializeSchema(): Result[Unit]                                                 = Right(())
    def dropSchema(): Result[Unit]                                                       = Right(())
    def close(): Unit                                                                    = ()
  }

  // ---- the warning

  "A build" should "warn when its keyword index is in memory beside a vector store that outlives the process (#4419)" in {
    val store    = durableStore()
    val keywords = ok(KeywordIndex.inMemory())
    try {
      val warning = RAG.inMemoryKeywordIndexWarning(RAGConfig.default.withVectorStore(store), searcher(store, keywords))
      warning.isDefined shouldBe true
      warning.get should include("SQLiteVectorStore")
      warning.get should include("keywordIndexPath")
      warning.get should include("withKeywordIndex")
      // a keyword-only search reads nothing but the keyword index: it warns too, and says it finds nothing
      RAG
        .inMemoryKeywordIndexWarning(
          RAGConfig.default.withVectorStore(store).keywordOnly,
          searcher(store, keywords, FusionStrategy.KeywordOnly)
        )
        .get should include("keyword-only search finds nothing")
    } finally { keywords.close(); store.close() }
  }

  it should "not warn when nothing outlives the process, the keyword index is the caller's or durable, or no search reads it (#4419)" in {
    val memoryStore = ok(VectorStoreFactory.inMemory())
    val store       = durableStore()
    val memory      = ok(KeywordIndex.inMemory())
    val onDisk      = ok(SQLiteKeywordIndex(tempDir().resolve("k.db").toString))
    try {
      // both in memory: the default pipeline
      RAG.inMemoryKeywordIndexWarning(RAGConfig.default, searcher(memoryStore, memory)) shouldBe None
      // the caller supplied the keyword index, even an in-memory one: it is theirs to manage
      RAG.inMemoryKeywordIndexWarning(
        RAGConfig.default.withVectorStore(store).withKeywordIndex(memory),
        searcher(store, memory)
      ) shouldBe None
      // a keyword index on disk
      RAG.inMemoryKeywordIndexWarning(RAGConfig.default.withVectorStore(store), searcher(store, onDisk)) shouldBe None
      // vector-only search never reads the keyword index
      RAG.inMemoryKeywordIndexWarning(
        RAGConfig.default.withVectorStore(store).vectorOnly,
        searcher(store, memory, FusionStrategy.VectorOnly)
      ) shouldBe None
      // a permission-aware pipeline searches its SearchIndex
      RAG.inMemoryKeywordIndexWarning(
        RAGConfig.default.withVectorStore(store).withSearchIndex(NoIndex),
        searcher(store, memory)
      ) shouldBe None
    } finally { memory.close(); onDisk.close(); memoryStore.close(); store.close() }
  }

  /** The WARN lines `RAG` logs while `run` runs. */
  private def warnings(run: => Unit): List[String] = {
    val logger   = LoggerFactory.getLogger(classOf[RAG]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    try run
    finally logger.detachAppender(appender)
    appender.list.asScala.toList.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage)
  }

  private def keywordWarnings(lines: List[String]) = lines.filter(_.contains("the keyword index is in memory"))

  it should "log the warning for a pipeline built over a supplied store, and not for a SQLite pipeline on disk (#4419)" in {
    val store = durableStore()
    try {
      val logged = keywordWarnings(warnings(build(RAGConfig.default.withVectorStore(store)).close()))
      logged should have size 1
      logged.head should include(classOf[SQLiteVectorStore].getName)
      logged.head should include("rag.rebuildKeywordIndex()")
      // withSQLite keeps the keyword index in a file beside the vectors
      keywordWarnings(
        warnings(build(RAGConfig.default.withSQLite(tempDir().resolve("rag.db").toString)).close())
      ) shouldBe
        empty
      // the default pipeline: both stores in memory
      keywordWarnings(warnings(build(RAGConfig.default).close())) shouldBe empty
    } finally store.close()
  }

  it should "name a store whose class has no simple name (#4419)" in {
    val store = durableStore()
    // an anonymous class's simple name is empty; its full name is not
    val anonymous: VectorStore = new VectorStore {
      override def upsert(record: VectorRecord)            = store.upsert(record)
      override def upsertBatch(records: Seq[VectorRecord]) = store.upsertBatch(records)
      override def search(queryVector: Array[Float], topK: Int, filter: Option[MetadataFilter]) =
        store.search(queryVector, topK, filter)
      override def get(id: String)                                               = store.get(id)
      override def getBatch(ids: Seq[String])                                    = store.getBatch(ids)
      override def delete(id: String)                                            = store.delete(id)
      override def deleteBatch(ids: Seq[String])                                 = store.deleteBatch(ids)
      override def deleteByPrefix(prefix: String)                                = store.deleteByPrefix(prefix)
      override def deleteByFilter(filter: MetadataFilter)                        = store.deleteByFilter(filter)
      override def count(filter: Option[MetadataFilter])                         = store.count(filter)
      override def list(limit: Int, offset: Int, filter: Option[MetadataFilter]) = store.list(limit, offset, filter)
      override def clear()                                                       = store.clear()
      override def stats()                                                       = store.stats()
      override def close(): Unit                                                 = store.close()
    }
    val keywords = ok(KeywordIndex.inMemory())
    try {
      anonymous.getClass.getSimpleName shouldBe empty
      val warning =
        RAG.inMemoryKeywordIndexWarning(RAGConfig.default.withVectorStore(anonymous), searcher(anonymous, keywords))
      warning.get should include(s"beside ${anonymous.getClass.getName}, which")
    } finally { keywords.close(); store.close() }
  }

  // ---- rebuildKeywordIndex

  /** `inner`, counting the documents each `indexBatch` writes. */
  final private class CountingKeywords(inner: KeywordIndex) extends KeywordIndex {
    var written: Int                                         = 0
    def index(doc: KeywordDocument): Result[Unit]            = inner.index(doc)
    def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] = { written += docs.size; inner.indexBatch(docs) }
    def search(query: String, topK: Int, filter: Option[MetadataFilter]): Result[Seq[KeywordSearchResult]] =
      inner.search(query, topK, filter)
    def searchWithHighlights(
      query: String,
      topK: Int,
      snippetLength: Int,
      filter: Option[MetadataFilter]
    ): Result[Seq[KeywordSearchResult]] = inner.searchWithHighlights(query, topK, snippetLength, filter)
    def get(id: String): Result[Option[KeywordDocument]] = inner.get(id)
    def delete(id: String): Result[Unit]                 = inner.delete(id)
    def deleteBatch(ids: Seq[String]): Result[Unit]      = inner.deleteBatch(ids)
    def deleteByPrefix(prefix: String): Result[Long]     = inner.deleteByPrefix(prefix)
    def count(): Result[Long]                            = inner.count()
    def clear(): Result[Unit]                            = inner.clear()
    def close(): Unit                                    = inner.close()
    def stats(): Result[KeywordIndexStats]               = inner.stats()
  }

  "rebuildKeywordIndex" should "give a restarted pipeline its keywords back from the vector store (#4419)" in {
    val store = durableStore()
    try {
      val docs  = Seq(Document("cats", "The cat sat on the mat."), Document("dogs", "The dog chewed a bone."))
      val first = build(RAGConfig.default.withVectorStore(store))
      try ok(first.sync(DocumentLoaders.fromDocuments(docs))).added shouldBe 2
      finally first.close()

      // a new process over the same vector store: its keyword index starts empty
      val restarted = build(RAGConfig.default.withVectorStore(store).keywordOnly)
      try {
        ok(restarted.query("cat mat")) shouldBe empty

        restarted.rebuildKeywordIndex() shouldBe Right(2L)

        ok(restarted.query("cat mat")).map(_.metadata("docId")) shouldBe Seq("cats")
        // the metadata came along, so a filtered keyword search still works
        ok(restarted.query("bone", RAGQueryOptions.default.withFilter(MetadataFilter.Equals("docId", "dogs"))))
          .map(_.metadata("docId")) shouldBe Seq("dogs")
        // running it again replaces nothing and adds nothing
        restarted.rebuildKeywordIndex() shouldBe Right(2L)
        restarted.hybridSearcher.keywordIndex.count() shouldBe Right(2L)
      } finally restarted.close()
    } finally store.close()
  }

  it should "page through the vector store, skip records without content, and write only entries that differ (#4419)" in {
    val vectors  = ok(VectorStoreFactory.inMemory())
    val keywords = new CountingKeywords(ok(KeywordIndex.inMemory()))
    try {
      val withText = (1 to 5).map(i => VectorRecord(s"r$i", Array(1f, 0f), Some(s"text number $i"), Map("n" -> s"$i")))
      ok(vectors.upsertBatch(withText :+ VectorRecord("blank", Array(0f, 1f), None, Map.empty)))

      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 2) shouldBe Right(5L)
      keywords.written shouldBe 5
      keywords.count() shouldBe Right(5L)
      keywords.get("blank") shouldBe Right(None)
      keywords.get("r5") shouldBe Right(Some(KeywordDocument("r5", "text number 5", Map("n" -> "5"))))

      // a second run finds every entry identical and writes none (a replace scans SQLite's whole FTS table)
      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 6) shouldBe Right(5L)
      keywords.written shouldBe 5

      // a chunk whose text or metadata changed is written again, and only that one
      ok(vectors.upsert(VectorRecord("r2", Array(1f, 0f), Some("new words"), Map("n" -> "2"))))
      ok(vectors.upsert(VectorRecord("r3", Array(1f, 0f), Some("text number 3"), Map("n" -> "three"))))
      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 100) shouldBe Right(5L)
      keywords.written shouldBe 7
      keywords.get("r2").map(_.map(_.content)) shouldBe Right(Some("new words"))

      // an entry for a chunk the vector store no longer holds stays, as the guide says
      ok(vectors.delete("r4"))
      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 100) shouldBe Right(4L)
      keywords.get("r4").map(_.isDefined) shouldBe Right(true)
    } finally { keywords.close(); vectors.close() }
  }

  it should "say how far it got and point to a durable keyword index when the store cannot list that far (#4419)" in {
    val vectors  = new OffsetOnlyVectorStore(ok(VectorStoreFactory.inMemory()), cap = 25)
    val keywords = ok(KeywordIndex.inMemory())
    try {
      ok(vectors.upsertBatch((1 to 40).map(i => VectorRecord(f"r$i%02d", Array(1f, 0f), Some(s"text $i")))))
      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 10) match {
        case Left(error: ProcessingError) =>
          error.message should include("stopped after indexing 20 chunks")
          error.message should include("Result window is too large")
          error.message should include("withKeywordIndex")
          error.message should include("keywordIndexPath")
        case other => fail(s"expected a ProcessingError, got $other")
      }
      keywords.count() shouldBe Right(20L)
    } finally { keywords.close(); vectors.close() }
  }

  it should "return the error of a keyword index or a vector store that fails (#4419)" in {
    val vectors  = ok(VectorStoreFactory.inMemory())
    val keywords = ok(KeywordIndex.inMemory())
    ok(vectors.upsert(VectorRecord("r1", Array(1f), Some("text"), Map.empty)))
    keywords.close()
    RAG.copyToKeywordIndex(vectors, keywords, pageSize = 10).isLeft shouldBe true

    val freshKeywords = ok(KeywordIndex.inMemory())
    vectors.close()
    try RAG.copyToKeywordIndex(vectors, freshKeywords, pageSize = 10).isLeft shouldBe true
    finally freshKeywords.close()
  }

  it should "be refused on a permission-aware pipeline (#4419)" in {
    val rag = build(RAGConfig.default.withSearchIndex(NoIndex).vectorOnly)
    try
      rag.rebuildKeywordIndex() match {
        case Left(error: ConfigurationError) => error.message should include("withSearchIndex")
        case other                           => fail(s"expected a ConfigurationError, got $other")
      }
    finally rag.close()
  }
}
