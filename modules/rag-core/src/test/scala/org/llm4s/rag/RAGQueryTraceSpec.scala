package org.llm4s.rag

import org.llm4s.error.NetworkError
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.permissions._
import org.llm4s.rag.transform.LLMQueryRewriter
import org.llm4s.trace.{ TraceContext, TraceEvent, TraceScope, Tracing }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, ScoredRecord, VectorRecord }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.jdk.CollectionConverters.*

/** With a tracer, a RAG query is one trace: its span, a span per stage, each call under its stage (#4416). */
class RAGQueryTraceSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private object Embeddings extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(
        EmbeddingResponse(
          embeddings = request.input.map(t => Seq(0.1, 0.2, (t.length % 10) / 10.0)),
          usage = Some(EmbeddingUsage(promptTokens = 7, totalTokens = 7))
        )
      )
  }

  /** Answers the reranker with a score per document, the rewriter and condenser with a query, else "42". */
  private class RoutingClient(failAnswer: Boolean = false) extends LLMClient {
    private def completion(text: String, usage: TokenUsage) =
      Completion(
        id = "c",
        created = Instant.EPOCH,
        model = ModelName("mock-model"),
        message = AssistantMessage(text),
        usage = Some(usage)
      )
    private def route(conversation: Conversation): Result[Completion] = {
      val system = conversation.messages.collectFirst { case m: SystemMessage => m.content }.getOrElse("")
      if (system.contains("relevance score")) {
        val docs =
          "Document \\d+:".r.findAllIn(conversation.messages.collect { case m: UserMessage => m.content }.mkString).size
        Right(completion(Seq.fill(math.max(docs, 1))("0.9").mkString("[", ", ", "]"), TokenUsage(5, 1, 6)))
      } else if (system.contains("rewrit") || system.toLowerCase.contains("standalone"))
        Right(completion("the answer", TokenUsage(3, 2, 5)))
      else if (failAnswer) Left(NetworkError("down", None, "test"))
      else Right(completion("42", TokenUsage(10, 2, 12)))
    }
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      route(conversation)
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = {
      onChunk(StreamedChunk(id = "c", contentDelta = Some("42")))
      route(conversation)
    }
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 1024
  }

  private class Recording extends Tracing {
    private val events                              = new ConcurrentLinkedQueue[TraceEvent]()
    def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }
    def all: Seq[TraceEvent]                        = events.asScala.toSeq
    def clear(): Unit                               = events.clear()
  }

  /** One query's trace as the recorder saw it. */
  final private case class Trace(events: Seq[TraceEvent]) {
    def stages: Seq[TraceEvent.CustomEvent]         = events.collect { case e: TraceEvent.CustomEvent => e }
    def stage(name: String): TraceEvent.CustomEvent = stages.find(_.name == name).getOrElse(fail(s"no $name span"))
    def stageNames: Seq[String]                     = stages.map(_.name)
    def root: TraceEvent.RAGOperationCompleted =
      events.collectFirst { case e: TraceEvent.RAGOperationCompleted => e }.getOrElse(fail("no root"))
    def completions: Seq[TraceEvent.CompletionReceived] = events.collect { case e: TraceEvent.CompletionReceived => e }
    def usages: Seq[TraceEvent.TokenUsageRecorded]      = events.collect { case e: TraceEvent.TokenUsageRecorded => e }
    def embeddings: Seq[TraceEvent.EmbeddingUsageRecorded] =
      events.collect { case e: TraceEvent.EmbeddingUsageRecorded => e }
    def parentOf(event: TraceEvent): Option[String] = event.span.flatMap(_.parent).map(_.spanId)
    def spanOf(event: TraceEvent): String           = event.span.getOrElse(fail(s"$event is unplaced")).context.spanId
    def traceIds: Set[String]                       = events.flatMap(_.span).map(_.context.traceId).toSet
  }

  private def built(config: RAGConfig, tracer: Recording): RAG = {
    val rag = RAG.buildWithClient(config, EmbeddingClient(Embeddings)).fold(e => fail(e.message), identity)
    if (!rag.hasPermissions)
      rag.ingestText("The answer to everything is 42.", "doc1").fold(e => fail(e.message), identity)
    tracer.clear() // only the query's events from here
    rag
  }

  private def full(client: LLMClient, tracer: Recording): RAGConfig =
    RAGConfig.default
      .withLLM(client)
      .withReranking(RerankingStrategy.LLM)
      .withQueryTransformer(LLMQueryRewriter(client))
      .withTracing(tracer)

  private def traced(config: Recording => RAGConfig)(run: RAG => Any): Trace = {
    val tracer = new Recording
    val rag    = built(config(tracer), tracer)
    try run(rag)
    finally rag.close()
    Trace(tracer.all)
  }

  "A traced queryWithAnswer" should "be one trace, every event placed in it" in {
    val trace =
      traced(full(new RoutingClient, _))(_.queryWithAnswer("What is the answer?").map(_.answer) shouldBe Right("42"))
    trace.events.foreach(e => withClue(e.eventType)(e.span shouldBe defined))
    trace.traceIds should have size 1
  }

  it should "have the RAGOperationCompleted as its root, and a span per stage under it" in {
    val trace = traced(full(new RoutingClient, _))(_.queryWithAnswer("What is the answer?"))
    trace.root.operation shouldBe "answer"
    trace.root.span.flatMap(_.parent) shouldBe None
    trace.stageNames shouldBe Seq("rag.rewrite", "rag.embedding", "rag.search", "rag.rerank", "rag.generate")
    trace.stages.foreach(s => trace.parentOf(s) shouldBe Some(trace.spanOf(trace.root)))
    // a stage spans from its start to its end, inside the query's
    trace.stages.foreach { s =>
      s.span.get.startedAt.isAfter(s.timestamp) shouldBe false
      s.span.get.startedAt.isBefore(trace.root.span.get.startedAt) shouldBe false
      s.data("status").str shouldBe "ok"
    }
  }

  it should "place each model call, its usage and the embedding under the stage that made it" in {
    val trace       = traced(full(new RoutingClient, _))(_.queryWithAnswer("What is the answer?"))
    val byOperation = trace.usages.map(u => u.operation -> trace.parentOf(u)).toMap
    byOperation("rag.rewrite") shouldBe Some(trace.spanOf(trace.stage("rag.rewrite")))
    byOperation("rag.rerank") shouldBe Some(trace.spanOf(trace.stage("rag.rerank")))
    byOperation("rag.answer") shouldBe Some(trace.spanOf(trace.stage("rag.generate")))
    trace.completions.map(trace.parentOf).toSet shouldBe
      Set("rag.rewrite", "rag.rerank", "rag.generate").map(n => Some(trace.spanOf(trace.stage(n))))
    trace.embeddings.map(trace.parentOf) shouldBe Seq(Some(trace.spanOf(trace.stage("rag.embedding"))))
  }

  it should "count usage only on the events that bill it" in {
    val trace = traced(full(new RoutingClient, _))(_.queryWithAnswer("What is the answer?"))
    // the stage spans carry timings and a status, no tokens
    trace.stages.foreach(_.data.obj.keySet shouldBe Set("duration_ms", "status"))
    trace.completions.flatMap(_.usage).map(_.totalTokens).sum shouldBe 5 + 6 + 12
  }

  "A traced query with no rewriter, reranker or answer" should "have spans only for the stages that ran" in {
    val trace =
      traced(t => RAGConfig.default.withTracing(t))(_.query("What is the answer?").map(_.size) shouldBe Right(1))
    trace.stageNames shouldBe Seq("rag.embedding", "rag.search")
    trace.root.operation shouldBe "query"
    trace.traceIds should have size 1
  }

  "A traced query inside a caller's TraceScope" should "be a child of the caller's span, in the caller's trace" in {
    val caller = TraceContext.rootFor("agent-run").spanFor("execute_tool rag")
    val trace  = traced(full(new RoutingClient, _))(rag => TraceScope.under(caller)(rag.queryWithAnswer("Q?")))
    trace.root.span.flatMap(_.parent) shouldBe Some(caller)
    trace.traceIds shouldBe Set(caller.traceId)
  }

  it should "keep the caller's sampling flag" in {
    val caller = TraceContext.rootFor("unsampled").withSampled(false)
    val trace  = traced(full(new RoutingClient, _))(rag => TraceScope.under(caller)(rag.query("Q?")))
    trace.events.flatMap(_.span).map(_.context.sampled).toSet shouldBe Set(false)
  }

  "Two traced queries" should "be two traces, also when they run at once" in {
    val sequential = traced(full(new RoutingClient, _)) { rag =>
      rag.queryWithAnswer("first?"); rag.queryWithAnswer("second?")
    }
    sequential.traceIds should have size 2

    given ExecutionContext = ExecutionContext.global
    val concurrent = traced(full(new RoutingClient, _)) { rag =>
      Await.result(Future.sequence(Seq.fill(4)(Future(rag.queryWithAnswer("Q?")))), 30.seconds)
    }
    concurrent.traceIds should have size 4
    // each trace is whole: its root and its five stages
    concurrent.events.groupBy(_.span.get.context.traceId).values.foreach { events =>
      Trace(events).stages should have size 5
      Trace(events).root.operation shouldBe "answer"
    }
  }

  "A traced query whose answer fails" should "place the failure under its stage, and close the query with it" in {
    val trace    = traced(full(new RoutingClient(failAnswer = true), _))(_.queryWithAnswer("Q?").isLeft shouldBe true)
    val generate = trace.stage("rag.generate")
    generate.data("status").str shouldBe "error"
    generate.data("error_type").str shouldBe "NetworkError"
    val errors = trace.events.collect { case e: TraceEvent.ErrorOccurred => e }
    // the model call's own error, under the stage; and the query's span, closed by its error
    errors.map(trace.parentOf) should contain(Some(trace.spanOf(generate)))
    val closing = errors.find(_.span.flatMap(_.parent).isEmpty).getOrElse(fail("the query's span was not emitted"))
    closing.operation shouldBe Some("rag.answer")
    trace.events.collect { case e: TraceEvent.RAGOperationCompleted => e } shouldBe empty
    trace.stages.foreach(s => trace.parentOf(s) shouldBe Some(trace.spanOf(closing)))
    trace.traceIds should have size 1
  }

  "A traced follow-up question" should "condense it in a stage of its own" in {
    val client = new RoutingClient
    val trace = traced(t => full(client, t).withQuestionCondenser(QuestionCondenser.llm(client)))(
      _.queryWithAnswer("And then?", history = Seq(UserMessage("What is the answer?"), AssistantMessage("42")))
    )
    trace.stageNames.head shouldBe "rag.condense"
    trace.usages.find(_.operation == "rag.condense").flatMap(trace.parentOf) shouldBe
      Some(trace.spanOf(trace.stage("rag.condense")))
    trace.traceIds should have size 1
  }

  private object OneChunkIndex extends SearchIndex {
    def principals: PrincipalStore   = throw new UnsupportedOperationException("not used")
    def collections: CollectionStore = throw new UnsupportedOperationException("not used")
    def query(
      auth: UserAuthorization,
      collectionPattern: CollectionPattern,
      queryVector: Array[Float],
      topK: Int,
      additionalFilter: Option[MetadataFilter]
    ): Result[Seq[ScoredRecord]] =
      Right(Seq(ScoredRecord(VectorRecord("c1", queryVector, Some("Allowed: 42."), Map.empty), 1.0)))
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

  private def permissioned(t: Recording): RAGConfig =
    RAGConfig.default
      .withSearchIndex(OneChunkIndex)
      .vectorOnly
      .withLLM(new RoutingClient)
      .withReranking(RerankingStrategy.LLM)
      .withTracing(t)

  "The traced permission queries" should "each be one trace, the embedding placed under the search" in {
    val auth = UserAuthorization.Admin
    val runs: Seq[RAG => Any] = Seq(
      _.queryWithPermissions(auth, CollectionPattern.All, "Q?"),
      _.queryWithPermissionsAndAnswer(auth, CollectionPattern.All, "Q?"),
      _.queryWithPermissionsAndAnswerStreaming(auth, CollectionPattern.All, "Q?")(_ => (), _ => ())
    )
    runs.zip(Seq("query", "answer", "answer")).foreach { case (run, operation) =>
      val trace = traced(permissioned)(rag => run(rag).asInstanceOf[Result[?]].isRight shouldBe true)
      trace.traceIds should have size 1
      trace.root.operation shouldBe operation
      // the permission search embeds as it searches: its embedding stage is the search's child
      val search    = trace.stage("rag.search")
      val embedding = trace.stage("rag.embedding")
      trace.parentOf(embedding) shouldBe Some(trace.spanOf(search))
      trace.parentOf(search) shouldBe Some(trace.spanOf(trace.root))
      trace.embeddings.map(trace.parentOf) shouldBe Seq(Some(trace.spanOf(embedding)))
    }
  }

  "A queryWithAnswerStreaming with a tracer" should "be one trace, with the streamed answer under rag.generate" in {
    val trace = traced(full(new RoutingClient, _))(_.queryWithAnswerStreaming("Q?")(_ => (), _ => ()))
    trace.traceIds should have size 1
    trace.completions.filter(_.streamed).map(trace.parentOf) shouldBe Seq(
      Some(trace.spanOf(trace.stage("rag.generate")))
    )
  }

  "A RAG without a tracer" should "make no spans" in {
    val rag = RAG.buildWithClient(RAGConfig.default, EmbeddingClient(Embeddings)).fold(e => fail(e.message), identity)
    try {
      rag.ingestText("The answer to everything is 42.", "doc1")
      rag.query("Q?").map(_.size) shouldBe Right(1)
      TraceScope.current shouldBe None
    } finally rag.close()
  }
}
