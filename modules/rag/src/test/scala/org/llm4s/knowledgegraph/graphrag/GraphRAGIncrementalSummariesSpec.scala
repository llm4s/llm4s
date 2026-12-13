package org.llm4s.knowledgegraph.graphrag

import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.knowledgegraph.storage.InMemoryGraphStore
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import scala.jdk.CollectionConverters._

/** Incremental, resumable community summarisation that reuses persisted summaries (#2981). */
class GraphRAGIncrementalSummariesSpec extends AnyFunSuite with Matchers {

  /** Answers every prompt; a summary prompt gets `summarise(callNumber, prompt)`, numbered from 1. */
  private class ScriptedLLM(summarise: (Int, String) => Result[String] = (_, _) => Right("community summary"))
      extends LLMClient {
    private val calls = new AtomicInteger()
    val prompts       = new ConcurrentLinkedQueue[String]()

    def summaryCalls: Int = calls.get()

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      val system = conversation.messages.collectFirst { case s: SystemMessage => s.content }.getOrElse("")
      val user   = conversation.messages.collect { case u: UserMessage => u.content }.mkString("\n")
      val content =
        if (system.contains("Summarize the graph community")) {
          prompts.add(user)
          summarise(calls.incrementAndGet(), user)
        } else Right("answer")
      content.map(text =>
        Completion(
          id = "test",
          created = Instant.ofEpochSecond(1L),
          model = ModelName("test-model"),
          message = AssistantMessage(text = Some(text)),
          usage = None
        )
      )
    }

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)

    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 1024
  }

  /** A store that fails its reads or writes while the flags are set. */
  private class FlakyStore extends CommunitySummaryStore {
    private val inner            = CommunitySummaryStore.inMemory()
    @volatile var failGets       = false
    @volatile var failPuts       = false
    private def down(op: String) = Left(ProcessingError("summary_store", s"$op is down"))

    override def get(keys: Set[String]): Result[Map[String, String]] =
      if (failGets) down("get") else inner.get(keys)
    override def putAll(summaries: Map[String, String]): Result[Unit] =
      if (failPuts) down("put") else inner.putAll(summaries)
  }

  /**
   * `n` separate triangles of people, so the hierarchy is one level of `n` communities. The nodes of triangle `i` are
   * named `alpha<i>`, `beta<i>` and `gamma<i>`.
   */
  private def triangles(n: Int): InMemoryGraphStore = {
    val store = new InMemoryGraphStore()
    (0 until n).foreach { i =>
      val ids = Seq("alpha", "beta", "gamma").map(name => s"$name$i")
      ids.foreach(id => store.upsertNode(Node(id, "Person", Map("name" -> ujson.Str(id)))).isRight shouldBe true)
      Seq((0, 1), (1, 2), (0, 2)).foreach { case (a, b) =>
        store.upsertEdge(Edge(ids(a), ids(b), "KNOWS")).isRight shouldBe true
      }
    }
    store
  }

  private val sequential = GraphRAGConfig(summaryConcurrency = 1)

  test("triangles(4) is one level of four communities, each summarised by the model") {
    val hierarchy = new GraphRAG(triangles(4), new ScriptedLLM()).detectCommunities().toOption.get
    hierarchy.allCommunities.size shouldBe 4
    hierarchy.allCommunities.forall(_.summary.isEmpty) shouldBe true
  }

  test("a Local search summarises only the communities it reads; summarizeCommunities then makes only the rest") {
    val llm = new ScriptedLLM()
    val rag = new GraphRAG(triangles(4), llm, sequential)

    val local = rag.localSearch("What does alpha0 do?", maxDepth = 1).toOption.get
    llm.summaryCalls shouldBe 1
    local.supportingCommunities.map(_.summary) shouldBe Seq(Some("community summary"))

    rag.summarizeCommunities().toOption.get.allCommunities.forall(_.summary.contains("community summary")) shouldBe true
    llm.summaryCalls shouldBe 4
  }

  test("a Hybrid search summarises only the communities of its hits") {
    val llm = new ScriptedLLM()
    val rag = new GraphRAG(triangles(4), llm, sequential)
    val vectorResults =
      Seq(
        org.llm4s.vectorstore.HybridSearchResult("c1", "alpha1 met beta1", 0.9, metadata = Map("entityId" -> "alpha1"))
      )

    rag.hybridSearch("Who did alpha1 meet?", vectorResults, maxDepth = 1).isRight shouldBe true
    llm.summaryCalls shouldBe 1
  }

  test("a failure part way keeps the summaries made, starts no further call, and the next call resumes") {
    val failure = ProcessingError("rate_limit", "slow down")
    val down    = new java.util.concurrent.atomic.AtomicBoolean(true)
    val llm     = new ScriptedLLM((call, _) => if (call == 3 && down.get()) Left(failure) else Right(s"summary $call"))
    val rag     = new GraphRAG(triangles(4), llm, sequential)

    rag.summarizeCommunities() shouldBe Left(failure)
    llm.summaryCalls shouldBe 3 // the fourth was not started after the third failed

    down.set(false)
    val hierarchy = rag.summarizeCommunities().toOption.get
    llm.summaryCalls shouldBe 5 // the failed one and the one not started
    hierarchy.allCommunities.flatMap(_.summary).sorted shouldBe Seq("summary 1", "summary 2", "summary 4", "summary 5")
  }

  test("a blank summary counts as summarised: nothing is asked again, and Global search has nothing to read") {
    val llm = new ScriptedLLM((_, _) => Right("   "))
    val rag = new GraphRAG(triangles(3), llm, sequential)

    rag.summarizeCommunities().toOption.get.allCommunities.map(_.summary) shouldBe Seq.fill(3)(Some(""))
    rag.summarizeCommunities().isRight shouldBe true
    rag.globalSearch("What are the themes?").left.toOption.get.message should include("No community summaries")
    llm.summaryCalls shouldBe 3
  }

  test("a second GraphRAG on the same summary store asks the model for nothing") {
    val store = CommunitySummaryStore.inMemory()
    val first = new ScriptedLLM()
    new GraphRAG(triangles(4), first, sequential.withSummaryStore(store)).summarizeCommunities().isRight shouldBe true
    first.summaryCalls shouldBe 4

    val second    = new ScriptedLLM()
    val reused    = new GraphRAG(triangles(4), second, sequential.withSummaryStore(store))
    val hierarchy = reused.summarizeCommunities().toOption.get
    second.summaryCalls shouldBe 0
    hierarchy.allCommunities.forall(_.summary.contains("community summary")) shouldBe true
    reused.globalSearch("What are the themes?").isRight shouldBe true
    second.summaryCalls shouldBe 0
  }

  test("a JSON summary store survives a restart: a new store on the same file is read back") {
    val dir  = Files.createTempDirectory("graphrag-summaries")
    val path = dir.resolve("nested").resolve("summaries.json")

    val first = new ScriptedLLM((call, _) => Right(s"summary $call"))
    val made = new GraphRAG(triangles(4), first, sequential.withSummaryStore(CommunitySummaryStore.json(path)))
      .summarizeCommunities()
    Files.exists(path) shouldBe true

    val second = new ScriptedLLM()
    val read = new GraphRAG(triangles(4), second, sequential.withSummaryStore(CommunitySummaryStore.json(path)))
      .summarizeCommunities()
    second.summaryCalls shouldBe 0
    read.map(_.allCommunities.map(_.summary)) shouldBe made.map(_.allCommunities.map(_.summary))
    ujson.read(Files.readString(path))("summaries").obj.size shouldBe 4
  }

  test("a JSON summary store that cannot be read is an error, never an empty store") {
    val path = Files.createTempFile("graphrag-summaries", ".json")
    Files.writeString(path, "not json")
    CommunitySummaryStore.json(path).get(Set("k")).isLeft shouldBe true
  }

  test("only a community whose content changed is summarised again, on a new instance or after forceRefresh") {
    val graph = triangles(4)
    val store = CommunitySummaryStore.inMemory()
    val llm   = new ScriptedLLM()
    val rag   = new GraphRAG(graph, llm, sequential.withSummaryStore(store))
    rag.summarizeCommunities().isRight shouldBe true
    llm.summaryCalls shouldBe 4

    graph
      .upsertNode(Node("alpha2", "Person", Map("name" -> ujson.Str("alpha2"), "role" -> ujson.Str("auditor"))))
      .isRight shouldBe true

    rag.summarizeCommunities(forceRefresh = true).isRight shouldBe true
    llm.summaryCalls shouldBe 5
    llm.prompts.asScala.last should include("alpha2")

    val fresh = new ScriptedLLM()
    new GraphRAG(graph, fresh, sequential.withSummaryStore(store)).summarizeCommunities().isRight shouldBe true
    fresh.summaryCalls shouldBe 0
  }

  test("at most summaryConcurrency summaries are asked at once, and that many are") {
    val inFlight = new AtomicInteger()
    val most     = new AtomicInteger()
    val met      = new CountDownLatch(2)
    val llm = new ScriptedLLM((_, _) => {
      most.accumulateAndGet(inFlight.incrementAndGet(), math.max): Unit
      // the first two calls wait for each other: only two running at once lets both through without the timeout
      met.countDown()
      met.await(5, TimeUnit.SECONDS): Unit
      inFlight.decrementAndGet(): Unit
      Right("community summary")
    })
    val rag = new GraphRAG(triangles(8), llm, GraphRAGConfig(summaryConcurrency = 2))

    rag.summarizeCommunities().isRight shouldBe true
    llm.summaryCalls shouldBe 8
    most.get() shouldBe 2
  }

  test("a query goes on when the summary store fails; summarizeCommunities returns the store's error") {
    val store = new FlakyStore
    store.failGets = true
    val llm = new ScriptedLLM()
    new GraphRAG(triangles(2), llm, sequential.withSummaryStore(store))
      .globalSearch("What are the themes?")
      .isRight shouldBe true

    val build = new GraphRAG(triangles(2), new ScriptedLLM(), sequential.withSummaryStore(store)).summarizeCommunities()
    build.left.toOption.get.message should include("get is down")
  }

  test("summaries that could not be written are written by the next call, without asking the model again") {
    val store = new FlakyStore
    store.failPuts = true
    val llm = new ScriptedLLM()
    val rag = new GraphRAG(triangles(3), llm, sequential.withSummaryStore(store))

    rag.summarizeCommunities().left.toOption.get.message should include("put is down")
    llm.summaryCalls shouldBe 3

    store.failPuts = false
    rag.summarizeCommunities().isRight shouldBe true
    llm.summaryCalls shouldBe 3
    val fresh = new ScriptedLLM()
    new GraphRAG(triangles(3), fresh, sequential.withSummaryStore(store)).summarizeCommunities().isRight shouldBe true
    fresh.summaryCalls shouldBe 0
  }

  test("a community's key depends on its content, not on its id, level or property order") {
    val a     = Node("a", "Person", Map("name" -> ujson.Str("A"), "age" -> ujson.Num(3)))
    val aSwap = Node("a", "Person", Map("age" -> ujson.Num(3), "name" -> ujson.Str("A")))
    val b     = Node("b", "Person", Map("name" -> ujson.Str("B")))
    val c     = Node("c", "Person", Map("name" -> ujson.Str("C")))
    def key(nodes: Seq[Node], edges: List[Edge]): String = {
      val graph = Graph(nodes.map(n => n.id -> n).toMap, edges)
      GraphRAG.communityKey(graph, Set("a", "b"), edges.groupBy(_.source))
    }
    val knows = List(Edge("a", "b", "KNOWS"))

    key(Seq(a, b, c), knows) shouldBe key(Seq(aSwap, b, c), knows)
    // an edge leaving the community is not part of it
    key(Seq(a, b, c), knows) shouldBe key(Seq(a, b, c), knows :+ Edge("a", "c", "KNOWS"))
    key(Seq(a, b, c), knows) should not be key(Seq(a, b, c), List(Edge("a", "b", "LIKES")))
    key(Seq(a, b, c), knows) should not be key(Seq(a.copy(label = "Org"), b, c), knows)
    key(Seq(a, b, c), knows) should not be key(Seq(a, b.copy(properties = Map("name" -> ujson.Str("Bee"))), c), knows)
  }

  test("withSummaryStore takes a store or an Option") {
    val store = CommunitySummaryStore.inMemory()
    GraphRAGConfig().summaryStore shouldBe None
    GraphRAGConfig().withSummaryStore(store).summaryStore shouldBe Some(store)
    GraphRAGConfig(summaryStore = Some(store)).withSummaryStore(None).summaryStore shouldBe None
  }

  test("summaryConcurrency is at least 1") {
    GraphRAGConfig(summaryConcurrency = 0).validate.left.toOption.get shouldBe a[ValidationError]
    GraphRAGConfig.create(summaryConcurrency = 0).isLeft shouldBe true
    GraphRAGConfig().withSummaryConcurrency(7).summaryConcurrency shouldBe 7
    GraphRAGConfig().summaryConcurrency shouldBe 4
    new GraphRAG(triangles(1), new ScriptedLLM(), GraphRAGConfig(summaryConcurrency = 0))
      .summarizeCommunities()
      .isLeft shouldBe
      true
  }
}
