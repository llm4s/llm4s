package org.llm4s.trace

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.LoneElement

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * [[TraceScope]] and the content hook it gives [[TracingLLMClient]] (#2950): a call made inside a scope is placed in
 * the scope's trace as a child of its span; a call outside one is traced on its own, as before.
 */
class TraceScopeSpec extends AnyFlatSpec with Matchers with LoneElement {

  private class Recording(capture: Boolean = false) extends Tracing {
    val events                                      = new ConcurrentLinkedQueue[TraceEvent]()
    def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }
    override def capturesContent: Boolean           = capture
  }

  private val answering = new LLMClient {
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(Completion("c1", Instant.now(), ModelName("m"), AssistantMessage("hi")))
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 1000
    def reserveCompletion: Int = 100
  }

  private val parent = TraceContext.rootFor("run").spanFor("chat")

  private val billedUsage = TokenUsage(10, 5, 15)
  private val billing = new LLMClient {
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(Completion("c1", Instant.now(), ModelName("m"), AssistantMessage("hi")).withUsage(Some(billedUsage)))
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 1000
    def reserveCompletion: Int = 100
  }

  "TracingLLMClient" should "place a call made inside a TraceScope as a child of the scope's span" in {
    val tracing = new Recording
    TraceScope.under(parent)(TracingLLMClient(answering, tracing).complete(Conversation(Seq(UserMessage("q")))))
    val event = tracing.events.asScala.collect { case e: TraceEvent.CompletionReceived => e }.head
    event.span.flatMap(_.parent) shouldBe Some(parent)
    event.span.map(_.context.traceId) shouldBe Some(parent.traceId)
    event.toJson("trace_id").str shouldBe parent.traceId
  }

  it should "place a failed call under the scope's failure parent" in {
    val tracing = new Recording
    val failing = new LLMClient {
      def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
        Left(org.llm4s.error.SimpleError("down"))
      def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(conversation, options)
      def contextWindow: Int     = 1000
      def reserveCompletion: Int = 100
    }
    val run = TraceContext.rootFor("run")
    TraceScope.under(parent, run, usageAccountedElsewhere = false)(
      TracingLLMClient(failing, tracing).complete(Conversation(Seq(UserMessage("q"))))
    )
    tracing.events.asScala.head.span.flatMap(_.parent) shouldBe Some(run)
  }

  it should "leave the usage off a call only when the scope says another observation reports it" in {
    val usage = TokenUsage(10, 5, 15)
    val billed = new LLMClient {
      def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
        Right(Completion("c1", Instant.now(), ModelName("m"), AssistantMessage("hi")).withUsage(Some(usage)))
      def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(conversation, options)
      def contextWindow: Int     = 1000
      def reserveCompletion: Int = 100
    }
    def usageUnder(scope: (=> Unit) => Unit): Option[TokenUsage] = {
      val tracing = new Recording
      scope(TracingLLMClient(billed, tracing).complete(Conversation(Seq(UserMessage("q")))): Unit)
      tracing.events.asScala.collect { case e: TraceEvent.CompletionReceived => e.usage }.head
    }
    // an agent's model step: its chat span reports the usage
    usageUnder(body => TraceScope.under(parent, parent, usageAccountedElsewhere = true)(body)) shouldBe None
    // a scope of the application's, a tool's own call say: the call keeps its usage
    usageUnder(body => TraceScope.under(parent)(body)) shouldBe Some(usage)
    usageUnder(body => body) shouldBe Some(usage)
  }

  "TraceScope.deferred" should "hold an agent step's completion until its run's tracing releases it" in {
    val usage = TokenUsage(10, 5, 15)
    val billed = new LLMClient {
      def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
        Right(Completion("c1", Instant.now(), ModelName("m"), AssistantMessage("hi")).withUsage(Some(usage)))
      def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(conversation, options)
      def contextWindow: Int     = 1000
      def reserveCompletion: Int = 100
    }
    val run     = TraceContext.rootFor("run-deferred")
    val tracing = new Recording
    TraceScope.Pending.register("run-key")
    def call(span: TraceContext) =
      TraceScope.deferred(span, run, "run-key", tracing)(
        TracingLLMClient(billed, tracing).complete(Conversation(Seq(UserMessage("q"))))
      )
    val committed = run.spanFor("a1")
    val lost      = run.spanFor("a2")
    call(committed)
    call(lost)
    tracing.events shouldBe empty

    TraceScope.Pending.release("run-key", committed.spanId)
    val first = tracing.events.asScala.collect { case e: TraceEvent.CompletionReceived => e }.loneElement
    first.span.flatMap(_.parent) shouldBe Some(committed)
    first.usage shouldBe None // the committed chat span reports it

    TraceScope.Pending.releaseAll("run-key")
    val second = tracing.events.asScala.collect { case e: TraceEvent.CompletionReceived => e }.last
    second.span.flatMap(_.parent) shouldBe Some(run) // its step never committed: under the run, billed here
    second.usage shouldBe Some(usage)
    TraceScope.Pending.deregister("run-key") // nothing left: deregistering traces nothing more
    tracing.events.size shouldBe 2
    TraceScope.Pending.tracks("run-key") shouldBe false
  }

  it should "hold a completion made before the run's tracing registered, for whoever registered the run first (#3459)" in {
    val tracing = new Recording
    val run     = TraceContext.rootFor("run-early")
    val span    = run.spanFor("a1")
    // the agent, before it starts the run: the run's thread may finish a model call before its tracing is built
    TraceScope.Pending.register("run-early")
    TraceScope.deferred(span, run, "run-early", tracing)(
      TracingLLMClient(billing, tracing).complete(Conversation(Seq(UserMessage("q"))))
    )
    tracing.events shouldBe empty
    // the run's tracing attaches, and the agent's registration ends: the tracing's own keeps the completion held
    TraceScope.Pending.register("run-early")
    TraceScope.Pending.deregister("run-early")
    tracing.events shouldBe empty
    TraceScope.Pending.tracks("run-early") shouldBe true
    // the step commits: under its chat span, without the usage that span reports
    TraceScope.Pending.release("run-early", span.spanId)
    val event = tracing.events.asScala.collect { case e: TraceEvent.CompletionReceived => e }.toSeq.loneElement
    event.span.flatMap(_.parent) shouldBe Some(span)
    event.usage shouldBe None
    TraceScope.Pending.deregister("run-early")
    TraceScope.Pending.tracks("run-early") shouldBe false
    tracing.events.size shouldBe 1
  }

  it should "emit what a run holds, uncommitted, when its only registration ends without a tracing (#3459)" in {
    val tracing = new Recording
    val run     = TraceContext.rootFor("run-unstarted")
    TraceScope.Pending.register("run-unstarted")
    TraceScope.deferred(run.spanFor("a1"), run, "run-unstarted", tracing)(
      TracingLLMClient(billing, tracing).complete(Conversation(Seq(UserMessage("q"))))
    )
    tracing.events shouldBe empty
    TraceScope.Pending.deregister("run-unstarted")
    val event = tracing.events.asScala.collect { case e: TraceEvent.CompletionReceived => e }.toSeq.loneElement
    event.span.flatMap(_.parent) shouldBe Some(run)
    event.usage shouldBe Some(billedUsage)
    TraceScope.Pending.tracks("run-unstarted") shouldBe false
    // a registration that was never taken ends nothing
    TraceScope.Pending.deregister("run-unstarted")
    TraceScope.Pending.tracks("run-unstarted") shouldBe false
  }

  it should "hold nothing for a run with no live tracing here: it emits at once, uncommitted, and leaves nothing behind" in {
    val tracing = new Recording
    val run     = TraceContext.rootFor("run-elsewhere")
    TraceScope.deferred(run.spanFor("x"), run, "traced-elsewhere", tracing)(
      TracingLLMClient(answering, tracing).complete(Conversation(Seq(UserMessage("q"))))
    )
    tracing.events.asScala
      .collect { case e: TraceEvent.CompletionReceived => e }
      .loneElement
      .span
      .flatMap(_.parent) shouldBe
      Some(run)
    TraceScope.Pending.tracks("traced-elsewhere") shouldBe false
  }

  it should "trace a completion at once, uncommitted, past the most held for one run" in {
    val tracing = new Recording
    val run     = TraceContext.rootFor("run-full")
    TraceScope.Pending.register("run-full")
    (0 until TraceScope.Pending.MaxPerRun).foreach(i => TraceScope.Pending.hold("run-full", s"s$i", _ => ()))
    TraceScope.deferred(run.spanFor("x"), run, "run-full", tracing)(
      TracingLLMClient(answering, tracing).complete(Conversation(Seq(UserMessage("q"))))
    )
    tracing.events.asScala
      .collect { case e: TraceEvent.CompletionReceived => e }
      .loneElement
      .span
      .flatMap(_.parent) shouldBe
      Some(run)
    TraceScope.Pending.deregister("run-full")
  }

  /** The usage each of `parts` records for one committed agent step whose client traces to `client`. */
  private def committedUsage(client: Tracing, agent: Tracing, parts: Recording*): Seq[Option[TokenUsage]] = {
    val run  = TraceContext.rootFor(s"run-${System.nanoTime()}")
    val key  = run.traceId
    val span = run.spanFor("a1")
    TraceScope.Pending.register(key)
    TraceScope.deferred(span, run, key, agent)(
      TracingLLMClient(billing, client).complete(Conversation(Seq(UserMessage("q"))))
    )
    TraceScope.Pending.release(key, span.spanId)
    TraceScope.Pending.deregister(key)
    parts.map(_.events.asScala.collect { case e: TraceEvent.CompletionReceived => e.usage }.toSeq.loneElement)
  }

  "An agent step's completion" should "keep its usage when the client traces to a tracer the agent does not (#3438)" in {
    val agent  = new Recording
    val client = new Recording
    committedUsage(client, agent, client) shouldBe Seq(Some(billedUsage))
    agent.events shouldBe empty
  }

  it should "be billed once when the client and the agent trace to the same tracer" in {
    val shared = new Recording
    committedUsage(shared, shared, shared) shouldBe Seq(None)
  }

  it should "leave its usage off only the parts of a composed client tracer that the agent's tracer reaches" in {
    val agent = new Recording
    val cost  = new Recording
    committedUsage(TracingComposer.combine(agent, cost), agent, agent, cost) shouldBe Seq(None, Some(billedUsage))
  }

  it should "leave its usage off a client tracer that is one part of the agent's composed tracer" in {
    val otel     = new Recording
    val langfuse = new Recording
    committedUsage(langfuse, TracingComposer.combine(otel, langfuse), langfuse) shouldBe Seq(None)
  }

  it should "see through filters, transforms and scrubbing on either side, and through nothing of the application's" in {
    val filtered = new Recording
    committedUsage(TracingComposer.filter(filtered)(_ => true), TraceScrubbing.wrap(filtered), filtered) shouldBe
      Seq(None)
    val transformed = new Recording
    committedUsage(TracingComposer.transform(transformed)(identity), transformed, transformed) shouldBe Seq(None)
    // a wrapper of the application's own that declares no parts (Tracing.parts) is opaque: what is behind it keeps
    // the usage, as a separate backend's does. TracingPartsSpec has the wrapper that declares them
    val opaque  = new Recording
    val wrapped = new Tracing { def traceEvent(event: TraceEvent): Result[Unit] = opaque.traceEvent(event) }
    committedUsage(opaque, wrapped, opaque) shouldBe Seq(Some(billedUsage))
  }

  it should "reach a part the agent does not trace to unplaced, with its usage, and a reached part without it" in {
    val agent = new Recording
    val cost  = new Recording
    val run   = TraceContext.rootFor("run-placed")
    val span  = run.spanFor("a1")
    TraceScope.Pending.register("run-placed")
    TraceScope.deferred(span, run, "run-placed", agent)(
      TracingLLMClient(billing, TracingComposer.combine(agent, cost)).complete(Conversation(Seq(UserMessage("q"))))
    )
    TraceScope.Pending.release("run-placed", span.spanId)
    TraceScope.Pending.deregister("run-placed")
    val reached = agent.events.asScala.collect { case e: TraceEvent.CompletionReceived => e }.toSeq.loneElement
    reached.usage shouldBe None
    reached.span.flatMap(_.parent) shouldBe Some(span)
    // `cost` never receives the agent's `chat` span: the event is on its own there, and the marker, not the placement,
    // is what withholds the content from a backend that does not capture it (#3459)
    val unreached = cost.events.asScala.collect { case e: TraceEvent.CompletionReceived => e }.toSeq.loneElement
    unreached.usage shouldBe Some(billedUsage)
    unreached.span shouldBe None
    unreached.agentContent shouldBe true
    reached.agentContent shouldBe true
  }

  it should "keep its usage on every part when its step never committed" in {
    val agent = new Recording
    val cost  = new Recording
    val run   = TraceContext.rootFor("run-uncommitted-composed")
    TraceScope.Pending.register("run-uncommitted-composed")
    TraceScope.deferred(run.spanFor("a1"), run, "run-uncommitted-composed", agent)(
      TracingLLMClient(billing, TracingComposer.combine(agent, cost)).complete(Conversation(Seq(UserMessage("q"))))
    )
    TraceScope.Pending.deregister("run-uncommitted-composed")
    Seq(agent, cost).map(
      _.events.asScala.collect { case e: TraceEvent.CompletionReceived => e.usage }.toSeq.loneElement
    ) shouldBe Seq(Some(billedUsage), Some(billedUsage))
  }

  "TraceEvent.CompletionReceived" should "keep its 1.0 apply, with no span, and annotate a placed one's JSON" in {
    val plain = TraceEvent.CompletionReceived(
      "id",
      ModelName("m"),
      0,
      "text",
      Instant.EPOCH,
      None,
      None,
      false,
      None,
      None,
      Seq.empty,
      None,
      None,
      Seq.empty,
      None
    )
    plain.span shouldBe None
    plain.withSpan(TraceSpan(parent.spanFor("c"), Some(parent), Instant.EPOCH)).toJson("parent_span_id").str shouldBe
      parent.spanId
    plain.withSpan(None).span shouldBe None
  }

  "TracingLLMClient" should "trace a call outside any scope on its own, as before" in {
    val tracing = new Recording
    TracingLLMClient(answering, tracing).complete(Conversation(Seq(UserMessage("q"))))
    tracing.events.asScala.head.span shouldBe None
  }

  "TraceScope" should "nest, and restore the previous scope after its body, also when the body throws" in {
    val inner = parent.spanFor("inner")
    TraceScope.current shouldBe None
    TraceScope.under(parent) {
      TraceScope.under(inner)(TraceScope.current shouldBe Some(inner))
      TraceScope.current shouldBe Some(parent)
    }
    an[IllegalStateException] should be thrownBy TraceScope.under(parent)(throw new IllegalStateException("boom"))
    TraceScope.current shouldBe None
  }

  "Tracing.capturesContent" should "be false by default, and true for a composition with any part that captures" in {
    new Recording().capturesContent shouldBe false
    new ConsoleTracing(captureContent = true).capturesContent shouldBe true
    TracingComposer.combine(new Recording(), new Recording(capture = true)).capturesContent shouldBe true
    TracingComposer.combine(new Recording(), new Recording()).capturesContent shouldBe false
    TracingComposer.filter(new Recording(capture = true))(_ => true).capturesContent shouldBe true
    TraceScrubbing.wrap(new Recording(capture = true)).capturesContent shouldBe true
  }

  "TraceEvent.ToolExecuted" should "keep its 1.0 constructor, with no span, and annotate a placed one's JSON" in {
    val plain = TraceEvent.ToolExecuted("t", "in", "out", scala.concurrent.duration.Duration.Zero, true, Instant.EPOCH)
    plain.span shouldBe None
    val placed = plain.withSpan(TraceSpan(parent.spanFor("c"), Some(parent), Instant.EPOCH))
    placed.toJson.render() should include(parent.traceId)
  }
}
