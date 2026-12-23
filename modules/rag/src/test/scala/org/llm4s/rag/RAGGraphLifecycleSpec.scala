package org.llm4s.rag

import org.llm4s.error.{ ConfigurationError, ProcessingError }
import org.llm4s.knowledgegraph.extraction.ExtractionConfig
import org.llm4s.knowledgegraph.graphrag.{ GraphRAGConfig, GraphRAGMode }
import org.llm4s.knowledgegraph.storage.InMemoryGraphStore
import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge, Graph, Node }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.loader.{ Document, DocumentLoaders }
import org.llm4s.rag.permissions._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, ScoredRecord }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable

/** The graph built at ingest and kept in step with the document lifecycle: delete, sync, clear, refresh (#2980). */
class RAGGraphLifecycleSpec extends AnyFunSuite with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private def ok[A](r: Result[A]): A = r.fold(e => fail(e.message), identity)

  /** Deterministic embeddings, so ingest and hybrid search run offline. */
  private object Embeddings extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map { text =>
        val hash = text.hashCode.abs
        (0 until 3).map(i => ((hash + i) % 100) / 100.0)
      }))
  }

  private def graphReply(nodes: (String, String, String)*)(edges: (String, String, String)*): String =
    ujson.write(
      ujson.Obj(
        "nodes" -> ujson.Arr.from(nodes.map { case (id, label, name) =>
          ujson.Obj("id" -> id, "label" -> label, "properties" -> ujson.Obj("name" -> name))
        }),
        "edges" -> ujson.Arr.from(edges.map { case (s, t, r) =>
          ujson.Obj("source" -> s, "target" -> t, "relationship" -> r)
        })
      )
    )

  private val AliceText  = "Alice works at Acme."
  private val BobText    = "Bob works at Acme."
  private val GlobexText = "Alice moved to Globex."

  /**
   * Answers an extraction prompt that carries one of the documents' texts with that document's graph, fails one that
   * carries `failOn`, and answers every other prompt (community summaries, answers) with a fixed text. Records every
   * user prompt.
   */
  final private class GraphLLM(failOn: Option[String] = None) extends LLMClient {
    val prompts: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
    private val graphs = Map(
      AliceText -> graphReply(("alice", "Person", "Alice"), ("acme", "Organization", "Acme"))(
        ("alice", "acme", "WORKS_FOR")
      ),
      BobText -> graphReply(("bob", "Person", "Bob"), ("acme", "Organization", "Acme"))(("bob", "acme", "WORKS_FOR")),
      GlobexText -> graphReply(("alice", "Person", "Alice"), ("globex", "Organization", "Globex"))(
        ("alice", "globex", "WORKS_FOR")
      )
    )

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      val prompt = conversation.messages.collect { case u: UserMessage => u.content }.mkString("\n")
      prompts += prompt
      if (failOn.exists(prompt.contains)) Left(ProcessingError("extraction", "model unavailable"))
      else {
        val reply = graphs.collectFirst { case (text, json) if prompt.contains(text) => json }.getOrElse("summary")
        Right(Completion("id", Instant.ofEpochSecond(1L), ModelName("m"), AssistantMessage(text = Some(reply)), None))
      }
    }

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)

    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 1024
  }

  private val extraction = ExtractionConfig(enableCoreference = false)

  /** A search index the build only needs to see configured. */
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

  private def build(
    store: InMemoryGraphStore,
    llm: LLMClient = new GraphLLM(),
    extract: Boolean = true
  ): RAG = {
    val base = RAGConfig.default
      .withGraphStore(store)
      .withGraphRAG(GraphRAGConfig(localTraversalDepth = 1))
      .copy(llmClient = Some(llm))
    ok(RAG.buildWithClient(if (extract) base.withGraphExtraction(extraction) else base, EmbeddingClient(Embeddings)))
  }

  private def graph(store: InMemoryGraphStore): Graph = ok(store.loadAll())

  private def names(store: InMemoryGraphStore): Set[String] =
    graph(store).nodes.values.map(_.properties("name").str).toSet

  private def sourcesOf(store: InMemoryGraphStore, name: String): Set[String] =
    graph(store).nodes.values
      .find(_.properties("name").str == name)
      .map(DocumentProvenance.sources)
      .getOrElse(fail(s"no node named $name"))

  // --- Graph built at ingest ---

  test("withGraphStore alone writes nothing to the graph at ingest") {
    val store = new InMemoryGraphStore()
    val rag   = build(store, extract = false)
    ok(rag.ingestText(AliceText, "doc1"))
    graph(store).nodes shouldBe empty
  }

  test("withGraphExtraction extracts each ingested document into the store, recording it as the source") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.ingestText(AliceText, "doc1"))
    names(store) shouldBe Set("Alice", "Acme")
    sourcesOf(store, "Alice") shouldBe Set("doc1")
    graph(store).edges.map(DocumentProvenance.sources) shouldBe List(Set("doc1"))
  }

  test("a second document links against the stored graph: a shared entity records both documents") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.ingestText(AliceText, "doc1"))
    ok(rag.ingestText(BobText, "doc2"))
    names(store) shouldBe Set("Alice", "Bob", "Acme")
    sourcesOf(store, "Acme") shouldBe Set("doc1", "doc2")
  }

  test("re-ingesting a document replaces what its earlier version contributed") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.ingestText(AliceText, "doc1"))
    ok(rag.ingestText(GlobexText, "doc1"))
    names(store) shouldBe Set("Alice", "Globex")
    sourcesOf(store, "Globex") shouldBe Set("doc1")
  }

  test("re-ingesting a document as empty text takes it out of the graph without a model call") {
    val store = new InMemoryGraphStore()
    val llm   = new GraphLLM()
    val rag   = build(store, llm = llm)
    ok(rag.ingestText(AliceText, "doc1"))
    llm.prompts.clear()
    ok(rag.ingestText("   ", "doc1"))
    graph(store).nodes shouldBe empty
    llm.prompts shouldBe empty
  }

  test("ingesting through a loader extracts each document too") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.ingest(DocumentLoaders.fromDocuments(Seq(Document("doc1", AliceText), Document("doc2", BobText)))))
    names(store) shouldBe Set("Alice", "Bob", "Acme")
  }

  test("a failed extraction fails the ingest and leaves the graph as it was") {
    val store = new InMemoryGraphStore()
    val rag   = build(store, llm = new GraphLLM(failOn = Some(BobText)))
    ok(rag.ingestText(AliceText, "doc1"))
    val before = graph(store)
    rag.ingestText(BobText, "doc2").isLeft shouldBe true
    graph(store) shouldBe before
  }

  // --- Kept in step on delete, sync and clear ---

  test("deleteDocument removes what only the document contributed and keeps shared entities for the others") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.ingestText(AliceText, "doc1"))
    ok(rag.ingestText(BobText, "doc2"))
    ok(rag.deleteDocument("doc1"))
    names(store) shouldBe Set("Bob", "Acme")
    sourcesOf(store, "Acme") shouldBe Set("doc2")
  }

  test("deleteDocument removes a document's graph elements by provenance even when ingest did not extract them") {
    val store = new InMemoryGraphStore()
    ok(
      store.upsertAll(
        Graph(
          Map(
            "a" -> DocumentProvenance.withSources(Node("a", "Person", Map("name" -> ujson.Str("Ann"))), Set("doc1")),
            "n" -> Node("n", "Note", Map("name" -> ujson.Str("Untracked")))
          ),
          List.empty
        )
      )
    )
    val rag = build(store, extract = false)
    ok(rag.ingestText(AliceText, "doc1"))
    ok(rag.deleteDocument("doc1"))
    names(store) shouldBe Set("Untracked")
  }

  test("sync's deletion pass removes an unlisted document from the graph") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.sync(DocumentLoaders.fromDocuments(Seq(Document("doc1", AliceText), Document("doc2", BobText)))))
    names(store) shouldBe Set("Alice", "Bob", "Acme")
    val stats = ok(rag.sync(DocumentLoaders.fromDocuments(Seq(Document("doc2", BobText)))))
    stats.deleted shouldBe 1
    names(store) shouldBe Set("Bob", "Acme")
    sourcesOf(store, "Acme") shouldBe Set("doc2")
  }

  test("clear deletes every element that records provenance and keeps the rest") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.ingestText(AliceText, "doc1"))
    ok(store.upsertNode(Node("n", "Note", Map("name" -> ujson.Str("Untracked")))))
    ok(rag.clear())
    names(store) shouldBe Set("Untracked")
    graph(store).edges shouldBe empty
  }

  test("ingest never adopts a hand-written node or edge it links to: delete and clear leave them as they were") {
    for (remove <- Seq[RAG => Result[Any]](_.deleteDocument("doc1"), _.clear())) {
      val store = new InMemoryGraphStore()
      val acme  = Node("acme", "Organization", Map("name" -> ujson.Str("Acme")))
      val alice = Node("alice", "Person", Map("name" -> ujson.Str("Alice")))
      val works = Edge("alice", "acme", "WORKS_FOR")
      ok(store.upsertAll(Graph(Map("acme" -> acme, "alice" -> alice), List(works))))
      val rag = build(store)
      ok(rag.ingestText(AliceText, "doc1"))
      graph(store) shouldBe Graph(Map("acme" -> acme, "alice" -> alice), List(works))
      ok(remove(rag))
      graph(store) shouldBe Graph(Map("acme" -> acme, "alice" -> alice), List(works))
    }
  }

  // --- Namespaces with entity linking off: a new version never takes an id another document's node holds (#2979) ---

  private def unlinked(store: InMemoryGraphStore): RAG =
    ok(
      RAG.buildWithClient(
        RAGConfig.default
          .withGraphStore(store)
          .withGraphExtraction(extraction.copy(enableEntityLinking = false))
          .copy(llmClient = Some(new GraphLLM())),
        EmbeddingClient(Embeddings)
      )
    )

  /** doc2's nodes as they are in the store: what an ingest of doc1 must leave alone. */
  private def ofDoc2(store: InMemoryGraphStore): Set[Node] =
    graph(store).nodes.values.filter(DocumentProvenance.sources(_) == Set("doc2")).toSet

  private def namespaceSurvives(reingest: RAG => Unit): Unit = {
    val store = new InMemoryGraphStore()
    val rag   = unlinked(store)
    ok(rag.ingestText(AliceText, "doc1"))
    ok(rag.ingestText(BobText, "doc2"))
    val doc2 = ofDoc2(store)
    doc2.map(_.properties("name").str) shouldBe Set("Bob", "Acme")
    reingest(rag)
    ofDoc2(store) shouldBe doc2
    graph(store).nodes.values.count(DocumentProvenance.sources(_) == Set("doc1")) shouldBe 2
    graph(store).edges.map(DocumentProvenance.sources).toSet shouldBe Set(Set("doc1"), Set("doc2"))
  }

  test("linking off: deleting a document and ingesting it again overwrites no other document's node") {
    namespaceSurvives { rag =>
      ok(rag.deleteDocument("doc1"))
      ok(rag.ingestText(GlobexText, "doc1"))
    }
  }

  test("linking off: a third version of a document overwrites no other document's node") {
    namespaceSurvives { rag =>
      ok(rag.ingestText(GlobexText, "doc1"))
      ok(rag.ingestText(AliceText, "doc1"))
    }
  }

  test("linking off: an empty re-ingest followed by a real one overwrites no other document's node") {
    namespaceSurvives { rag =>
      ok(rag.ingestText("", "doc1"))
      ok(rag.ingestText(GlobexText, "doc1"))
    }
  }

  // --- GraphRAG reads the graph afresh ---

  /** The nodes a local GraphRAG search reaches; none when it finds no seed in the graph it has loaded. */
  private def reached(rag: RAG, question: String): Seq[String] =
    rag.queryWithGraphRAGMode(question, GraphRAGMode.Local).fold(_ => Seq.empty, _.nodeIds)

  test("a GraphRAG query sees what ingest extracted after an earlier query, and stops seeing a deleted document") {
    val store = new InMemoryGraphStore()
    val rag   = build(store)
    ok(rag.ingestText(AliceText, "doc1"))
    reached(rag, "What does Alice do?") should not be empty

    ok(rag.ingestText(BobText, "doc2"))
    val bob = graph(store).nodes.values.find(_.properties("name").str == "Bob").get.id
    reached(rag, "Where does Bob work?") should contain(bob)

    ok(rag.deleteDocument("doc2"))
    reached(rag, "Where does Bob work?") should not contain bob
  }

  test("refreshGraph makes GraphRAG see a node written to the store out of band") {
    val store = new InMemoryGraphStore()
    val rag   = build(store, extract = false)
    ok(store.upsertNode(Node("alice", "Person", Map("name" -> ujson.Str("Alice")))))
    reached(rag, "What does Alice do?") shouldBe Seq("alice")

    ok(store.upsertNode(Node("zed", "Person", Map("name" -> ujson.Str("Zed")))))
    ok(store.upsertEdge(Edge("alice", "zed", "KNOWS")))
    reached(rag, "Who is Zed?") should not contain "zed"

    ok(rag.refreshGraph())
    reached(rag, "Who is Zed?") should contain("zed")
  }

  test("refreshGraph is a ConfigurationError without GraphRAG") {
    val rag = ok(RAG.buildWithClient(RAGConfig.default, EmbeddingClient(Embeddings)))
    rag.refreshGraph().left.toOption.get shouldBe a[ConfigurationError]
  }

  test("GraphRAG prompts never show a node's recorded provenance") {
    val store = new InMemoryGraphStore()
    val llm   = new GraphLLM()
    val rag   = build(store, llm = llm)
    ok(rag.ingestText(AliceText, "doc1"))
    llm.prompts.clear()
    ok(rag.queryWithGraphRAGMode("What does Alice do?", GraphRAGMode.Local))
    llm.prompts should not be empty
    (all(llm.prompts) should not).include(DocumentProvenance.SourcesKey)
  }

  // --- Configuration ---

  test("graph extraction without a graph store fails the build") {
    val config = RAGConfig.default.withGraphExtraction().copy(llmClient = Some(new GraphLLM()))
    RAG.buildWithClient(config, EmbeddingClient(Embeddings)).left.toOption.get shouldBe a[ConfigurationError]
  }

  test("graph extraction on a pipeline with a search index fails the build") {
    val config = RAGConfig.default
      .withGraphStore(new InMemoryGraphStore())
      .withGraphExtraction()
      .withSearchIndex(NoIndex)
      .copy(llmClient = Some(new GraphLLM()))
    RAG.buildWithClient(config, EmbeddingClient(Embeddings)).left.toOption.get shouldBe a[ConfigurationError]
  }
}
