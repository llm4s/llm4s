package org.llm4s.rag

import org.llm4s.error.{ LLMError, NetworkError, ProcessingError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.loader._
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.{ Await, Future }
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.util.Using

/**
 * `refresh` must not destroy the index when the loader fails, and `sync` must not delete a
 * document whose read failed (#1236 follow-up). Everything runs in memory: a mock embedding
 * provider, the default in-memory stores and scripted loaders.
 */
class RAGSyncRefreshDataLossSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private class MockEmbeddingProvider extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map(t => Seq(0.1, 0.2, (t.hashCode.abs % 100) / 100.0))))
  }

  /** Embeds like the mock, except that a document whose text holds "BAD" cannot be embedded (an indexing failure). */
  private class FailingOnBadProvider extends MockEmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      if (request.input.exists(_.contains("BAD"))) Left(ProcessingError("embed", "embedding service failed"))
      else super.embed(request)
  }

  /** A registry that cannot register "doc-2" (a registration failure after the document is indexed). */
  private class FailingRegistry extends InMemoryDocumentRegistry {
    override def register(docId: String, version: DocumentVersion, sourceId: String): Result[Unit] =
      if (docId == "doc-2") Left(ProcessingError("register", "registry unavailable"))
      else super.register(docId, version, sourceId)
  }

  private def withRag[A](config: RAGConfig = RAGConfig.default)(f: RAG => A): A =
    Using.resource(RAG.buildWithClient(config, EmbeddingClient(new MockEmbeddingProvider)).toOption.get)(f)

  private def withFailingRag[A](f: RAG => A): A =
    Using.resource(RAG.buildWithClient(RAGConfig.default, EmbeddingClient(new FailingOnBadProvider)).toOption.get)(f)

  private val failFast = RAGConfig.default.copy(loadingConfig = LoadingConfig(failFast = true))

  private def doc(id: String): Document = Document(id = id, content = s"Content of $id.")

  private def docs(ids: String*): TextLoader = TextLoader(ids.map(doc))

  /** A loader that yields exactly the given results, every time it is loaded. */
  private def scripted(results: LoadResult*): DocumentLoader = new DocumentLoader {
    def load(): Iterator[LoadResult] = results.iterator
    def description: String          = "Scripted"
  }

  private val listingError: LLMError = NetworkError("listing failed", None, "s3")
  private val readError: LLMError    = NetworkError("read timed out", None, "s3")

  private def vectorCount(rag: RAG): Long = rag.stats.toOption.get.vectorCount

  private def await[A](f: Future[A]): A = Await.result(f, 10.seconds)

  /** Index doc-1 and doc-2, and check the index holds both. */
  private def seed(rag: RAG): Long = {
    rag.sync(docs("doc-1", "doc-2")).map(_.added) shouldBe Right(2)
    val count = vectorCount(rag)
    count should be > 0L
    count
  }

  /** A sync with the seeded documents finds both still indexed, at the same version. */
  private def assertSeedIntact(rag: RAG, before: Long): Unit = {
    vectorCount(rag) shouldBe before
    rag.sync(docs("doc-1", "doc-2")) shouldBe Right(SyncStats(added = 0, updated = 0, deleted = 0, unchanged = 2))
  }

  // ========== refresh ==========

  private def refreshBehaviour(name: String, refresh: (RAG, DocumentLoader) => Result[SyncStats]): Unit = {
    s"RAG.$name" should "leave the index untouched when the loader cannot list its documents" in
      withRag() { rag =>
        val before = seed(rag)

        val result = refresh(rag, scripted(LoadResult.listingFailure("S3(s3://bucket/docs/)", listingError)))

        result shouldBe Left(listingError)
        assertSeedIntact(rag, before)
      }

    it should "leave the index untouched when the listing fails part-way through" in
      withRag() { rag =>
        val before = seed(rag)

        val result = refresh(
          rag,
          scripted(
            LoadResult.success(doc("doc-3")),
            LoadResult.success(doc("doc-4")),
            LoadResult.listingFailure("S3(s3://bucket/docs/)", listingError)
          )
        )

        result shouldBe Left(listingError)
        // Neither cleared nor half-rebuilt: doc-3 and doc-4 were not ingested either
        assertSeedIntact(rag, before)
      }

    it should "leave the index untouched when a document fails to read under failFast" in
      withRag(failFast) { rag =>
        val before = seed(rag)

        val result = refresh(
          rag,
          scripted(
            LoadResult.success(doc("doc-1")),
            LoadResult.Failure("docs/doc-2.txt", readError, recoverable = true)
          )
        )

        result shouldBe Left(readError)
        assertSeedIntact(rag, before)
      }

    it should "rebuild the index from the loader when it reads cleanly" in
      withRag() { rag =>
        seed(rag)

        refresh(rag, docs("doc-3")) shouldBe Right(SyncStats(added = 1, updated = 0, deleted = 0, unchanged = 0))

        // A clean slate: doc-1 and doc-2 are gone, doc-3 is indexed
        rag.sync(docs("doc-3")) shouldBe Right(SyncStats(added = 0, updated = 0, deleted = 0, unchanged = 1))
      }

    it should "still rebuild, without the unreadable document, when failFast is off" in
      withRag() { rag =>
        seed(rag)

        val result = refresh(
          rag,
          scripted(
            LoadResult.success(doc("doc-1")),
            LoadResult.Failure("docs/doc-2.txt", readError, recoverable = true)
          )
        )

        // The unreadable document is reported, not silently dropped (#3939)
        val stats = result.toOption.get
        (stats.added, stats.updated, stats.deleted, stats.unchanged) shouldBe ((1, 0, 0, 0))
        stats.failed shouldBe 1
        stats.hasFailures shouldBe true
        stats.failures.map(_.documentId) shouldBe Seq(Some("docs/doc-2.txt"))
        stats.failures.map(_.error) shouldBe Seq(readError)
      }

    it should "name an unreadable document by the loader's documentId when it gives one" in
      withRag() { rag =>
        val stats = refresh(
          rag,
          scripted(LoadResult.Failure("docs/doc-2.txt", readError, documentId = Some("doc-2")))
        ).toOption.get

        stats.failures.map(_.documentId) shouldBe Seq(Some("doc-2"))
      }

    it should "report a document that fails to index, and still index the others" in
      withFailingRag { rag =>
        val result = refresh(
          rag,
          scripted(
            LoadResult.success(doc("doc-1")),
            LoadResult.success(Document(id = "doc-2", content = "BAD content")),
            LoadResult.success(doc("doc-3"))
          )
        )

        val stats = result.toOption.get
        stats.added shouldBe 2
        stats.failed shouldBe 1
        stats.failures.map(_.documentId) shouldBe Seq(Some("doc-2"))
      }

    it should "report a document whose version could not be registered, and not count it as added" in {
      val registry = new FailingRegistry
      withRag(RAGConfig.default.withDocumentRegistry(registry)) { rag =>
        val stats = refresh(rag, docs("doc-1", "doc-2", "doc-3")).toOption.get

        stats.added shouldBe 2
        stats.failed shouldBe 1
        stats.failures.map(_.documentId) shouldBe Seq(Some("doc-2"))
        // doc-2 is indexed but unregistered, so the next sync ingests it again
        registry.getVersion("doc-1").toOption.get should not be empty
        registry.getVersion("doc-2") shouldBe Right(None)
      }
    }

    it should "return a failed version registration as the error under failFast" in {
      val registry = new FailingRegistry
      withRag(failFast.withDocumentRegistry(registry)) { rag =>
        val result = refresh(rag, docs("doc-1", "doc-2", "doc-3"))
        result.left.toOption.get.message should include("registry unavailable")
      }
    }

    it should "report no failures when every document is indexed" in
      withRag() { rag =>
        val stats = refresh(rag, docs("doc-1", "doc-2")).toOption.get
        stats.failed shouldBe 0
        stats.failures shouldBe empty
      }
  }

  refreshBehaviour("refresh", (rag, loader) => rag.refresh(loader))
  refreshBehaviour("refreshAsync", (rag, loader) => await(rag.refreshAsync(loader)))

  // ========== sync ==========

  private def syncBehaviour(name: String, sync: (RAG, DocumentLoader) => Result[SyncStats]): Unit = {
    s"RAG.$name" should "keep a previously indexed document whose read fails" in
      withRag() { rag =>
        val before = seed(rag)

        val result = sync(
          rag,
          scripted(
            LoadResult.success(doc("doc-1")),
            LoadResult.Failure("docs/doc-2.txt", readError, recoverable = true, documentId = Some("doc-2"))
          )
        )

        // doc-2 is neither deleted nor counted as updated
        result shouldBe Right(SyncStats(added = 0, updated = 0, deleted = 0, unchanged = 1))
        assertSeedIntact(rag, before)
      }

    it should "still delete a document that is genuinely gone" in
      withRag() { rag =>
        rag.sync(docs("doc-1", "doc-2", "doc-3")).map(_.added) shouldBe Right(3)

        val result = sync(
          rag,
          scripted(
            LoadResult.success(doc("doc-1")),
            LoadResult.Failure("docs/doc-2.txt", readError, recoverable = true, documentId = Some("doc-2"))
          )
        )

        // doc-3 is no longer listed; doc-2 was listed but unreadable
        result shouldBe Right(SyncStats(added = 0, updated = 0, deleted = 1, unchanged = 1))
        rag.sync(docs("doc-1", "doc-2")) shouldBe Right(SyncStats(added = 0, updated = 0, deleted = 0, unchanged = 2))
      }

    it should "delete nothing when a failed read does not name its document" in
      withRag() { rag =>
        rag.sync(docs("doc-1", "doc-2", "doc-3")).map(_.added) shouldBe Right(3)

        // Which document failed is unknown, so none of the unlisted ones can safely be deleted
        val result = sync(
          rag,
          scripted(
            LoadResult.success(doc("doc-1")),
            LoadResult.failure("somewhere", ProcessingError("load", "unreadable"))
          )
        )

        result shouldBe Right(SyncStats(added = 0, updated = 0, deleted = 0, unchanged = 1))
        rag.sync(docs("doc-1", "doc-2", "doc-3")) shouldBe
          Right(SyncStats(added = 0, updated = 0, deleted = 0, unchanged = 3))
      }

    it should "not invent a document that was never indexed and fails to read" in
      withRag() { rag =>
        sync(
          rag,
          scripted(LoadResult.Failure("docs/new.txt", readError, recoverable = true, documentId = Some("new")))
        ) shouldBe Right(SyncStats.empty)
        vectorCount(rag) shouldBe 0L
      }
  }

  syncBehaviour("sync", (rag, loader) => rag.sync(loader))
  syncBehaviour("syncAsync", (rag, loader) => await(rag.syncAsync(loader)))
}
