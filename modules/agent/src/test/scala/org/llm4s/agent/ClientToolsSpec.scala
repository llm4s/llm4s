package org.llm4s.agent

import org.llm4s.agent.AgentFixture.built
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.events.{ AgentEvents, ToolExecutionOutcome }
import org.llm4s.agent.graph.{ InterruptId, RunConfig, StreamEvent, ThreadId }
import org.llm4s.agent.graph.middleware.{ AgentMiddleware, ApprovalMiddleware, MiddlewareId, ToolCallRequest }
import org.llm4s.agent.graph.tool.*
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*

/** Client tools (RFC 0017, slice C1): a run's caller declares them, the model calls them, the caller runs them. */
class ClientToolsSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement {

  import ClientToolsSpec.*

  private def suspensionOf(result: AgentResult): Suspension = result.status match {
    case AgentStatus.Suspended(s) => s
    case other                    => fail(s"expected Suspended, got $other")
  }

  private def supporting(client: ScriptedLLMClient): AgentBuilder =
    Agent.builder("assistant", client).withClientToolSupport()

  /** The `tool` messages of the last request the model was sent, by call id. */
  private def results(client: ScriptedLLMClient): Map[String, String] =
    client.sent.last.collect { case t: ToolMessage => t.toolCallId.asString -> t.content }.toMap

  private def offered(client: ScriptedLLMClient, request: Int): Vector[String] =
    client.calls(request)._2.tools.map(_.name).toVector

  // ---- the types

  "ClientToolSpec.of" should "refuse a bad name and a root that is not an object, and read no schema as an object" in {
    ClientToolSpec.of("bad name", "d", ujson.Obj()).left.value shouldBe a[ValidationError]
    ClientToolSpec.of("a" * 65, "d", ujson.Obj()).left.value shouldBe a[ValidationError]
    ClientToolSpec.of("ok", "d", ujson.Obj("type" -> "array")).left.value shouldBe a[ValidationError]
    ClientToolSpec.of("ok", "d", ujson.Obj("properties" -> ujson.Obj())).left.value shouldBe a[ValidationError]
    ClientToolSpec.of("ok", "d", ujson.Obj()).value.parameters shouldBe ujson.Obj("type" -> "object")
  }

  it should "refuse what a client sends without repeating it whole, or overflowing on it" in {
    ClientToolSpec.of("x" * 1000000, "d", ujson.Obj()).left.value.message.length should be < 300
    val deep = (1 to 20000).foldLeft(ujson.Obj("type" -> "object"))((inner, _) =>
      ujson.Obj("type" -> "object", "properties" -> ujson.Obj("p" -> inner))
    )
    ClientToolSpec.of("deep", "d", deep).left.value.message should include("nested deeper")
  }

  it should "keep its own copy of the schema" in {
    val mine = ujson.Obj("type" -> "object")
    val spec = ClientToolSpec.of("ok", "d", mine).value
    mine("type") = "array"
    spec.parameters shouldBe ujson.Obj("type" -> "object")
  }

  "ClientToolResult" should "be stored as content and, only when the call failed, error" in {
    val ok = ClientToolResult(ToolContent.Json(ujson.Str("blue")))
    upickle.default.writeJs(ok).obj.keySet shouldBe Set("content")
    upickle.default.read[ClientToolResult](upickle.default.write(ok)) shouldBe ok
    val failed = ok.withError("denied")
    upickle.default.writeJs(failed).obj("error") shouldBe ujson.Str("denied")
    upickle.default.read[ClientToolResult](upickle.default.write(failed)) shouldBe failed
    failed.withError(None) shouldBe ok
  }

  it should "keep the JSON a client sends and a checkpoint stores (RFC 0017, Wire formats)" in {
    val parts = ToolContent.Parts(Vector(ContentPart.Text("blue")))
    for (result, json) <- Seq(
        ClientToolResult(ToolContent.Json(ujson.Str("blue"))) ->
          """{"content":{"$type":"Json","value":"blue"}}""",
        ClientToolResult(ToolContent.Json(ujson.Obj("hex" -> "#00f")), Some("denied")) ->
          """{"content":{"$type":"Json","value":{"hex":"#00f"}},"error":"denied"}""",
        ClientToolResult(parts) ->
          """{"content":{"$type":"Parts","parts":[{"type":"text","text":"blue"}]}}"""
      )
    do
      ujson.read(upickle.default.write(result)) shouldBe ujson.read(json)
      upickle.default.read[ClientToolResult](json) shouldBe result
  }

  // ---- offered, called, answered

  "A run with client tools" should "offer them after the agent's own, suspend on a call, and go on with its result" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
    val agent  = built(supporting(client).withToolSet(SpecTools.set(echo)))
    val thread = ThreadId("client")
    val first  = agent.withClientTools(Vector(pick)).run(thread, "go").value
    offered(client, 0) shouldBe Vector("echo", "pick_color")

    val s = suspensionOf(first)
    s.questions shouldBe empty
    val (id, request) = s.clientCalls.loneElement
    request.call shouldBe pickCall("c1", "red")
    request.question shouldBe ujson.Obj("clientTool" -> "pick_color")
    agent.pending(thread).value shouldBe Some(s)

    // the request that brings the result need not repeat the tool
    val done = agent.resume(thread, Map(first.reply(id, result("blue")))).value
    done.answer shouldBe Some("done")
    results(client) shouldBe Map("c1" -> "blue")
    offered(client, 1) shouldBe Vector("echo")
  }

  it should "give the model the error and then the content of a failed call" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("sorry"))
    val agent  = built(supporting(client)).withClientTools(Vector(pick))
    val first  = agent.run(ThreadId("failed"), "go").value
    val id     = suspensionOf(first).clientCalls.loneElement._1
    agent.resume(ThreadId("failed"), Map(first.reply(id, result("no picker").withError("denied")))).value
    val text = results(client)("c1")
    text should include("denied")
    text.indexOf("denied") should be < text.indexOf("no picker")
  }

  it should "name the tool in its durable events, also when the resume does not repeat it" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
    val agent  = built(supporting(client))
    val seen   = new CopyOnWriteArrayList[StreamEvent]()
    val thread = ThreadId("events")
    val parked = agent.withClientTools(Vector(pick)).stream(thread, "go")(seen.add(_): Unit).flatMap(_.await()).value
    val id     = suspensionOf(parked).clientCalls.loneElement._1
    agent.streamResume(thread, Map(parked.reply(id, result("blue"))))(seen.add(_): Unit).flatMap(_.await()).value
    seen.asScala.toVector.collect { case AgentEvents.ToolExecuted(t) => t.tool -> t.outcome } shouldBe
      Vector("pick_color" -> ToolExecutionOutcome.Asked, "pick_color" -> ToolExecutionOutcome.Succeeded)
  }

  it should "check a call's arguments against the client's schema, and suspend on none that fail" in {
    val client = ScriptedLLMClient.of(
      calling(ToolCall(ToolCallId("c1"), "pick_color", ujson.Obj("current" -> 7))),
      CompletionFixture.simple("my mistake")
    )
    val agent = built(supporting(client)).withClientTools(Vector(pick))
    agent.run(ThreadId("invalid"), "go").value.answer shouldBe Some("my mistake")
    results(client)("c1") should include("Invalid arguments for 'pick_color'")
  }

  it should "run a server tool of the same batch, and take two clients' results one resume at a time" in {
    val client = ScriptedLLMClient.of(
      calling(pickCall("c1", "red"), call("c2", "echo", "hi"), pickCall("c3", "green")),
      CompletionFixture.simple("done")
    )
    val agent  = built(supporting(client).withToolSet(SpecTools.set(echo))).withClientTools(Vector(pick))
    val thread = ThreadId("two")
    val first  = agent.run(thread, "go").value
    val byCall = suspensionOf(first).clientCalls.map((id, r) => r.call.id.asString -> id).toMap
    byCall.keySet shouldBe Set("c1", "c3")

    val second = agent.resume(thread, Map(first.reply(byCall("c3"), result("lime")))).value
    suspensionOf(second).clientCalls.loneElement._2.call.id shouldBe ToolCallId("c1")
    client.callCount shouldBe 1 // the model waits for every result

    agent.resume(thread, Map(second.reply(byCall("c1"), result("pink")))).value.answer shouldBe Some("done")
    results(client) shouldBe Map("c1" -> "pink", "c2" -> "hi", "c3" -> "lime")
  }

  it should "let an approval hold a client call, and send it on with the arguments approved" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
    val agent =
      built(supporting(client).withMiddleware(new ApprovalMiddleware(_ => Some("review"))))
        .withClientTools(Vector(pick))
    val thread = ThreadId("approval")
    val first  = agent.run(thread, "go").value
    suspensionOf(first).clientCalls shouldBe empty
    val approval = suspensionOf(first).approvals.loneElement._1

    val second        = agent.resume(thread, Map(first.edit(approval, ujson.Obj("current" -> "teal")))).value
    val (id, request) = suspensionOf(second).clientCalls.loneElement
    request.call.arguments shouldBe ujson.Obj("current" -> "teal")
    agent.resume(thread, Map(second.reply(id, result("blue")))).value.answer shouldBe Some("done")
  }

  it should "take a review from a request that does not repeat the tool: an approval, a rejection, a middleware's answer" in {
    val approving = new ApprovalMiddleware(_ => Some("review"))
    def held(name: String, middleware: AgentMiddleware) = {
      val client = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
      val plain  = built(supporting(client).withMiddleware(middleware))
      (client, plain, plain.withClientTools(Vector(pick)).run(ThreadId(name), "go").value)
    }
    val (client, reviewer, first) = held("approved", approving)
    val ok                        = first.approve(suspensionOf(first).approvals.loneElement._1)
    val sent                      = reviewer.resume(ThreadId("approved"), Map(ok)).value
    val (id, request)             = suspensionOf(sent).clientCalls.loneElement
    request.call shouldBe pickCall("c1", "red")
    reviewer.resume(ThreadId("approved"), Map(sent.reply(id, result("blue")))).value.answer shouldBe Some("done")
    results(client) shouldBe Map("c1" -> "blue")

    val (_, refusing, second) = held("rejected", approving)
    val seen                  = new CopyOnWriteArrayList[StreamEvent]()
    val no                    = second.reject(suspensionOf(second).approvals.loneElement._1, "no")
    refusing.streamResume(ThreadId("rejected"), Map(no))(seen.add(_): Unit).flatMap(_.await()).value
    seen.asScala.toVector.collect { case AgentEvents.ToolExecuted(t) => t.tool -> t.outcome } shouldBe
      Vector("pick_color" -> ToolExecutionOutcome.Rejected)

    val (_, answering, third) = held("asked", new AgentPendingSpec.EnvGate)
    val question              = suspensionOf(third).middlewareQuestions.loneElement._1
    val asked = answering.resume(ThreadId("asked"), Map(third.reply(question, AgentPendingSpec.Info("eu")))).value
    suspensionOf(asked).clientCalls should have size 1
  }

  it should "answer a call with an error the model can read when the result is null or not a ClientToolResult" in {
    val nullParts = ujson.Obj("$type" -> "Parts", "parts" -> ujson.Null)
    for (name, json, problem) <- Seq(
        ("null", ujson.Null, "Invalid answer for 'pick_color'"),
        ("shape", ujson.Obj("colour" -> "blue"), "Invalid answer for 'pick_color'"),
        // accepted, then failing inside the loop, it would leave the thread incomplete for good
        ("null-content", ujson.Obj("content" -> ujson.Null), "Invalid answer for 'pick_color'"),
        ("null-content-failed", ujson.Obj("content" -> ujson.Null, "error" -> "denied"), "denied"),
        ("null-parts", ujson.Obj("content" -> nullParts), "Invalid answer for 'pick_color'"),
        ("null-parts-failed", ujson.Obj("content" -> nullParts, "error" -> "denied"), "denied"),
        ("blank-error", ujson.Obj("content" -> ujson.Null, "error" -> " "), "gave no reason")
      )
    do
      val client = ScriptedLLMClient.of(
        calling(pickCall("c1", "red")),
        CompletionFixture.simple("done"),
        CompletionFixture.simple("next")
      )
      val agent = built(supporting(client))
      val first = agent.withClientTools(Vector(pick)).run(ThreadId(name), "go").value
      val id    = suspensionOf(first).clientCalls.loneElement._1
      agent.resume(ThreadId(name), Map(id -> json)).value.answer shouldBe Some("done")
      results(client)("c1") should include(problem)
      (results(client)("c1") should not).include("Cannot invoke")
      agent.run(ThreadId(name), "again").value.answer shouldBe Some("next") // the thread goes on
  }

  it should "offer them on every way to start or go on with a run: imported history, streamed resume and recover" in {
    val client = ScriptedLLMClient.of(
      calling(pickCall("c1", "red")),
      calling(pickCall("c2", "red")),
      CompletionFixture.simple("done")
    )
    val agent  = built(supporting(client)).withClientTools(Vector(pick))
    val thread = ThreadId("ways")
    val first  = agent.run(thread, "go", RunConfig(), Seq(UserMessage("hi"), AssistantMessage("hello"))).value
    val c1     = suspensionOf(first).clientCalls.loneElement._1
    val second = agent.streamResume(thread, Map(first.reply(c1, result("a"))))(_ => ()).flatMap(_.await()).value
    val c2     = suspensionOf(second).clientCalls.loneElement._1
    agent.startResume(thread, Map(second.reply(c2, result("b")))).flatMap(_.await()).value.answer shouldBe Some("done")
    (0 to 2).map(offered(client, _)).distinct shouldBe Seq(Vector("pick_color"))

    val crashing = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
    val crashed  = built(supporting(crashing).withMiddleware(new CrashOnce)).withClientTools(Vector(pick))
    crashed.run(ThreadId("stream-recover"), "go").isLeft shouldBe true
    val again = crashed.streamRecover(ThreadId("stream-recover"))(_ => ()).flatMap(_.await()).value
    suspensionOf(again).clientCalls should have size 1
  }

  it should "hold an answered client call at a breakpoint after the tool node, as any other call" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
    val agent =
      built(supporting(client).withInterruptAfter(AgentNode.Tool)).withClientTools(Vector(pick))
    val thread = ThreadId("breakpoint")
    val first  = agent.run(thread, "go").value
    val id     = suspensionOf(first).clientCalls.loneElement._1
    val held   = agent.resume(thread, Map(first.reply(id, result("blue")))).value
    val point  = suspensionOf(held).breakpoints.loneElement._1
    client.callCount shouldBe 1
    agent.resume(thread, Map(held.proceed(point))).value.answer shouldBe Some("done")
  }

  // ---- recovery

  it should "record a call it made before a crash as unknown when recovered without the tool, and ask it again with it" in {
    def crashed(name: String) = {
      val client  = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
      val agent   = built(supporting(client).withMiddleware(new CrashOnce))
      val started = agent.withClientTools(Vector(pick)).run(ThreadId(name), "go")
      started.isLeft shouldBe true
      (client, agent)
    }
    val (without, bare) = crashed("crash-without")
    bare.recover(ThreadId("crash-without")).value.answer shouldBe Some("done")
    results(without)("c1") should include("Unknown tool 'pick_color'")

    val (_, again) = crashed("crash-with")
    suspensionOf(
      again.withClientTools(Vector(pick)).recover(ThreadId("crash-with")).value
    ).clientCalls should have size 1
  }

  // ---- refused before anything runs

  private def refused(agent: Agent, client: ScriptedLLMClient, specs: ClientToolSpec*): String = {
    val offering = agent.withClientTools(specs.toVector)
    val errors = Vector(
      offering.run(ThreadId("refused"), "go").left.value,
      offering.resume(ThreadId("refused"), Map(InterruptId("i") -> ujson.Null)).left.value,
      offering.recover(ThreadId("refused")).left.value,
      offering.stream(ThreadId("refused"), "go")(_ => ()).left.value,
      offering.streamResume(ThreadId("refused"), Map(InterruptId("i") -> ujson.Null))(_ => ()).left.value,
      offering.streamRecover(ThreadId("refused"))(_ => ()).left.value
    )
    all(errors) shouldBe a[ValidationError]
    client.callCount shouldBe 0
    errors.map(_.message).distinct.loneElement
  }

  it should "be refused when no agent of the family is built for client tools" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("no"))
    refused(AgentFixture.plain(client), client, pick) should include("withClientToolSupport")
  }

  it should "be refused when a tool shares a name with the agent's, a middleware's, a handoff's or another client tool" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("no"))
    val other = Agent
      .builder("physics", client)
      .withToolSet(SpecTools.set(SpecTools.tool("measure")((_, _) => ToolOutcome.Error("unused"))))
    val agent = built(
      supporting(client)
        .withToolSet(SpecTools.set(echo))
        .withMiddleware(new Contributing)
        .withHandoffs(Handoff.to("physics", other))
    )
    // `measure` is the handoff target's, offered only after a handoff
    for name <- Seq("echo", "noted", "handoff_to_physics", "measure") do
      refused(agent, client, named(name)) should include(name)
    refused(agent, client, pick, pick) should include("duplicate")
  }

  it should "be refused for a schema keyword the agent's validator cannot check" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("no"))
    val spec =
      ClientToolSpec.of("either", "d", ujson.Obj("type" -> "object", "$ref" -> "#/definitions/x")).value
    refused(built(supporting(client)), client, spec) should include("either")

    // the keyword at fault ends the path, and a client decides how many there are
    val nested = (1 to 12).foldLeft(ujson.Obj("type" -> "string", "format" -> "x"))((inner, _) =>
      ujson.Obj("type" -> "object", "properties" -> ujson.Obj("coordinates" -> inner))
    )
    refused(built(supporting(client)), client, named("nested", nested)) should include("format")
    val many = ujson.Obj("type" -> "object")
    (1 to 5000).foreach(i => many(s"keyword$i") = true)
    val message = refused(built(supporting(client)), client, named("many", many))
    message.length should be < 3000
    message should include("more")
  }

  it should "check a lenient schema with the agent's own validator, which may support what the default does not" in {
    // a validator that knows a `type` JSON Schema does not have: a colour, a string beginning with '#'
    val colours = new ToolArgumentValidator {
      def unsupported(schema: ujson.Value): Vector[String] = Vector.empty
      def validate(schema: ujson.Value, arguments: ujson.Value): Vector[String] =
        val wanted = schema.obj.get("properties").flatMap(_.obj.get("current")).flatMap(_.obj.get("type"))
        val sent   = arguments.obj.get("current").flatMap(_.strOpt)
        if wanted.contains(ujson.Str("colour")) && !sent.exists(_.startsWith("#")) then
          Vector("$.current: not a colour")
        else Vector.empty
    }
    val client = ScriptedLLMClient.of(calling(pickCall("c1", "red")), CompletionFixture.simple("done"))
    val agent  = built(supporting(client).withToolSet(ToolSet.of(colours).value))
    val spec = ClientToolSpec
      .of(
        "pick_color",
        "d",
        ujson.Obj("type" -> "object", "properties" -> ujson.Obj("current" -> ujson.Obj("type" -> "colour")))
      )
      .value
    // the default validator would drop `type: colour` from the check, and the call would reach the client
    val offering = agent.checkingClientTools(Vector(spec), lenient = true).value
    offering.run(ThreadId("own-validator"), "go").value.answer shouldBe Some("done")
    client.sent.last.collect { case t: ToolMessage => t.content }.loneElement should include("not a colour")
  }

  "Agent.withClientTools" should "leave the agent it was called on, and one given no tools, as they were" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("a"), CompletionFixture.simple("b"))
    val agent  = built(supporting(client))
    agent.withClientTools(Vector(pick))
    agent.run(ThreadId("same-1"), "go").value.answer shouldBe Some("a")
    AgentFixture.plain(client).withClientTools(Vector.empty).run(ThreadId("same-2"), "go").value.answer shouldBe Some(
      "b"
    )
    client.calls.flatMap(_._2.tools) shouldBe empty
  }

  // ---- who is offered them

  it should "offer none to a handoff target built without support, where a call to one is unknown" in {
    val client = ScriptedLLMClient.of(
      calling(ToolCall(ToolCallId("h"), "handoff_to_physics", ujson.Obj("reason" -> "r"))),
      calling(pickCall("c1", "red")),
      CompletionFixture.simple("done")
    )
    val agent = built(supporting(client).withHandoffs(Handoff.to("physics", Agent.builder("physics", client))))
    agent.withClientTools(Vector(pick)).run(ThreadId("handoff"), "go").value.answer shouldBe Some("done")
    offered(client, 0) should contain("pick_color")
    offered(client, 1) shouldBe empty
    results(client)("c1") should include("Unknown tool 'pick_color'")
  }

  it should "offer none to a subagent" in {
    import org.llm4s.agent.delegation.DelegationSpec as D
    val seen = new CopyOnWriteArrayList[(String, Vector[String])]()
    val routed = D.RoutingClient {
      case D.Lead(messages) if D.toolResults(messages).isEmpty =>
        Right(D.calling(D.call("c1", "task_researcher", ujson.Obj("topic" -> "a"))))
      case D.Lead(_)                => Right(CompletionFixture.simple("done"))
      case D.Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"s","sources":1}"""))
    }
    val client = new LLMClient {
      def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
        val who = conversation.messages.toVector match {
          case D.Lead(_) => "lead"
          case _         => "child"
        }
        seen.add(who -> options.tools.map(_.name).toVector)
        routed.complete(conversation, options)
      }
      def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(conversation, options)
      def contextWindow: Int     = routed.contextWindow
      def reserveCompletion: Int = routed.reserveCompletion
    }
    val agent = built(D.lead(client).withSubagents(D.researcher).withClientToolSupport())
    agent.withClientTools(Vector(pick)).run(ThreadId("child"), "go").value.answer shouldBe Some("done")
    val byAgent = seen.asScala.toVector.groupMap(_._1)(_._2)
    all(byAgent("lead")) should contain("pick_color")
    byAgent("child") should not be empty
    byAgent("child").flatten should not contain "pick_color"
  }

  // ---- what stays the same

  "An agent built without client tool support" should "have the graph it had" in {
    val client = ScriptedLLMClient.of()
    val plain  = built(Agent.builder("assistant", client).withToolSet(SpecTools.set(echo))).loop.graph
    val able   = built(supporting(client).withToolSet(SpecTools.set(echo))).loop.graph
    def nodes(shape: org.llm4s.agent.graph.GraphShape) = upickle.default.writeJs(shape).render()
    (nodes(plain.shape) should not).include("ask-client")
    nodes(able.shape) should include("assistant/ask-client")
  }

  // a suspended thread restores only into its own version, so this must stay what 1.1 computed for such an agent
  it should "have the version it had, and another once it has support" in {
    val client = ScriptedLLMClient.of()
    val plain  = Agent.builder("assistant", client).withMaxSteps(3)
    built(plain).loop.graph.version shouldBe org.llm4s.util.Hex.sha256(
      """[{"id":"assistant","systemPrompt":null,"maxSteps":3,"tools":[],"middleware":[],"handoffs":[]}]"""
    )
    built(plain.withClientToolSupport()).loop.graph.version should not be built(plain).loop.graph.version
  }

  "Suspension" should "still be built as 1.1 built it, with no client calls" in {
    Suspension().clientCalls shouldBe empty
    Suspension(Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, Map.empty) shouldBe Suspension()
    Suspension.getClass.getMethods.filter(_.getName == "apply").map(_.getParameterCount).toSet shouldBe Set(5, 6, 7)
  }
}

object ClientToolsSpec {

  val pick: ClientToolSpec = named(
    "pick_color",
    ujson.Obj(
      "type"       -> "object",
      "properties" -> ujson.Obj("current" -> ujson.Obj("type" -> "string")),
      "required"   -> ujson.Arr("current")
    )
  )

  def named(name: String, parameters: ujson.Obj = ujson.Obj()): ClientToolSpec =
    ClientToolSpec.of(name, s"The client's $name", parameters).fold(e => throw new AssertionError(e.message), identity)

  def pickCall(id: String, current: String): ToolCall =
    ToolCall(ToolCallId(id), "pick_color", ujson.Obj("current" -> current))

  def result(text: String): ClientToolResult = ClientToolResult(ToolContent.Json(ujson.Str(text)))

  private val echo: AgentTool[?] =
    SpecTools.tool("echo")((args, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(args.text))))

  /** A middleware that brings a tool of its own, `noted`. */
  final class Contributing extends AgentMiddleware {
    val id: MiddlewareId = MiddlewareId("contributing")
    override val tools: Vector[AgentTool[?]] = Vector(
      SpecTools.tool("noted")((_, _) => ToolOutcome.Error("unused"))
    )
  }

  /** Fails the run at its first tool call, as a crash would before the call's outcome commits. */
  final class CrashOnce extends AgentMiddleware {
    val id: MiddlewareId = MiddlewareId("crash-once")
    private val crashed  = new AtomicBoolean(false)
    override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome =
      if crashed.compareAndSet(false, true) then ToolOutcome.Fatal(ProcessingError("crash", "stopped")) else next()
  }
}
