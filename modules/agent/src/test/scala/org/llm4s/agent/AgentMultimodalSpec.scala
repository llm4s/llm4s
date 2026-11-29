package org.llm4s.agent

import org.llm4s.agent.AgentFixture._
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.{ RunConfig, ThreadId }
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.agent.graph.toolloop.AgentInput
import org.llm4s.error.{ UnsupportedContentPartError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI

/** Media on a text-only provider's tool results (#3141), and an image from the user on an existing thread (#3153). */
class AgentMultimodalSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def part[A](built: Result[A]): A = built.fold(e => fail(e.message), identity)

  private val chart = part(
    ContentPart.image(MediaSource.Url(URI.create("https://example.com/chart.png")), MediaType.Png)
  )

  /**
   * A provider whose tool results take text only, as OpenAI's and Gemini's do: a tool message with media is refused
   * before anything is sent, as `PartEncoding.check` refuses it. Otherwise `delegate` answers.
   */
  final private class TextOnlyToolResults(delegate: ScriptedLLMClient) extends LLMClient {
    var refused = 0
    private def check(conversation: Conversation): Result[Unit] =
      conversation.messages
        .collectFirst {
          case t: ToolMessage if t.parts.exists(ContentPart.isMedia) =>
            refused += 1
            UnsupportedContentPartError(ProviderId("textonly"), "image (url, image/png)", "tool")
        }
        .toLeft(())
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      check(conversation).flatMap(_ => delegate.complete(conversation, options))
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = check(conversation).flatMap(_ => delegate.streamComplete(conversation, options)(onChunk))
    override def contextWindow: Int     = delegate.contextWindow
    override def reserveCompletion: Int = delegate.reserveCompletion
  }

  "A tool's image on a provider whose tool results are text only" should "reach the model as a user turn, and not wedge the thread (#3141)" in {
    val tool = SpecTools.tool("render")((_, _) =>
      ToolOutcome.success(ToolContent.Parts(Vector(ContentPart.Text("Here is the chart."), chart)))
    )
    val scripted = ScriptedLLMClient.of(
      calling(call("c1", "render")),
      CompletionFixture.simple("done"),
      CompletionFixture.simple("again")
    )
    val client = new TextOnlyToolResults(scripted)
    val agent  = built(Agent.builder("assistant", client).withToolSet(SpecTools.set(tool)))

    agent.run(ThreadId("wedge"), "draw it").value.answer shouldBe Some("done")
    client.refused shouldBe 1
    val sent = scripted.sent(1)
    val tm   = sent.collect { case t: ToolMessage => t }.head
    tm.parts.forall(_.isInstanceOf[ContentPart.Text]) shouldBe true
    tm.content should include("Here is the chart.")
    tm.content should include("attached in the next user message")
    val lifted = sent.last.asInstanceOf[UserMessage]
    lifted.parts.last shouldBe chart
    lifted.content should include("tool call c1")

    // the stored thread keeps the tool's image where it was, and the next turn on it works
    agent.run(ThreadId("wedge"), "and now?").value.answer shouldBe Some("again")
  }

  "A user message with an image" should "be stored and sent after its text, on an existing thread (#3153)" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("hello"), CompletionFixture.simple("a chart"))
    val agent  = built(Agent.builder("assistant", client))
    agent.run(ThreadId("photo"), "hi").value.answer shouldBe Some("hello")

    val result = agent.run(ThreadId("photo"), UserMessage(Vector(ContentPart.Text("What is this?"), chart))).value
    result.answer shouldBe Some("a chart")
    val sentUser = client.sent(1).collect { case u: UserMessage => u }.last
    sentUser.parts shouldBe Vector(ContentPart.Text("What is this?"), chart)
    result.messages.collect { case u: UserMessage => u }.last.parts shouldBe Vector(
      ContentPart.Text("What is this?"),
      chart
    )
  }

  it should "refuse a message with no text, which admission and the guardrails need" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("unused"))
    val agent  = built(Agent.builder("assistant", client))
    agent.run(ThreadId("media-only"), UserMessage(Vector(chart))).left.value shouldBe a[ValidationError]
    agent
      .run(ThreadId("blank"), UserMessage(Vector(ContentPart.Text(" "), chart)))
      .left
      .value shouldBe a[ValidationError]
    client.callCount shouldBe 0
  }

  "AgentInput's stored JSON" should "be unchanged for a text-only turn" in {
    // pinned against the code before #3153: no `media` key when there is none
    upickle.default.write(AgentInput("q")) shouldBe """{"query":"q"}"""
    AgentInput.fromMessage(UserMessage(Vector(ContentPart.Text("a"), chart, ContentPart.Text("b")))).media shouldBe
      Vector(chart)
  }

  "A multimodal turn handed off to an agent whose admission rewrites the query" should "keep the image, for the specialist and the thread" in {
    import org.llm4s.agent.guardrails.InputGuardrail
    val redact: InputGuardrail = new InputGuardrail {
      val name: String                            = "Redact"
      def validate(value: String): Result[String] = Right(value.replace("4111", "[card]"))
    }
    val root = ScriptedLLMClient.of(
      CompletionFixture.withMessage(
        AssistantMessage(
          None,
          Seq(ToolCall(ToolCallId("call_h"), "handoff_to_specialist", ujson.Obj("reason" -> "specialist")))
        )
      )
    )
    val specialist = ScriptedLLMClient.of(CompletionFixture.simple("a chart"))
    val agent = built(
      Agent
        .builder("triage", root)
        .withHandoffs(Handoff.to("specialist", Agent.builder("specialist", specialist).withInputGuardrails(redact)))
    )
    val result = agent
      .run(ThreadId("handoff-media"), UserMessage(Vector(ContentPart.Text("card 4111, see this"), chart)), RunConfig())
      .value
    result.answer shouldBe Some("a chart")
    val sent = specialist.sent.head.collect { case u: UserMessage => u }.head
    sent.parts shouldBe Vector(ContentPart.Text("card [card], see this"), chart)
    result.messages.collect { case u: UserMessage => u }.head.parts shouldBe sent.parts
  }
}
