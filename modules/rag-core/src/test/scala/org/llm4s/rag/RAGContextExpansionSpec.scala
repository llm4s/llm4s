package org.llm4s.rag

import org.llm4s.chunking.ChunkerFactory
import org.llm4s.error.{ ConfigurationError, ContextError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.model._
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.rag.permissions._
import org.llm4s.testutil.MockEmbeddingProviders
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.llm4s.vectorstore.{
  MetadataFilter,
  ScoredRecord,
  VectorRecord,
  VectorStore,
  VectorStoreFactory,
  VectorStoreStats
}
import org.scalatest.{ EitherValues, LoneElement }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable

/** An answer's contexts widened to their neighbouring chunks, through the pipeline and its default store (#4641). */
class RAGContextExpansionSpec extends AnyFlatSpec with Matchers with EitherValues with LoneElement {

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  private class RecordingClient extends LLMClient {
    val conversations: mutable.Buffer[Conversation] = mutable.Buffer.empty
    private val completion =
      Completion(id = "a", created = Instant.EPOCH, model = ModelName("m"), message = AssistantMessage("It is [1]."))
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      conversations += conversation
      Right(completion)
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = {
      conversations += conversation
      onChunk(StreamedChunk(id = "a", contentDelta = Some("It is [1].")))
      Right(completion)
    }
    override def contextWindow: Int     = 100000
    override def reserveCompletion: Int = 1000
    def lastUserText: String            = conversations.last.messages.last.content
  }

  // twelve sentences, each with a word of its own; chunks of about two sentences, overlapping
  private val words = Seq(
    "apple",
    "banana",
    "cherry",
    "damson",
    "elder",
    "fig",
    "grape",
    "hazel",
    "iris",
    "juniper",
    "kiwi",
    "lemon"
  )
  private val text = words.map(w => s"The $w grows here.").mkString(" ")

  private def expanding(n: Int): RAGConfig =
    RAGConfig.default.vectorOnly
      .withChunking(ChunkerFactory.Strategy.Simple, 40, 12)
      .withAnswerContext(RAGAnswerContext.default.withExpansion(ContextExpansion.neighbours(n)))

  private def rag(client: LLMClient, config: RAGConfig): RAG =
    RAG
      .buildWithClient(config.withLLM(client), EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock()))
      .fold(e => fail(e.message), identity)

  private def withRag[A](config: RAGConfig, docs: (String, String, Map[String, String])*)(
    body: (RAG, RecordingClient) => A
  ): A = {
    val client = new RecordingClient
    val r      = rag(client, config)
    try {
      docs.foreach { case (id, t, md) => r.ingestText(t, id, md).fold(e => fail(e.message), identity) }
      body(r, client)
    } finally r.close()
  }

  "A RAG with context expansion" should "send the model the passage around the chunk it found, as the text reads" in
    withRag(expanding(1), ("doc", text, Map.empty)) { (r, client) =>
      val hit     = r.query("juniper", Some(1)).value.loneElement
      val index   = hit.metadata("chunkIndex").toInt
      val answer  = r.queryWithAnswer("juniper", Some(1)).value
      val context = answer.contexts.loneElement
      context.id shouldBe hit.id
      context.metadata(ContextExpansion.FirstChunkKey) shouldBe (index - 1).toString
      context.metadata(ContextExpansion.LastChunkKey) shouldBe (index + 1).toString
      // one piece of the document, longer than the chunk: the neighbours' overlap appears once
      text should include(context.content)
      context.content should include(hit.content)
      context.content.length should be > hit.content.length
      client.lastUserText should include(context.content)
    }

  it should "leave query's results as retrieved" in
    withRag(expanding(2), ("doc", text, Map.empty)) { (r, _) =>
      val hit = r.query("juniper", Some(1)).value.loneElement
      hit.metadata.keySet should not contain ContextExpansion.FirstChunkKey
    }

  it should "read neighbours within the query's filter, through the store's own filtering" in
    withRag(
      expanding(1),
      ("a", text, Map("tenant" -> "a")),
      ("b", text.toUpperCase(java.util.Locale.ROOT), Map("tenant" -> "b"))
    ) { (r, _) =>
      val tenant  = RAGQueryOptions(topK = Some(1), filter = Some(MetadataFilter.Equals("tenant", "a")))
      val context = r.queryWithAnswer("juniper", tenant).value.contexts.loneElement
      context.metadata("docId") shouldBe "a"
      text should include(context.content)
      context.metadata(ContextExpansion.LastChunkKey).toInt should be > context.metadata("chunkIndex").toInt
      // a filter no neighbour passes leaves the hit alone, never another tenant's chunk
      val onlyHit = MetadataFilter.And(
        MetadataFilter.Equals("tenant", "a"),
        MetadataFilter.Equals("chunkIndex", context.metadata("chunkIndex"))
      )
      val alone = r.queryWithAnswer("juniper", RAGQueryOptions(topK = Some(1), filter = Some(onlyHit))).value
      alone.contexts.loneElement.content shouldBe r
        .query("juniper", RAGQueryOptions(topK = Some(1), filter = Some(onlyHit)))
        .value
        .loneElement
        .content
    }

  it should "give a streamed answer's onContexts the widened passages" in
    withRag(expanding(1), ("doc", text, Map.empty)) { (r, _) =>
      var seen = Seq.empty[RAGSearchResult]
      r.queryWithAnswerStreaming("juniper", Some(1))(seen = _, _ => ()).value
      seen.loneElement.metadata.keySet should contain(ContextExpansion.FirstChunkKey)
    }

  it should "merge a document's neighbouring hits into one passage" in
    withRag(expanding(1), ("doc", text, Map.empty)) { (r, _) =>
      // the chunks about the two neighbouring sentences are both hits; their windows overlap
      val answer = r.queryWithAnswer("iris juniper", Some(2)).value
      answer.contexts.loneElement.content should (include("iris").and(include("juniper")))
    }

  private def sentenceExpanding(n: Int): RAGConfig =
    RAGConfig.default.vectorOnly
      .withAnswerContext(RAGAnswerContext.default.withExpansion(ContextExpansion.neighbours(n)))

  it should "keep the text of the chunk found, with the default chunker and a document full of spaces" in {
    // a table taken from a PDF: the overlap words are written with single spaces, far shorter than their span
    val table = (1 to 14).map(i => s"Item $i" + " " * 40 + s"price $i.").mkString("\n") +
      "\n\nTotal due is 4,310 euros by Friday."
    withRag(sentenceExpanding(1), ("table", table, Map.empty)) { (r, _) =>
      r.query("Total due euros Friday", Some(1)).value.loneElement.content should include("4,310")
      r.queryWithAnswer("Total due euros Friday", Some(1)).value.contexts.loneElement.content should include("4,310")
    }
  }

  it should "send the overlap once with the default chunker, across paragraphs" in {
    val sentences = words.map(w => s"The $w grows by the river in summer.")
    val prose     = sentences.grouped(3).map(_.mkString("  ")).mkString("\n\n")
    withRag(sentenceExpanding(2), ("prose", prose, Map.empty)) { (r, _) =>
      val context = r.queryWithAnswer("juniper", Some(1)).value.contexts.loneElement.content
      context should include("juniper")
      sentences.foreach(s => context.sliding(s.length).count(_ == s) should be <= 1)
      context.length should be > sentences.head.length * 2
    }
  }

  /** A store that keeps records in memory but cannot list them, as a store does when its list query fails. */
  private class Unlistable(inner: VectorStore) extends VectorStore {
    def search(queryVector: Array[Float], topK: Int, filter: Option[MetadataFilter]): Result[Seq[ScoredRecord]] =
      inner.search(queryVector, topK, filter)
    def upsert(record: VectorRecord): Result[Unit]            = inner.upsert(record)
    def upsertBatch(records: Seq[VectorRecord]): Result[Unit] = inner.upsertBatch(records)
    def get(id: String): Result[Option[VectorRecord]]         = inner.get(id)
    def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] = inner.getBatch(ids)
    def delete(id: String): Result[Unit]                      = inner.delete(id)
    def deleteBatch(ids: Seq[String]): Result[Unit]           = inner.deleteBatch(ids)
    def deleteByPrefix(prefix: String): Result[Long]          = inner.deleteByPrefix(prefix)
    def deleteByFilter(filter: MetadataFilter): Result[Long]  = inner.deleteByFilter(filter)
    def count(filter: Option[MetadataFilter]): Result[Long]   = inner.count(filter)
    def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
      Left(ProcessingError("list", "the store is down"))
    def clear(): Result[Unit]             = inner.clear()
    def stats(): Result[VectorStoreStats] = inner.stats()
    def close(): Unit                     = inner.close()
  }

  it should "answer from the chunks as found when the neighbours cannot be read" in {
    val store = new Unlistable(VectorStoreFactory.inMemory().fold(e => fail(e.message), identity))
    withRag(expanding(1).withVectorStore(store), ("doc", text, Map.empty)) { (r, client) =>
      val hit     = r.query("juniper", Some(1)).value.loneElement
      val context = r.queryWithAnswer("juniper", Some(1)).value.contexts.loneElement
      context.content shouldBe hit.content
      context.metadata.keySet should not contain ContextExpansion.FirstChunkKey
      client.lastUserText should include(hit.content)
    }
  }

  it should "answer from the chunks as found when the widened passages exceed the token budget" in {
    def budgeted(config: RAGConfig, tokens: Int) =
      config.withAnswerContext(config.answerContext.withTokenBudget(ContextTokenBudget.Tokens(tokens)))
    def answer(config: RAGConfig) =
      withRag(config, ("doc", text, Map.empty))((r, _) => r.queryWithAnswer("juniper", Some(1)))
    // the smallest budget the chunk as found fits, which leaves no room for a wider passage
    val plain  = RAGConfig.default.vectorOnly.withChunking(ChunkerFactory.Strategy.Simple, 40, 12)
    val tokens = (5 to 2000 by 5).find(t => answer(budgeted(plain, t)).isRight).getOrElse(fail("no budget fits"))
    answer(budgeted(plain, tokens - 5)).left.value shouldBe a[ContextError]
    val widened = answer(budgeted(expanding(3), tokens)).value
    widened.contexts.loneElement.content shouldBe answer(budgeted(plain, tokens)).value.contexts.loneElement.content
    widened.contexts.loneElement.metadata.keySet should not contain ContextExpansion.FirstChunkKey
    // with room, the same configuration widens
    answer(expanding(3)).value.contexts.loneElement.metadata.keySet should contain(ContextExpansion.FirstChunkKey)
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

  "Building a RAG" should "refuse an expansion out of range, and one with a SearchIndex" in {
    def build(config: RAGConfig) =
      RAG.buildWithClient(config, EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock()))
    def widening(e: ContextExpansion) =
      RAGConfig.default.vectorOnly.withAnswerContext(RAGAnswerContext.default.withExpansion(e))
    build(widening(ContextExpansion.Neighbours(-1, 0))).left.value shouldBe a[ValidationError]
    build(widening(ContextExpansion.Neighbours(0, 11))).left.value shouldBe a[ValidationError]
    val permissioned = build(widening(ContextExpansion.neighbours(1)).withSearchIndex(NoIndex)).left.value
    permissioned shouldBe a[ConfigurationError]
    permissioned.message should include("withSearchIndex")
    build(widening(ContextExpansion.neighbours(ContextExpansion.MaxNeighbours))).map(_.close()) shouldBe Right(())
  }
}
