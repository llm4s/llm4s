package org.llm4s.agent.agui

import org.llm4s.agent.*
import org.llm4s.agent.AgentFixture.built
import org.llm4s.agent.AgentPendingSpec.EnvGate
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.agui.AguiRunSpec.{
  answer,
  finishedResult,
  input,
  resolved,
  results,
  starts,
  ClientRun,
  RecordingMetrics,
  Seen,
  StreamingClient
}
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.{ AgentMiddleware, ApprovalMiddleware, MiddlewareId, ToolCallRequest }
import org.llm4s.agent.graph.tool.{ ClientToolResult, ToolContent, ToolContext, ToolOutcome }
import org.llm4s.agent.graph.toolloop.StoredMessage
import org.llm4s.agent.guardrails.OutputGuardrail
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.*
import org.llm4s.metrics.{ Metric, MetricsCollector, Outcome }
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration.{ DurationInt, DurationLong, FiniteDuration }

/**
 * Slice C2 of RFC 0017 (#3457): frontend tools over AG-UI. The expected values come from the design
 * (`2026-12-03-agui-client-tools-design.md`, decisions 2, 3, 5 and 6, and the C2 row of its slice plan). Every
 * sequence is checked against AG-UI's 1.0 schema and the ordering checker.
 */
class AguiClientToolsSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement {
  import AguiClientToolsSpec.*

  // ---- one request calls a client tool, the next brings its result

  "A client tool" should "reach the client as a call after the run has nothing left to decide, named as pending" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    val first  = request(agent, withTools(input("t-call"), pick))

    client.calls(0)._2.tools.map(_.name) shouldBe Seq("echo", "pick_color")
    first.collect { case e @ (_: ToolCallStart | _: ToolCallArgs | _: ToolCallEnd) => e } shouldBe Vector(
      ToolCallStart("c1", "pick_color", None),
      ToolCallArgs("c1", """{"current":"red"}"""),
      ToolCallEnd("c1")
    )
    coreTypes(first).takeRight(5) shouldBe
      Vector("TOOL_CALL_START", "TOOL_CALL_ARGS", "TOOL_CALL_END", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
    results(first) shouldBe empty
    outcome(first) shouldBe ujson.Obj("type" -> "success", "pendingToolCallIds" -> ujson.Arr("c1"))
    first.last.toJson.value.get("metadata") shouldBe None
    finishedResult(first) shouldBe None
    shownCalls(first) shouldBe Vector("c1")

    // CopilotKit's next input: its whole list, the tool's result last, the tools again
    val second = request(agent, withTools(answering("t-call", toolResult("c1", "blue")), pick), answering = Set("c1"))
    starts(second) shouldBe empty
    results(second) shouldBe empty
    finishedResult(second) shouldBe Some(ujson.Str("done"))
    outcome(second) shouldBe ujson.Obj("type" -> "success")
    toolMessages(client) shouldBe Map("c1" -> "blue")
    shownCalls(second) shouldBe Vector("c1")
    shownResults(second) shouldBe Map("c1" -> "blue")
    second.head.asInstanceOf[RunStarted].llm4sRunId shouldBe defined
  }

  it should "give the model the error and then the content of a failed one, and take an empty result" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), callsPick("c2"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-error"), pick))
    val failed = toolResult("c1", "half a palette")
    failed("error") = "denied"
    val second = request(agent, withTools(answering("t-error", failed), pick), answering = Set("c1"))
    toolMessages(client)("c1") should (include("denied").and(include("half a palette")))
    pendingIds(second) shouldBe Vector("c2")

    // a handler that returns nothing sends an empty string
    val third = request(agent, answering("t-error", toolResult("c2", "")), answering = Set("c1", "c2"))
    finishedResult(third) shouldBe Some(ujson.Str("done"))
  }

  it should "tell the model a result whose content llm4s does not hold failed, rather than ask for it for ever" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-video"), pick))
    val video = toolResult("c1", "")
    video("content") = ujson.Arr(
      ujson.Obj("type" -> "video", "source" -> ujson.Obj("type" -> "url", "value" -> "https://example.com/v.mp4"))
    )
    finishedResult(request(agent, answering("t-video", video), answering = Set("c1"))) shouldBe Some(ujson.Str("done"))
    toolMessages(client)("c1") should include("does not hold")
  }

  it should "be called after text, in the message that text opened" in {
    val client = ScriptedLLMClient.of(
      callsPick("c1").withMessage(AssistantMessage(Some("Pick one"), Seq(pickCall("c1"))))
    )
    val agent = built(
      Agent.builder("assistant", new StreamingClient(client)).withClientToolSupport().withStreaming()
    )
    val events = request(agent, withTools(input("t-text"), pick))
    val text   = events.collectFirst { case TextMessageStart(id) => id }.value
    events.collectFirst { case ToolCallStart("c1", _, parent) => parent }.value shouldBe Some(text)
  }

  it should "wait beside another, each answered on its own: the rest sent again, the answered one not shown to run" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1"), pickCall("c2")), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    val first  = request(agent, withTools(input("t-two"), pick))
    starts(first) shouldBe Vector("c1", "c2")
    pendingIds(first) shouldBe Vector("c1", "c2")

    val second = request(agent, answering("t-two", toolResult("c2", "blue")), answering = Set("c2"))
    starts(second) shouldBe Vector("c1")
    pendingIds(second) shouldBe Vector("c1")
    // c2's result is held until the batch is whole: a snapshot that listed the call without it would offer it again
    shownCalls(second) shouldBe Vector("c1")
    client.callCount shouldBe 1

    val third = request(agent, answering("t-two", toolResult("c1", "red"), toolResult("c2", "blue")), Set("c1", "c2"))
    finishedResult(third) shouldBe Some(ujson.Str("done"))
    toolMessages(client) shouldBe Map("c1" -> "red", "c2" -> "blue")
  }

  it should "sit beside a server tool, whose call streams live as before" in {
    val client = ScriptedLLMClient.of(calling(call("s1", "echo", "hi"), pickCall("c1")), CompletionFixture.simple("ok"))
    val agent  = supporting(client)
    val first  = request(agent, withTools(input("t-beside"), pick))
    starts(first) shouldBe Vector("s1", "c1")
    results(first).map(_._1) shouldBe Vector("s1")
    pendingIds(first) shouldBe Vector("c1")
    shownCalls(first) should contain theSameElementsAs Vector("s1", "c1")
  }

  // ---- approvals: the client never sees a call the server has not let go

  it should "not reach the client while an approval holds it, then be sent with the arguments approved" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client, _.withMiddleware(approveAll))
    val first  = request(agent, withTools(input("t-approve"), pick))
    starts(first) shouldBe empty
    results(first) shouldBe empty
    shownCalls(first) shouldBe empty
    first.last.asInstanceOf[RunFinished].outcome shouldBe a[AguiOutcome.Interrupt]
    val held = interrupts(first).loneElement
    held.reason shouldBe "tool_call"
    held.toolCallId shouldBe None
    held.message shouldBe Some("review")
    held.responseSchema shouldBe defined
    held.metadata.value.contains(AguiInterrupts.ToolExecution) shouldBe false
    held.metadata("llm4s") shouldBe
      ujson.Obj("toolCallId" -> "c1", "tool" -> "pick_color", "arguments" -> ujson.Obj("current" -> "red"))

    // the approver's page need not declare the tool
    val edited = ujson.Obj("approved" -> true, "editedArgs" -> ujson.Obj("current" -> "teal"))
    val second = request(agent, resuming("t-approve", answer(held.id, resolved(edited))))
    starts(second) shouldBe Vector("c1")
    second.collect { case ToolCallArgs(_, args) => args } shouldBe Vector("""{"current":"teal"}""")
    pendingIds(second) shouldBe Vector("c1")
    shownCalls(second) shouldBe Vector("c1")

    val third = request(agent, answering("t-approve", toolResult("c1", "blue")), answering = Set("c1"))
    finishedResult(third) shouldBe Some(ujson.Str("done"))
  }

  it should "never reach the client once rejected: a later snapshot shows it with its error" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client, _.withMiddleware(approveAll))
    val held   = interrupts(request(agent, withTools(input("t-reject"), pick))).loneElement
    val no     = resolved(ujson.Obj("approved" -> false, "reason" -> "not now"))
    val second = request(agent, resuming("t-reject", answer(held.id, no)))
    starts(second) shouldBe empty
    results(second) shouldBe empty
    finishedResult(second) shouldBe Some(ujson.Str("done"))
    shownCalls(second) shouldBe Vector("c1")
    shownResults(second)("c1") should include("not now")
  }

  it should "not reach the client when a middleware refuses it without asking" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client, _.withMiddleware(new Denying))
    val events = request(agent, withTools(input("t-deny"), pick))
    starts(events) shouldBe empty
    results(events) shouldBe empty
    finishedResult(events) shouldBe Some(ujson.Str("done"))
    shownResults(events)("c1") should include("denied here")
  }

  it should "not reach the client when its arguments are invalid: the model is told, and no <unknown> call is sent" in {
    val bad    = ToolCall(ToolCallId("c1"), "pick_color", ujson.Obj("current" -> 5))
    val client = ScriptedLLMClient.of(calling(bad, call("s1", "echo", "hi")), CompletionFixture.simple("done"))
    val events = request(supporting(client), withTools(input("t-invalid"), pick))
    starts(events) shouldBe Vector("s1")
    results(events).map(_._1) shouldBe Vector("s1")
    toolMessages(client)("c1") should include("current")
    shownResults(events)("c1") should include("current")
  }

  it should "leave a name the model made up, and a server tool's invalid arguments, shown as without client tools" in {
    val made   = ToolCall(ToolCallId("x1"), "no_such_tool", ujson.Obj())
    val wrong  = ToolCall(ToolCallId("s1"), "echo", ujson.Obj("text" -> 5))
    val client = ScriptedLLMClient.of(calling(made, wrong), CompletionFixture.simple("done"))
    val events = request(supporting(client), withTools(input("t-made-up"), pick))
    starts(events) should contain theSameElementsAs Vector("x1", "s1")
    results(events).map(_._1) should contain theSameElementsAs Vector("x1", "s1")

    // by one id in the events and in every snapshot, also when the model calls it beside a handoff
    val billing = Agent.builder("billing", ScriptedLLMClient.of())
    for (calls, n) <- Seq(Seq(made), Seq(call("h1", "handoff_to_billing", ""), made)).zipWithIndex do
      withClue(s"${calls.map(_.name)}: ") {
        val again =
          ScriptedLLMClient.of(calling(calls*), CompletionFixture.simple("done"), CompletionFixture.simple("bye"))
        val agent   = supporting(again, _.withHandoffs(Handoff.to("billing", billing, "billing")))
        val invents = exchange(agent, withTools(input(s"t-made-up-$n"), pick))
        val sent    = invents.collectFirst { case ToolCallStart(id, "<unknown>", _) => id }.value
        shownCalls(invents) should contain(sent)
        results(invents).map(_._1) should contain(sent)
        (shownResults(invents) should contain).key(sent)
        shownCalls(exchange(agent, input(s"t-made-up-$n", "bye"))) should contain(sent)
      }
  }

  it should "keep its id when its result reads like the error of a tool nobody has" in {
    val told = """{"error":"Unknown tool 'pick_color'"}"""
    val client =
      ScriptedLLMClient.of(callsPick("call_0"), callsPick("call_0"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    val one    = pendingIds(exchange(agent, withTools(input("t-alike"), pick))).loneElement
    val second = exchange(agent, withTools(answering("t-alike", toolResult(one, told)), pick), Set(one))
    val two    = pendingIds(second).loneElement
    val third  = exchange(agent, answering("t-alike", toolResult(two, told)), Set(two))
    shownCalls(third) shouldBe Vector(one, two)
    shownResults(third).keySet shouldBe Set(one, two)
  }

  it should "not be bound to a middleware's question or a breakpoint that holds it" in {
    val asked = interrupts(
      request(
        supporting(ScriptedLLMClient.of(callsPick("c1")), _.withMiddleware(new EnvGate)),
        withTools(input("t-mq"), pick)
      )
    ).loneElement
    asked.reason shouldBe "llm4s:middleware_question"
    asked.toolCallId shouldBe None
    asked.metadata("llm4s")("toolCallId") shouldBe ujson.Str("c1")
    asked.metadata("llm4s")("tool") shouldBe ujson.Str("pick_color")
    asked.metadata("llm4s")("arguments") shouldBe ujson.Obj("current" -> "red")

    val events = request(
      supporting(ScriptedLLMClient.of(callsPick("c1")), _.withInterruptBefore(AgentNode.Tool)),
      withTools(input("t-break"), pick)
    )
    val broke = interrupts(events).loneElement
    broke.reason shouldBe "llm4s:breakpoint"
    broke.toolCallId shouldBe None
    broke.metadata("llm4s")("toolCallId") shouldBe ujson.Str("c1")
    shownCalls(events) shouldBe empty
  }

  // ---- an approval and a client call pending together

  /** `deploy` waits for an approval, `pick_color` for the client. */
  private def mixed(
    thread: String,
    more: Completion*
  ): (ScriptedLLMClient, Agent, AguiInterrupt, Vector[AguiEvent]) = {
    val script = Seq(calling(call("s1", "echo", "prod"), pickCall("c1")), CompletionFixture.simple("ok")) ++ more
    val client = ScriptedLLMClient.of(script*)
    val agent = supporting(
      client,
      _.withMiddleware(new ApprovalMiddleware(r => Option.when(r.call.name == "echo")("review")))
    )
    val first = request(agent, withTools(input(thread), pick))
    (client, agent, interrupts(first).loneElement, first)
  }

  it should "end with the approval's interrupt when both are pending, its id in the run's metadata" in {
    val (_, _, held, first) = mixed("t-mixed")
    held.toolCallId shouldBe Some("s1")
    outcome(first)("type") shouldBe ujson.Str("interrupt")
    outcome(first).value.contains("pendingToolCallIds") shouldBe false
    first.last.toJson("metadata") shouldBe ujson.Obj("llm4s" -> ujson.Obj("pendingToolCallIds" -> ujson.Arr("c1")))
    starts(first) should contain theSameElementsAs Vector("s1", "c1")
    coreTypes(first).takeRight(3) shouldBe Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
  }

  it should "take the client's result alone, and send the approval again" in {
    val (client, agent, held, _) = mixed("t-mixed-result")
    val second = request(agent, answering("t-mixed-result", toolResult("c1", "blue")), answering = Set("c1"))
    starts(second) shouldBe empty
    second.last.asInstanceOf[RunFinished].outcome shouldBe a[AguiOutcome.Interrupt]
    interrupts(second).loneElement shouldBe held
    client.callCount shouldBe 1

    val yes = resolved(ujson.Obj("approved" -> true))
    finishedResult(
      request(agent, resuming("t-mixed-result", answer(held.id, yes)), answering = Set("s1", "c1"))
    ) shouldBe
      Some(ujson.Str("ok"))
  }

  it should "refuse the client's result alone under strictInterrupts, resuming nothing" in {
    val (client, agent, _, _) = mixed("t-mixed-strict")
    val strict                = Options.withStrictInterrupts(true)
    val refused               = request(agent, answering("t-mixed-strict", toolResult("c1", "blue")), options = strict)
    codeOf(refused) shouldBe "llm4s:resume_required"
    refused.head shouldBe RunStarted("t-mixed-strict", ClientRun, None)
    agent.pending(ThreadId("t-mixed-strict")).value.value.clientCalls should have size 1
    client.callCount shouldBe 1
  }

  it should "take a resume and the client's result in one input, and a resume alone with the call sent again" in {
    val yes                 = resolved(ujson.Obj("approved" -> true))
    val (_, agent, held, _) = mixed("t-mixed-both")
    val both                = answering("t-mixed-both", toolResult("c1", "blue"))
    both("resume") = ujson.Arr(answer(held.id, yes))
    finishedResult(request(agent, both, answering = Set("s1", "c1"))) shouldBe Some(ujson.Str("ok"))

    val (_, other, second, _) = mixed("t-mixed-resume")
    val events = request(other, resuming("t-mixed-resume", answer(second.id, yes)), answering = Set("s1"))
    results(events).map(_._1) shouldBe Vector("s1")
    starts(events) shouldBe Vector("c1")
    pendingIds(events) shouldBe Vector("c1")
  }

  it should "send both again, declining nothing, for a new message while an approval is pending too" in {
    val (client, agent, held, _) = mixed("t-mixed-message")
    val events                   = request(agent, input("t-mixed-message", "and now?"))
    interrupts(events).loneElement shouldBe held
    starts(events) shouldBe Vector("c1")
    notTaken(events) shouldBe Vector(ujson.Obj())
    client.callCount shouldBe 1
    agent.pending(ThreadId("t-mixed-message")).value.value.clientCalls should have size 1
  }

  it should "be named in the order the model made the calls, not the order they came to wait" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1"), pickCall("c2")))
    val agent =
      supporting(client, _.withMiddleware(new ApprovalMiddleware(r => Option.when(r.call.id == ToolCallId("c1"))("r"))))
    val first = request(agent, withTools(input("t-order"), pick))
    starts(first) shouldBe Vector("c2")
    shownCalls(first) shouldBe Vector("c2")
    val yes    = answer(interrupts(first).loneElement.id, resolved(ujson.Obj("approved" -> true)))
    val second = request(agent, resuming("t-order", yes))
    pendingIds(second) shouldBe Vector("c1", "c2")
    starts(second) shouldBe Vector("c1", "c2")
  }

  // ---- input that does not answer

  it should "be declined by a new message that brings no result, which then runs in the same request" in {
    val client =
      ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("moving on"), CompletionFixture.simple("four"))
    val agent = supporting(client)
    request(agent, withTools(input("t-decline"), pick))
    val second = request(agent, input("t-decline", "what is 2+2?"))
    notTaken(second) shouldBe empty
    starts(second) shouldBe empty
    finishedResult(second) shouldBe Some(ujson.Str("four"))
    ujson.read(toolMessages(client)("c1")) shouldBe ujson.Obj("error" -> "the client returned no result for this call")
    texts(second) shouldBe Vector(
      "user"      -> "go",
      "assistant" -> "",
      "tool"      -> toolMessages(client)("c1"),
      "assistant" -> "moving on",
      "user"      -> "what is 2+2?",
      "assistant" -> "four"
    )
  }

  it should "be declined only where the message's input brings no result for it" in {
    val client = ScriptedLLMClient.of(
      calling(pickCall("c1"), pickCall("c2")),
      CompletionFixture.simple("done"),
      CompletionFixture.simple("bye")
    )
    val agent = supporting(client)
    request(agent, withTools(input("t-some"), pick))
    val second = request(agent, input("t-some", "and?", earlier = Seq(toolResult("c1", "blue"))))
    finishedResult(second) shouldBe Some(ujson.Str("bye"))
    toolMessages(client)("c1") shouldBe "blue"
    toolMessages(client)("c2") should include("no result for this call")
  }

  it should "keep waiting under Refuse, the message refused" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    val refuse = Options.withOnUnanswered(AguiUnanswered.Refuse)
    request(agent, withTools(input("t-refuse"), pick), options = refuse)
    val refused = request(agent, input("t-refuse", "never mind"), options = refuse)
    codeOf(refused) shouldBe "llm4s:client_result_missing"
    refused.head shouldBe RunStarted("t-refuse", ClientRun, None)
    client.callCount shouldBe 1
    finishedResult(request(agent, answering("t-refuse", toolResult("c1", "blue")), Set("c1"), refuse)) shouldBe
      Some(ujson.Str("done"))
  }

  // CopilotKit sends a result with the user's next message when its tool threw, or is marked `followUp: false`
  it should "be answered by a result with a new message behind it, both runs streamed, whatever onUnanswered says" in {
    for unanswered <- Seq(AguiUnanswered.Decline, AguiUnanswered.Refuse) do
      withClue(unanswered) {
        val thread = s"t-both-$unanswered"
        val client = ScriptedLLMClient.of(
          callsPick("c1"),
          CompletionFixture.simple("Painted it blue"),
          CompletionFixture.simple("It is four")
        )
        val agent = built(
          Agent.builder("assistant", new StreamingClient(client)).withClientToolSupport().withStreaming()
        )
        request(agent, withTools(input(thread), pick))
        val both   = input(thread, "what is 2+2?", earlier = Seq(toolResult("c1", "blue")))
        val events = request(agent, both, Set("c1"), Options.withOnUnanswered(unanswered))
        notTaken(events) shouldBe empty
        streamed(events) shouldBe Vector("Painted it blue", "It is four")
        finishedResult(events) shouldBe Some(ujson.Str("It is four"))
        toolMessages(client) shouldBe Map("c1" -> "blue")
        texts(events).takeRight(4) shouldBe Vector(
          "tool"      -> "blue",
          "assistant" -> "Painted it blue",
          "user"      -> "what is 2+2?",
          "assistant" -> "It is four"
        )
      }
  }

  it should "keep the message out when its result leads to another call, and take it with that call's result" in {
    val client = ScriptedLLMClient.of(
      callsPick("c1"),
      callsPick("c2"),
      CompletionFixture.simple("done"),
      CompletionFixture.simple("four")
    )
    val agent = supporting(client)
    request(agent, withTools(input("t-more"), pick))
    def next(results: ujson.Obj*) = withTools(input("t-more", "what is 2+2?", earlier = results), pick)
    val second                    = request(agent, next(toolResult("c1", "blue")), Set("c1"))
    pendingIds(second) shouldBe Vector("c2")
    starts(second) shouldBe Vector("c2")
    notTaken(second) shouldBe Vector(ujson.Obj())
    texts(second).map(_._2) should not contain "what is 2+2?"

    val third = request(agent, next(toolResult("c1", "blue"), toolResult("c2", "red")), Set("c2"))
    finishedResult(third) shouldBe Some(ujson.Str("four"))
  }

  it should "end in the error of a resumed run that fails, the message not run" in {
    val client =
      new ScriptedLLMClient(Right(callsPick("c1")), Left(ValidationError("model", "down"): org.llm4s.error.LLMError))
    val agent = supporting(client)
    request(agent, withTools(input("t-fails"), pick))
    val events = request(agent, input("t-fails", "what is 2+2?", earlier = Seq(toolResult("c1", "blue"))), Set("c1"))
    codeOf(events) shouldBe "llm4s:failed"
    // the closing snapshot has no such message, so the client is told
    notTaken(events) shouldBe Vector(ujson.Obj())
    client.callCount shouldBe 2
  }

  it should "show the state the resumed run left when it fails, before the error" in {
    val client =
      new ScriptedLLMClient(Right(callsPick("c1")), Left(ValidationError("model", "down"): org.llm4s.error.LLMError))
    val agent   = supporting(client)
    val view    = AguiStateView(c => Right(Some(ujson.Obj("checkpoint" -> c.id))))
    val options = Options.withStateView(view)
    request(agent, withTools(input("t-fails-state"), pick), options = options)
    val both   = input("t-fails-state", "and?", earlier = Seq(toolResult("c1", "blue")))
    val events = request(agent, both, Set("c1"), options)
    val latest = agent.runtime.history(ThreadId("t-fails-state"), limit = 1).value.loneElement.id
    ujson.write(events.collect { case StateSnapshot(s) => s; case StateDelta(p) => ujson.Arr.from(p) }.last) should
      include(latest)
  }

  it should "end in the block of a resumed run a guardrail blocks, the message not run" in {
    val noSecrets = new OutputGuardrail {
      val name: String = "no_secrets"
      def validate(value: String): Result[String] =
        if value.contains("secret") then Left(ValidationError("output", "secret")) else Right(value)
    }
    val client =
      ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("a secret"), CompletionFixture.simple("x"))
    val agent = supporting(client, _.withOutputGuardrails(noSecrets))
    request(agent, withTools(input("t-blocked"), pick))
    val events = request(agent, input("t-blocked", "and?", earlier = Seq(toolResult("c1", "blue"))), Set("c1"))
    codeOf(events) shouldBe "llm4s:blocked"
    notTaken(events) shouldBe Vector(ujson.Obj())
    client.callCount shouldBe 2
  }

  it should "take back the state of a turn whose resumed run is blocked, when the view shows nothing without it" in {
    val noSecrets = new OutputGuardrail {
      val name: String = "no_secrets"
      def validate(value: String): Result[String] =
        if value.contains("secret") then Left(ValidationError("output", "secret")) else Right(value)
    }
    val count = AguiStateView { c =>
      val n = c.snapshot.state.get("messages").fold(0)(_.value.arr.size)
      Right(Option.when(n > 0)(ujson.Obj("messages" -> n)))
    }
    val client  = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("a secret"))
    val agent   = supporting(client, _.withOutputGuardrails(noSecrets))
    val options = Options.withStateView(count)
    request(agent, withTools(input("t-blocked-state"), pick), options = options)
    val both   = input("t-blocked-state", "and?", earlier = Seq(toolResult("c1", "blue")))
    val events = request(agent, both, Set("c1"), options)
    codeOf(events) shouldBe "llm4s:blocked"
    snapshot(events) shouldBe empty
    events.collect { case StateSnapshot(state) => state }.last shouldBe ujson.Obj()
  }

  it should "not wait out the drain timeout between the runs" in {
    val client =
      ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"), CompletionFixture.simple("four"))
    val agent = supporting(client)
    request(agent, withTools(input("t-prompt"), pick))
    val began = System.nanoTime()
    val both  = input("t-prompt", "and?", earlier = Seq(toolResult("c1", "blue")))
    finishedResult(request(agent, both, Set("c1"), Options.withDrainTimeout(60.seconds))) shouldBe Some(
      ujson.Str("four")
    )
    (System.nanoTime() - began).nanos should be < 20.seconds
  }

  it should "say the message was not taken when the caller is interrupted while a slow client takes the first run" in {
    val client = new StreamingClient(
      ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("Painted it blue"), CompletionFixture.simple("x"))
    )
    val agent = built(Agent.builder("assistant", client).withClientToolSupport().withStreaming())
    val sent  = pendingIds(exchange(agent, withTools(input("t-cut"), pick))).loneElement
    val both  = AguiInput.parse(input("t-cut", "and?", earlier = Seq(toolResult(sent, "blue")))).value
    val (seen, started, flagged) = (new Seen, new CountDownLatch(1), new AtomicBoolean(false))
    val caller = Thread.ofVirtual().start { () =>
      AguiRun.stream(agent, both, AguiScope.Unscoped, Options.withOutboundBytes(1)) { event =>
        if event.isInstanceOf[TextMessageStart] && started.getCount > 0 then
          started.countDown()
          Thread.sleep(1500)
        seen.emit(event)
      }
      flagged.set(Thread.currentThread().isInterrupted)
    }
    started.await(20, TimeUnit.SECONDS) shouldBe true
    Thread.sleep(500) // the run has ended, and waits for the client
    caller.interrupt()
    caller.join(java.time.Duration.ofSeconds(30)) shouldBe true
    AguiOrdering.violations(seen.all, Set(sent)) shouldBe empty
    seen.all.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
    notTaken(seen.all) shouldBe Vector(ujson.Obj())
    flagged.get shouldBe true
    // and the thread is free for the message
    finishedResult(exchange(agent, input("t-cut", "and?"))) shouldBe Some(ujson.Str("x"))
  }

  it should "say the message was not taken when the request ends in an unexpected failure" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"), CompletionFixture.simple("x"))
    val agent  = supporting(client)
    val sent   = pendingIds(exchange(agent, withTools(input("t-throws"), pick))).loneElement
    val both   = AguiInput.parse(input("t-throws", "and?", earlier = Seq(toolResult(sent, "blue")))).value
    val broken = new MetricsCollector {
      override def observeRequest(provider: String, model: String, outcome: Outcome, duration: FiniteDuration): Unit =
        ()
      override def addTokens(provider: String, model: String, inputTokens: Long, outputTokens: Long): Unit = ()
      override def recordCost(provider: String, model: String, costUsd: Double): Unit                      = ()
      override def increment(metric: Metric.Counter, labels: Seq[String], amount: Double): Unit =
        if labels.contains("answered") then throw new IllegalStateException("collector")
    }
    val seen = new Seen
    an[IllegalStateException] should be thrownBy
      AguiRun.stream(agent, both, AguiScope.Unscoped, Options.withMetrics(broken))(seen.emit)
    AguiOrdering.violations(seen.all, Set(sent)) shouldBe empty
    codeOf(seen.all) shouldBe "llm4s:failed"
    notTaken(seen.all) shouldBe Vector(ujson.Obj())
  }

  it should "give the usage of both runs" in {
    val client =
      ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"), CompletionFixture.simple("four"))
    val agent = supporting(client)
    request(agent, withTools(input("t-usage"), pick))
    val events = request(agent, input("t-usage", "and?", earlier = Seq(toolResult("c1", "blue"))), Set("c1"))
    // 30 tokens each
    events.last.asInstanceOf[RunFinished].usage.loneElement("totalTokens") shouldBe ujson.Num(60)
  }

  it should "end in one error, on one RUN_STARTED, when the thread cannot be read between the runs" in {
    val unread  = new UnreadLatest(1)
    val client  = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"), CompletionFixture.simple("x"))
    val agent   = supporting(client, _.withRuntime(new GraphRuntime(unread.store)))
    val abandon = Options.withOnIncomplete(AguiIncomplete.Abandon)
    request(agent, withTools(input("t-between"), pick), options = abandon)
    val sent = pendingIds(exchange(agent, answering("t-between"), options = abandon)).loneElement
    unread.armed.set(true)
    // `exchange` refuses a second RUN_STARTED
    val both   = input("t-between", "and?", earlier = Seq(toolResult(sent, "blue")))
    val events = exchange(agent, both, Set(sent), abandon)
    codeOf(events) shouldBe "llm4s:failed"
    notTaken(events) shouldBe Vector(ujson.Obj())
    client.callCount shouldBe 2
  }

  it should "stream both runs whole to a slow client, and nothing more of the first to one too slow for it" in {
    // the first run's events come late: its second delta is held at the listener, for a while or into the second run
    for late <- Seq(false, true) do
      withClue(s"into the second run: $late ") {
        val script = ScriptedLLMClient.of(
          callsPick("c1"),
          CompletionFixture.simple("Painted it blue"),
          CompletionFixture.simple("It is four")
        )
        val agent = built(
          Agent.builder("assistant", new StreamingClient(script)).withClientToolSupport().withStreaming()
        )
        val thread = s"t-slow-$late"
        val sent   = pendingIds(exchange(agent, withTools(input(thread), pick))).loneElement
        val both   = AguiInput.parse(input(thread, "and?", earlier = Seq(toolResult(sent, "blue")))).value
        val deltas = new AtomicInteger(0)
        val probe = AguiRun.Probe(onListen = {
          case AgentEvents.TextDelta(_) if deltas.incrementAndGet() == 2 =>
            Thread.sleep(300)
            // longer than the first run waits for its listener
            if late then
              val until = System.nanoTime() + 20.seconds.toNanos
              while script.callCount < 3 && System.nanoTime() < until do Thread.sleep(5)
          case _ => ()
        })
        val seen = new Seen
        AguiRun.probed(agent, both, AguiScope.Unscoped, Options, RunConfig(), probe)(seen.emit)
        AguiOrdering.violations(seen.all, Set(sent)) shouldBe empty
        finishedResult(seen.all) shouldBe Some(ujson.Str("It is four"))
        streamed(seen.all) shouldBe Vector(if late then "Painted" else "Painted it blue", "It is four")
        texts(seen.all).map(_._2) should contain("Painted it blue")
      }
  }

  it should "take an approval, a result and a new message in one input, the state shown at each step" in {
    val yes                      = resolved(ujson.Obj("approved" -> true))
    val view                     = AguiRunSpec.Counting
    val (client, agent, held, _) = mixed("t-three", CompletionFixture.simple("four"))
    def messages(): Int =
      agent.runtime.history(ThreadId("t-three"), limit = 1).value.head.snapshot.state("messages").value.arr.size
    val before = messages()
    val all    = input("t-three", "what is 2+2?", earlier = Seq(toolResult("c1", "blue")))
    all("resume") = ujson.Arr(answer(held.id, yes))
    val events = request(agent, all, Set("s1", "c1"), Options.withStateView(view))
    finishedResult(events) shouldBe Some(ujson.Str("four"))
    results(events).map(_._1) shouldBe Vector("s1")
    toolMessages(client).keySet shouldBe Set("s1", "c1")
    // it opens on the thread as it waited, and the client ends on the thread as the message's turn left it
    events.collectFirst { case StateSnapshot(state) => state("messages").num.toInt } shouldBe Some(before)
    val after = messages()
    AguiRunSpec.stateOf(events)("messages").num.toInt shouldBe after
    // the results' turn adds s1's and c1's results and "ok", the message's turn the question and "four": so the state
    // between the two runs, five fewer, cannot pass for the last
    after shouldBe before + 5
  }

  it should "free the thread when the client leaves during the first of the two runs" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"), CompletionFixture.simple("x"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-left"), pick))
    val both = AguiInput.parse(input("t-left", "and?", earlier = Seq(toolResult("c1", "blue")))).value
    AguiRun.stream(agent, both, AguiScope.Unscoped, Options)(_ => throw new java.io.IOException("gone"))
    client.callCount should be <= 2 // the message never ran
    // whatever the first run got to, nothing holds the thread
    (agent.recover(ThreadId("t-left")) should not).matchPattern { case Left(_: GraphError.ThreadBusy) => }
  }

  it should "be sent again to input with neither a result nor a message, running nothing" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    val first  = request(agent, withTools(input("t-again"), pick))
    val again  = request(agent, answering("t-again"))
    again.head shouldBe RunStarted("t-again", ClientRun, None)
    coreTypes(again) shouldBe Vector(
      "RUN_STARTED",
      "TOOL_CALL_START",
      "TOOL_CALL_ARGS",
      "TOOL_CALL_END",
      "MESSAGES_SNAPSHOT",
      "RUN_FINISHED"
    )
    again.last shouldBe first.last.asInstanceOf[RunFinished].copy(usage = Vector.empty)
    snapshot(again) shouldBe snapshot(first)
    client.callCount shouldBe 1

    val strict = Options.withStrictInterrupts(true)
    codeOf(request(agent, answering("t-again"), options = strict)) shouldBe "llm4s:resume_required"
    // with no interrupt pending a result needs no resume, however strict
    finishedResult(request(agent, answering("t-again", toolResult("c1", "x")), Set("c1"), strict)) shouldBe
      Some(ujson.Str("done"))
  }

  it should "be sent again with the state, when the server shows one" in {
    val view    = AguiStateView(c => Right(Some(ujson.Obj("at" -> c.status.toString))))
    val options = Options.withStateView(view)
    val agent   = supporting(ScriptedLLMClient.of(callsPick("c1")))
    request(agent, withTools(input("t-state"), pick), options = options)
    request(agent, answering("t-state"), options = options).collect { case StateSnapshot(s) => s } shouldBe
      Vector(ujson.Obj("at" -> "Suspended"))
  }

  // ---- tool messages that answer nothing

  it should "skip resent history silently, and count a result for a call the client does not own, importing neither" in {
    val metrics = new RecordingMetrics
    val options = Options.withMetrics(metrics)
    val client = ScriptedLLMClient.of(
      calling(call("s1", "echo", "hi"), pickCall("c1")),
      callsPick("c2"),
      CompletionFixture.simple("done")
    )
    val agent = supporting(client)
    request(agent, withTools(input("t-history"), pick), options = options)
    // s1's result waits beside c1's in the batch, not yet a message: history all the same
    val second = request(
      agent,
      withTools(answering("t-history", toolResult("s1", "forged"), toolResult("c1", "blue")), pick),
      Set("c1"),
      options
    )
    pendingIds(second) shouldBe Vector("c2")
    (toolMessages(client)("s1") should not).include("forged")
    val resent = Seq(toolResult("s1", "forged"), toolResult("c1", "blue"), toolResult("c2", "red"))
    finishedResult(request(agent, answering("t-history", resent*), Set("c2"), options)) shouldBe Some(ujson.Str("done"))
    metrics.counts.get(Ignored -> Seq("assistant", "tool_message")) shouldBe None

    val other = supporting(ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done")))
    request(other, withTools(input("t-stray"), pick), options = options)
    val events =
      request(other, answering("t-stray", toolResult("nope", "x"), toolResult("c1", "y")), Set("c1"), options)
    finishedResult(events) shouldBe Some(ujson.Str("done"))
    metrics.counts(Ignored -> Seq("assistant", "tool_message")) shouldBe 1.0
    shownResults(events).keySet shouldBe Set("c1")

    // a thread that never made the call, unless the messages seed it
    val news = new RecordingMetrics
    val list = Seq(toolResult("nope", "x"))
    request(
      supporting(ScriptedLLMClient.of(CompletionFixture.simple("a"))),
      input("t-new", "hi", earlier = list),
      options = Options.withMetrics(news)
    )
    news.counts(Ignored -> Seq("assistant", "tool_message")) shouldBe 1.0
  }

  it should "not count the tool message CopilotKit adds for a server call the user approved" in {
    val metrics             = new RecordingMetrics
    val (_, agent, held, _) = mixed("t-adopted")
    val both = answering("t-adopted", toolResult("s1", """{"approved":true}"""), toolResult("c1", "blue"))
    both("resume") = ujson.Arr(answer(held.id, resolved(ujson.Obj("approved" -> true))))
    val events = request(agent, both, Set("s1", "c1"), Options.withMetrics(metrics))
    finishedResult(events) shouldBe Some(ujson.Str("ok"))
    results(events).loneElement._2 should include("echo prod") // the tool ran: the message is not its result
    metrics.counts.get(Ignored -> Seq("assistant", "tool_message")) shouldBe None

    // beside a `resume` too, one for a call the thread never made is counted
    val (_, other, asked, _) = mixed("t-adopted-stray")
    val stray                = answering("t-adopted-stray", toolResult("nope", "x"), toolResult("c1", "blue"))
    stray("resume") = ujson.Arr(answer(asked.id, resolved(ujson.Obj("approved" -> true))))
    request(other, stray, Set("s1", "c1"), Options.withMetrics(metrics))
    metrics.counts(Ignored -> Seq("assistant", "tool_message")) shouldBe 1.0
  }

  it should "count a tool message for a call held for the user when no resume comes with it" in {
    val metrics          = new RecordingMetrics
    val (_, agent, _, _) = mixed("t-unresumed")
    val alone            = answering("t-unresumed", toolResult("s1", """{"approved":true}"""), toolResult("c1", "blue"))
    val events           = request(agent, alone, Set("s1", "c1"), Options.withMetrics(metrics))
    results(events)
      .map(_._2)
      .filter(_.contains("echo prod")) shouldBe empty // it approves nothing: the tool did not run
    metrics.counts(Ignored -> Seq("assistant", "tool_message")) shouldBe 1.0
  }

  it should "not count a result sent again while the run that took it goes on" in {
    // held while the answered call runs through the middleware: its result is in no message and not recorded yet
    val (asked, go, armed) = (new CountDownLatch(1), new CountDownLatch(1), new AtomicBoolean(false))
    val holding = new AgentMiddleware {
      val id: MiddlewareId = MiddlewareId("holding")
      override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome =
        if armed.get then
          asked.countDown()
          go.await(20, TimeUnit.SECONDS): Unit
        next()
    }
    val metrics = new RecordingMetrics
    val options = Options.withMetrics(metrics)
    val agent = supporting(
      ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done")),
      _.withMiddleware(holding)
    )
    request(agent, withTools(input("t-twice"), pick), options = options)
    armed.set(true)
    val first = Thread.ofVirtual().start { () =>
      val _ = request(agent, answering("t-twice", toolResult("c1", "blue")), Set("c1"), options)
    }
    asked.await(20, TimeUnit.SECONDS) shouldBe true
    request(agent, answering("t-twice", toolResult("c1", "blue")), options = options).last shouldBe a[RunError]
    go.countDown()
    first.join(20000)
    metrics.counts.get(Ignored -> Seq("assistant", "tool_message")) shouldBe None
    metrics.counts("llm4s.agui.client.tools" -> Seq("assistant", "answered")) shouldBe 1.0
  }

  it should "have an id no other call has, the same wherever the client meets it, and the model its own" in {
    val client = ScriptedLLMClient.of(
      callsPick("call_0"),
      CompletionFixture.simple("first"),
      callsPick("call_0"),
      callsPick("call_0"),
      CompletionFixture.simple("second")
    )
    val agent = supporting(client)
    def called(events: Vector[AguiEvent]): String = {
      val id = pendingIds(events).loneElement
      starts(events) shouldBe Vector(id)
      events.collect { case ToolCallArgs(i, _) => i; case ToolCallEnd(i) => i }.toSet shouldBe Set(id)
      shownCalls(events).last shouldBe id
      id should fullyMatch.regex("[a-zA-Z0-9_-]{1,40}")
      id
    }
    val one = called(exchange(agent, withTools(input("t-ids"), pick)))
    called(exchange(agent, answering("t-ids"))) shouldBe one
    val done = exchange(agent, answering("t-ids", toolResult(one, "blue")), Set(one))
    shownCalls(done) shouldBe Vector(one)
    shownResults(done) shouldBe Map(one -> "blue")
    val two    = called(exchange(agent, withTools(input("t-ids", "again"), pick)))
    val events = exchange(agent, withTools(answering("t-ids", toolResult(two, "red")), pick), Set(two))
    val three  = called(events)
    shownCalls(events) shouldBe Vector(one, two, three)
    shownResults(events) shouldBe Map(one -> "blue", two -> "red")
    Set(one, two, three) should have size 3
    exchange(agent, answering("t-ids", toolResult(three, "teal")), Set(three))
    client.sent.last.collect { case t: ToolMessage => t.toolCallId.asString -> t.content } shouldBe
      Seq("call_0" -> "blue", "call_0" -> "red", "call_0" -> "teal")

    // nor does another thread's first call share it
    val other = supporting(ScriptedLLMClient.of(callsPick("call_0")))
    called(exchange(other, withTools(input("t-ids-other"), pick))) should not be one
  }

  it should "take no result sent under the model's own id" in {
    val client = ScriptedLLMClient.of(callsPick("call_0"), CompletionFixture.simple("wrong"))
    val agent  = supporting(client)
    val first  = exchange(agent, withTools(input("t-own-id"), pick))
    pendingIds(exchange(agent, answering("t-own-id", toolResult("call_0", "blue")))) shouldBe pendingIds(first)
    client.callCount shouldBe 1
  }

  it should "keep its id to itself when a guardrail took the turn of the call before it back" in {
    val noSecrets = new OutputGuardrail {
      val name: String = "no_secrets"
      def validate(value: String): Result[String] =
        if value.contains("secret") then Left(ValidationError("output", "secret")) else Right(value)
    }
    val client = ScriptedLLMClient.of(
      callsPick("call_0"),
      CompletionFixture.simple("a secret"),
      callsPick("call_0"),
      CompletionFixture.simple("wrong")
    )
    val agent = supporting(client, _.withOutputGuardrails(noSecrets))
    val one   = pendingIds(exchange(agent, withTools(input("t-back"), pick))).loneElement
    val old   = answering("t-back", toolResult(one, "blue"))
    codeOf(exchange(agent, old, Set(one))) shouldBe "llm4s:blocked"
    val two = pendingIds(exchange(agent, withTools(input("t-back", "again"), pick)))
    two should not be Vector(one)
    pendingIds(exchange(agent, old)) shouldBe two
    client.callCount shouldBe 3
  }

  it should "not take an old call's result for a new call the model gave the same id" in {
    val client = ScriptedLLMClient.of(
      callsPick("call_0"),
      CompletionFixture.simple("first"),
      callsPick("call_0"),
      CompletionFixture.simple("second")
    )
    val agent = supporting(client)
    val old   = pendingIds(exchange(agent, withTools(input("t-reused"), pick))).loneElement
    exchange(agent, answering("t-reused", toolResult(old, "blue")), Set(old))
    val third = exchange(agent, withTools(input("t-reused", "again"), pick))
    // a reload: the client's list, with the old result in it
    val messages = snapshot(third)
    val reload   = input("t-reused")
    reload("messages") = ujson.Arr.from(messages)
    val fourth = exchange(agent, reload)
    pendingIds(fourth) shouldBe pendingIds(third)
    client.callCount shouldBe 3
    val now = pendingIds(third).loneElement
    reload("messages") = ujson.Arr.from(messages :+ toolResult(now, "green"))
    finishedResult(exchange(agent, reload, Set(now))) shouldBe Some(ujson.Str("second"))
    client.sent.last.collect { case t: ToolMessage => t.content }.last shouldBe "green"
  }

  it should "reach the client when its id was a server tool's before, in the same run" in {
    val client = ScriptedLLMClient.of(calling(call("call_0", "echo", "hi")), callsPick("call_0"))
    val events = request(supporting(client), withTools(input("t-id-again"), pick))
    events.collect { case ToolCallStart(id, name, _) => id -> name } shouldBe
      Vector("call_0" -> "echo", "call_0" -> "pick_color")
    results(events).map(_._1) shouldBe Vector("call_0")
    pendingIds(events) shouldBe Vector("call_0")
  }

  it should "keep each result with its own tool when an id is used again by a call with invalid arguments" in {
    val badPick = ToolCall(ToolCallId("call_0"), "pick_color", ujson.Obj("current" -> 5))
    val badEcho = ToolCall(ToolCallId("call_0"), "echo", ujson.Obj("text" -> 5))
    val serverFirst =
      ScriptedLLMClient.of(calling(call("call_0", "echo", "hi")), calling(badPick), CompletionFixture.simple("done"))
    val one = request(supporting(serverFirst), withTools(input("t-bad-client"), pick))
    results(one).loneElement._2 should include("echo hi")

    val clientFirst = ScriptedLLMClient.of(callsPick("call_0"), calling(badEcho), CompletionFixture.simple("done"))
    val agent       = supporting(clientFirst)
    request(agent, withTools(input("t-bad-server"), pick))
    val two = request(agent, withTools(answering("t-bad-server", toolResult("call_0", "blue")), pick))
    results(two).loneElement._2 should include("echo")
  }

  it should "take a result with the front end's own text behind it" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-text-behind"), pick))
    val said = ujson.Obj("id" -> "x", "role" -> "assistant", "content" -> "Picked blue")
    finishedResult(request(agent, answering("t-text-behind", toolResult("c1", "blue"), said), Set("c1"))) shouldBe
      Some(ujson.Str("done"))
    toolMessages(client) shouldBe Map("c1" -> "blue")
  }

  // a retried request is the same body twice; a client may also send the old result with no list around it
  Vector[(String, (String, Vector[ujson.Obj], ujson.Obj) => ujson.Obj)](
    "the request that answered an earlier one is sent again" -> { (thread, list, result) =>
      val body = input(thread)
      body("messages") = ujson.Arr.from(list :+ result)
      body
    },
    "an earlier one's result is sent again by itself" -> ((thread, _, result) => answering(thread, result))
  ).zipWithIndex.foreach { case ((what, retry), n) =>
    it should s"leave a new call pending, its id used before, when $what" in {
      val client = ScriptedLLMClient.of(
        callsPick("call_0"),
        CompletionFixture.simple("first"),
        callsPick("call_0"),
        CompletionFixture.simple("wrong")
      )
      val agent  = supporting(client)
      val thread = s"t-retried-$n"
      val first  = exchange(agent, withTools(input(thread), pick))
      val sent   = pendingIds(first).loneElement
      val old    = retry(thread, snapshot(first), toolResult(sent, "blue"))
      finishedResult(exchange(agent, old, Set(sent))) shouldBe Some(ujson.Str("first"))
      val second = exchange(agent, withTools(input(thread, "again"), pick))
      pendingIds(second) should have size 1
      // the late copy
      pendingIds(exchange(agent, old)) shouldBe pendingIds(second)
      client.callCount shouldBe 3
    }
  }

  it should "not take an earlier call's result from a client whose list is behind the thread" in {
    val client = ScriptedLLMClient.of(
      callsPick("call_0"),
      CompletionFixture.simple("first"),
      callsPick("call_0"),
      CompletionFixture.simple("second")
    )
    val agent  = supporting(client)
    val old    = pendingIds(exchange(agent, withTools(input("t-behind"), pick))).loneElement
    val behind = input("t-behind")
    behind("messages") =
      ujson.Arr.from(snapshot(exchange(agent, answering("t-behind", toolResult(old, "blue")), Set(old))))
    // another tab goes on, and its call waits under the model's id used before
    val waiting = pendingIds(exchange(agent, withTools(input("t-behind", "again"), pick)))
    pendingIds(exchange(agent, behind)) shouldBe waiting
    // nor with the old result in its list twice
    val messages = behind("messages").arr.toVector
    val at       = messages.indexWhere(_("role").str == "tool")
    behind("messages") = ujson.Arr.from(messages.take(at + 1) ++ messages.drop(at))
    pendingIds(exchange(agent, behind)) shouldBe waiting
    client.callCount shouldBe 3
  }

  it should "end in an error, not an empty list, when it is sent again and the thread cannot be read" in {
    val unread = new UnreadLatest(1)
    val agent  = supporting(ScriptedLLMClient.of(callsPick("c1")), _.withRuntime(new GraphRuntime(unread.store)))
    val first  = exchange(agent, withTools(input("t-again-unread"), pick))
    unread.armed.set(true)
    val events = exchange(agent, answering("t-again-unread"))
    codeOf(events) shouldBe "llm4s:failed"
    starts(events) shouldBe empty
    events.exists(_.isInstanceOf[MessagesSnapshot]) shouldBe false
    pendingIds(exchange(agent, answering("t-again-unread"))) shouldBe pendingIds(first)
  }

  it should "take a new result with a text behind it, whether the client's list is whole or trimmed" in {
    for trimmed <- Seq(false, true) do
      withClue(s"trimmed: $trimmed ") {
        val client = ScriptedLLMClient.of(
          callsPick("call_0"),
          CompletionFixture.simple("first"),
          callsPick("call_0"),
          CompletionFixture.simple("second")
        )
        val agent  = supporting(client)
        val thread = s"t-current-$trimmed"
        val old    = pendingIds(exchange(agent, withTools(input(thread), pick))).loneElement
        exchange(agent, answering(thread, toolResult(old, "blue")), Set(old))
        val second = exchange(agent, withTools(input(thread, "again"), pick))
        val now    = pendingIds(second).loneElement
        val list   = if trimmed then snapshot(second).takeRight(1) else snapshot(second)
        val said   = ujson.Obj("id" -> "x", "role" -> "assistant", "content" -> "Picked green")
        val json   = input(thread)
        json("messages") = ujson.Arr.from(list :+ toolResult(now, "green") :+ said)
        finishedResult(exchange(agent, json, Set(now))) shouldBe Some(ujson.Str("second"))
        client.sent.last.collect { case t: ToolMessage => t.content } shouldBe Seq("blue", "green")
      }
  }

  it should "leave its id free for a server tool's call once it was rejected, which is sent from its start" in {
    val client =
      ScriptedLLMClient.of(callsPick("call_0"), calling(call("call_0", "echo", "hi")), CompletionFixture.simple("done"))
    val agent = supporting(
      client,
      _.withMiddleware(new ApprovalMiddleware(r => Option.when(r.call.name == "pick_color")("review")))
    )
    val held   = interrupts(request(agent, withTools(input("t-freed"), pick))).loneElement
    val no     = answer(held.id, resolved(ujson.Obj("approved" -> false)))
    val events = request(agent, resuming("t-freed", no))
    events.collect { case ToolCallStart(id, name, _) => id -> name } shouldBe Vector("call_0" -> "echo")
    results(events).map(_._1) shouldBe Vector("call_0")
  }

  it should "read a blank error as none" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-blank"), pick))
    val result = toolResult("c1", "blue")
    result("error") = ""
    request(agent, answering("t-blank", result), Set("c1"))
    toolMessages(client) shouldBe Map("c1" -> "blue")
  }

  it should "not be mistaken for a missing user message: a result nothing waits for is refused as that" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-late"), pick))
    request(agent, answering("t-late", toolResult("c1", "blue")), Set("c1"))
    val late = request(agent, answering("t-late", toolResult("c1", "blue")))
    codeOf(late) shouldBe "llm4s:no_user_message"
    late.last.asInstanceOf[RunError].message should include("no call waits")
  }

  it should "not take the result of a call for the next one of the same turn, made with the same id" in {
    val client = ScriptedLLMClient.of(callsPick("call_0"), callsPick("call_0"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    val old    = pendingIds(exchange(agent, withTools(input("t-same-turn"), pick))).loneElement
    val second = exchange(agent, withTools(answering("t-same-turn", toolResult(old, "blue")), pick), Set(old))
    // no answer lies between the two calls in the list the client resends
    val reload = input("t-same-turn")
    reload("messages") = ujson.Arr.from(snapshot(second))
    pendingIds(exchange(agent, reload)) shouldBe pendingIds(second)
    client.callCount shouldBe 2
  }

  it should "not take an old result for calls the client never saw, nor be stuck on it" in {
    val client = ScriptedLLMClient.of(
      callsPick("call_0"),
      CompletionFixture.simple("first"),
      calling(pickCall("call_0"), pickCall("call_1")),
      CompletionFixture.simple("second"),
      CompletionFixture.simple("third")
    )
    val agent = supporting(client)
    val old   = pendingIds(exchange(agent, withTools(input("t-unseen"), pick))).loneElement
    val list  = snapshot(exchange(agent, answering("t-unseen", toolResult(old, "blue")), Set(old)))
    val again = withTools(input("t-unseen"), pick)
    again("messages") = ujson.Arr.from(list :+ ujson.Obj("id" -> "n", "role" -> "user", "content" -> "again"))
    val lost   = exchange(agent, again) // the client loses this answer, and sends the same list
    val events = exchange(agent, again, pendingIds(lost).toSet)
    finishedResult(events) shouldBe Some(ujson.Str("third"))
    client.sent.last.collect { case t: ToolMessage => t.content }.takeRight(2).foreach { told =>
      ujson.read(told) shouldBe ujson.Obj("error" -> "the client returned no result for this call")
    }
  }

  it should "take each of two results set behind its own call's message, as CopilotKit sets them" in {
    val client = ScriptedLLMClient.of(calling(pickCall("c1"), pickCall("c2")), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-split"), pick))
    def made(id: String) = ujson.Obj(
      "id"   -> s"a-$id",
      "role" -> "assistant",
      "toolCalls" -> ujson.Arr(
        ujson.Obj(
          "id"       -> id,
          "type"     -> "function",
          "function" -> ujson.Obj("name" -> "pick_color", "arguments" -> "{}")
        )
      )
    )
    val split = input("t-split")
    split("messages") = ujson.Arr(made("c1"), toolResult("c1", "red"), made("c2"), toolResult("c2", "blue"))
    request(agent, split, Set("c1", "c2"))
    toolMessages(client) shouldBe Map("c1" -> "red", "c2" -> "blue")
  }

  it should "not hide a server tool's result whose call reuses the id of one the client answered" in {
    val client =
      ScriptedLLMClient.of(callsPick("call_0"), calling(call("call_0", "echo", "hi")), CompletionFixture.simple("done"))
    val agent = supporting(client)
    request(agent, withTools(input("t-same-id"), pick))
    val events = request(agent, answering("t-same-id", toolResult("call_0", "blue")))
    starts(events) shouldBe Vector("call_0")
    results(events).map(_._1) shouldBe Vector("call_0")
  }

  it should "not be answered by a resume entry that names it" in {
    val agent = supporting(ScriptedLLMClient.of(callsPick("c1")))
    request(agent, withTools(input("t-entry"), pick))
    val id = agent.pending(ThreadId("t-entry")).value.value.clientCalls.loneElement._1.value
    codeOf(request(agent, resuming("t-entry", answer(id, resolved(ujson.Str("blue")))))) shouldBe
      "llm4s:interrupt_not_pending"
  }

  // ---- what a client may declare

  private def refusal(policy: ClientToolPolicy, tools: ujson.Value*): String = {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("never"))
    val agent  = supporting(client)
    val json   = input("t-refused")
    json("tools") = ujson.Arr(tools*)
    val events = request(agent, json, options = AguiOptions.default.withClientTools(policy))
    client.callCount shouldBe 0
    codeOf(events) shouldBe "llm4s:invalid_client_tool"
    events should have size 2
    agent.runtime.history(ThreadId("t-refused")).value shouldBe empty
    events.last.asInstanceOf[RunError].message
  }

  "ClientToolPolicy.strict" should "refuse a name that is invalid, repeated or taken, naming it" in {
    val strict = ClientToolPolicy.strict
    refusal(strict, tool("bad name")) should include("bad name")
    refusal(strict, pick, pick) should include("pick_color")
    refusal(strict, tool("echo")) should include("echo")
    refusal(strict, ujson.Str("pick")) should include("tools[0]")
    refusal(strict, pick, ujson.Obj("description" -> "no name")) should include("tools[1]")
    refusal(strict, ujson.Obj("name" -> "x", "description" -> "d", "parameters" -> ujson.Arr())) should include("x")
    refusal(strict, tool("x" * 100000)).length should be < 400
  }

  it should "refuse a name of any agent of the family, and a handoff's" in {
    val target = Agent
      .builder("billing", ScriptedLLMClient.of())
      .withToolSet(SpecTools.set(SpecTools.tool("refund") { (_, _) =>
        ToolOutcome.success(ToolContent.Json(ujson.Null))
      }))
    val agent = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of())
        .withClientToolSupport()
        .withHandoffs(Handoff.to("billing", target, "billing"))
    )
    for name <- Seq("refund", "handoff_to_billing") do
      codeOf(request(agent, withTools(input("t-family"), tool(name)))) shouldBe "llm4s:invalid_client_tool"
  }

  it should "refuse more tools, longer descriptions, larger or deeper schemas than it allows, and their total" in {
    val strict       = ClientToolPolicy.strict
    def many(n: Int) = (1 to n).map(i => tool(s"t$i"))
    accepted(strict, many(32)*)
    refusal(strict, many(33)*) should include("32")

    accepted(strict, tool("d", description = "é" * 1024))
    refusal(strict, tool("d", description = "é" * 1024 + "x")) should include("2048")

    def sized(bytes: Int) = {
      val empty = ujson.write(ujson.Obj("type" -> "object", "title" -> "")).length
      ujson.Obj("type" -> "object", "title" -> "x" * (bytes - empty))
    }
    accepted(strict, tool("s", parameters = sized(16 * 1024)))
    refusal(strict, tool("s", parameters = sized(16 * 1024 + 1))) should include("16384")

    accepted(strict, tool("deep", parameters = nested(16)))
    refusal(strict, tool("deep", parameters = nested(17))) should include("16")
    refusal(strict, tool("deep", parameters = nested(20001))) should include("16")

    val quarter = 16 * 1024
    def four(extra: Int) =
      (1 to 4).map(i => tool(s"a$i", description = "", parameters = sized(quarter - 2 + (if i == 4 then extra else 0))))
    accepted(strict, four(0)*)
    refusal(strict, four(1)*) should include("65536")
  }

  it should "refuse a name off its allow-list" in {
    val only = ClientToolPolicy.strict.withAllow(Set("pick_color"))
    accepted(only, pick)
    refusal(only, pick, tool("delete_all")) should include("delete_all")
  }

  it should "refuse a schema keyword llm4s cannot check, naming it, which lenient schemas keep unchecked" in {
    val lenient = ClientToolPolicy.strict.withLenientSchemas(true)
    val unsupported = Seq(
      "oneOf"                -> ujson.Arr(ujson.Obj("type" -> "string")),
      "$ref"                 -> ujson.Str("#/$defs/Color"),
      "additionalProperties" -> ujson.Obj("type" -> "string")
    )
    for (keyword, value) <- unsupported do
      val schema = ujson.Obj("type" -> "object", keyword -> value)
      refusal(ClientToolPolicy.strict, tool("odd", parameters = schema)) should include(keyword)
      accepted(lenient, tool("odd", parameters = schema)).loneElement.parameters shouldBe schema
    for (keyword, value) <- Seq(
        "additionalProperties" -> ujson.Bool(false),
        "$schema"              -> ujson.Str("https://json-schema.org/draft/2020-12/schema"),
        "title"                -> ujson.Str("Color")
      )
    do
      accepted(ClientToolPolicy.strict, tool("fine", parameters = ujson.Obj("type" -> "object", keyword -> value)))
      accepted(lenient, tool("fine", parameters = ujson.Obj("type" -> "object", keyword -> value)))
  }

  it should "still check what it can of a lenient schema, and fail no run on a malformed one" in {
    val lenient = Options.withClientTools(ClientToolPolicy.strict.withLenientSchemas(true))
    val odd = ujson.Obj(
      "type" -> "object",
      "properties" -> ujson.Obj(
        "current" -> ujson.Obj("type" -> "string", "format" -> "color", "pattern" -> "("),
        "n"       -> ujson.Obj("type" -> "integer", "minimum" -> "x"),
        "any"     -> ujson.Obj("type" -> "any"),
        "deep"    -> ujson.Arr()
      ),
      "required" -> ujson.Arr("current", "n"),
      "enum"     -> "x",
      "anyOf"    -> ujson.Obj()
    )
    val client = ScriptedLLMClient.of(
      calling(ToolCall(ToolCallId("c1"), "odd", ujson.Obj("current" -> "red"))),
      calling(ToolCall(ToolCallId("c2"), "odd", ujson.Obj("current" -> "red", "n" -> 1, "deep" -> 2, "any" -> "x"))),
      CompletionFixture.simple("done")
    )
    val events =
      request(supporting(client), withTools(input("t-lenient"), tool("odd", parameters = odd)), options = lenient)
    // c1 has no `n`: the model is told, and only the call that passes reaches the client
    toolMessages(client)("c1") should include("n")
    pendingIds(events) shouldBe Vector("c2")
  }

  it should "tell the model a result over its limit failed, so the list that holds it locks no thread" in {
    val options = AguiOptions.default.withClientTools(ClientToolPolicy.strict.withMaxResultBytes(100))
    val error   = toolResult("c1", "")
    error("error") = "x" * 101
    for (result, i) <- Seq(toolResult("c1", "é" * 51), error).zipWithIndex do
      val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
      val agent  = supporting(client)
      request(agent, withTools(input(s"t-large-$i"), pick), options = options)
      val events = request(agent, answering(s"t-large-$i", result), Set("c1"), options)
      finishedResult(events) shouldBe Some(ujson.Str("done"))
      toolMessages(client)("c1") should include("more than 100 bytes")
      (toolMessages(client)("c1") should not).include("éé")
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-fits"), pick), options = options)
    request(agent, answering("t-fits", toolResult("c1", "é" * 50)), Set("c1"), options)
    toolMessages(client) shouldBe Map("c1" -> "é" * 50)
  }

  it should "hold each limit it is given, as it holds the defaults" in {
    val strict = ClientToolPolicy.strict
    val two    = Vector(tool("a", description = ""), tool("b", description = ""))
    val each   = ujson.write(two.head("parameters")).length + 1
    // the tools at each limit are taken, and one over it is refused, naming the limit
    def holds(at: ClientToolPolicy, over: ClientToolPolicy, limit: Int)(tools: ujson.Value*) = {
      at.decode(ujson.Arr(tools*)).value should have size tools.size
      over.decode(ujson.Arr(tools*)).left.value should include(limit.toString)
    }
    holds(strict.withMaxDescriptionBytes(4), strict.withMaxDescriptionBytes(3), 3)(tool("a", description = "four"))
    holds(strict.withMaxSchemaBytes(each - 1), strict.withMaxSchemaBytes(each - 2), each - 2)(two.head)
    holds(strict.withMaxSchemaDepth(3), strict.withMaxSchemaDepth(2), 2)(tool("a", parameters = nested(3)))
    holds(strict.withMaxTotalBytes(2 * each), strict.withMaxTotalBytes(2 * each - 1), 2 * each - 1)(two*)
    // a limit below its least value is that value
    strict.withMaxDescriptionBytes(-1) shouldBe strict.withMaxDescriptionBytes(0)
    strict.withMaxSchemaBytes(-1) shouldBe strict.withMaxSchemaBytes(0)
    strict.withMaxSchemaDepth(0) shouldBe strict.withMaxSchemaDepth(1)
    strict.withMaxTotalBytes(-1) shouldBe strict.withMaxTotalBytes(0)
    strict.withAllow(Set("a")).withAllow(None) shouldBe strict
  }

  it should "take a tool with no description or parameters, and refuse either, or the list, of the wrong shape" in {
    val strict = ClientToolPolicy.strict
    val bare   = strict.decode(ujson.Arr(ujson.Obj("name" -> "bare"))).value.loneElement
    bare shouldBe strict.decode(ujson.Arr(tool("bare", description = "", parameters = ujson.Obj()))).value.loneElement
    refusal(strict, ujson.Obj("name" -> "odd", "description" -> 1)) should include("description")
    strict.decode(ujson.Str("pick")).left.value should include("not an array")
  }

  it should "measure a result of several parts as the JSON they are written as" in {
    val content = ToolContent.Parts(Vector(ContentPart.Text("a"), ContentPart.Text("é")))
    val bytes   = upickle.default.write[ToolContent](content).getBytes("UTF-8").length
    val result  = ClientToolResult(content)
    ClientToolPolicy.strict.withMaxResultBytes(bytes).admits(result) shouldBe true
    ClientToolPolicy.strict.withMaxResultBytes(bytes - 1).admits(result) shouldBe false
    // its error counts too
    ClientToolPolicy.strict.withMaxResultBytes(bytes).admits(result.withError("x")) shouldBe false
  }

  it should "refuse tools for an agent not built to offer them" in {
    val agent = built(Agent.builder("assistant", ScriptedLLMClient.of()))
    codeOf(request(agent, withTools(input("t-unsupported"), pick))) shouldBe "llm4s:invalid_client_tool"
  }

  "ClientToolPolicy.none" should "ignore tools and count them, whatever their shape, as without client tools" in {
    val metrics = new RecordingMetrics
    for (tools, i) <- Seq[ujson.Value](ujson.Arr(pick), ujson.Arr(1, "x"), ujson.Str("odd")).zipWithIndex do
      val client = ScriptedLLMClient.of(CompletionFixture.simple("hi"))
      val json   = input(s"t-none-$i")
      json("tools") = tools
      val events = request(supporting(client), json, options = AguiOptions.default.withMetrics(metrics))
      finishedResult(events) shouldBe Some(ujson.Str("hi"))
      client.calls(0)._2.tools.map(_.name) shouldBe Seq("echo")
    metrics.counts(Ignored -> Seq("assistant", "tools")) shouldBe 3.0
    AguiOptions.default.clientTools shouldBe ClientToolPolicy.none
    AguiOptions.default.onUnanswered shouldBe AguiUnanswered.Decline
  }

  it should "leave an agent built without client tools as it was: a call to a tool nobody has is bound to its interrupt" in {
    val agent =
      built(Agent.builder("assistant", ScriptedLLMClient.of(callsPick("c1"))).withInterruptBefore(AgentNode.Tool))
    val events = request(agent, input("t-plain"))
    interrupts(events).loneElement.toolCallId shouldBe Some("c1")
    shownCalls(events) shouldBe Vector("c1")
  }

  it should "still take the result of a call that already waits, so turning it on and off strands no thread" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    request(agent, withTools(input("t-off"), pick))
    val events = request(agent, answering("t-off", toolResult("c1", "blue")), Set("c1"), AguiOptions.default)
    finishedResult(events) shouldBe Some(ujson.Str("done"))
  }

  // ---- tenancy, metrics, later turns

  "AguiRun with client tools" should "not take a result for another tenant's thread" in {
    val client = ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"))
    val agent  = supporting(client)
    val mine   = AguiScope.Tenant(TenantId("a"), Principal("p"))
    request(agent, withTools(input("t-tenant"), pick), scope = mine)
    val theirs = AguiScope.Tenant(TenantId("b"), Principal("q"))
    codeOf(request(agent, answering("t-tenant", toolResult("c1", "blue")), scope = theirs)) shouldBe "llm4s:failed"
    client.callCount shouldBe 1
    finishedResult(request(agent, answering("t-tenant", toolResult("c1", "blue")), Set("c1"), scope = mine)) shouldBe
      Some(ujson.Str("done"))
  }

  it should "count what is offered, called, answered, declined and refused, by agent only" in {
    val metrics = new RecordingMetrics
    val options = Options.withMetrics(metrics)
    val agent = supporting(
      ScriptedLLMClient.of(
        calling(pickCall("c1"), pickCall("c2")),
        callsPick("c3"),
        CompletionFixture.simple("done"),
        CompletionFixture.simple("stopped")
      )
    )
    request(agent, withTools(input("t-count"), pick, tool("other")), options = options)
    // sent again, not called again
    request(agent, answering("t-count"), options = options)
    request(agent, answering("t-count", toolResult("c1", "a")), Set("c1"), options)
    request(agent, withTools(answering("t-count", toolResult("c2", "b")), pick), Set("c2"), options)
    request(agent, input("t-count", "stop"), Set("c3"), options)
    request(agent, withTools(input("t-count"), tool("echo")), options = options)
    def count(outcome: String) = metrics.counts.get("llm4s.agui.client.tools" -> Seq("assistant", outcome))
    count("offered") shouldBe Some(2.0)
    count("called") shouldBe Some(3.0)
    count("answered") shouldBe Some(2.0)
    count("declined") shouldBe Some(1.0)
    count("refused") shouldBe Some(1.0)
  }

  it should "offer the tools again to the run that takes a result, and to the turn after" in {
    val client =
      ScriptedLLMClient.of(callsPick("c1"), CompletionFixture.simple("done"), CompletionFixture.simple("bye"))
    val agent = supporting(client)
    request(agent, withTools(input("t-offer"), pick))
    request(agent, withTools(answering("t-offer", toolResult("c1", "x")), pick), Set("c1"))
    request(agent, input("t-offer", "bye"))
    client.calls.map(_._2.tools.map(_.name)).toVector shouldBe
      Vector(Seq("echo", "pick_color"), Seq("echo", "pick_color"), Seq("echo"))
  }
}

object AguiClientToolsSpec {
  import org.scalatest.Assertions.{ fail, withClue }

  val Options: AguiOptions = AguiOptions.default.withClientTools(ClientToolPolicy.strict)
  val Ignored: String      = "llm4s.agui.ignored"

  /** A frontend tool as a client declares it in `RunAgentInput.tools`. */
  def tool(
    name: String,
    description: String = "d",
    parameters: ujson.Obj = ujson.Obj("type" -> "object")
  ): ujson.Obj = ujson.Obj("name" -> name, "description" -> description, "parameters" -> parameters)

  val pick: ujson.Obj = tool(
    "pick_color",
    "Lets the user pick a colour",
    ujson.Obj("type" -> "object", "properties" -> ujson.Obj("current" -> ujson.Obj("type" -> "string")))
  )

  def pickCall(id: String): ToolCall    = ToolCall(ToolCallId(id), "pick_color", ujson.Obj("current" -> "red"))
  def callsPick(id: String): Completion = calling(pickCall(id))

  /** An object schema nested `depth` containers deep, itself counted. */
  def nested(depth: Int): ujson.Obj =
    val root    = ujson.Obj("type" -> "object")
    val default = (2 to depth).foldLeft[ujson.Value](ujson.Num(1))((inner, _) => ujson.Arr(inner))
    if depth > 1 then root("default") = default
    root

  val approveAll: ApprovalMiddleware = new ApprovalMiddleware(_ => Some("review"))

  /** An agent with the `echo` server tool, built to offer client tools. */
  def supporting(client: ScriptedLLMClient, more: AgentBuilder => AgentBuilder = identity): Agent =
    val echo = SpecTools.tool("echo")((t, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(s"echo ${t.text}"))))
    built(more(Agent.builder("assistant", client).withToolSet(SpecTools.set(echo)).withClientToolSupport()))

  def withTools(json: ujson.Obj, tools: ujson.Value*): ujson.Obj =
    json("tools") = ujson.Arr(tools.map(ujson.copy)*)
    json

  def toolResult(id: String, content: String): ujson.Obj =
    ujson.Obj("id" -> s"result-$id", "role" -> "tool", "toolCallId" -> id, "content" -> content)

  /** The input a client sends after running its tools: its list, `results` last, and no new user message. */
  def answering(thread: String, results: ujson.Obj*): ujson.Obj =
    val json = input(thread)
    json("messages") = ujson.Arr(
      (Seq(
        ujson.Obj("id" -> "u", "role" -> "user", "content"      -> "go"),
        ujson.Obj("id" -> "a", "role" -> "assistant", "content" -> "")
      ) ++ results)*
    )
    json

  def resuming(thread: String, entries: ujson.Obj*): ujson.Obj =
    val json = answering(thread)
    json("resume") = ujson.Arr(entries*)
    json

  /**
   * [[exchange]] for a test that names calls as its model does ("c1"): a client tool's call has an id of its own on the
   * wire, so the ids in `json` and `answering` are replaced by those of the thread's last call with each, and the ones
   * in the events by the model's. The tests of the ids themselves use [[exchange]].
   */
  def request(
    agent: Agent,
    json: ujson.Value,
    answering: Set[String] = Set.empty,
    options: AguiOptions = Options,
    scope: AguiScope = AguiScope.Unscoped
  ): Vector[AguiEvent] =
    val thread = json("threadId").str
    val before = wireIds(agent, thread, scope).toMap
    // `messages` alone: a test may nest a tool's schema very deep
    val sent = ujson.Obj.from(json.obj.toVector.map {
      case ("messages", ms) => "messages" -> replaced(ms, Set("toolCallId", "id"), before)
      case other            => other
    })
    val events            = exchange(agent, sent, answering.map(id => before.getOrElse(id, id)), options, scope)
    val models            = wireIds(agent, thread, scope).map(_.swap).toMap
    def model(id: String) = models.getOrElse(id, id)
    events.map {
      case ToolCallStart(id, name, parent)             => ToolCallStart(model(id), name, parent)
      case ToolCallArgs(id, args)                      => ToolCallArgs(model(id), args)
      case ToolCallEnd(id)                             => ToolCallEnd(model(id))
      case ToolCallResult(message, id, content, error) => ToolCallResult(message, model(id), content, error)
      case MessagesSnapshot(ms) => MessagesSnapshot(ms.map(replaced(_, Set("toolCallId", "id"), models).obj))
      case f @ RunFinished(_, _, _, AguiOutcome.ClientTools(ids, is), _) =>
        f.copy(outcome = AguiOutcome.ClientTools(ids.map(model), is))
      case other => other
    }

  /** The model's id and the wire's, of each call in the thread that is not a server tool's, in order. */
  private def wireIds(agent: Agent, thread: String, scope: AguiScope): Vector[(String, String)] =
    val config = scope match
      case AguiScope.Tenant(tenant, principal) => RunConfig().withTenantId(tenant).withPrincipal(principal)
      case AguiScope.Unscoped                  => RunConfig()
    for
      checkpoint <- agent.runtime.history(ThreadId(thread), limit = 1, config = config).toOption.toVector.flatten
      messages   <- checkpoint.snapshot.state.get("messages").toVector
      stored     <- upickle.default.read[Vector[StoredMessage]](messages.value)
      call <- stored.message match
        case a: AssistantMessage => a.toolCalls.filter(_.name != "echo").toVector
        case _                   => Vector.empty
    yield call.id.asString -> AguiMessages.clientId(ThreadId(thread), stored.id, call.id)

  private def replaced(json: ujson.Value, keys: Set[String], ids: Map[String, String]): ujson.Value = json match
    case ujson.Obj(fields) =>
      ujson.Obj.from(fields.toVector.map {
        case (key, ujson.Str(id)) if keys(key) => key -> ujson.Str(ids.getOrElse(id, id))
        case (key, value)                      => key -> replaced(value, keys, ids)
      })
    case ujson.Arr(items) => ujson.Arr.from(items.map(replaced(_, keys, ids)))
    case other            => other

  /** One request, its events as the client gets them, each checked against the schema and the ordering rules. */
  def exchange(
    agent: Agent,
    json: ujson.Value,
    answering: Set[String] = Set.empty,
    options: AguiOptions = Options,
    scope: AguiScope = AguiScope.Unscoped
  ): Vector[AguiEvent] =
    val seen  = new Seen
    val input = AguiInput.parse(json).fold(e => fail(e.message), identity)
    AguiRun.stream(agent, input, scope, options)(seen.emit)
    val events = seen.all
    withClue(events.map(_.eventType)) {
      val invalid = events.flatMap(e => AguiSchema.errors(e.toJson))
      if invalid.nonEmpty then fail(invalid.mkString("; "))
      val broken = AguiOrdering.violations(events, answering)
      if broken.nonEmpty then fail(broken.mkString("; "))
    }
    events

  /** The tools `policy` lets a request declare, once the model is offered them. */
  def accepted(policy: ClientToolPolicy, tools: ujson.Value*): Vector[org.llm4s.agent.graph.tool.ClientToolSpec] =
    val client = ScriptedLLMClient.of(CompletionFixture.simple("ok"))
    val events =
      request(
        supporting(client),
        withTools(input("t-ok"), tools*),
        options = AguiOptions.default.withClientTools(policy)
      )
    events.last match
      case _: RunFinished => ()
      case other          => fail(s"refused: $other")
    val offered = client.calls(0)._2.tools.map(_.name).tail
    if offered != tools.map(_("name").str) then fail(s"offered $offered")
    policy.decode(ujson.Arr(tools*)).fold(fail(_), identity)

  def codeOf(events: Vector[AguiEvent]): String = events.last match
    case RunError(_, Some(code)) => code
    case other                   => fail(s"expected RUN_ERROR, got $other")

  def outcome(events: Vector[AguiEvent]): ujson.Obj = events.last match
    case f: RunFinished => f.outcome.toJson
    case other          => fail(s"expected RUN_FINISHED, got $other")

  def pendingIds(events: Vector[AguiEvent]): Vector[String] =
    outcome(events)("type") match
      case ujson.Str("success") => outcome(events)("pendingToolCallIds").arr.map(_.str).toVector
      case other                => fail(s"expected success, got $other")

  def interrupts(events: Vector[AguiEvent]): Vector[AguiInterrupt] = events.last match
    case RunFinished(_, _, _, AguiOutcome.Interrupt(is), _)      => is
    case RunFinished(_, _, _, AguiOutcome.ClientTools(_, is), _) => is
    case other                                                   => fail(s"expected an interrupt, got $other")

  def coreTypes(events: Vector[AguiEvent]): Vector[String] = events.map(_.eventType).filterNot(_ == "CUSTOM")

  /** The closing snapshot's messages, as role and text. */
  def texts(events: Vector[AguiEvent]): Vector[(String, String)] =
    snapshot(events).map(m => m("role").str -> m.value.get("content").fold("")(_.str))

  /** The text messages streamed, each whole, in order. */
  def streamed(events: Vector[AguiEvent]): Vector[String] =
    events
      .collect { case TextMessageStart(id) => id }
      .map(id => events.collect { case TextMessageContent(`id`, delta) => delta }.mkString)

  def notTaken(events: Vector[AguiEvent]): Vector[ujson.Value] =
    events.collect { case Custom("llm4s.message_not_taken", value) => value }

  def snapshot(events: Vector[AguiEvent]): Vector[ujson.Obj] =
    events.collect { case MessagesSnapshot(ms) => ms }.lastOption.getOrElse(fail("no MESSAGES_SNAPSHOT"))

  /** The calls the closing snapshot's assistant messages list. */
  def shownCalls(events: Vector[AguiEvent]): Vector[String] =
    snapshot(events).flatMap(_.value.get("toolCalls")).flatMap(_.arr.map(_("id").str))

  def shownResults(events: Vector[AguiEvent]): Map[String, String] =
    snapshot(events).collect { case m if m("role").str == "tool" => m("toolCallId").str -> m("content").str }.toMap

  /** The `tool` messages of the last request the model was sent, by call id. */
  def toolMessages(client: ScriptedLLMClient): Map[String, String] =
    client.sent.last.collect { case t: ToolMessage => t.toolCallId.asString -> t.content }.toMap

  /** A store whose `nth` read of a thread's latest checkpoint fails, counted once [[armed]]. */
  final class UnreadLatest(nth: Int) {
    val armed         = new AtomicBoolean(false)
    private val reads = new AtomicInteger(0)
    val store: Checkpointer = AguiRunSpec.intercepted { (method, args) =>
      Option.when(method == "history" && args.contains(None) && armed.get && reads.incrementAndGet() == nth)(
        Left(ValidationError("store", "a read that failed"))
      )
    }
  }

  /** Refuses every call before it runs, asking nobody. */
  final class Denying extends AgentMiddleware {
    val id: MiddlewareId = MiddlewareId("denying")
    override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome =
      ToolOutcome.Error("denied here")
  }
}
