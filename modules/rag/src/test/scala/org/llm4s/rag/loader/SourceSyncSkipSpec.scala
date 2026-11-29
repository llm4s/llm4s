package org.llm4s.rag.loader

import org.llm4s.error.ProcessingError
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.{ RAG, RAGConfig }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.concurrent.TrieMap
import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*

/**
 * A sync skips a source's unchanged documents before reading them (#3027): a source whose listing carries each
 * object's version (an S3 ETag) is read only for the objects that changed, and a loader over a closeable source
 * closes it.
 */
class SourceSyncSkipSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val provider = new EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map(t => Seq(t.length % 7 / 7.0, 0.5, 0.25))))
  }

  private def pipeline(): RAG =
    RAG.buildWithClient(RAGConfig.default, EmbeddingClient(provider)).fold(e => fail(e.formatted), identity)

  /** Objects by key, each with an ETag; counts the reads and the version checks. */
  final private class CountingSource(syncable: Boolean) extends SyncableSource with AutoCloseable {
    val objects: TrieMap[String, (String, String)] = TrieMap.empty // key -> (etag, body)
    val reads                                      = new AtomicInteger()
    val versionChecks                              = new AtomicInteger()
    @volatile var closed                           = false

    override def listDocuments(): Iterator[Result[DocumentRef]] =
      objects.toSeq.sortBy(_._1).iterator.map { case (key, (etag, _)) =>
        // a plain source lists no ETag, so only getVersionInfo can give the version
        Right(DocumentRef(id = s"mem://$key", path = key, etag = Option.when(!syncable)(etag)))
      }

    override def readDocument(ref: DocumentRef): Result[RawDocument] = {
      reads.incrementAndGet()
      objects.get(ref.path).map(o => RawDocument(ref, o._2.getBytes("UTF-8"))).toRight(ProcessingError("read", "gone"))
    }

    override def getVersionInfo(ref: DocumentRef): Result[DocumentVersion] = {
      versionChecks.incrementAndGet()
      objects
        .get(ref.path)
        .map(o => DocumentVersion(contentHash = o._1, timestamp = None, etag = Some(o._1)))
        .toRight(ProcessingError("version", "gone"))
    }

    override def description: String = "counting"
    override def close(): Unit       = closed = true
  }

  /** The same source seen as a plain DocumentSource: its versions come from the listing's ETags. */
  private def plain(source: CountingSource): DocumentSource with AutoCloseable =
    new DocumentSource with AutoCloseable {
      override def listDocuments(): Iterator[Result[DocumentRef]]      = source.listDocuments()
      override def readDocument(ref: DocumentRef): Result[RawDocument] = source.readDocument(ref)
      override def description: String                                 = source.description
      override def close(): Unit                                       = source.close()
    }

  private def seeded(syncable: Boolean): CountingSource = {
    val source = new CountingSource(syncable)
    (1 to 5).foreach(i => source.objects.put(s"doc$i.txt", (s"e$i", s"Body of document number $i.")))
    source
  }

  "RAG.sync over a source listing ETags" should "read only the objects whose ETag changed" in {
    val source = seeded(syncable = false)
    val loader = SourceBackedLoader(plain(source))
    val rag    = pipeline()
    try {
      rag.sync(loader).map(s => (s.added, s.unchanged)) shouldBe Right((5, 0))
      source.reads.get shouldBe 5

      rag.sync(loader).map(s => (s.added, s.updated, s.deleted, s.unchanged)) shouldBe Right((0, 0, 0, 5))
      source.reads.get shouldBe 5 // nothing read

      source.objects.put("doc3.txt", ("e3-v2", "A new body for document three."))
      source.objects.remove("doc5.txt")
      rag.sync(loader).map(s => (s.added, s.updated, s.deleted, s.unchanged)) shouldBe Right((0, 1, 1, 3))
      source.reads.get shouldBe 6 // only doc3
      rag.documentCount shouldBe 4
    } finally rag.close()
  }

  it should "ask a SyncableSource's getVersionInfo when the listing has no ETag" in {
    val source = seeded(syncable = true)
    val loader = SourceBackedLoader.syncable(source)
    val rag    = pipeline()
    try {
      rag.sync(loader).map(_.added) shouldBe Right(5)
      rag.sync(loader).map(_.unchanged) shouldBe Right(5)
      source.reads.get shouldBe 5
      source.versionChecks.get shouldBe 10
    } finally rag.close()
  }

  "RAG.syncAsync" should "skip unchanged objects too" in {
    val source = seeded(syncable = false)
    val loader = SourceBackedLoader(plain(source))
    val rag    = pipeline()
    try {
      Await.result(rag.syncAsync(loader), 30.seconds).map(_.added) shouldBe Right(5)
      source.objects.put("doc1.txt", ("e1-v2", "Changed body for document one."))
      Await.result(rag.syncAsync(loader), 30.seconds).map(s => (s.updated, s.deleted, s.unchanged)) shouldBe
        Right((1, 0, 4))
      source.reads.get shouldBe 6
    } finally rag.close()
  }

  "RAG.ingest" should "still read every object" in {
    val source = seeded(syncable = false)
    val rag    = pipeline()
    try {
      rag.ingest(SourceBackedLoader(plain(source))).map(_.successful) shouldBe Right(5)
      rag.ingest(SourceBackedLoader(plain(source))).map(_.successful) shouldBe Right(5)
      source.reads.get shouldBe 10
    } finally rag.close()
  }

  "SourceBackedLoader.load" should "never report Unchanged" in {
    val source = seeded(syncable = false)
    SourceBackedLoader(plain(source)).load().count(_.isSuccess) shouldBe 5
  }

  "SourceBackedLoader.close" should "close a closeable source" in {
    val source = seeded(syncable = true)
    SourceBackedLoader(source).close()
    source.closed shouldBe true
  }

  "DocumentLoaders.combine" should "pass loadChanged and close to every loader" in {
    val a      = seeded(syncable = false)
    val b      = seeded(syncable = false)
    val loader = SourceBackedLoader(plain(a)) ++ SourceBackedLoader(plain(b))
    loader.loadChanged((_, _) => true).toList.map(_.isSkipped).distinct shouldBe List(true)
    (a.reads.get, b.reads.get) shouldBe ((0, 0))
    loader.close()
    (a.closed, b.closed) shouldBe ((true, true))
  }

  "DocumentLoaders.map" should "read every document, since it cannot rewrite one it never reads" in {
    val source = seeded(syncable = false)
    val mapped = DocumentLoaders.map(SourceBackedLoader(plain(source)))(identity)
    mapped.loadChanged((_, _) => true).count(_.isSuccess) shouldBe 5
  }
}
