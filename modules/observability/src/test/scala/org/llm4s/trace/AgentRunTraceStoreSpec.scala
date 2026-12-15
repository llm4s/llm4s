package org.llm4s.trace

import org.llm4s.agent.{ Agent, AgentResult }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.llm4s.trace.model.{ Span, SpanKind }
import org.llm4s.trace.store.{ InMemoryTraceStore, TraceQuery }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ macroRW, ReadWriter }

import java.time.Instant

/** How an agent run's spans are read back from a `TraceStore`, as the observability guides show (#3996). */
class AgentRunTraceStoreSpec extends AnyFlatSpec with Matchers {

  private case class EchoResult(echo: String)
  private object EchoResult {
    implicit val rw: ReadWriter[EchoResult] = macroRW
  }

  private def echoTool = ToolBuilder[EchoResult](
    "echo",
    "Echoes the supplied message back",
    Schema.`object`[Map[String, Any]]("Echo parameters").withRequiredField("message", Schema.string("The message"))
  ).withHandler(_.getString("message").map(EchoResult(_))).build().fold(e => fail(e.formatted), identity)

  /** Calls the echo tool once, then answers. */
  private def client: LLMClient = new LLMClient {
    private var calls = 0
    private val usage = Some(TokenUsage(promptTokens = 20, completionTokens = 10, totalTokens = 30))

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      calls += 1
      val message =
        if (calls == 1)
          AssistantMessage(None, Seq(ToolCall(ToolCallId("call-1"), "echo", ujson.Obj("message" -> "hello"))))
        else AssistantMessage("done")
      Right(Completion(s"turn-$calls", Instant.EPOCH, ModelName("test-model"), message, usage = usage))
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 1024
  }

  private def runSpans(store: InMemoryTraceStore, result: AgentResult): List[Span] =
    store
      .queryTraces(TraceQuery.empty)
      .traces
      .map(t => store.getSpans(t.traceId))
      .filter(_.exists(_.attributes.get("run_id").flatMap(_.asString).contains(result.runId.value)))
      .flatten

  "A TraceCollectorTracing on an agent" should "store a run's spans under the run's own trace" in {
    val store  = InMemoryTraceStore()
    val tracer = TraceCollectorTracing(store).getOrElse(fail("tracing init failed"))
    val result = Agent
      .builder("assistant", client)
      .withTools(ToolRegistry.of(Seq(echoTool)).toOption.get)
      .withTracing(tracer)
      .build()
      .flatMap(_.run("Echo hello"))
      .fold(e => fail(e.message), identity)

    store.getSpans(tracer.traceId) shouldBe empty

    val spans = runSpans(store, result)
    spans.map(_.traceId).distinct should have size 1

    val toolTasks = spans.filter { s =>
      s.name == "custom:graph.task_completed" &&
      s.attributes.get("nodeId").flatMap(_.asString).exists(_.endsWith("/call-tool"))
    }
    toolTasks should have size 1

    spans.count(_.name == "custom:agent.model_call_completed") shouldBe 2
    spans
      .filter(_.name == "token_usage_recorded")
      .flatMap(_.attributes.get("prompt_tokens").flatMap(_.asLong))
      .sum shouldBe 40L
    // an agent run records its model calls as the spans above, not as `LlmCall` spans
    spans.filter(_.kind == SpanKind.LlmCall) shouldBe empty
  }
}
