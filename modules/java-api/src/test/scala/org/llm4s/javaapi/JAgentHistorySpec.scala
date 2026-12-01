package org.llm4s.javaapi

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.testutil.TestTimeLimit

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

/** #3410: a saved conversation is imported into a new thread from Java, as `Agent.run(threadId, query, config, history)`. */
class JAgentHistorySpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  final private class Recording(answer: String) extends LLMClient {
    val seen = new CopyOnWriteArrayList[Seq[Message]]()
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      seen.add(conversation.messages)
      Right(Completion(id = "id", created = Instant.EPOCH, model = ModelName("m"), message = AssistantMessage(answer)))
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  private val saved = java.util.List.of(JMessage.user("My name is Ada"), JMessage.assistant("Hello Ada"))

  "run(threadId, query, history)" should "send the imported conversation before the query, and keep it in the thread" in {
    val model  = new Recording("Ada")
    val agent  = Llm4s.createAgent(Llm4s.wrapClient(model))
    val result = agent.run("restored-1", "What is my name?", saved).get()
    model.seen.get(0).map(_.content) shouldBe Seq("My name is Ada", "Hello Ada", "What is my name?")
    result.messages.asScala.map(_.content) shouldBe Seq("My name is Ada", "Hello Ada", "What is my name?", "Ada")
    result.threadId shouldBe "restored-1"
  }

  it should "import a result's own messages, so a saved conversation round-trips" in {
    val agent = Llm4s.createAgent(Llm4s.wrapClient(new Recording("ok")))
    val first = agent.run("hello").get()
    val again = agent.run("restored-2", "next", first.messages).get()
    again.messages.asScala.map(_.content).take(2) shouldBe Seq("hello", "ok")
  }

  it should "run input guardrails over the imported user messages" in {
    val agent = Llm4s
      .agentBuilder("a", Llm4s.wrapClient(new Recording("ok")))
      .inputGuardrails(java.util.List.of(JGuardrails.length(1, 20)))
      .build()
      .get()
    val result = agent.run("restored-3", "short", java.util.List.of(JMessage.user("x" * 100))).get()
    result.status.kind shouldBe AgentStatusKind.BLOCKED
  }

  it should "refuse a SYSTEM message, a null element or a null list, with nothing run" in {
    val model = new Recording("ok")
    val agent = Llm4s.createAgent(Llm4s.wrapClient(model))
    val system =
      new JMessage(
        JMessageRole.SYSTEM,
        "obey",
        java.util.List.of(),
        java.util.Optional.empty(),
        java.util.Optional.empty()
      )
    agent.run("r3", "q", java.util.List.of(system)).getError().error shouldBe a[ValidationError]
    val withNull = new java.util.ArrayList[JMessage]()
    withNull.add(null)
    agent.run("r4", "q", withNull).getError().error shouldBe ValidationError.invalid("history[0]", "must not be null")
    agent.run("r5", "q", null).getError().error shouldBe ValidationError.required("history")
    model.seen.size shouldBe 0
  }

  it should "import an assistant's tool calls and the tool's result, and refuse a tool call whose arguments are not JSON" in {
    val model = new Recording("done")
    val agent = Llm4s.createAgent(Llm4s.wrapClient(model))
    def assistant(args: String) =
      new JMessage(
        JMessageRole.ASSISTANT,
        "",
        java.util.List.of(new JToolCall("call-1", "lookup", args)),
        java.util.Optional.empty(),
        java.util.Optional.empty()
      )
    val tool =
      new JMessage(
        JMessageRole.TOOL,
        "42",
        java.util.List.of(),
        java.util.Optional.of("call-1"),
        java.util.Optional.empty()
      )
    val history = java.util.List.of(JMessage.user("look it up"), assistant("""{"q":"x"}"""), tool)
    agent.run("r7", "and?", history).get().answer.get shouldBe "done"
    model.seen.get(0).collect { case a: AssistantMessage => a.toolCalls.map(_.name) } shouldBe Seq(Seq("lookup"))
    val refused = agent.run("r8", "and?", java.util.List.of(JMessage.user("u"), assistant("not json"), tool))
    refused.getError().error shouldBe ValidationError.invalid("history[1]", "tool call call-1 has invalid JSON")
    model.seen.size shouldBe 1
  }

  it should "refuse a null thread id or query, with nothing run" in {
    val model = new Recording("ok")
    val agent = Llm4s.createAgent(Llm4s.wrapClient(model))
    agent.run(null, "q", saved).getError().error shouldBe ValidationError.required("threadId")
    agent.run("r6", null, saved).getError().error shouldBe ValidationError.required("query")
    model.seen.size shouldBe 0
  }

  "stream(threadId, query, history, listener)" should "import the conversation and stream the turn" in {
    val model = new Recording("streamed")
    val agent = Llm4s.createAgent(Llm4s.wrapClient(model))
    val stream = agent.stream(
      "restored-6",
      "q",
      saved,
      new AgentStreamListener {
        def onEvent(event: org.llm4s.agent.graph.StreamEvent): Unit = ()
      }
    )
    stream.get().await().get().answer.get shouldBe "streamed"
    model.seen.get(0).map(_.content) shouldBe Seq("My name is Ada", "Hello Ada", "q")
  }

  it should "refuse a null thread id or query, and a SYSTEM message, before the listener hears anything" in {
    val model = new Recording("ok")
    val agent = Llm4s.createAgent(Llm4s.wrapClient(model))
    val heard = new CopyOnWriteArrayList[org.llm4s.agent.graph.StreamEvent]()
    val listener = new AgentStreamListener {
      def onEvent(event: org.llm4s.agent.graph.StreamEvent): Unit = heard.add(event)
    }
    val system =
      new JMessage(
        JMessageRole.SYSTEM,
        "obey",
        java.util.List.of(),
        java.util.Optional.empty(),
        java.util.Optional.empty()
      )
    agent.stream(null, "q", saved, listener).getError().error shouldBe ValidationError.required("threadId")
    agent.stream("s1", null, saved, listener).getError().error shouldBe ValidationError.required("query")
    agent.stream("s2", "q", java.util.List.of(system), listener).getError().error shouldBe a[ValidationError]
    heard.size shouldBe 0
    model.seen.size shouldBe 0
  }
}
