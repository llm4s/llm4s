package org.llm4s.rag

import org.llm4s.error.ConfigurationError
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

import java.nio.file.Files

/**
 * A keyword index kept in memory beside a vector store that outlives the process (#4419): the build warns, and
 * `rebuildKeywordIndex` refills the index from the vector store after a restart.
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
      warning.get should include("rebuildKeywordIndex")
      warning.get should include("withKeywordIndex")
      // a keyword-only search reads nothing but the keyword index: it warns too
      RAG.inMemoryKeywordIndexWarning(
        RAGConfig.default.withVectorStore(store).keywordOnly,
        searcher(store, keywords, FusionStrategy.KeywordOnly)
      ) shouldBe defined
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

  it should "warn for a pipeline built over a supplied store, and not for a SQLite pipeline on disk (#4419)" in {
    val store = durableStore()
    try {
      val supplied = build(RAGConfig.default.withVectorStore(store))
      try
        RAG.inMemoryKeywordIndexWarning(supplied.config, supplied.hybridSearcher) shouldBe defined
      finally supplied.close()
      // withSQLite keeps the keyword index in a file beside the vectors
      val onDisk = build(RAGConfig.default.withSQLite(tempDir().resolve("rag.db").toString))
      try
        RAG.inMemoryKeywordIndexWarning(onDisk.config, onDisk.hybridSearcher) shouldBe None
      finally onDisk.close()
    } finally store.close()
  }

  // ---- rebuildKeywordIndex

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

        val found = ok(restarted.query("cat mat"))
        found.map(_.metadata("docId")) shouldBe Seq("cats")
        // the metadata came along, so a filtered keyword search still works
        ok(restarted.query("bone", RAGQueryOptions.default.withFilter(MetadataFilter.Equals("docId", "dogs"))))
          .map(_.metadata("docId")) shouldBe Seq("dogs")
        // running it again replaces each entry rather than adding another
        restarted.rebuildKeywordIndex() shouldBe Right(2L)
        restarted.hybridSearcher.keywordIndex.count() shouldBe Right(2L)
      } finally restarted.close()
    } finally store.close()
  }

  it should "read the vector store a page at a time and skip records without content (#4419)" in {
    val vectors  = ok(VectorStoreFactory.inMemory())
    val keywords = ok(KeywordIndex.inMemory())
    try {
      val withText = (1 to 5).map(i => VectorRecord(s"r$i", Array(1f, 0f), Some(s"text number $i"), Map("n" -> s"$i")))
      ok(vectors.upsertBatch(withText :+ VectorRecord("blank", Array(0f, 1f), None, Map.empty)))

      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 2) shouldBe Right(5L)
      keywords.count() shouldBe Right(5L)
      keywords.get("blank") shouldBe Right(None)
      keywords.get("r5").map(_.map(d => (d.content, d.metadata))) shouldBe Right(
        Some(("text number 5", Map("n" -> "5")))
      )
      // a page exactly the size of the store, and one larger, end the same way
      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 6) shouldBe Right(5L)
      RAG.copyToKeywordIndex(vectors, keywords, pageSize = 100) shouldBe Right(5L)
    } finally { keywords.close(); vectors.close() }
  }

  it should "return the error of a store that fails (#4419)" in {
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
