package org.llm4s.trace

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.LoneElement.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable.ArrayBuffer

/**
 * What a tracer declares it wraps, and what usage accounting makes of it (RFC 0011, #3459): [[Tracing.parts]] on
 * llm4s's own wrappers and on a wrapper an application writes, and the delivery of an agent step's completion to
 * each part of a client's tracer - placed and without its usage where the agent's tracer reaches the part, unplaced
 * and with it where it does not, the content marked as the run's either way.
 */
class TracingPartsSpec extends AnyFlatSpec with Matchers {

  /** A backend's tracer: records what it is handed. */
  final private class Recording extends Tracing {
    val seen                                        = ArrayBuffer.empty[TraceEvent]
    def traceEvent(event: TraceEvent): Result[Unit] = { seen += event; Right(()) }
    def completions: Seq[TraceEvent.CompletionReceived] = seen.toSeq.collect { case e: TraceEvent.CompletionReceived =>
      e
    }
    def errors: Seq[TraceEvent.ErrorOccurred]     = seen.toSeq.collect { case e: TraceEvent.ErrorOccurred => e }
    def completion: TraceEvent.CompletionReceived = completions.loneElement
  }

  /** A wrapper an application wrote: forwards each event to all it wraps, and says what it wraps. */
  final private class Declared(wrapped: Tracing*) extends Tracing {
    def traceEvent(event: TraceEvent): Result[Unit] = { wrapped.foreach(_.traceEvent(event)); Right(()) }
    override def parts: Seq[Tracing]                = wrapped
  }

  /** The same wrapper, written before `parts` existed: it says nothing. */
  final private class Undeclared(wrapped: Tracing*) extends Tracing {
    def traceEvent(event: TraceEvent): Result[Unit] = { wrapped.foreach(_.traceEvent(event)); Right(()) }
  }

  private val usage = TokenUsage(10, 5, 15)

  private val answering: LLMClient = new LLMClient {
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(Completion("c1", Instant.EPOCH, ModelName("m"), AssistantMessage("answer")).withUsage(Some(usage)))
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 1000
    def reserveCompletion: Int = 100
  }

  private val failing: LLMClient = new LLMClient {
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Left(org.llm4s.error.SimpleError("no"))
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 1000
    def reserveCompletion: Int = 100
  }

  private val run  = TraceContext.rootFor("run-1")
  private val step = run.spanFor("a1")

  /**
   * One model step of an agent traced to `agent`, through a client traced to `client`: held until the step commits
   * (`committed`) or is released with its run, uncommitted.
   */
  private def modelStep(client: Tracing, agent: Tracing, committed: Boolean, model: LLMClient = answering): Unit = {
    val key = s"parts-${System.nanoTime()}"
    TraceScope.Pending.register(key)
    TraceScope.deferred(step, run, key, agent)(
      TracingLLMClient(model, client).complete(Conversation(Seq(UserMessage("query"))))
    )
    if (committed) TraceScope.Pending.release(key, step.spanId) else TraceScope.Pending.releaseAll(key)
    TraceScope.Pending.deregister(key)
  }

  private def underStep(e: TraceEvent): Boolean = e.span.flatMap(_.parent).contains(step)
  private def underRun(e: TraceEvent): Boolean  = e.span.flatMap(_.parent).contains(run)

  "Tracing.parts" should "be empty for a backend" in {
    new Recording().parts shouldBe empty
    new NoOpTracing().parts shouldBe empty
    new ConsoleTracing().parts shouldBe empty
  }

  it should "name what each of llm4s's wrappers wraps" in {
    val a = new Recording
    val b = new Recording
    TracingComposer.combine(a, b).parts shouldBe Seq(a, b)
    TracingComposer.filter(a)(_ => true).parts shouldBe Seq(a)
    TracingComposer.transform(a)(identity).parts shouldBe Seq(a)
    TraceScrubbing.wrap(a).parts shouldBe Seq(a)
  }

  "Reaching a part" should "follow a wrapper of an application's own that declares its parts, to any depth" in {
    val a = new Recording
    val b = new Recording
    UsageAccounting.reaches(new Declared(a), a) shouldBe true
    UsageAccounting.reaches(new Declared(a), b) shouldBe false
    UsageAccounting.reaches(new Declared(TracingComposer.combine(b, new Declared(a))), a) shouldBe true
    UsageAccounting.reaches(TracingComposer.filter(new Declared(a))(_ => false), a) shouldBe true
  }

  it should "stop at a wrapper that declares nothing" in {
    val a = new Recording
    UsageAccounting.reaches(new Undeclared(a), a) shouldBe false
  }

  it should "end on a tracer that lists itself among its parts" in {
    val a = new Recording
    lazy val loop: Tracing = new Tracing {
      def traceEvent(event: TraceEvent): Result[Unit] = Right(())
      override def parts: Seq[Tracing]                = Seq(loop)
    }
    UsageAccounting.reaches(loop, a) shouldBe false
    // as the client's tracer, it is a tracer nothing reaches
    modelStep(client = loop, agent = a, committed = true)
  }

  "A committed step's completion" should "reach a backend the agent traces to placed, without its usage" in {
    val a = new Recording
    modelStep(client = a, agent = a, committed = true)
    underStep(a.completion) shouldBe true
    a.completion.usage shouldBe None
    a.completion.agentContent shouldBe true
  }

  it should "reach a backend the agent does not trace to unplaced, with its usage, marked as the run's content" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = TracingComposer.combine(a, b), agent = a, committed = true)
    underStep(a.completion) shouldBe true
    a.completion.usage shouldBe None
    b.completion.span shouldBe None
    b.completion.usage shouldBe Some(usage)
    b.completion.agentContent shouldBe true
    // unplaced, it is the event the reached part got in everything else
    b.completion.withUsage(None).withSpan(a.completion.span) shouldBe a.completion
  }

  it should "reach the backend behind the agent's own declared wrapper without its usage" in {
    // the agent traces through a wrapper of its own; the client straight to the backend: one backend, billed once
    val a = new Recording
    modelStep(client = a, agent = new Declared(a), committed = true)
    underStep(a.completion) shouldBe true
    a.completion.usage shouldBe None
  }

  it should "count twice behind an agent's wrapper that declares nothing, unplaced" in {
    // what `parts` is for: undeclared, the wrapper hides that the agent traces to `a` as well
    val a = new Recording
    modelStep(client = a, agent = new Undeclared(a), committed = true)
    a.completion.span shouldBe None
    a.completion.usage shouldBe Some(usage)
    a.completion.agentContent shouldBe true
  }

  "A client's wrapper that declares its parts" should "get the completion placed, without usage, when the agent reaches them all" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = new Declared(a, b), agent = TracingComposer.combine(b, a), committed = true)
    Seq(a, b).foreach { part =>
      underStep(part.completion) shouldBe true
      part.completion.usage shouldBe None
    }
  }

  it should "get it unplaced, with usage, when the agent reaches none" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = new Declared(a, b), agent = new Recording, committed = true)
    Seq(a, b).foreach { part =>
      part.completion.span shouldBe None
      part.completion.usage shouldBe Some(usage)
      part.completion.agentContent shouldBe true
    }
  }

  it should "get it placed, with usage, when the agent reaches only some: counted twice there, never dropped" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = new Declared(a, b), agent = a, committed = true)
    // one event for both: `a`, which has the chat span and its usage, counts the call twice; `b` loses nothing
    Seq(a, b).foreach { part =>
      underStep(part.completion) shouldBe true
      part.completion.usage shouldBe Some(usage)
      part.completion.agentContent shouldBe true
    }
  }

  it should "be told apart from its parts when it is composed by llm4s instead" in {
    // the same two backends under TracingComposer.combine: each treated on its own
    val a = new Recording
    val b = new Recording
    modelStep(client = TracingComposer.combine(a, b), agent = a, committed = true)
    a.completion.usage shouldBe None
    b.completion.usage shouldBe Some(usage)
    b.completion.span shouldBe None
  }

  it should "be followed through its own nesting" in {
    val a      = new Recording
    val b      = new Recording
    val c      = new Recording
    val client = new Declared(TracingComposer.filter(a)(_ => true), new Declared(b))
    modelStep(client, agent = TracingComposer.combine(a, b, c), committed = true)
    Seq(a, b).foreach(_.completion.usage shouldBe None)
  }

  "A client's wrapper that declares nothing" should "get the completion unplaced, with usage" in {
    val a = new Recording
    modelStep(client = new Undeclared(a), agent = a, committed = true)
    a.completion.span shouldBe None
    a.completion.usage shouldBe Some(usage)
    a.completion.agentContent shouldBe true
  }

  it should "get it placed, without usage, when it is the agent's tracer itself" in {
    val a       = new Recording
    val wrapper = new Undeclared(a)
    modelStep(client = wrapper, agent = wrapper, committed = true)
    underStep(a.completion) shouldBe true
    a.completion.usage shouldBe None
  }

  "An uncommitted step's completion" should "be placed under the run, with its usage, where the agent's tracer reaches" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = TracingComposer.combine(a, b), agent = a, committed = false)
    underRun(a.completion) shouldBe true
    a.completion.usage shouldBe Some(usage)
    a.completion.agentContent shouldBe true
  }

  it should "be unplaced, with its usage, on a part the agent's tracer does not reach" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = TracingComposer.combine(a, b), agent = a, committed = false)
    b.completion.span shouldBe None
    b.completion.usage shouldBe Some(usage)
    b.completion.agentContent shouldBe true
  }

  it should "reach a declared wrapper placed when any of its parts has the run's span, unplaced when none has" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = new Declared(a, b), agent = a, committed = false)
    Seq(a, b).foreach(part => underRun(part.completion) shouldBe true)
    val c = new Recording
    modelStep(client = new Declared(c), agent = a, committed = false)
    c.completion.span shouldBe None
    c.completion.usage shouldBe Some(usage)
  }

  "A failed step's error" should "be placed where the agent's tracer reaches, and unplaced where it does not" in {
    val a = new Recording
    val b = new Recording
    modelStep(client = TracingComposer.combine(a, b), agent = a, committed = false, model = failing)
    underRun(a.errors.loneElement) shouldBe true
    b.errors.loneElement.span shouldBe None
  }

  "A completion traced outside any scope" should "not be marked as an agent's content, and reach every part as it is" in {
    val a = new Recording
    val b = new Recording
    TracingLLMClient(answering, new Declared(a, TracingComposer.combine(b)))
      .complete(Conversation(Seq(UserMessage("query"))))
    Seq(a, b).foreach { part =>
      part.completion.agentContent shouldBe false
      part.completion.span shouldBe None
      part.completion.usage shouldBe Some(usage)
    }
  }

  "TraceEvent.agentContent" should "be false unless an emitter sets it, and kept through the setters" in {
    val completion = TraceEvent.CompletionReceived("id", ModelName("m"), 0, "answer")
    completion.agentContent shouldBe false
    completion.withAgentContent(true).withContent("other").withSpan(None).agentContent shouldBe true
    val tool = TraceEvent.ToolExecuted("t", "in", "out", scala.concurrent.duration.Duration.Zero, success = true)
    tool.agentContent shouldBe false
    tool.withAgentContent(true).withOutput("other").agentContent shouldBe true
    (TraceEvent.CustomEvent("x", ujson.Obj()): TraceEvent).agentContent shouldBe false
  }

  it should "be no part of the event's JSON" in {
    val completion = TraceEvent.CompletionReceived("id", ModelName("m"), 0, "answer", Instant.EPOCH)
    completion.withAgentContent(true).toJson shouldBe completion.toJson
    val tool =
      TraceEvent.ToolExecuted("t", "in", "out", scala.concurrent.duration.Duration.Zero, success = true, Instant.EPOCH)
    tool.withAgentContent(true).toJson shouldBe tool.toJson
  }

  it should "survive scrubbing" in {
    val completion = TraceEvent.CompletionReceived("id", ModelName("m"), 0, "answer").withAgentContent(true)
    org.llm4s.security.KnownSecrets.isolated {
      org.llm4s.security.Secret("sk-parts-spec-credential-0123456789"): Unit
      TraceScrubbing.event(completion).agentContent shouldBe true
    }
  }
}
