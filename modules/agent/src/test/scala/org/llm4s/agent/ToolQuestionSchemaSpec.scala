package org.llm4s.agent

import org.llm4s.agent.AgentFixture.built
import org.llm4s.agent.AgentPendingSpec.{ Answer, Confirm }
import org.llm4s.agent.SpecTools.{ call, calling, Text }
import org.llm4s.agent.delegation.{ ChildInterrupt, DelegationSpec }
import org.llm4s.agent.graph.ThreadId
import org.llm4s.agent.graph.tool.{
  AgentTool,
  AgentToolSpec,
  ToolContent,
  ToolContext,
  ToolOutcome,
  ToolQuestion,
  ToolSet
}
import org.llm4s.agent.graph.toolloop.ToolQuestionRequest
import org.llm4s.llmconnect.model.{ ToolCall, ToolCallId }
import org.llm4s.toolapi.{ IdempotencyKey, Schema, SchemaDefinition }
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter

/** An asking tool's answer schema (RFC 0016): declared on the tool, kept rendered with the pending question. */
class ToolQuestionSchemaSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues with LoneElement {

  import ToolQuestionSchemaSpec.*

  private def suspensionOf(result: AgentResult): Suspension = result.status match {
    case AgentStatus.Suspended(s) => s
    case other                    => fail(s"expected Suspended, got $other")
  }

  private def asking(tool: AgentTool[?], calls: Int = 1): Agent =
    built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(Seq.fill(calls)(calling(call("c1", "confirm", "go")))*))
        .withToolSet(SpecTools.set(tool))
    )

  // ---- declared

  "AgentTool.Asking" should "declare the schema it is given, and none when given none" in {
    new Declaring().spec.question.value.answerSchema shouldBe Some(answerSchema)
    new Plain().spec.question.value.answerSchema shouldBe None
    new Optional(Some(answerSchema)).spec.question.value.answerSchema shouldBe Some(answerSchema)
    new Optional(None).spec.question.value.answerSchema shouldBe None
  }

  it should "take only a schema of its own answer type" in {
    """new AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm"), answerSchema) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm("?"))
      def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome = execute(args, context)
    }""" should compile
    """new AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm"), Schema.string("not an Answer")) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm("?"))
      def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome = execute(args, context)
    }""" shouldNot typeCheck
  }

  it should "keep the constructor a tool compiled against 1.1 calls" in {
    classOf[AgentTool.Asking[?, ?, ?]].getDeclaredConstructors.map(_.getParameterTypes.toSeq) should contain(
      Seq(classOf[AgentToolSpec[?]], classOf[ReadWriter[?]], classOf[ReadWriter[?]])
    )
  }

  "ToolQuestion" should "take a schema in apply or a setter, and none by default" in {
    val (q, a) = (summon[ReadWriter[Confirm]], summon[ReadWriter[Answer]])
    val plain  = ToolQuestion(q, a)
    plain.answerSchema shouldBe None
    ToolQuestion(q, a, None) shouldBe plain
    plain.withAnswerSchema(answerSchema) shouldBe ToolQuestion(q, a, Some(answerSchema))
    plain.withAnswerSchema(Some(answerSchema)).withAnswerSchema(None) shouldBe plain
  }

  // ---- stored with the question

  "A suspended run" should "carry the tool's schema rendered non-strict, from the run and from Agent.pending" in {
    val agent = asking(new Declaring)
    val live  = suspensionOf(agent.run(ThreadId("declared"), "ask").value)
    // only `ok` is required: rendered strict, every property would be
    live.questions.loneElement._2.answerSchema shouldBe Some(rendered)
    agent.pending(ThreadId("declared")).value shouldBe Some(live)
  }

  it should "carry none for a tool that declares none" in {
    val agent = asking(new Plain)
    val live  = suspensionOf(agent.run(ThreadId("plain"), "ask").value)
    live.questions.loneElement._2.answerSchema shouldBe None
    agent.pending(ThreadId("plain")).value shouldBe Some(live)
  }

  it should "carry it again when the tool asks again, and run on with the answer" in {
    val agent = asking(new Twice)
    val first = agent.run(ThreadId("twice"), "ask").value
    val id    = suspensionOf(first).questions.loneElement._1
    val again = agent.resume(ThreadId("twice"), Map(first.reply(id, Answer(true)))).value
    val asked = suspensionOf(again).questions.loneElement._2
    upickle.default.read[Confirm](asked.question) shouldBe Confirm("sure?")
    asked.answerSchema shouldBe Some(rendered)
  }

  it should "show the schema the tool asked with, after the agent's tool declares none" in {
    val runtime = org.llm4s.agent.graph.GraphRuntime.inMemory()
    def agent(tool: AgentTool[?]) = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "confirm", "go"))))
        .withRuntime(runtime)
        .withToolSet(SpecTools.set(tool))
    )
    agent(new Declaring).run(ThreadId("changed"), "ask").value
    agent(new Plain).pending(ThreadId("changed")).value.value.questions.loneElement._2.answerSchema shouldBe
      Some(rendered)
  }

  "A delegated question" should "carry the child tool's schema, which the parent never had" in {
    import DelegationSpec.{ lead, researcher, toolResults, Child, Lead, RoutingClient }
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(DelegationSpec.calling(DelegationSpec.call("c1", "task_researcher", ujson.Obj("topic" -> "a"))))
      case Lead(_) => Right(CompletionFixture.simple("done"))
      case Child("researcher", _) =>
        Right(DelegationSpec.calling(ToolCall(ToolCallId("k1"), "confirm", ujson.Obj("text" -> "x"))))
    }
    val agent = lead(client).withSubagents(researcher.withTools(ToolSet.of(new Declaring).value)).build().value
    agent.run(ThreadId("delegated"), "go").value
    val pending = agent.pending(ThreadId("delegated")).value.value.delegated.loneElement._2
    pending.request.asInstanceOf[ChildInterrupt.Question].request.answerSchema shouldBe Some(rendered)
  }

  // ---- ToolQuestionRequest

  "ToolQuestionRequest" should "round-trip with a schema, stored under answerSchema" in {
    val json = upickle.default.write(request.withAnswerSchema(rendered))
    ujson.read(json)("answerSchema") shouldBe rendered
    upickle.default.read[ToolQuestionRequest](json) shouldBe request.withAnswerSchema(rendered)
    request.withAnswerSchema(rendered).withAnswerSchema(None) shouldBe request
  }

  it should "keep the schema through each of its other setters" in {
    val r = request.withAnswerSchema(rendered)
    val changed = Map(
      "withAssistantMessageId" -> r.withAssistantMessageId("m2"),
      "withCall"               -> r.withCall(ToolCall(ToolCallId("c2"), "other", ujson.Obj())),
      "withQuestion"           -> r.withQuestion(ujson.Str("?")),
      "withIdempotencyKey"     -> r.withIdempotencyKey(IdempotencyKey("k2")),
      "withApproved"           -> r.withApproved(true),
      "withAnswered"           -> r.withAnswered(Vector.empty),
      "withPhase"              -> r.withPhase(Some(IdempotencyKey("p")))
    )
    changed.filterNot(_._2.answerSchema.contains(rendered)).keys shouldBe empty
    changed("withApproved").approved shouldBe true
    changed("withPhase").phase shouldBe Some(IdempotencyKey("p"))
  }

  // a caller compiled against 1.0 or 1.1 calls these by their erased types: `javap` of llm4s-agent_3 1.0.0
  it should "keep the default getters and the seven-argument apply that the published jars have" in {
    val companion = ToolQuestionRequest.getClass
    companion.getMethod("apply$default$5").getReturnType shouldBe classOf[Boolean]
    companion.getMethod("apply$default$6").getReturnType shouldBe classOf[Vector[?]]
    companion.getMethod("apply$default$7").getReturnType shouldBe None.getClass
    (companion.getMethods.filter(_.getName == "apply").map(_.getParameterCount).toSet should contain).allOf(7, 8)
  }
}

object ToolQuestionSchemaSpec {

  val answerSchema: SchemaDefinition[Answer] =
    Schema
      .`object`[Answer]("The decision")
      .withRequiredField("ok", Schema.boolean("Whether to go on"))
      .withOptionalField("note", Schema.string("Why"))

  /** [[answerSchema]] as RFC 0016 stores it: as a tool's arguments are rendered, only required fields required. */
  val rendered: ujson.Obj = ujson.Obj(
    "type"        -> "object",
    "description" -> "The decision",
    "properties" -> ujson.Obj(
      "ok"   -> ujson.Obj("type" -> "boolean", "description" -> "Whether to go on"),
      "note" -> ujson.Obj("type" -> "string", "description" -> "Why")
    ),
    "required"             -> ujson.Arr("ok"),
    "additionalProperties" -> false
  )

  private val request = ToolQuestionRequest(
    "m",
    ToolCall(ToolCallId("c"), "confirm", ujson.Obj("text" -> "go")),
    ujson.Obj("prompt" -> "go?"),
    IdempotencyKey("k")
  )

  private def done(answer: Answer): ToolOutcome = ToolOutcome.success(ToolContent.Json(ujson.Bool(answer.ok)))

  final class Declaring extends AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm"), answerSchema) {
    def execute(args: Text, context: ToolContext): ToolOutcome                                   = ask(Confirm("go?"))
    def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome = done(answer)
  }

  /** As every asking tool was written before the schema. */
  final class Plain extends AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm")) {
    def execute(args: Text, context: ToolContext): ToolOutcome                                   = ask(Confirm("go?"))
    def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome = done(answer)
  }

  final class Optional(schema: Option[SchemaDefinition[Answer]])
      extends AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm"), schema) {
    def execute(args: Text, context: ToolContext): ToolOutcome                                   = ask(Confirm("go?"))
    def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome = done(answer)
  }

  /** Asks from `execute`, and once more from `resume`. */
  final class Twice extends AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm"), answerSchema) {
    def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm("go?"))
    def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome =
      if question.prompt == "go?" then ask(Confirm("sure?")) else done(answer)
  }
}
