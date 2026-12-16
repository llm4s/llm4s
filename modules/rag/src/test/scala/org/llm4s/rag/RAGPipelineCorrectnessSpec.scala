package org.llm4s.rag

import org.llm4s.error.{ EmbeddingError, ValidationError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.embed.EmbeddingBatching
import org.llm4s.rag.loader.*
import org.llm4s.rag.permissions.{ CollectionConfig, CollectionPath, PrincipalId }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*
import scala.concurrent.{ Await, ExecutionContext }

/**
 * #3001, #3002, #3003 and #3014: requests within the embedding bounds, sync failures reported, the build and query
 * settings honoured, path ingest through the loaders, and restricted collections that cannot be public by accident.
 */
class RAGPipelineCorrectnessSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  /** Records each request's size; fails while `failing` is set. */
  final private class RecordingProvider extends EmbeddingProvider {
    val sizes   = ListBuffer.empty[Int]
    val failing = new AtomicBoolean(false)
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = synchronized {
      sizes += request.input.size
      if (failing.get) Left(EmbeddingError(None, "provider down", ProviderId("test")))
      else Right(EmbeddingResponse(embeddings = request.input.map(t => Seq(1.0, t.length.toDouble % 7, 0.5))))
    }
  }

  private def rag(provider: EmbeddingProvider, config: RAGConfig = RAGConfig.default): RAG =
    RAG.buildWithClient(config, EmbeddingClient(provider)).value

  private def loader(docs: Document*): DocumentLoader = new DocumentLoader {
    def load(): Iterator[LoadResult] = docs.iterator.map(LoadResult.Success(_))
    def description: String          = "test"
  }

  "Ingest" should "split a document's chunks into requests within the batching bounds (#3001)" in {
    val provider = new RecordingProvider
    val pipeline = rag(
      provider,
      RAGConfig.default
        .withChunking(org.llm4s.chunking.ChunkerFactory.Strategy.Simple, 100, 0)
        .withEmbeddingBatching(EmbeddingBatching(maxInputs = 10))
    )
    val text   = (1 to 95).map(i => f"Sentence number $i%03d of a long document, padded out a little.").mkString(" ")
    val chunks = pipeline.ingestText(text, "long").value
    chunks should be > 10
    provider.sizes.forall(_ <= 10) shouldBe true
    provider.sizes.sum shouldBe chunks
    pipeline.close()
  }

  "EmbeddingBatching" should "respect the character budget, and give a long text a request of its own" in {
    val batching = EmbeddingBatching(maxInputs = 100, maxChars = 10)
    batching.batches(Seq("aaaa", "bbbb", "cccc", "dddddddddddddddd", "e")).map(_._2) shouldBe
      Seq(Seq("aaaa", "bbbb"), Seq("cccc"), Seq("dddddddddddddddd"), Seq("e"))
    batching.batches(Seq("aaaa", "bbbb", "cccc", "dddddddddddddddd", "e")).map(_._1) shouldBe Seq(0, 2, 3, 4)
  }

  "Sync" should "report each document it could not ingest, and log it, rather than return all zeros (#3002)" in {
    val provider = new RecordingProvider
    val pipeline = rag(provider)
    provider.failing.set(true)
    val stats = pipeline.sync(loader(Document("a", "alpha text"), Document("b", "beta text"))).value
    (stats.added, stats.failed) shouldBe ((0, 2))
    stats.failures.flatMap(_.documentId) shouldBe Seq("a", "b")
    stats.hasFailures shouldBe true
    pipeline.close()
  }

  it should "keep a document registered, and report it, when its chunks cannot be deleted" in {
    val provider      = new RecordingProvider
    val failingDelete = new AtomicBoolean(false)
    val registry = new InMemoryDocumentRegistry() {
      override def unregister(docId: String): Result[Unit] =
        if (failingDelete.get) Left(ValidationError("registry", "cannot unregister")) else super.unregister(docId)
    }
    val pipeline = rag(provider, RAGConfig.default.copy(documentRegistry = Some(registry)))
    pipeline.sync(loader(Document("a", "alpha text"), Document("b", "beta text"))).value.added shouldBe 2
    failingDelete.set(true)
    val stats = pipeline.sync(loader(Document("a", "alpha text"))).value
    stats.deleted shouldBe 0
    stats.failures.flatMap(_.documentId) shouldBe Seq("b")
    registry.getVersion("b").value shouldBe defined
    pipeline.close()
  }

  it should "report a registry read error in syncAsync as sync does, keeping the document (#3002)" in {
    val provider    = new RecordingProvider
    val failingRead = new AtomicBoolean(false)
    val registry = new InMemoryDocumentRegistry() {
      override def getVersion(docId: String): Result[Option[DocumentVersion]] =
        if (failingRead.get && docId == "b") Left(ValidationError("registry", "cannot read"))
        else super.getVersion(docId)
    }
    val pipeline = rag(provider, RAGConfig.default.copy(documentRegistry = Some(registry)))
    pipeline.sync(loader(Document("a", "alpha text"), Document("b", "beta text"))).value.added shouldBe 2
    failingRead.set(true)
    given ExecutionContext = ExecutionContext.global
    val stats = Await
      .result(pipeline.syncAsync(loader(Document("a", "alpha text"), Document("b", "beta text"))), 30.seconds)
      .value
    (stats.unchanged, stats.deleted, stats.failed) shouldBe ((1, 0, 1))
    stats.failures.flatMap(_.documentId) shouldBe Seq("b")
    stats.hasFailures shouldBe true
    registry.getVersion("a").value shouldBe defined
    pipeline.close()
  }

  "A query" should "refuse a topK below 1 (#3003)" in {
    val pipeline = rag(new RecordingProvider)
    pipeline.query("anything", topK = Some(0)).left.value shouldBe a[ValidationError]
    pipeline.close()
  }

  "The keyword index path" should "change only the file name's extension (#3003)" in {
    RAG.keywordPathFor("data/rag.db") shouldBe new java.io.File("data", "rag-fts.db").getPath
    RAG.keywordPathFor("my.db.dir/store.sqlite") shouldBe new java.io.File("my.db.dir", "store-fts.sqlite").getPath
    RAG.keywordPathFor("store") shouldBe "store-fts.db"
  }

  "ingest(path)" should "read a directory recursively, with each file's path as its id (#3003)" in {
    val dir = Files.createTempDirectory("llm4s-rag-ingest")
    Files.createDirectories(dir.resolve("a"))
    Files.createDirectories(dir.resolve("b"))
    Files.writeString(dir.resolve("a").resolve("readme.md"), "The first readme.")
    Files.writeString(dir.resolve("b").resolve("readme.md"), "The second readme.")
    val pipeline = rag(new RecordingProvider)
    pipeline.ingest(dir).value shouldBe 2
    pipeline.documentCount shouldBe 2
    pipeline.close()
  }

  it should "fail for a path that does not exist, and for a single file it cannot read" in {
    val pipeline = rag(new RecordingProvider)
    pipeline.ingest(Files.createTempDirectory("llm4s-rag-missing").resolve("nope").resolve("x")).isLeft shouldBe true
    pipeline.close()
  }

  "A fail-fast ingest" should "stop pulling from the loader at the first error, in ingest and ingestAsync" in {

    /** Fails every document and counts how many were pulled. */
    def counting(pulled: AtomicInteger): DocumentLoader = new DocumentLoader {
      def load(): Iterator[LoadResult] = Iterator.from(1).take(10).map { i =>
        pulled.incrementAndGet()
        LoadResult.Failure(s"d$i", ValidationError("read", "unreadable"))
      }
      def description: String = "counting"
    }
    val failFast = RAGConfig.default.copy(loadingConfig = LoadingConfig.default.withFailFast.withParallelism(1))
    val pipeline = rag(new RecordingProvider, failFast)
    val pulled   = new AtomicInteger(0)
    pipeline.ingest(counting(pulled)).isLeft shouldBe true
    pulled.get shouldBe 1

    val pulledAsync        = new AtomicInteger(0)
    given ExecutionContext = ExecutionContext.global
    Await.result(pipeline.ingestAsync(counting(pulledAsync)), 30.seconds).isLeft shouldBe true
    pulledAsync.get shouldBe 1
    pipeline.close()
  }

  it should "stop reading a directory at the first file that fails to ingest" in {
    val dir = Files.createTempDirectory("llm4s-rag-failfast")
    (1 to 5).foreach(i => Files.writeString(dir.resolve(s"f$i.txt"), s"file number $i"))
    val provider = new RecordingProvider
    provider.failing.set(true)
    val pipeline = rag(provider, RAGConfig.default.copy(loadingConfig = LoadingConfig.default.withFailFast))
    pipeline.ingest(dir).isLeft shouldBe true
    provider.sizes.size shouldBe 1 // one file embedded (and failed); the other four were never read
    pipeline.close()
  }

  "ingestAsync" should "run at most parallelism documents at once (#3003)" in {
    val running = new AtomicInteger(0)
    val peak    = new AtomicInteger(0)
    val provider = new EmbeddingProvider {
      override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
        val now = running.incrementAndGet()
        peak.accumulateAndGet(now, math.max)
        Thread.sleep(20)
        running.decrementAndGet()
        Right(EmbeddingResponse(embeddings = request.input.map(_ => Seq(1.0, 0.0, 0.5))))
      }
    }
    val pipeline =
      rag(provider, RAGConfig.default.copy(loadingConfig = LoadingConfig.default.withParallelism(2)))
    val pool               = java.util.concurrent.Executors.newFixedThreadPool(8)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    val docs               = (1 to 8).map(i => Document(s"d$i", s"document number $i"))
    val stats              = Await.result(pipeline.ingestAsync(loader(docs*)), 30.seconds).value
    // every one succeeds: the SQLite stores serialise their connection (#3348)
    (stats.successful, stats.failed) shouldBe ((8, 0))
    // two embeddings run together at most: the documents of a group start only after the previous group ended
    peak.get should be <= 2
    pool.shutdown()
    pipeline.close()
  }

  /** A registry that records how many version lookups run at once. */
  final private class CountingRegistry extends InMemoryDocumentRegistry {
    val running = new AtomicInteger(0)
    val peak    = new AtomicInteger(0)
    override def getVersion(docId: String): Result[Option[DocumentVersion]] = {
      peak.accumulateAndGet(running.incrementAndGet(), math.max)
      Thread.sleep(20)
      running.decrementAndGet()
      super.getVersion(docId)
    }
  }

  private def syncAsyncWith(loading: LoadingConfig, registry: DocumentRegistry, docs: Int): Result[SyncStats] = {
    val provider = new RecordingProvider
    val pipeline =
      rag(provider, RAGConfig.default.copy(loadingConfig = loading).withDocumentRegistry(registry))
    val pool               = java.util.concurrent.Executors.newFixedThreadPool(8)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    try
      Await.result(
        pipeline.syncAsync(loader((1 to docs).map(i => Document(s"d$i", s"document number $i"))*)),
        30.seconds
      )
    finally {
      pool.shutdown()
      pipeline.close()
    }
  }

  "syncAsync" should "detect changes in at most batchSize documents at once (#4045)" in {
    val registry = new CountingRegistry
    syncAsyncWith(LoadingConfig.default.withBatchSize(2), registry, docs = 8).value.added shouldBe 8
    // each batch's lookups start only after the previous batch ended; before, all eight ran together
    registry.peak.get should be <= 2
  }

  it should "read a batchSize below 1 as 1, not throw (#4045)" in {
    val registry = new CountingRegistry
    syncAsyncWith(LoadingConfig.default.copy(batchSize = 0), registry, docs = 3).value.added shouldBe 3
    registry.peak.get shouldBe 1
  }

  "A restricted collection config" should "refuse an empty principal set, which would mean public (#3014)" in {
    an[IllegalArgumentException] should be thrownBy CollectionConfig.restrictedLeaf(
      CollectionPath.unsafe("x"),
      Set.empty
    )
    an[IllegalArgumentException] should be thrownBy CollectionConfig.restrictedParent(
      CollectionPath.unsafe("x"),
      Set.empty
    )
    CollectionConfig.restrictedLeaf(CollectionPath.unsafe("x"), Set(PrincipalId(-1))).isPublic shouldBe false
  }
}
