package org.llm4s.rag

import org.llm4s.chunking.{ ChunkerFactory, DocumentChunk }
import org.llm4s.error.{ ConfigurationError, ProcessingError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.rag.permissions._
import org.llm4s.testutil.MockEmbeddingProviders
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, ScoredRecord }
import org.scalatest.{ EitherValues, LoneElement }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable

/** Contextual retrieval through the pipeline and its default stores (#4674). */
class RAGChunkContextSpec extends AnyFlatSpec with Matchers with EitherValues with LoneElement {

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  // the same sentence in two reports: only the document around it says whose revenue it is
  private val revenue = "Revenue grew by three percent over the quarter."
  private def report(company: String) =
    s"$company annual report. The board met in spring and approved the plan. $revenue"

  /** The document's first sentence as every chunk's context, recording each call. */
  private class Titles {
    val documents: mutable.Buffer[String] = mutable.Buffer.empty
    val contextualizer: ChunkContextualizer = (document, chunks) => {
      documents += document
      Right(chunks.map(_ => document.takeWhile(_ != '.') + "."))
    }
  }

  private def config(base: RAGConfig) = base.withChunking(ChunkerFactory.Strategy.Simple, 60, 0)

  private def build(c: RAGConfig): RAG =
    RAG
      .buildWithClient(c, EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock()))
      .fold(e => fail(e.message), identity)

  private def withRag[A](c: RAGConfig)(body: RAG => A): A = {
    val r = build(c)
    try {
      Seq("acme" -> report("Acme"), "globex" -> report("Globex")).foreach { case (id, text) =>
        r.ingestText(text, id).fold(e => fail(e.message), identity)
      }
      body(r)
    } finally r.close()
  }

  private def found(r: RAG, question: String) = r.query(question, Some(1)).value.loneElement

  "A RAG with a chunk contextualizer" should "find a chunk by what only its context says, on either search" in {
    for (base <- Seq(RAGConfig.default.vectorOnly, RAGConfig.default.keywordOnly)) {
      val titles = new Titles
      withRag(config(base).withChunkContextualizer(titles.contextualizer)) { r =>
        val hit = found(r, "Globex revenue quarter")
        hit.metadata("docId") shouldBe "globex"
        // the chunk as the document has it, its context in the metadata
        hit.content should include("Revenue grew")
        (hit.content should not).include("annual report")
        hit.metadata(ChunkContextualizer.ContextKey) shouldBe "Globex annual report."
      }
      titles.documents shouldBe Seq(report("Acme"), report("Globex"))
    }
  }

  it should "need the context to tell the two apart" in
    withRag(config(RAGConfig.default.keywordOnly)) { r =>
      val hits        = r.query("Globex revenue quarter", Some(5)).value
      val revenueHits = hits.filter(_.content.contains("Revenue grew"))
      // without contexts the revenue chunks hold no company name: nothing ties Globex to its revenue
      revenueHits.map(_.metadata("docId")).toSet shouldBe Set("acme", "globex")
      hits.filter(_.content.contains("Globex")).foreach(_.content should not include "Revenue")
      hits.foreach(_.metadata.keySet should not contain ChunkContextualizer.ContextKey)
    }

  it should "store nothing of a document whose contexts fail, and keep its previous version" in {
    var failing = false
    val flaky: ChunkContextualizer = (_, chunks) =>
      if (failing) Left(ProcessingError("complete", "the model is down")) else Right(chunks.map(_ => "ctx"))
    val r = build(config(RAGConfig.default.vectorOnly).withChunkContextualizer(flaky))
    try {
      r.ingestText(report("Acme"), "acme").value
      val before = r.query("revenue", Some(10)).value.map(h => (h.id, h.content))
      failing = true
      r.ingestText("Something else entirely.", "acme").left.value.message should include("the model is down")
      r.ingestText(report("Initech"), "initech").left.value.message should include("the model is down")
      r.query("revenue", Some(10)).value.map(h => (h.id, h.content)) shouldBe before
      r.query("revenue", Some(10)).value.map(_.metadata("docId")).toSet shouldBe Set("acme")
    } finally r.close()
  }

  it should "fail a document whose contextualizer returns another number of contexts" in {
    val short: ChunkContextualizer = (_, _) => Right(Seq("one"))
    val r                          = build(config(RAGConfig.default.vectorOnly).withChunkContextualizer(short))
    try r.ingestText(report("Acme"), "acme").left.value shouldBe a[ProcessingError]
    finally r.close()
  }

  it should "write the contexts of pre-chunked text from its chunks, and leave a chunk with no context as it is" in {
    val titles = new Titles
    val none: ChunkContextualizer = (document, chunks) =>
      titles.contextualizer
        .contextualize(document, chunks)
        .map(cs => cs.zipWithIndex.map((c, i) => if (i == 0) c else ""))
    val r = build(config(RAGConfig.default.keywordOnly).withChunkContextualizer(none))
    try {
      val chunks = Seq(DocumentChunk("Globex annual report.", 0), DocumentChunk(revenue, 1))
      r.ingestChunks("globex", chunks).value
      titles.documents shouldBe Seq(s"Globex annual report.\n\n$revenue")
      val hits = r.query("Globex", Some(5)).value
      hits.map(_.content) shouldBe Seq("Globex annual report.")
      r.query("quarter", Some(5)).value.loneElement.metadata.keySet should not contain ChunkContextualizer.ContextKey
    } finally r.close()
  }

  it should "send each chunk of long pre-chunked text a window that holds it (#4674)" in {
    // overlapping chunks with offsets into a text the pipeline never sees: the window is cut from the chunks joined
    val text = (0 until 6000).map(i => (0x4e00 + i).toChar).mkString
    val chunks = ChunkerFactory
      .simple()
      .chunk(text, org.llm4s.chunking.ChunkingConfig(targetSize = 300, maxSize = 300, overlap = 100))
    chunks.size should be > 20
    val windows = mutable.Buffer.empty[(String, String)]
    val holding: ChunkContextualizer = (document, cs) => {
      cs.foreach(c => windows += (ChunkContextualizer.window(document, c, 1000) -> c.content))
      Right(cs.map(_ => ""))
    }
    val r = build(config(RAGConfig.default.keywordOnly).withChunkContextualizer(holding))
    try r.ingestChunks("long", chunks).value
    finally r.close()
    windows should have size chunks.size.toLong
    windows.foreach { case (window, content) => window should include(content) }
  }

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

  "Building a RAG" should "refuse a chunk contextualizer on a pipeline with a SearchIndex" in {
    val titles = new Titles
    val refused = RAG
      .buildWithClient(
        RAGConfig.default.withChunkContextualizer(titles.contextualizer).withSearchIndex(NoIndex),
        EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock())
      )
      .left
      .value
    refused shouldBe a[ConfigurationError]
    refused.message should include("withSearchIndex")
  }
}
