package org.llm4s.trace

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * [[TraceScope]] and the content hook it gives [[TracingLLMClient]] (#2950): a call made inside a scope is placed in
 * the scope's trace as a child of its span; a call outside one is traced on its own, as before.
 */
class TraceScopeSpec extends AnyFlatSpec with Matchers {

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

  it should "trace a call outside any scope on its own, as before" in {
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
