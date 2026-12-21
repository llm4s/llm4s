package org.llm4s.agent.agui

import org.llm4s.agent.*
import org.llm4s.agent.AgentFixture.built
import org.llm4s.agent.AgentPendingSpec.{ Answer, Confirm, EnvGate }
import org.llm4s.agent.SpecTools.{ call, calling, Text }
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.delegation.{ DelegatedAnswers, DelegationConfig, DelegationMiddleware }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.tool.{ AgentTool, LockKey, ToolContent, ToolContext, ToolOutcome }
import org.llm4s.agent.graph.toolloop.{ Messages as StoredMessages, ToolLoop }
import org.llm4s.agent.guardrails.OutputGuardrail
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.chaining.*

/**
 * Slice U2 of #2451: `AguiRun`, an AG-UI request run in-process against an agent with a scripted model (design,
 * decisions 2, 4, 6 and 7, and the U2 row of its slice plan). Every sequence is checked against AG-UI's 1.0 schema and
 * the ordering checker; the expected values come from the design, not from running the code.
 */
class AguiRunSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement {
  import AguiRunSpec.*

  // ---- a plain answer, and the client's runId

  "AguiRun" should "stream a plain answer: text events, the closing snapshot and RUN_FINISHED echoing the client's runId" in {
    val agent  = streaming(ScriptedLLMClient.of(CompletionFixture.simple("Hello there")))
    val events = runAgui(agent, input("t-plain", "hi"))

    val started = events.head.asInstanceOf[RunStarted]
    started.runId shouldBe ClientRun
    started.llm4sRunId shouldBe defined
    started.llm4sRunId should not be Some(ClientRun)
    events.collect { case TextMessageContent(_, d) => d }.mkString shouldBe "Hello there"
    snapshotTexts(events) shouldBe Vector("user" -> "hi", "assistant" -> "Hello there")
    events.last shouldBe a[RunFinished]
    val finished = events.last.asInstanceOf[RunFinished]
    finished.runId shouldBe ClientRun
    finished.threadId shouldBe "t-plain"
    finished.result shouldBe Some(ujson.Str("Hello there"))
    finished.outcome shouldBe AguiOutcome.Success
  }

  it should "log a client's thread id with its control characters replaced and its length bounded" in {
    AguiRun.loggable("t-1") shouldBe "t-1"
    AguiRun.loggable("t\r\n2026 WARN forged\u0000\u007f\u0085\u2028\tend") shouldBe "t??2026 WARN forged?????end"
    AguiRun.loggable("a" * 500) shouldBe ("a" * AguiRun.LoggedLength) + "..."
    AguiRun.loggable("a" * AguiRun.LoggedLength) shouldBe "a" * AguiRun.LoggedLength
  }

  it should "refuse an invalid client runId before anything runs, echoing it, with no llm4s run id" in {
    for bad <- Seq("", "has space", "slash/no", "x" * 129) do
      val client = ScriptedLLMClient.of(CompletionFixture.simple("never"))
      val events = runAgui(plain(client), input("t-bad-run", runId = bad))
      events.head shouldBe RunStarted("t-bad-run", bad, None)
      codeOf(events) shouldBe "llm4s:invalid_run_id"
      events should have size 2
      client.callCount shouldBe 0
    val ok    = ScriptedLLMClient.of(CompletionFixture.simple("a"), CompletionFixture.simple("b"))
    val agent = plain(ok)
    finishedResult(runAgui(agent, input("t-ok-run-1", runId = "a.B_c:d-9"))) shouldBe Some(ujson.Str("a"))
    finishedResult(runAgui(agent, input("t-ok-run-2", runId = "y" * 128))) shouldBe Some(ujson.Str("b"))
  }

  it should "refuse a protocolVersion whose major is not 1, and take 1.x or none" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("a"), CompletionFixture.simple("b"))
    val agent  = plain(client)
    codeOf(runAgui(agent, input("t-v2", version = Some("2.0")))) shouldBe "llm4s:unsupported_version"
    client.callCount shouldBe 0
    finishedResult(runAgui(agent, input("t-v1", version = Some("1.0")))) shouldBe Some(ujson.Str("a"))
    finishedResult(runAgui(agent, input("t-v-none"))) shouldBe Some(ujson.Str("b"))
  }

  it should "refuse input whose last message is not a user message" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("never"))
    val json   = input("t-no-user")
    json("messages") = ujson.Arr(ujson.Obj("id" -> "a", "role" -> "assistant", "content" -> "hi"))
    val events = runAgui(plain(client), json)
    codeOf(events) shouldBe "llm4s:no_user_message"
    events.head shouldBe RunStarted("t-no-user", ClientRun, None)
    client.callCount shouldBe 0
  }

  // ---- approvals across two requests

  it should "suspend on an approval, then resume it approved, edited, rejected with and without a reason, and cancelled" in {
    final case class Case(name: String, answer: ujson.Obj, ran: Vector[String], result: String)
    val cases = Seq(
      Case("approved", resolved(ujson.Obj("approved" -> true)), Vector("prod"), "deployed prod"),
      Case(
        "edited",
        resolved(ujson.Obj("approved" -> true, "editedArgs" -> ujson.Obj("text" -> "staging"))),
        Vector("staging"),
        "deployed staging"
      ),
      Case(
        "rejected",
        resolved(ujson.Obj("approved" -> false, "reason" -> "not on a Friday")),
        Vector(),
        "not on a Friday"
      ),
      Case("rejected-bare", resolved(ujson.Obj("approved" -> false)), Vector(), "rejected by the user"),
      Case(
        "rejected-blank",
        resolved(ujson.Obj("approved" -> false, "reason" -> " ")),
        Vector(),
        "rejected by the user"
      ),
      Case("cancelled", ujson.Obj("status" -> "cancelled"), Vector(), "cancelled by the user")
    )
    for c <- cases do
      withClue(c.name) {
        val ran = new CopyOnWriteArrayList[String]()
        val agent =
          approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("done")), ran)
        val thread = s"t-approval-${c.name}"
        val first  = runAgui(agent, input(thread, "deploy"))
        starts(first) shouldBe Vector("c1")
        val interrupt = interrupts(first).loneElement
        interrupt.reason shouldBe "tool_call"
        interrupt.toolCallId shouldBe Some("c1")
        interrupt.message shouldBe Some("review c1")
        coreTypes(first).takeRight(3) shouldBe Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")

        val second = runAgui(agent, resuming(thread, answer(interrupt.id, c.answer)), answering = Set("c1"))
        starts(second) shouldBe empty
        results(second).map(_._1) shouldBe Vector("c1")
        results(second).head._2 should include(c.result)
        finishedResult(second) shouldBe Some(ujson.Str("done"))
        ran.asScala.toVector shouldBe c.ran
        second.head.asInstanceOf[RunStarted].llm4sRunId shouldBe defined
      }
  }

  it should "refuse an approval answer that is not {approved, editedArgs?, reason?}, resuming nothing" in {
    for payload <- Seq(
        Some(ujson.Obj("approved" -> "yes")),
        Some(ujson.Str("ok")),
        None,
        Some(ujson.Obj("approved" -> true, "editedArgs" -> "x"))
      )
    do
      withClue(payload) {
        val ran    = new CopyOnWriteArrayList[String]()
        val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("done"))
        val agent  = approving(client, ran)
        val thread = s"t-invalid-${payload.hashCode}"
        val id     = interrupts(runAgui(agent, input(thread, "deploy"))).loneElement.id
        val entry  = ujson.Obj("interruptId" -> id, "status" -> "resolved")
        payload.foreach(p => entry("payload") = p)
        val events = runAgui(agent, resumingWith(thread, entry))
        codeOf(events) shouldBe "llm4s:invalid_payload"
        events.head shouldBe RunStarted(thread, ClientRun, None)
        agent.pending(ThreadId(thread)).value shouldBe defined
        ran.asScala shouldBe empty
        client.callCount shouldBe 1
      }
  }

  it should "send only TOOL_CALL_RESULT on resume for an edit refused for its locks and for edited arguments that fail validation" in {
    val ran = new CopyOnWriteArrayList[String]()
    val write = AgentTool(SpecTools.spec("write").withLocks(t => Set(LockKey(t.text)))) { (t, _) =>
      ran.add(t.text)
      ToolOutcome.success(ToolContent.Json(ujson.Str(s"wrote ${t.text}")))
    }
    def agentWith(client: ScriptedLLMClient) = built(
      Agent
        .builder("assistant", client)
        .withToolSet(SpecTools.set(write))
        .withMiddleware(new ApprovalMiddleware(r => Option.when(r.call.arguments("text").str == "/prod")("review")))
    )

    // c1 waits for approval while c2, on another lock, runs beside it; an edit onto c2's lock is refused
    val locks = agentWith(
      ScriptedLLMClient.of(
        calling(call("c1", "write", "/prod"), call("c2", "write", "/tmp")),
        CompletionFixture.simple("ok")
      )
    )
    val first = runAgui(locks, input("t-locks", "write"))
    // the two calls start in parallel, in either order, each once
    starts(first) should contain theSameElementsAs Vector("c1", "c2")
    val id = interrupts(first).loneElement.id
    val second = runAgui(
      locks,
      resuming(
        "t-locks",
        answer(id, resolved(ujson.Obj("approved" -> true, "editedArgs" -> ujson.Obj("text" -> "/tmp"))))
      ),
      answering = Set("c1")
    )
    starts(second) shouldBe empty
    results(second).loneElement._1 shouldBe "c1"
    results(second).loneElement._2 should include(ToolLoop.EditTakesLocks)
    ran.asScala.toVector shouldBe Vector("/tmp")

    // edited arguments the tool's schema refuses: a result, never a start
    ran.clear()
    val invalid = agentWith(ScriptedLLMClient.of(calling(call("c1", "write", "/prod")), CompletionFixture.simple("ok")))
    val parked  = runAgui(invalid, input("t-invalid-edit", "write"))
    starts(parked) shouldBe Vector("c1")
    val resumed = runAgui(
      invalid,
      resuming(
        "t-invalid-edit",
        answer(
          interrupts(parked).loneElement.id,
          resolved(ujson.Obj("approved" -> true, "editedArgs" -> ujson.Obj("wrong" -> 1)))
        )
      ),
      answering = Set("c1")
    )
    starts(resumed) shouldBe empty
    results(resumed).map(_._1) shouldBe Vector("c1")
    events(resumed).collect { case r: ToolCallResult => r.isError }.loneElement shouldBe true
    ran.asScala shouldBe empty
  }

  // ---- questions and breakpoints

  it should "resume a middleware question raised around a tool call, its start sent once in the suspending run" in {
    val agent = built(
      Agent
        .builder(
          "assistant",
          ScriptedLLMClient.of(calling(call("c1", "deploy", "eu")), CompletionFixture.simple("done"))
        )
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new EnvGate)
    )
    val first = runAgui(agent, input("t-middleware", "deploy"))
    starts(first) shouldBe Vector("c1")
    val interrupt = interrupts(first).loneElement
    interrupt.reason shouldBe "llm4s:middleware_question"
    interrupt.toolCallId shouldBe Some("c1")

    val second =
      runAgui(agent, resuming("t-middleware", answer(interrupt.id, resolved(ujson.Obj("env" -> "eu")))), Set("c1"))
    starts(second) shouldBe empty
    results(second).map(_._1) shouldBe Vector("c1")
    finishedResult(second) shouldBe Some(ujson.Str("done"))
  }

  it should "resume a before-call breakpoint: no start in either run, its result in the second" in {
    val agent = built(
      Agent
        .builder(
          "assistant",
          ScriptedLLMClient.of(calling(call("c1", "deploy", "one")), CompletionFixture.simple("done"))
        )
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withInterruptBefore(AgentNode.Tool)
    )
    val first = runAgui(agent, input("t-before", "deploy"))
    starts(first) shouldBe empty
    val interrupt = interrupts(first).loneElement
    interrupt.reason shouldBe "llm4s:breakpoint"
    interrupt.toolCallId shouldBe Some("c1")

    // a breakpoint's answer is null, whatever the payload
    val second =
      runAgui(agent, resuming("t-before", answer(interrupt.id, resolved(ujson.Obj("anything" -> 1)))), Set("c1"))
    starts(second) shouldBe empty
    results(second).map(_._1) shouldBe Vector("c1")
    finishedResult(second) shouldBe Some(ujson.Str("done"))
  }

  it should "resume a breakpoint on no tool call" in {
    val agent = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(CompletionFixture.simple("held answer")))
        .withInterruptAfter(AgentNode.Model)
    )
    val first     = runAgui(agent, input("t-after", "hi"))
    val interrupt = interrupts(first).loneElement
    interrupt.reason shouldBe "llm4s:breakpoint"
    interrupt.toolCallId shouldBe None
    val second = runAgui(agent, resuming("t-after", answer(interrupt.id, ujson.Obj("status" -> "resolved"))))
    finishedResult(second) shouldBe Some(ujson.Str("held answer"))
  }

  it should "resume a tool question with the payload as its answer" in {
    val agent = asker(ScriptedLLMClient.of(calling(call("c1", "confirm", "go")), CompletionFixture.simple("done")))
    val first = runAgui(agent, input("t-question", "ask"))
    starts(first) shouldBe Vector("c1")
    val interrupt = interrupts(first).loneElement
    interrupt.reason shouldBe "input_required"
    interrupt.toolCallId shouldBe Some("c1")

    val second =
      runAgui(agent, resuming("t-question", answer(interrupt.id, resolved(ujson.Obj("ok" -> true)))), Set("c1"))
    starts(second) shouldBe empty
    results(second).loneElement._2 should include("really go? true")
    finishedResult(second) shouldBe Some(ujson.Str("done"))
  }

  it should "send a tool's answer schema with its question, and again to a client that reloads (RFC 0016)" in {
    val tool = new AgentTool.Asking[Text, Confirm, Answer](
      SpecTools.spec("confirm"),
      Schema.`object`[Answer]("The decision").withRequiredField("ok", Schema.boolean("Whether to go on"))
    ) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm("go?"))
      def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome =
        ToolOutcome.success(ToolContent.Json(ujson.Bool(answer.ok)))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "confirm", "go")), CompletionFixture.simple("done"))
    val agent  = built(Agent.builder("assistant", client).withToolSet(SpecTools.set(tool)))

    val asked  = interrupts(runAgui(agent, input("t-schema", "ask"))).loneElement
    val schema = asked.responseSchema.value
    schema("properties").obj.keySet shouldBe Set("ok")
    schema("required") shouldBe ujson.Arr("ok")
    interrupts(runAgui(agent, input("t-schema", "hello?"))).loneElement shouldBe asked

    val done = runAgui(agent, resuming("t-schema", answer(asked.id, resolved(ujson.Obj("ok" -> true)))), Set("c1"))
    finishedResult(done) shouldBe Some(ujson.Str("done"))
  }

  it should "refuse a cancelled question and a cancelled breakpoint with llm4s:cancel_unsupported, the thread still suspended" in {
    val questioned = asker(ScriptedLLMClient.of(calling(call("c1", "confirm", "go")), CompletionFixture.simple("done")))
    val q          = interrupts(runAgui(questioned, input("t-cancel-q", "ask"))).loneElement.id
    val qEvents    = runAgui(questioned, resuming("t-cancel-q", answer(q, ujson.Obj("status" -> "cancelled"))))
    codeOf(qEvents) shouldBe "llm4s:cancel_unsupported"
    qEvents.head shouldBe RunStarted("t-cancel-q", ClientRun, None)
    questioned.pending(ThreadId("t-cancel-q")).value.value.questions should have size 1

    val held = built(
      Agent
        .builder(
          "assistant",
          ScriptedLLMClient.of(calling(call("c1", "deploy", "one")), CompletionFixture.simple("done"))
        )
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withInterruptBefore(AgentNode.Tool)
    )
    val b       = interrupts(runAgui(held, input("t-cancel-b", "deploy"))).loneElement.id
    val bEvents = runAgui(held, resuming("t-cancel-b", answer(b, ujson.Obj("status" -> "cancelled"))))
    codeOf(bEvents) shouldBe "llm4s:cancel_unsupported"
    held.pending(ThreadId("t-cancel-b")).value.value.breakpoints should have size 1
  }

  // ---- delegated approvals

  it should "show a delegated approval at depth 1 by its composite id, and resume it with only the task call's result" in {
    import org.llm4s.agent.delegation.DelegationSpec.lead
    import org.llm4s.agent.delegation.DelegatedSuspensionSpec.{ approvingClient, asking, probe }
    val runs  = new AtomicInteger(0)
    val agent = lead(approvingClient()).withSubagents(asking(probe(runs))).build().value
    val first = runAgui(agent, input("t-delegated", "go"))
    starts(first) shouldBe Vector("c1")
    val interrupt = interrupts(first).loneElement
    interrupt.id should include(DelegatedAnswers.Separator.toString)
    delegatedShape(interrupt, agent, "t-delegated")

    val second =
      runAgui(agent, resuming("t-delegated", answer(interrupt.id, resolved(ujson.Obj("approved" -> true)))), Set("c1"))
    starts(second) shouldBe empty
    results(second).map(_._1) shouldBe Vector("c1")
    second.last shouldBe a[RunFinished]
    runs.get shouldBe 1
  }

  it should "show p~c~g at maxDepth = 2 bound to the root's task call c1, and resume it with only c1's result" in {
    import org.llm4s.agent.delegation.DelegationSpec as D
    import org.llm4s.agent.delegation.DelegationSpec.{ general, lead, toolResults, Child, Lead, RoutingClient }
    import org.llm4s.agent.delegation.DelegatedSuspensionSpec.{ asking, probe }
    val runtime = GraphRuntime.inMemory()
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(D.calling(D.call("c1", "task", ujson.Obj("subagent_type" -> "general", "description" -> "delegate"))))
      case Lead(messages) => Right(CompletionFixture.simple(s"lead: ${toolResults(messages).mkString}"))
      case Child("general", messages) if toolResults(messages).isEmpty =>
        Right(D.calling(D.call("g1", "task_researcher", ujson.Obj("topic" -> "deep"))))
      case Child("general", messages) => Right(CompletionFixture.simple(s"general: ${toolResults(messages).mkString}"))
      case Child("researcher", messages) if toolResults(messages).isEmpty =>
        Right(D.calling(ToolCall(ToolCallId("k1"), "probe", ujson.Obj("text" -> "x"))))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"deep","sources":3}"""))
    }
    val runs       = new AtomicInteger(0)
    val grandchild = asking(probe(runs)).bind(client, runtime).value
    val nested     = new DelegationMiddleware(Vector(grandchild), DelegationConfig().withMaxDepth(2), depth = 1)
    val agent = lead(client)
      .withRuntime(runtime)
      .withDelegation(DelegationConfig().withMaxDepth(2))
      .withSubagents(general.withMiddleware(nested))
      .build()
      .value

    val first     = runAgui(agent, input("t-deep", "go"))
    val interrupt = interrupts(first).loneElement
    interrupt.id.count(_ == DelegatedAnswers.Separator) shouldBe 2
    starts(first) shouldBe Vector("c1")
    delegatedShape(interrupt, agent, "t-deep")

    val second =
      runAgui(agent, resuming("t-deep", answer(interrupt.id, resolved(ujson.Obj("approved" -> true)))), Set("c1"))
    starts(second) shouldBe empty
    results(second).map(_._1) shouldBe Vector("c1")
    finishedResult(second).value.str should include("deep")
    runs.get shouldBe 1
  }

  // ---- resumes refused before anything runs

  it should "refuse an incomplete, an unknown and a replayed resume, starting no run" in {
    val ran = new CopyOnWriteArrayList[String]()
    val client = ScriptedLLMClient.of(
      calling(call("c1", "deploy", "one"), call("c2", "deploy", "two")),
      CompletionFixture.simple("done")
    )
    val agent = approving(client, ran)
    val ids   = interrupts(runAgui(agent, input("t-refused", "deploy"))).map(_.id)
    ids should have size 2

    val incomplete = runAgui(agent, resuming("t-refused", answer(ids.head, resolved(ujson.Obj("approved" -> true)))))
    codeOf(incomplete) shouldBe "llm4s:resume_incomplete"
    incomplete.head shouldBe RunStarted("t-refused", ClientRun, None)

    val unknown = runAgui(
      agent,
      resuming(
        "t-refused",
        ids.map(answer(_, resolved(ujson.Obj("approved" -> true)))) :+ answer(
          "nope",
          resolved(ujson.Obj("approved" -> true))
        )*
      )
    )
    codeOf(unknown) shouldBe "llm4s:interrupt_not_pending"
    unknown.head shouldBe RunStarted("t-refused", ClientRun, None)
    agent.pending(ThreadId("t-refused")).value.value.approvals should have size 2
    client.callCount shouldBe 1
    ran.asScala shouldBe empty

    val all  = resuming("t-refused", ids.map(answer(_, resolved(ujson.Obj("approved" -> true))))*)
    val done = runAgui(agent, all, answering = Set("c1", "c2"))
    finishedResult(done) shouldBe Some(ujson.Str("done"))
    val replayed = runAgui(agent, all)
    codeOf(replayed) shouldBe "llm4s:interrupt_not_pending"
    replayed.head shouldBe RunStarted("t-refused", ClientRun, None)
    client.callCount shouldBe 2
    // the two approved calls run in parallel, in either order
    ran.asScala.toVector should contain theSameElementsAs Vector("one", "two")
  }

  it should "answer input with no resume on a suspended thread with its interrupts again, running nothing" in {
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("done"))
    val agent  = approving(client, new CopyOnWriteArrayList[String]())
    val first  = runAgui(agent, input("t-reload", "deploy"))
    val again  = runAgui(agent, input("t-reload", "something else"))

    types(again) shouldBe Vector("RUN_STARTED", "STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
    again.head shouldBe RunStarted("t-reload", ClientRun, None)
    again(1) shouldBe StateSnapshot(ujson.Obj())
    again.last.asInstanceOf[RunFinished].outcome.toJson shouldBe first.last.asInstanceOf[RunFinished].outcome.toJson
    snapshotTexts(again).map(_._2) should not contain "something else"
    snapshotTexts(again) shouldBe snapshotTexts(first)
    client.callCount shouldBe 1

    val strict = runAgui(agent, input("t-reload", "again"), options = AguiOptions.default.withStrictInterrupts(true))
    types(strict) shouldBe Vector("RUN_STARTED", "RUN_ERROR")
    codeOf(strict) shouldBe "llm4s:resume_required"
    client.callCount shouldBe 1
    agent.pending(ThreadId("t-reload")).value shouldBe defined
  }

  it should "send interrupts again without an empty MESSAGES_SNAPSHOT when the thread's latest checkpoint cannot be read" in {
    // an empty snapshot would clear the client's message list; with no readable messages none is sent
    (1 to 4).foreach { nth =>
      val armed = new java.util.concurrent.atomic.AtomicBoolean(false)
      val reads = new AtomicInteger(0)
      val store = intercepted { (method, args) =>
        val latest = method == "history" && args.contains(None)
        Option.when(latest && armed.get && reads.incrementAndGet() == nth)(
          Left(ValidationError("store", "a read that failed"))
        )
      }
      val agent = built(
        Agent
          .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))))
          .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
          .withMiddleware(new ApprovalMiddleware(request => Some(s"review ${request.call.id.asString}")))
          .withRuntime(new GraphRuntime(store))
      )
      runAgui(agent, input(s"t-unread-$nth", "deploy"))
      armed.set(true)
      val again = runAgui(agent, input(s"t-unread-$nth", "something else"))
      withClue(s"latest read $nth fails: ${types(again)}: ") {
        again.collect { case MessagesSnapshot(ms) => ms } should not contain Vector.empty
        types(again).last should (be("RUN_FINISHED").or(be("RUN_ERROR")))
        agent.pending(ThreadId(s"t-unread-$nth")).value shouldBe defined // nothing ran: the interrupts still wait
      }
    }
  }

  it should "before a resume commits, send the interrupts again and refuse a second resume; after, find none pending" in {
    // `Agent.pending` reads the suspension until the resume's first checkpoint (a note on #3545). The store holds that
    // commit; the thread is claimed, so a second resume is busy, in this runtime or another over the same store
    val committing = new CountDownLatch(1)
    val commit     = new CountDownLatch(1)
    val running    = new CountDownLatch(1)
    val finish     = new CountDownLatch(1)
    val store = heldCommits { c =>
      if c.events.exists(_.event.isInstanceOf[RunEvent.RunResumed]) then
        committing.countDown()
        commit.await(20, TimeUnit.SECONDS): Unit
    }
    val ran = new AtomicInteger(0)
    val slow = SpecTools.tool("slow") { (_, _) =>
      ran.incrementAndGet()
      running.countDown()
      finish.await(20, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("slow done")))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("done"))
    def instance = built(
      Agent
        .builder("assistant", client)
        .withToolSet(SpecTools.set(slow))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review")))
        .withRuntime(new GraphRuntime(store))
    )
    val agent     = instance
    val instances = Seq("the same instance" -> agent, "another instance" -> instance)
    val thread    = "t-window"
    val parked    = runAgui(agent, input(thread))
    val id        = interrupts(parked).loneElement.id
    val approved  = resuming(thread, answer(id, resolved(ujson.Obj("approved" -> true))))
    val rejected  = resuming(thread, answer(id, resolved(ujson.Obj("approved" -> false))))
    val first     = new Seen
    val caller = Thread
      .ofPlatform()
      .start(() => AguiRun.stream(agent, AguiInput.parse(approved).value, AguiScope.Unscoped)(first.emit))
    def refused(on: Agent, json: ujson.Value, options: AguiOptions = AguiOptions.default): String =
      val events = runAgui(on, json, options = options)
      types(events) shouldBe Vector("RUN_STARTED", "RUN_ERROR")
      codeOf(events)
    try
      committing.await(10, TimeUnit.SECONDS) shouldBe true
      instances.foreach { (name, on) =>
        withClue(s"not committed, $name: ") {
          val reload = runAgui(on, input(thread, "something else"))
          interrupts(reload).map(_.toJson) shouldBe interrupts(parked).map(_.toJson)
          refused(on, input(thread), AguiOptions.default.withStrictInterrupts(true)) shouldBe "llm4s:resume_required"
          refused(on, approved) shouldBe "llm4s:thread_busy"
          refused(on, rejected) shouldBe "llm4s:thread_busy"
        }
      }
      ran.get shouldBe 0

      commit.countDown()
      running.await(10, TimeUnit.SECONDS) shouldBe true
      instances.foreach { (name, on) =>
        withClue(s"committed, the approved call running, $name: ") {
          refused(on, approved) shouldBe "llm4s:interrupt_not_pending"
          refused(on, rejected) shouldBe "llm4s:interrupt_not_pending"
        }
      }
    finally
      commit.countDown()
      finish.countDown()
      caller.join(20000)
    // the first resume is untouched by the others
    caller.isAlive shouldBe false
    finishedResult(checked(first.all, answering = Set("c1"))) shouldBe Some(ujson.Str("done"))
    ran.get shouldBe 1
    client.callCount shouldBe 2
  }

  // ---- scope

  it should "run under a Tenant scope, and refuse another tenant's thread and an unscoped run on it" in {
    val client  = ScriptedLLMClient.of(CompletionFixture.simple("a"), CompletionFixture.simple("never"))
    val agent   = plain(client)
    val tenantA = AguiScope.Tenant(TenantId("a"), Principal("alice"))
    finishedResult(runAgui(agent, input("t-tenant"), scope = tenantA)) shouldBe Some(ujson.Str("a"))
    agent.runtime
      .history(ThreadId("t-tenant"), config = RunConfig().withTenantId(TenantId("a")))
      .value should not be empty

    val other = runAgui(agent, input("t-tenant"), scope = AguiScope.Tenant(TenantId("b"), Principal("bob")))
    codeOf(other) shouldBe "llm4s:failed"
    other.last.asInstanceOf[RunError].message shouldBe "the run failed"
    other.head shouldBe RunStarted("t-tenant", ClientRun, None)
    val exposed = runAgui(
      agent,
      input("t-tenant"),
      scope = AguiScope.Tenant(TenantId("b"), Principal("bob")),
      options = AguiOptions.default.withExposeErrors(true)
    )
    exposed.last.asInstanceOf[RunError].message shouldBe GraphError.TenantMismatch("t-tenant", Some("b")).message
    exposed.head shouldBe RunStarted("t-tenant", ClientRun, None)
    codeOf(runAgui(agent, input("t-tenant"), scope = AguiScope.Unscoped)) shouldBe "llm4s:failed"
    client.callCount shouldBe 1
  }

  // ---- incomplete threads

  it should "refuse a thread with an incomplete run by default, abandon it and run with Abandon" in {
    val client =
      new ScriptedLLMClient(Left(ValidationError("provider", "unavailable")), Right(CompletionFixture.simple("back")))
    val agent = plain(client)
    agent.run(ThreadId("t-incomplete"), "go").isLeft shouldBe true

    val refused = runAgui(agent, input("t-incomplete", "again"))
    codeOf(refused) shouldBe "llm4s:incomplete_run"
    refused.head shouldBe RunStarted("t-incomplete", ClientRun, None)
    client.callCount shouldBe 1

    val abandoned = runAgui(
      agent,
      input("t-incomplete", "again"),
      options = AguiOptions.default.withOnIncomplete(AguiIncomplete.Abandon)
    )
    finishedResult(abandoned) shouldBe Some(ujson.Str("back"))
  }

  it should "refuse a thread a run still holds with llm4s:thread_busy" in {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      release.await(10, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("slow done")))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("done"))
    val agent  = built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow)))
    val run    = agent.start(ThreadId("t-busy"), "one").value
    entered.await(10, TimeUnit.SECONDS) shouldBe true

    for incomplete <- Seq(AguiIncomplete.Refuse, AguiIncomplete.Abandon) do
      val events = runAgui(agent, input("t-busy", "two"), options = AguiOptions.default.withOnIncomplete(incomplete))
      codeOf(events) shouldBe "llm4s:thread_busy"
      events.head shouldBe RunStarted("t-busy", ClientRun, None)
    release.countDown()
    run.await().value.answer shouldBe Some("done")
  }

  // The guide's "Runs cut off" (asked on #4029): a start on another instance reads the thread's checkpoint before its
  // claim, so a live run there reads as a cut-off one. `Agent.abandon` checks the claim, so `Abandon` never closes it.
  it should "answer input on another instance, while a run holds the thread, with llm4s:incomplete_run, or thread_busy under Abandon" in {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      release.await(10, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("slow done")))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("done"))
    val store  = new InMemoryCheckpointer()
    def instance(): Agent = built(
      Agent.builder("assistant", client).withToolSet(SpecTools.set(slow)).withRuntime(new GraphRuntime(store))
    )
    val run = instance().start(ThreadId("t-elsewhere"), "one").value
    entered.await(10, TimeUnit.SECONDS) shouldBe true

    val other = instance()
    for (incomplete, code) <- Seq(
        AguiIncomplete.Refuse  -> "llm4s:incomplete_run",
        AguiIncomplete.Abandon -> "llm4s:thread_busy"
      )
    do
      val options = AguiOptions.default.withOnIncomplete(incomplete)
      codeOf(runAgui(other, input("t-elsewhere", "two"), options = options)) shouldBe code
    // so an application that answers incomplete_run with a recovery does not disturb the live run
    other.recover(ThreadId("t-elsewhere")).left.value shouldBe a[GraphError.ThreadBusy]
    release.countDown()
    run.await().value.answer shouldBe Some("done")
  }

  // ---- ignored fields and history

  it should "run the same whether state, tools, context and forwardedProps are absent, null or present" in {
    val client = ScriptedLLMClient.of((1 to 3).map(i => CompletionFixture.simple(s"a$i"))*)
    val agent  = plain(client)
    val nulls  = input("t-ignored-2")
    val full   = input("t-ignored-3")
    for f <- AguiInput.IgnoredFields do nulls(f) = ujson.Null
    full("state") = ujson.Obj("count" -> 1)
    full("tools") = ujson.Arr(ujson.Obj("name" -> "confirm", "description" -> "d", "parameters" -> ujson.Obj()))
    full("context") = ujson.Arr(ujson.Obj("description" -> "d", "value" -> "v"))
    full("forwardedProps") = ujson.Obj("x" -> 1)
    finishedResult(runAgui(agent, input("t-ignored-1"))) shouldBe Some(ujson.Str("a1"))
    finishedResult(runAgui(agent, nulls)) shouldBe Some(ujson.Str("a2"))
    finishedResult(runAgui(agent, full)) shouldBe Some(ujson.Str("a3"))
    client.sent.map(_.loneElement) shouldBe Vector(UserMessage("go"), UserMessage("go"), UserMessage("go"))
  }

  it should "ignore the earlier messages by default, and seed a new thread from them with seedHistory" in {
    val earlier = Seq(
      ujson.Obj("id" -> "u0", "role" -> "user", "content" -> "first"),
      ujson.Obj(
        "id"      -> "a0",
        "role"    -> "assistant",
        "content" -> "looking",
        "toolCalls" -> ujson.Arr(
          ujson
            .Obj("id" -> "c0", "type" -> "function", "function" -> ujson.Obj("name" -> "search", "arguments" -> "{}"))
        )
      ),
      ujson.Obj("id" -> "t0", "role" -> "tool", "content"      -> "found", "toolCallId" -> "c0"),
      ujson.Obj("id" -> "a1", "role" -> "assistant", "content" -> "done")
    )
    val seeded = Vector(
      UserMessage("first"),
      AssistantMessage("looking", Seq(ToolCall(ToolCallId("c0"), "search", ujson.Obj()))),
      ToolMessage("found", ToolCallId("c0")),
      AssistantMessage("done")
    )
    val client = ScriptedLLMClient.of((1 to 4).map(i => CompletionFixture.simple(s"a$i"))*)
    val agent  = plain(client)
    val seed   = AguiOptions.default.withSeedHistory(true)

    finishedResult(runAgui(agent, input("t-history-off", "q", earlier = earlier))) shouldBe Some(ujson.Str("a1"))
    client.sent(0) shouldBe Vector(UserMessage("q"))

    finishedResult(runAgui(agent, input("t-history-on", "q", earlier = earlier), options = seed)) shouldBe
      Some(ujson.Str("a2"))
    client.sent(1) shouldBe (seeded :+ UserMessage("q"))

    // the thread exists now: its history is its own, the input's earlier messages are ignored
    finishedResult(runAgui(agent, input("t-history-on", "q2", earlier = earlier), options = seed)) shouldBe
      Some(ujson.Str("a3"))
    client.sent(2) shouldBe (seeded ++ Vector(UserMessage("q"), AssistantMessage("a2"), UserMessage("q2")))

    val system = Seq(ujson.Obj("id" -> "s", "role" -> "system", "content" -> "be terse"))
    codeOf(runAgui(agent, input("t-history-system", "q", earlier = system), options = seed)) shouldBe
      "llm4s:unsupported_role"
    val developer = Seq(ujson.Obj("id" -> "d", "role" -> "developer", "content" -> "note"))
    codeOf(runAgui(agent, input("t-history-dev", "q", earlier = developer), options = seed)) shouldBe
      "llm4s:unsupported_role"
    client.callCount shouldBe 3
    // without seeding, a system message is ignored like the rest
    finishedResult(runAgui(agent, input("t-history-system-off", "q", earlier = system))) shouldBe Some(ujson.Str("a4"))
  }

  // ---- terminal events from the run's end

  it should "map a deadline to llm4s:timed_out and a step limit to a completed turn" in {
    val slow = SpecTools.tool("slow") { (_, _) =>
      Try(Thread.sleep(5000))
      ToolOutcome.success(ToolContent.Json(ujson.Str("late")))
    }
    val timed = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("never")))
        .withToolSet(SpecTools.set(slow))
    )
    val deadline = RunConfig().withBudgets(RunConfig().budgets.withTimeout(300.millis))
    val timedOut = runAgui(timed, input("t-deadline"), config = deadline)
    codeOf(timedOut) shouldBe "llm4s:timed_out"
    timedOut.collect { case _: MessagesSnapshot => 1 } should have size 1

    val limited = built(
      Agent
        .builder(
          "assistant",
          ScriptedLLMClient.of(calling(call("c1", "deploy", "x")), CompletionFixture.simple("never"))
        )
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMaxSteps(1)
    )
    val stepped = runAgui(limited, input("t-steps"))
    stepped.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Success
    finishedResult(stepped) shouldBe Some(ujson.Obj("status" -> "step_limit_reached"))
  }

  it should "send a guarded answer that is blocked as no text, and RUN_ERROR naming the guardrail only" in {
    val noSecrets = new OutputGuardrail {
      val name: String = "NoSecrets"
      def validate(value: String): Result[String] =
        if value.contains("secret") then Left(ValidationError.invalid("output", "response must not contain secrets"))
        else Right(value)
    }
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple("the secret is 42"))))
        .withStreaming()
        .withOutputGuardrails(noSecrets)
    )
    val events = runAgui(agent, input("t-blocked"))
    events.collect { case e @ (_: TextMessageStart | _: TextMessageContent | _: TextMessageEnd) => e } shouldBe empty
    codeOf(events) shouldBe "llm4s:blocked"
    val message = events.last.asInstanceOf[RunError].message
    message should include("NoSecrets")
    (message should not).include("secret")
  }

  it should "cancel the run when the calling thread is interrupted while it awaits, writing RUN_FINISHED cancelled once" in {
    val entered = new CountDownLatch(1)
    val agent = blocking(entered, ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("never")))
    val seen  = new Seen
    val flagged = new AtomicBoolean(false)
    val caller = Thread.ofPlatform().start { () =>
      AguiRun.stream(agent, AguiInput.parse(input("t-interrupted")).value, AguiScope.Unscoped)(seen.emit)
      flagged.set(Thread.currentThread().isInterrupted)
    }
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    caller.interrupt()
    caller.join(20000)
    caller.isAlive shouldBe false
    val events = checked(seen.all)
    events.count(e => e.isInstanceOf[RunFinished] || e.isInstanceOf[RunError]) shouldBe 1
    events.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
    flagged.get shouldBe true
    // the thread is free: its incomplete run can be abandoned at once
    agent.abandon(ThreadId("t-interrupted")) shouldBe Right(())
  }

  it should "write RUN_ERROR llm4s:cancel_timeout once when an interrupted run does not end in time" in {
    // a provider that ignores the interrupt: its call ends only when released
    val entered  = new CountDownLatch(1)
    val released = new AtomicBoolean(false)
    val stubborn = new LLMClient {
      override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
        entered.countDown()
        while !released.get do
          val _ = CancelledError.catchInterrupt(Thread.sleep(5))
        Right(CompletionFixture.simple("finally"))
      override def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(conversation, options)
      override def contextWindow: Int     = 128000
      override def reserveCompletion: Int = 4096
    }
    val agent = plain(stubborn)
    val seen  = new Seen
    val caller = Thread.ofPlatform().start { () =>
      AguiRun.stream(
        agent,
        AguiInput.parse(input("t-stubborn")).value,
        AguiScope.Unscoped,
        AguiOptions.default.withDrainTimeout(300.millis)
      )(seen.emit)
    }
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    caller.interrupt()
    caller.join(20000)
    caller.isAlive shouldBe false
    released.set(true)
    val events = checked(seen.all)
    events.count(e => e.isInstanceOf[RunFinished] || e.isInstanceOf[RunError]) shouldBe 1
    codeOf(events) shouldBe "llm4s:cancel_timeout"
  }

  it should "cancel the run and free the thread when emit fails (the client went away), writing nothing after" in {
    val entered = new CountDownLatch(1)
    val client  = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("never"))
    val agent   = blocking(entered, client)
    val written = new CopyOnWriteArrayList[AguiEvent]()
    val thrown  = new AtomicBoolean(false)
    val after   = new AtomicInteger(0)
    AguiRun.stream(agent, AguiInput.parse(input("t-gone")).value, AguiScope.Unscoped) { e =>
      if thrown.get then after.incrementAndGet(): Unit
      e match
        case _: ToolCallStart =>
          entered.await(10, TimeUnit.SECONDS)
          thrown.set(true)
          throw new java.io.IOException("broken pipe")
        case _ => written.add(e): Unit
    }
    thrown.get shouldBe true
    // cancelled: the model is never called after the tool
    after.get shouldBe 0
    written.asScala.head shouldBe a[RunStarted]
    client.callCount shouldBe 1
    agent.abandon(ThreadId("t-gone")) shouldBe Right(())
  }

  it should "end with RUN_ERROR llm4s:stream_failed when the listener fails, cancel the run and free the thread" in {
    val entered = new CountDownLatch(1)
    val client  = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("never"))
    val agent   = blocking(entered, client)
    val thrown  = new AtomicBoolean(false)
    val probe = AguiRun.Probe(onListen = {
      case AgentEvents.ToolCallStarted(_) if thrown.compareAndSet(false, true) =>
        entered.await(10, TimeUnit.SECONDS)
        throw new IllegalStateException("a bug in the mapper")
      case _ => ()
    })
    val seen = new Seen
    AguiRun.probed(
      agent,
      AguiInput.parse(input("t-listener")).value,
      AguiScope.Unscoped,
      AguiOptions.default,
      RunConfig(),
      probe
    )(
      seen.emit
    )
    val events = checked(seen.all)
    codeOf(events) shouldBe "llm4s:stream_failed"
    // cancelled: the model is never called after the tool
    client.callCount shouldBe 1
    agent.abandon(ThreadId("t-listener")) shouldBe Right(())
  }

  it should "never read a checkpoint on the listener thread" in {
    val listeners = new CopyOnWriteArrayList[Thread]()
    val readers   = new CopyOnWriteArrayList[Thread]()
    val probe =
      AguiRun.Probe(_ => listeners.add(Thread.currentThread()): Unit, () => readers.add(Thread.currentThread()): Unit)
    val agent = streaming(ScriptedLLMClient.of(calling(call("c1", "deploy", "x")), CompletionFixture.simple("done")))
    val seen  = new Seen
    AguiRun.probed(
      agent,
      AguiInput.parse(input("t-reads")).value,
      AguiScope.Unscoped,
      AguiOptions.default.withSeedHistory(true),
      RunConfig(),
      probe
    )(seen.emit)
    checked(seen.all).last shouldBe a[RunFinished]
    listeners.asScala should not be empty
    readers.asScala should not be empty
    readers.asScala.toSet.intersect(listeners.asScala.toSet) shouldBe empty
  }

  // ---- a client slower than the run

  it should "follow a lagging subscription under a Tenant scope: live_gap, no cancel, durable events continued, nothing lost" in {
    val l      = new LagScenario(maxResubscribes = 3)
    val events = l.events
    gaps(events) shouldBe 2
    events.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Success
    finishedResult(events) shouldBe Some(ujson.Str("all done"))
    burst(events, "burst-1") shouldBe (0 until Burst).toVector
    burst(events, "burst-2") shouldBe (0 until Burst).toVector
    val last = events.indexWhere { case Custom("burst-2-done", _) => true; case _ => false }
    last should be > 0
    last should be < events.indexWhere(_.isInstanceOf[MessagesSnapshot])
    snapshotTexts(events).last shouldBe ("assistant" -> "all done")
  }

  it should "stop following after maxResubscribes, with a last live_gap, and still close the run" in {
    val l      = new LagScenario(maxResubscribes = 1)
    val events = l.events
    gaps(events) shouldBe 2
    burst(events, "burst-2").size should be < Burst
    events.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Success
    snapshotTexts(events).last shouldBe ("assistant" -> "all done")
  }

  it should "ignore an earlier message llm4s cannot hold unless it would seed a new thread, and refuse it then" in {
    // decision 7: earlier messages are ignored with seedHistory off and on an existing thread
    val video = Seq(
      ujson.Obj(
        "id"   -> "v",
        "role" -> "user",
        "content" -> ujson.Arr(
          ujson.Obj("type" -> "video", "source" -> ujson.Obj("type" -> "url", "value" -> "https://x.test/v.mp4"))
        )
      )
    )
    val client = ScriptedLLMClient.of((1 to 3).map(i => CompletionFixture.simple(s"a$i"))*)
    val agent  = plain(client)
    val seed   = AguiOptions.default.withSeedHistory(true)

    finishedResult(runAgui(agent, input("t-video-off", "q", earlier = video))) shouldBe Some(ujson.Str("a1"))
    client.sent(0) shouldBe Vector(UserMessage("q"))

    finishedResult(runAgui(agent, input("t-video-old"))) shouldBe Some(ujson.Str("a2"))
    finishedResult(runAgui(agent, input("t-video-old", "q", earlier = video), options = seed)) shouldBe
      Some(ujson.Str("a3"))

    val refused = runAgui(agent, input("t-video-new", "q", earlier = video), options = seed)
    codeOf(refused) shouldBe "llm4s:unsupported_content"
    refused.head shouldBe RunStarted("t-video-new", ClientRun, None)
    client.callCount shouldBe 3
  }

  it should "count runs by outcome, errors by code and ignored fields, labelled by agent, with a collector" in {
    val metrics = new RecordingMetrics
    val options = AguiOptions.default.withMetrics(metrics)
    val client  = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("done"))
    val agent   = approving(client, new CopyOnWriteArrayList[String]())
    val first   = input("t-metrics", "deploy")
    first("tools") = ujson.Arr(ujson.Obj("name" -> "confirm", "description" -> "d", "parameters" -> ujson.Obj()))
    first("context") = ujson.Null
    val id = interrupts(runAgui(agent, first, options = options)).loneElement.id
    runAgui(agent, input("t-metrics", runId = "bad id"), options = options)
    runAgui(
      agent,
      resuming("t-metrics", answer(id, resolved(ujson.Obj("approved" -> true)))),
      Set("c1"),
      options = options
    )

    metrics.counts shouldBe Map(
      ("llm4s.agui.ignored", Seq("assistant", "tools"))               -> 1.0,
      ("llm4s.agui.runs", Seq("assistant", "interrupt"))              -> 1.0,
      ("llm4s.agui.runs", Seq("assistant", "error"))                  -> 1.0,
      ("llm4s.agui.errors", Seq("assistant", "llm4s:invalid_run_id")) -> 1.0,
      ("llm4s.agui.runs", Seq("assistant", "success"))                -> 1.0
    )
    AguiMetrics.Runs.labelNames shouldBe Vector("agent", "outcome")
    AguiMetrics.Errors.labelNames shouldBe Vector("agent", "code")
    AguiMetrics.Ignored.labelNames shouldBe Vector("agent", "field")
  }

  it should "write exactly one terminal event, and free its writer, when interrupted while draining a resubscription" in {
    // a lag with the writer blocked leaves a resubscription pending when the run ends, so the closing waits for it;
    // an interrupt then must end that wait as a timeout would, never abort the request
    val bursting = SpecTools.tool("burst") { (_, context) =>
      (0 until Burst).foreach(i => context.run.emit("burst-1", 1, ujson.Obj("i" -> i)))
      ToolOutcome.success(ToolContent.Json(ujson.Str("burst")))
    }
    val agent = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "burst", "1")), CompletionFixture.simple("done")))
        .withToolSet(SpecTools.set(bursting))
    )
    val gate    = new CountDownLatch(1)
    val seen    = new Seen
    val flagged = new AtomicBoolean(false)
    val caller = Thread.ofPlatform().start { () =>
      AguiRun.stream(
        agent,
        AguiInput.parse(input("t-drain-interrupt")).value,
        AguiScope.Unscoped,
        AguiOptions.default.withDrainTimeout(60.seconds)
      ) { e =>
        gate.await(30, TimeUnit.SECONDS)
        seen.emit(e)
      }
      flagged.set(Thread.currentThread().isInterrupted)
    }
    val waiting = System.nanoTime() + 30.seconds.toNanos
    while !caller.getStackTrace.exists(_.getMethodName.contains("awaitTerminal")) && System.nanoTime() < waiting do
      Thread.sleep(10)
    caller.getStackTrace.exists(_.getMethodName.contains("awaitTerminal")) shouldBe true
    caller.interrupt()
    gate.countDown()
    caller.join(20000)
    caller.isAlive shouldBe false
    val events = checked(seen.all)
    events.count(e => e.isInstanceOf[RunFinished] || e.isInstanceOf[RunError]) shouldBe 1
    finishedResult(events) shouldBe Some(ujson.Str("done"))
    flagged.get shouldBe true
  }

  it should "end as a client gone when emit throws anything, an InterruptedException included, whatever the buffer" in {
    for bytes <- Seq(64, AguiOptions.DefaultOutboundBytes) do
      withClue(s"outboundBytes $bytes: ") {
        val entered = new CountDownLatch(1)
        val client  = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("never"))
        val agent   = blocking(entered, client)
        val metrics = new RecordingMetrics
        val thread  = s"t-emit-interrupted-$bytes"
        val caller = Thread.ofPlatform().start { () =>
          AguiRun.stream(
            agent,
            AguiInput.parse(input(thread)).value,
            AguiScope.Unscoped,
            AguiOptions.default.withOutboundBytes(bytes).withMetrics(metrics)
          )(_ => throw new InterruptedException("x"))
        }
        caller.join(20000)
        caller.isAlive shouldBe false
        // cancelled, so the model is not called after the tool, and the thread is free
        client.callCount should be <= 1
        // not busy: abandoned, or never created when the cancel came before the run's first commit
        agent.abandon(ThreadId(thread)) should (equal(Right(())).or(equal(Left(GraphError.NothingToRecover(thread)))))
        metrics.counts.keySet.collect { case ("llm4s.agui.runs", labels) => labels } shouldBe
          Set(Seq("assistant", "client_gone"))
      }
  }

  it should "replace the config's tenant, principal and run id with the scope's and a fresh one for each request" in {
    val client   = ScriptedLLMClient.of(CompletionFixture.simple("a"), CompletionFixture.simple("b"))
    val agent    = plain(client)
    val base     = RunConfig().withTenantId(TenantId("x")).withPrincipal(Principal("mallory")).withRunId(RunId("fixed"))
    val unscoped = runAgui(agent, input("t-config-none"), config = base)
    finishedResult(unscoped) shouldBe Some(ujson.Str("a"))
    val scoped =
      runAgui(agent, input("t-config-a"), scope = AguiScope.Tenant(TenantId("a"), Principal("alice")), config = base)
    finishedResult(scoped) shouldBe Some(ujson.Str("b"))

    agent.runtime.history(ThreadId("t-config-none")).value should not be empty
    agent.runtime
      .history(ThreadId("t-config-none"), config = RunConfig().withTenantId(TenantId("x")))
      .left
      .value shouldBe
      a[GraphError.TenantMismatch]
    agent.runtime.history(ThreadId("t-config-a"), config = RunConfig().withTenantId(TenantId("a"))).value should not be
      empty
    agent.runtime.history(ThreadId("t-config-a"), config = RunConfig().withTenantId(TenantId("x"))).left.value shouldBe
      a[GraphError.TenantMismatch]

    // the durable RunStarted of each run names the scope's tenant and principal, never the config's
    startedDetails(agent, "t-config-none", RunConfig()) shouldBe RunStartedDetails(None, None)
    startedDetails(agent, "t-config-a", RunConfig().withTenantId(TenantId("a"))) shouldBe
      RunStartedDetails(Some("a"), Some("alice"))

    val ids = Seq(unscoped, scoped).map(_.head.asInstanceOf[RunStarted].llm4sRunId.value)
    ids.distinct should have size 2
    ids should not contain "fixed"
  }

  it should "go on when a resubscription throws, writing the run's own terminal event once" in {
    val bursting = SpecTools.tool("burst") { (_, context) =>
      (0 until Burst).foreach(i => context.run.emit("burst-1", 1, ujson.Obj("i" -> i)))
      ToolOutcome.success(ToolContent.Json(ujson.Str("burst")))
    }
    val client  = ScriptedLLMClient.of(calling(call("c1", "burst", "1")), CompletionFixture.simple("done"))
    val agent   = built(Agent.builder("assistant", client).withToolSet(SpecTools.set(bursting)))
    val tried   = new AtomicInteger(0)
    val metrics = new RecordingMetrics
    val probe = AguiRun.Probe(beforeResubscribe = () => {
      tried.incrementAndGet()
      throw new IllegalStateException("the store read failed")
    })
    val seen = new Seen
    AguiRun.probed(
      agent,
      AguiInput.parse(input("t-resubscribe-throws")).value,
      AguiScope.Unscoped,
      AguiOptions.default.withMetrics(metrics),
      RunConfig(),
      probe
    )(seen.emit)
    val events = checked(seen.all)
    tried.get shouldBe 1
    gaps(events) shouldBe 1
    events.count(e => e.isInstanceOf[RunFinished] || e.isInstanceOf[RunError]) shouldBe 1
    finishedResult(events) shouldBe Some(ujson.Str("done"))
    client.callCount shouldBe 2
    metrics.counts.keySet.collect { case ("llm4s.agui.runs", labels) => labels } shouldBe Set(
      Seq("assistant", "success")
    )
  }

  it should "rethrow a fatal error from emit once the request is closed" in {
    val entered = new CountDownLatch(1)
    val client  = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("never"))
    val agent   = blocking(entered, client)
    val thrown = intercept[StackOverflowError] {
      AguiRun.stream(agent, AguiInput.parse(input("t-emit-fatal")).value, AguiScope.Unscoped)(_ =>
        throw new StackOverflowError("in emit")
      )
    }
    thrown.getMessage shouldBe "in emit"
    agent.abandon(ThreadId("t-emit-fatal")) should (equal(Right(())).or(
      equal(Left(GraphError.NothingToRecover("t-emit-fatal")))
    ))
  }

  // ---- state and messages (slice U3, design decision 5)

  it should "send no state event without a view, except the {} snapshot of an interrupt ending" in {
    val ran = new CopyOnWriteArrayList[String]()
    val tools = runAgui(
      streaming(ScriptedLLMClient.of(calling(call("c1", "deploy", "x")), CompletionFixture.simple("ok"))),
      input("t-nostate")
    )
    tools.collect { case e @ (_: StateSnapshot | _: StateDelta) => e } shouldBe empty
    tools.last shouldBe a[RunFinished]

    val suspended =
      runAgui(approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))), ran), input("t-nostate-i"))
    suspended.collect { case e @ (_: StateSnapshot | _: StateDelta) => e } shouldBe Vector(StateSnapshot(ujson.Obj()))
    types(suspended).takeRight(3) shouldBe Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
  }

  it should "with a view, send its snapshot after RUN_STARTED and deltas that end at the view of the closing checkpoint" in {
    val client = ScriptedLLMClient.of(
      calling(call("c1", "deploy", "a")),
      CompletionFixture.simple("first"),
      calling(call("c2", "deploy", "b")),
      CompletionFixture.simple("second")
    )
    val agent   = streaming(client)
    val options = AguiOptions.default.withStateView(Counting)
    val first   = runAgui(agent, input("t-view", "one"), options = options)
    // a new thread has no checkpoint before the turn: its first state event is the first view's snapshot (the
    // ordering checker refuses a delta before it)
    stateOf(first) shouldBe viewOfLatest(agent, "t-view")
    lastStateIndex(first) should be < (first.length - 1)

    val before = viewOfLatest(agent, "t-view")
    val second = runAgui(agent, input("t-view", "two"), options = options)
    second(1) shouldBe StateSnapshot(before)
    second.count(_.isInstanceOf[StateDelta]) should be >= 1
    stateOf(second) shouldBe viewOfLatest(agent, "t-view")
    stateOf(second) should not be before
    second.last shouldBe a[RunFinished]
  }

  it should "read one checkpoint per writer batch, the batch's newest, off the listener, and send STATE_DELTA only on a change" in {
    def burstRun(thread: String, view: AguiStateView) =
      val listeners = new CopyOnWriteArrayList[Thread]()
      val batches   = new CopyOnWriteArrayList[Vector[String]]()
      val reads     = new CopyOnWriteArrayList[(String, Thread)]()
      val gate      = new CountDownLatch(1)
      val probe = AguiRun.Probe(
        onListen = e =>
          listeners.add(Thread.currentThread())
          e match
            case StreamEvent.Durable(r) if r.event == RunEvent.RunCompleted => gate.countDown()
            case _                                                          => ()
        ,
        onBatch = ids => batches.add(ids): Unit,
        onStateRead = id => reads.add(id -> Thread.currentThread()): Unit
      )
      val agent = streaming(
        ScriptedLLMClient.of(
          calling(call("c1", "deploy", "a")),
          calling(call("c2", "deploy", "b")),
          calling(call("c3", "deploy", "c")),
          CompletionFixture.simple("done")
        )
      )
      val seen = new Seen
      // the writer is held at its first frame until the run has committed its last checkpoint
      val emit: AguiEvent => Unit = e =>
        gate.await(30, TimeUnit.SECONDS)
        seen.emit(e)
      AguiRun.probed(
        agent,
        AguiInput.parse(input(thread)).value,
        AguiScope.Unscoped,
        AguiOptions.default.withStateView(view),
        RunConfig(),
        probe
      )(emit)
      val events = checked(seen.all)
      (agent, events, batches.asScala.toVector, reads.asScala.toVector, listeners.asScala.toSet)

    val (agent, events, batches, reads, listeners) = burstRun("t-burst", Counting)
    val marked                                     = batches.filter(_.nonEmpty)
    marked.flatten.size should be >= 4
    // coalesced: the commits made while the writer was held are one batch, read once, its newest; a batch whose
    // newest was read already (the closing's mark of the checkpoint the run ended on) is not read again
    reads.size should be < marked.flatten.size
    reads.map(_._1) shouldBe marked
      .map(_.last)
      .foldLeft(Vector.empty[String])((acc, id) => if acc.lastOption.contains(id) then acc else acc :+ id)
    reads.map(_._2).toSet.intersect(listeners) shouldBe empty
    events.last shouldBe a[RunFinished]
    stateOf(events) shouldBe viewOfLatest(agent, "t-burst")

    // a view that never changes: one snapshot, no delta, though checkpoints are read
    val fixed                      = AguiStateView(_ => Right(Some(ujson.Obj("fixed" -> 1))))
    val (_, same, _, sameReads, _) = burstRun("t-burst-fixed", fixed)
    sameReads should not be empty
    same.collect { case e @ (_: StateSnapshot | _: StateDelta) => e } shouldBe Vector(
      StateSnapshot(ujson.Obj("fixed" -> 1))
    )
  }

  it should "give the closing snapshot's messages ids <thread>.<index> and their AG-UI roles" in {
    val agent  = streaming(ScriptedLLMClient.of(calling(call("c1", "deploy", "x")), CompletionFixture.simple("done")))
    val events = runAgui(agent, input("t-ids", "go"))
    val ms     = events.collect { case MessagesSnapshot(ms) => ms }.loneElement
    ms.map(_("id").str) shouldBe Vector("t-ids.0", "t-ids.1", "t-ids.2", "t-ids.3")
    ms.map(_("role").str) shouldBe Vector("user", "assistant", "tool", "assistant")
    ms(1)("toolCalls")(0)("id").str shouldBe "c1"
    ms(2)("toolCallId").str shouldBe "c1"
    ms(3)("content").str shouldBe "done"
  }

  it should "leave a blocked turn out of the closing snapshot and of every state event, the state ending retracted" in {
    // F2: with and without a tool call before the blocked answer; the block retracts the whole turn (from its user
    // message), so the state the events build is the view of the retracted closing checkpoint, with no message
    Seq(
      "t-blocked-view"      -> Seq(CompletionFixture.simple(Secret)),
      "t-blocked-view-tool" -> Seq(calling(call("c1", "deploy", "x")), CompletionFixture.simple(Secret))
    ).foreach { (thread, script) =>
      val agent  = guarded(ScriptedLLMClient.of(script*), noSecrets())
      val events = runAgui(agent, input(thread), options = AguiOptions.default.withStateView(Messages))
      codeOf(events) shouldBe "llm4s:blocked"
      events.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
      events.exists(_.isInstanceOf[MessagesSnapshot]) shouldBe true
      events.exists(_.isInstanceOf[StateSnapshot]) shouldBe true
      val closing = viewOfLatest(agent, thread, view = Messages)
      closing shouldBe ujson.Obj("messages" -> ujson.Arr())
      stateOf(events) shouldBe closing
    }
  }

  it should "show no answer committed before its output guardrails ran, when a deadline ends the run while they run" in {
    // F1: the deadline lands while the guardrail runs, so the run ends RunTimedOut on the model step's checkpoint,
    // which holds the answer the guardrail was about to block
    val entered = new CountDownLatch(1)
    val agent   = guarded(ScriptedLLMClient.of(CompletionFixture.simple(Secret)), noSecrets(entered, 1500.millis))
    val config  = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    val events =
      runAgui(agent, input("t-guard-deadline"), options = AguiOptions.default.withStateView(Messages), config = config)
    entered.getCount shouldBe 0
    codeOf(events) shouldBe "llm4s:timed_out"
    snapshotsHoldNo(events, Secret)
  }

  it should "show no answer committed before its output guardrails ran, when the run is cancelled while they run" in {
    // F1, the cancel variant: the calling thread is interrupted while the guardrail runs
    val entered = new CountDownLatch(1)
    val agent   = guarded(ScriptedLLMClient.of(CompletionFixture.simple(Secret)), noSecrets(entered, 1500.millis))
    val seen    = new Seen
    val caller = Thread.ofPlatform().start { () =>
      AguiRun.stream(
        agent,
        AguiInput.parse(input("t-guard-cancel")).value,
        AguiScope.Unscoped,
        AguiOptions.default.withStateView(Messages)
      )(seen.emit)
    }
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    caller.interrupt()
    caller.join(20000)
    caller.isAlive shouldBe false
    val events = checked(seen.all)
    events.count(e => e.isInstanceOf[RunFinished] || e.isInstanceOf[RunError]) shouldBe 1
    snapshotsHoldNo(events, Secret)
  }

  it should "show no answer an afterAgent question holds for review, in the suspending run or the reload after it" in {
    // F3: the review middleware guards the answer and asks at finish, so the run suspends with the answer stored but
    // not yet passed; once it is passed, the next run shows it
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple(Secret))))
        .withStreaming()
        .withMiddleware(new HeldReview)
    )
    val options = AguiOptions.default.withStateView(Messages)
    val parked  = runAgui(agent, input("t-review", "write"), options = options)
    interrupts(parked) should not be empty
    parked.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    // the unpassed answer is left out; the user's own message is kept
    snapshotTexts(parked) shouldBe Vector("user" -> "write")

    val reload = runAgui(agent, input("t-review", "write"), options = options)
    interrupts(reload) should not be empty
    reload.foreach(e => (ujson.write(e.toJson) should not).include(Secret))

    val id = interrupts(parked).head.id
    val passed =
      runAgui(agent, resuming("t-review", answer(id, resolved(ujson.Obj("value" -> "ok")))), options = options)
    passed.last shouldBe a[RunFinished]
    snapshotTexts(passed).last shouldBe ("assistant" -> Secret)
  }

  it should "with a view, send the view of the closing checkpoint as an interrupt ending's STATE_SNAPSHOT" in {
    val agent =
      approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))), new CopyOnWriteArrayList[String]())
    val events = runAgui(agent, input("t-view-i"), options = AguiOptions.default.withStateView(Counting))
    val at     = events.length - 3
    events(at) shouldBe StateSnapshot(viewOfLatest(agent, "t-view-i"))
    interrupts(events) should not be empty
  }

  it should "go on to the run's own terminal event when the view returns Left or throws, sending no state" in {
    val failing = Vector(
      AguiStateView(_ => Left(ValidationError("view", "no"))),
      AguiStateView(_ => throw new IllegalStateException("a bug in the view"))
    )
    failing.zipWithIndex.foreach { (view, i) =>
      val agent  = streaming(ScriptedLLMClient.of(calling(call("c1", "deploy", "x")), CompletionFixture.simple("ok")))
      val events = runAgui(agent, input(s"t-view-fails-$i"), options = AguiOptions.default.withStateView(view))
      events.collect { case e @ (_: StateSnapshot | _: StateDelta) => e } shouldBe empty
      finishedResult(events) shouldBe Some(ujson.Str("ok"))
    }
  }

  it should "with a view on a lagging subscription, write the last STATE_DELTA, from the end's checkpoint, before the terminal event" in {
    val l      = new LagScenario(maxResubscribes = 3, view = Some(Counting), thread = "t-lag-view")
    val events = l.events
    gaps(events) shouldBe 2
    events.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Success
    lastStateIndex(events) should be < (events.length - 1)
    stateOf(events) shouldBe viewOfLatest(l.agent, "t-lag-view", RunConfig().withTenantId(TenantId("lagging")))
    burst(events, "burst-2") shouldBe (0 until Burst).toVector
  }

  // ---- the state a client ends at does not depend on how far its writer lags

  it should "end an afterAgent suspension at the same state whether or not the writer lags" in {
    // the run commits the user's message, the tool call and its result (3 messages), then the answer the review holds
    def run(thread: String, lag: Boolean) =
      val agent = reviewed(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret))
      paced(agent, input(thread), lag)
    val fast = run("t-fast", lag = false)
    val slow = run("t-slow", lag = true)
    Seq(fast, slow).foreach { events =>
      interrupts(events) should not be empty
      counted(events).last shouldBe 3
      events(events.length - 3) shouldBe a[StateSnapshot]
    }
    stateOf(slow) shouldBe stateOf(fast)
  }

  it should "never move the state back when a lagging run suspends on a thread with an earlier turn" in {
    Seq(false, true).foreach { lag =>
      val thread = s"t-back-$lag"
      val agent = reviewed(
        CompletionFixture.simple("first"),
        calling(call("c1", "deploy", "a")),
        CompletionFixture.simple(Secret)
      )
      // the first turn's answer is passed, so the thread holds 2 messages before the turn that suspends
      val asked = paced(agent, input(thread, "one"), lag = false)
      runAgui(agent, resuming(thread, answer(interrupts(asked).head.id, resolved(ujson.Obj("value" -> "ok")))))
      val states = counted(paced(agent, input(thread, "two"), lag))
      withClue(s"lag = $lag: $states") {
        states.head shouldBe 2
        states shouldBe states.sorted
        states.last shouldBe 5
      }
    }
  }

  it should "end at the same state whether or not the writer lags, when a deadline lands while the guardrails run" in {
    def run(thread: String, lag: Boolean) =
      val entered = new CountDownLatch(1)
      val agent = guarded(
        ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret)),
        noSecrets(entered, 5.seconds)
      )
      val config = RunConfig().withBudgets(RunConfig().budgets.withTimeout(2.seconds))
      val events = paced(agent, input(thread), lag, config = config)
      entered.getCount shouldBe 0
      codeOf(events) shouldBe "llm4s:timed_out"
      events
    counted(run("t-fast-deadline", lag = false)).last shouldBe 3
    counted(run("t-slow-deadline", lag = true)).last shouldBe 3
  }

  it should "give a reload, and the resume after it, the state the suspending run ended at" in {
    val agent  = reviewed(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret))
    val parked = paced(agent, input("t-again"), lag = false)
    counted(parked).last shouldBe 3
    // the interrupt's STATE_SNAPSHOT replaces what the client holds: a reload must not empty it
    stateOf(paced(agent, input("t-again"), lag = false)) shouldBe stateOf(parked)

    val ok      = answer(interrupts(parked).head.id, resolved(ujson.Obj("value" -> "ok")))
    val resumed = paced(agent, resuming("t-again", ok), lag = false)
    resumed(1) shouldBe StateSnapshot(stateOf(parked))
    counted(resumed).last shouldBe 4
  }

  it should "end at the newest state the view shows, whether or not the writer lags, when it refuses the last checkpoint" in {
    // the view refuses the closing checkpoint (4 messages), so the state stands at the tool step's (3)
    def run(thread: String, lag: Boolean) =
      val agent  = streaming(ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple("ok")))
      val events = paced(agent, input(thread), lag, view = refusingAt(4))
      finishedResult(events) shouldBe Some(ujson.Str("ok"))
      events
    counted(run("t-fast-refused", lag = false)).last shouldBe 3
    counted(run("t-slow-refused", lag = true)).last shouldBe 3
  }

  it should "end at the newest state the view shows when following stopped before the run's last commits" in {
    // maxResubscribes = 1: the second lag ends the subscription, so the commits after it are never marked
    val l = new LagScenario(maxResubscribes = 1, view = Some(refusingAt(6)), thread = "t-lag-refused")
    gaps(l.events) shouldBe 2
    counted(l.events).last shouldBe 5
  }

  it should "read each of the run's checkpoints at most once for a view that shows nothing, and none from before it" in {
    val nothing = AguiStateView(_ => Right(None))
    Seq(false, true).foreach { lag =>
      val thread = s"t-nothing-$lag"
      val agent = streaming(
        ScriptedLLMClient.of(
          CompletionFixture.simple("first"),
          calling(call("c1", "deploy", "a")),
          CompletionFixture.simple("second")
        )
      )
      runAgui(agent, input(thread, "one"))
      val before = agent.runtime.history(ThreadId(thread)).value.map(_.id).toSet
      val reads  = new CopyOnWriteArrayList[String]()
      val events = paced(agent, input(thread, "two"), lag, view = nothing, onStateRead = id => reads.add(id): Unit)
      events.collect { case e @ (_: StateSnapshot | _: StateDelta) => e } shouldBe empty
      reads.asScala should not be empty
      reads.asScala.toSet.intersect(before) shouldBe empty
      reads.asScala.distinct shouldBe reads.asScala
    }
  }

  it should "end at the state before a turn its afterAgent refuses without a guardrail, whether or not the writer lags" in {
    // the refusal retracts the turn and deletes its checkpoints, closing with a plain RunOutcome.Failed: the thread is
    // back at the first turn's 2 messages. Refused twice, so the second turn also opens on such a closing
    Seq(false, true).foreach { lag =>
      val thread = s"t-refused-$lag"
      val client = new Client
      val agent  = refusing(client)
      counted(paced(agent, input(thread, "one"), lag = false, client = client)).last shouldBe 2
      Seq("two", "three").foreach { text =>
        val events = paced(agent, input(thread, text), lag, client = client)
        withClue(s"lag = $lag, $text: ${counted(events)}") {
          events.last shouldBe a[RunError]
          viewOfLatest(agent, thread)("messages").num shouldBe 2
          counted(events).last shouldBe 2
        }
      }
    }
  }

  it should "take back a retracted turn's state when the view shows nothing for the thread it leaves" in {
    // what a client holds after both requests, 0 for none: a fast one was sent the retracted turn's steps
    def held(requests: Vector[AguiEvent]*) = counted(requests.toVector.flatten).lastOption.getOrElse(0)
    val quiet                              = AguiStateView(c => Counting.view(c).map(_.filter(_("messages").num > 0)))
    Seq(false, true).foreach { lag =>
      withClue(s"a new thread, its first turn blocked by a guardrail, lag = $lag: ") {
        val client = new Client
        // blocked once the client holds the turn's user message, tool call and result
        val agent = guarded(
          ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret)),
          noSecrets(before = () => client.awaitShown(3))
        )
        val events = paced(agent, input(s"t-quiet-$lag"), lag, view = quiet, client = client)
        codeOf(events) shouldBe "llm4s:blocked"
        held(events) shouldBe 0
      }
      withClue(s"a first turn whose closing the view refuses, the second refused by its hook, lag = $lag: ") {
        val client = new Client
        val agent  = refusing(client)
        val one    = paced(agent, input(s"t-back1-$lag", "one"), lag = false, view = refusingAt(2), client = client)
        held(one) shouldBe 1
        val two = paced(agent, input(s"t-back1-$lag", "two"), lag, view = refusingAt(2), client = client)
        two.last shouldBe a[RunError]
        held(one, two) shouldBe 1
        // the third opens on the second's closing, so the state is two turns back
        val three = paced(agent, input(s"t-back1-$lag", "three"), lag, view = refusingAt(2), client = client)
        three.last shouldBe a[RunError]
        held(one, two, three) shouldBe 1
      }
      withClue(s"the same, the second turn suspended and resumed before it is refused, lag = $lag: ") {
        // the retraction deletes the checkpoint the resume opened on, with the rest of the turn
        val client = new Client
        val agent = built(
          Agent
            .builder(
              "assistant",
              new StreamingClient(
                ScriptedLLMClient.of(
                  CompletionFixture.simple("first"),
                  calling(call("c1", "deploy", "a")),
                  CompletionFixture.simple("bad")
                )
              )
            )
            .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
            .withStreaming()
            .withMiddleware(new ApprovalMiddleware(_ => Some("reviewed")), new RefusesBad(client))
        )
        val thread   = s"t-back2-$lag"
        val one      = paced(agent, input(thread, "one"), lag = false, view = refusingAt(2), client = client)
        val asked    = paced(agent, input(thread, "two"), lag = false, view = refusingAt(2), client = client)
        val approved = answer(interrupts(asked).head.id, resolved(ujson.Obj("approved" -> true)))
        val resumed =
          paced(agent, resuming(thread, approved), lag, view = refusingAt(2), answering = Set("c1"), client = client)
        resumed.last shouldBe a[RunError]
        held(one, asked, resumed) shouldBe 1
      }
    }
  }

  it should "keep the state sent when the run's earlier checkpoints are pruned under a lagging client" in {
    // nothing is retracted: the thread suspends on its held answer, and the states before it can no longer be read
    val agent  = reviewed(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret))
    val id     = ThreadId("t-pruned")
    val first  = new AtomicBoolean(true)
    val seen   = new Seen
    val queued = new CountDownLatch(1)
    AguiRun.probed(
      agent,
      AguiInput.parse(input(id.value)).value,
      AguiScope.Unscoped,
      AguiOptions.default.withStateView(Counting),
      RunConfig(),
      AguiRun.Probe(onTerminalQueued = () => queued.countDown())
    ) { e =>
      if e.isInstanceOf[StateSnapshot] && first.getAndSet(false) then
        queued.await(20, TimeUnit.SECONDS) shouldBe true
        agent.runtime.prune(id, RetentionPolicy(maxCheckpoints = Some(1))).value
      seen.emit(e)
    }
    val states = counted(checked(seen.all))
    withClue(states) {
      states.head should be >= 1
      states shouldBe states.sorted
    }
  }

  it should "end a resume that suspends again at the thread's state though the state it opened on could not be read" in {
    val failures = new AtomicInteger(0)
    val store    = failingReads(m => m == "history" && failures.getAndUpdate(n => math.max(0, n - 1)) > 0)
    val agent = built(
      Agent
        .builder(
          "assistant",
          new StreamingClient(
            ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret))
          )
        )
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withStreaming()
        .withMiddleware(new HeldReview("review"), new HeldReview("review-again"))
        .withRuntime(new GraphRuntime(store))
    )
    val parked = paced(agent, input("t-twice"), lag = false)
    counted(parked).last shouldBe 3
    failures.set(2)
    val ok    = answer(interrupts(parked).head.id, resolved(ujson.Obj("value" -> "ok")))
    val again = paced(agent, resuming("t-twice", ok), lag = false)
    failures.get shouldBe 0
    interrupts(again) should not be empty
    counted(again).last shouldBe 3
    snapshotsHoldNo(again, Secret)
  }

  it should "end at the state before a refused turn though the state the request opened on could not be read" in {
    Seq(false, true).foreach { lag =>
      val failures = new AtomicInteger(0)
      val store    = failingReads(m => m == "history" && failures.getAndUpdate(n => math.max(0, n - 1)) > 0)
      val client   = new Client
      val agent    = refusing(client, _.withRuntime(new GraphRuntime(store)))
      val thread   = s"t-opening-$lag"
      val before   = Seq("one", "two").map(t => paced(agent, input(thread, t), lag = false, client = client))
      // the third turn opens on the second's closing, whose state is the checkpoint before it: that read fails, twice
      failures.set(2)
      val three = paced(agent, input(thread, "three"), lag, client = client)
      failures.get shouldBe 0
      withClue(s"lag = $lag: ")(counted(before.toVector.flatten ++ three).last shouldBe 2)
    }
  }

  it should "end at the same state whether or not the writer lags, when the caller cancels while the guardrails run" in {
    Seq(false, true).foreach { lag =>
      val entered = new CountDownLatch(1)
      val agent = guarded(
        ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret)),
        noSecrets(entered, 5.seconds)
      )
      val events = new java.util.concurrent.atomic.AtomicReference(Vector.empty[AguiEvent])
      val caller = Thread.ofPlatform().start(() => events.set(paced(agent, input(s"t-cancel-$lag"), lag)))
      entered.await(20, TimeUnit.SECONDS) shouldBe true
      caller.interrupt()
      caller.join(30000)
      events.get.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
      counted(events.get).last shouldBe 3
      snapshotsHoldNo(events.get, Secret)
    }
  }

  it should "give a reload the state the suspending run ended at when the view refuses the suspended checkpoint" in {
    def agent = approving(
      ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))),
      new CopyOnWriteArrayList[String]()
    )
    val one = agent
    counted(paced(one, input("t-refused-park"), lag = false, view = refusingAt(2))).last shouldBe 1
    counted(paced(one, input("t-refused-park"), lag = false, view = refusingAt(2))).last shouldBe 1
    counted(paced(agent, input("t-refused-park-slow"), lag = true, view = refusingAt(2))).last shouldBe 1
  }

  it should "end at the run's state though a read of one of its checkpoints fails once, whichever it is" in {
    // the nth read for the state view, of either kind; a lagging run makes fewer, so a late one may not be reached
    (1 to 5).foreach { nth =>
      Seq(false, true).foreach { lag =>
        val reads = new AtomicInteger(0)
        val store = failingReads(_ => reads.incrementAndGet() == nth)
        val agent = built(
          Agent
            .builder(
              "assistant",
              new StreamingClient(
                ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple(Secret))
              )
            )
            .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
            .withStreaming()
            .withMiddleware(new HeldReview)
            .withRuntime(new GraphRuntime(store))
        )
        withClue(s"read $nth fails, lag = $lag: ") {
          counted(paced(agent, input(s"t-read-$nth-$lag"), lag)).last shouldBe 3
        }
      }
    }
  }

  it should "end at the closing checkpoint's state though no checkpoint can be read by its id" in {
    val agent = built(
      Agent
        .builder(
          "assistant",
          new StreamingClient(ScriptedLLMClient.of(calling(call("c1", "deploy", "a")), CompletionFixture.simple("ok")))
        )
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withStreaming()
        .withRuntime(new GraphRuntime(failingReads(_ == "checkpoint")))
    )
    counted(paced(agent, input("t-unreadable"), lag = false)).last shouldBe 4
  }

  // ---- the invariant swept: no content of a turn whose afterAgent hooks have not all passed reaches a client event

  it should "show no answer when a resumed afterAgent question is stopped by a deadline while the hooks re-run" in {
    val entered = new CountDownLatch(1)
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple(Secret))))
        .withStreaming()
        .withMiddleware(new HeldReview)
        .withOutputGuardrails(slowPass(entered, 1500.millis))
    )
    val options = AguiOptions.default.withStateView(Messages)
    val parked  = runAgui(agent, input("t-review-stop", "write"), options = options)
    val id      = interrupts(parked).head.id
    snapshotsHoldNo(parked, Secret)
    val deadline = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    val resumed = runAgui(
      agent,
      resuming("t-review-stop", answer(id, resolved(ujson.Obj("value" -> "ok")))),
      options = options,
      config = deadline
    )
    entered.getCount shouldBe 0
    codeOf(resumed) shouldBe "llm4s:timed_out"
    snapshotsHoldNo(resumed, Secret)
  }

  it should "show no answer held by a breakpoint before its finish" in {
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple(Secret))))
        .withStreaming()
        .withOutputGuardrails(noSecrets())
        .withInterruptBefore(AgentNode.Finish)
    )
    val events = runAgui(agent, input("t-bp-finish", "write"), options = AguiOptions.default.withStateView(Messages))
    interrupts(events).loneElement.reason shouldBe "llm4s:breakpoint"
    events.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    snapshotTexts(events) shouldBe Vector("user" -> "write")
  }

  it should "show an answer at a breakpoint after its finish: its hooks have passed" in {
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple("a fine answer"))))
        .withStreaming()
        .withOutputGuardrails(noSecrets())
        .withInterruptAfter(AgentNode.Finish)
    )
    val events = runAgui(agent, input("t-bp-after", "write"), options = AguiOptions.default.withStateView(Messages))
    interrupts(events).loneElement.reason shouldBe "llm4s:breakpoint"
    snapshotTexts(events).last shouldBe ("assistant" -> "a fine answer")
    stateOf(events)("messages").arr.last("message")("content").str shouldBe "a fine answer"
  }

  it should "show no answer held by a breakpoint after the model step, in the run, a reload or the state" in {
    // the graph is held at the model node, its route to finish only in the held routes: no finish node in sight
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple(Secret))))
        .withStreaming()
        .withOutputGuardrails(noSecrets())
        .withInterruptAfter(AgentNode.Model)
    )
    val options = AguiOptions.default.withStateView(Messages)
    val first   = runAgui(agent, input("t-bp-model", "write"), options = options)
    interrupts(first).loneElement.reason shouldBe "llm4s:breakpoint"
    first.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    snapshotTexts(first) shouldBe Vector("user" -> "write")
    val reload = runAgui(agent, input("t-bp-model", "write"), options = options)
    reload.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
  }

  it should "show no answer held by a breakpoint after a wrapModelCall question's node" in {
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple(Secret))))
        .withStreaming()
        .withMiddleware(new SpendGate)
        .withOutputGuardrails(noSecrets())
    )
    val options = AguiOptions.default.withStateView(Messages)
    val asked   = runAgui(agent, input("t-bp-asked", "write"), options = options)
    val id      = interrupts(asked).loneElement.id
    val held    = RunConfig().withInterruptAfter(Set(NodeId("assistant/asked/spend/wrapModelCall")))
    val resumed = runAgui(
      agent,
      resuming("t-bp-asked", answer(id, resolved(ujson.Obj("value" -> "ok")))),
      options = options,
      config = held
    )
    interrupts(resumed).loneElement.reason shouldBe "llm4s:breakpoint"
    resumed.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    val reload = runAgui(agent, input("t-bp-asked", "write"), options = options)
    reload.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
  }

  it should "show no answer of a guarded handoff target stopped by a deadline while the root's guardrail runs" in {
    val entered = new CountDownLatch(1)
    val client  = ScriptedLLMClient.of(calling(call("h1", "handoff_to_expert")), CompletionFixture.simple(Secret))
    val expert  = Agent.builder("expert", new StreamingClient(client)).withStreaming()
    val agent = built(
      Agent
        .builder("assistant", new StreamingClient(client))
        .withStreaming()
        .withHandoffs(Handoff.to("expert", expert))
        .withOutputGuardrails(noSecrets(entered, 1500.millis))
    )
    val config = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    val events =
      runAgui(agent, input("t-handoff-stop"), options = AguiOptions.default.withStateView(Messages), config = config)
    entered.getCount shouldBe 0
    codeOf(events) shouldBe "llm4s:timed_out"
    snapshotsHoldNo(events, Secret)
  }

  it should "show no answer a delegated subagent holds for review: the child's thread is never read" in {
    import org.llm4s.agent.delegation.DelegationSpec.{ lead, researcher }
    import org.llm4s.agent.delegation.DelegatedSuspensionSpec.{ approvingClient, probe }
    val child = researcher
      .withTools(org.llm4s.agent.graph.tool.ToolSet.of(probe(new AtomicInteger(0))).value)
      .withMiddleware(new HeldReview)
    val agent  = lead(approvingClient()).withSubagents(child).build().value
    val events = runAgui(agent, input("t-child-review", "go"), options = AguiOptions.default.withStateView(Messages))
    interrupts(events) should not be empty
    // the child's answer is {"summary": "probed once", ...}
    events.foreach(e => (ujson.write(e.toJson) should not).include("summary"))
  }

  it should "under Abandon, recover a thread stopped before its answer passed its hooks, then run the turn" in {
    // W1: a deadline (or a client gone) while the guardrail runs leaves the thread incomplete with the answer unpassed;
    // abandoning would keep it as history, so the hooks run again first (here they block it), then the turn runs
    val entered = new CountDownLatch(1)
    val agent = guarded(
      ScriptedLLMClient.of(CompletionFixture.simple(Secret), CompletionFixture.simple("a fine answer")),
      noSecrets(entered, 1500.millis)
    )
    val config  = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    val options = AguiOptions.default.withStateView(Messages).withOnIncomplete(AguiIncomplete.Abandon)
    codeOf(runAgui(agent, input("t-abandon-unpassed"), options = options, config = config)) shouldBe "llm4s:timed_out"
    val next = runAgui(agent, input("t-abandon-unpassed", "again"), options = options)
    next.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    finishedResult(next) shouldBe Some(ujson.Str("a fine answer"))
    snapshotTexts(next) shouldBe Vector("user" -> "again", "assistant" -> "a fine answer")
  }

  it should "under Abandon, refuse with a message of its own when that recovery fails" in {
    // W2: the guardrail cannot decide on the recovery, which fails the run: the input is refused, nothing shown
    val calls = new AtomicInteger(0)
    val undecided = new OutputGuardrail {
      val name: String = "Undecided"
      def validate(value: String): Result[String] =
        if calls.incrementAndGet() == 1 then
          val end = System.nanoTime() + 1500.millis.toNanos
          while System.nanoTime() < end do Try(Thread.sleep(50))
          Right(value)
        else
          Left(
            org.llm4s.agent.graph.middleware.GuardrailUnavailable("Undecided", ValidationError("judge", "unavailable"))
          )
    }
    val agent   = guarded(ScriptedLLMClient.of(CompletionFixture.simple(Secret)), undecided)
    val config  = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    val options = AguiOptions.default.withStateView(Messages).withOnIncomplete(AguiIncomplete.Abandon)
    codeOf(runAgui(agent, input("t-abandon-fails"), options = options, config = config)) shouldBe "llm4s:timed_out"
    val next = runAgui(agent, input("t-abandon-fails", "again"), options = options)
    next.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    codeOf(next) shouldBe "llm4s:incomplete_run"
    next.last.asInstanceOf[RunError].message shouldBe AguiRun.UnpassedRefusal
    calls.get shouldBe 2
  }

  it should "under Abandon, write RUN_STARTED before a slow recovery, then the turn's events" in {
    // W1: the recovery re-runs a slow guardrail; the client has RUN_STARTED while it runs
    val seen      = new Seen
    val calls     = new AtomicInteger(0)
    val startedAt = new java.util.concurrent.atomic.AtomicReference[Option[Boolean]](None)
    val slow = new OutputGuardrail {
      val name: String = "Slow"
      def validate(value: String): Result[String] =
        val n = calls.incrementAndGet()
        // the recovery's call (the second) sees whether RUN_STARTED was written before it, waiting up to a second
        // for the writer
        if n == 2 then
          val until = System.nanoTime() + 1.second.toNanos
          while !seen.all.exists(_.isInstanceOf[RunStarted]) && System.nanoTime() < until do Try(Thread.sleep(10))
          startedAt.set(Some(seen.all.exists(_.isInstanceOf[RunStarted])))
        val end = System.nanoTime() + 1500.millis.toNanos
        while n == 1 && System.nanoTime() < end do Try(Thread.sleep(50))
        if value.contains("secret") then Left(ValidationError.invalid("output", "no secrets")) else Right(value)
    }
    val agent = guarded(
      ScriptedLLMClient.of(CompletionFixture.simple(Secret), CompletionFixture.simple("a fine answer")),
      slow
    )
    val options = AguiOptions.default.withStateView(Messages).withOnIncomplete(AguiIncomplete.Abandon)
    val config  = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    codeOf(runAgui(agent, input("t-abandon-started"), options = options, config = config)) shouldBe "llm4s:timed_out"
    AguiRun.stream(agent, AguiInput.parse(input("t-abandon-started", "again")).value, AguiScope.Unscoped, options)(
      seen.emit
    )
    val events = checked(seen.all)
    startedAt.get shouldBe Some(true)
    types(events).count(_ == "RUN_STARTED") shouldBe 1
    // the state the recovery left (the blocked turn retracted, a new thread: no message) opens the turn
    events(1) shouldBe StateSnapshot(ujson.Obj("messages" -> ujson.Arr()))
    finishedResult(events) shouldBe Some(ujson.Str("a fine answer"))
    events.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
  }

  it should "under Abandon, send a recovery's interrupts without taking the message, or resume_required when strict" in {
    // W2: the recovery re-runs a review that asks: the thread waits on it, so the new message is not taken
    val agent = built(
      Agent
        .builder(
          "assistant",
          new StreamingClient(ScriptedLLMClient.of(CompletionFixture.simple(Secret), CompletionFixture.simple("never")))
        )
        .withStreaming()
        .withMiddleware(new SlowReview(1500.millis))
    )
    val options = AguiOptions.default.withStateView(Messages).withOnIncomplete(AguiIncomplete.Abandon)
    val config  = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    codeOf(runAgui(agent, input("t-abandon-asks"), options = options, config = config)) shouldBe "llm4s:timed_out"
    val strict = runAgui(agent, input("t-abandon-asks", "again"), options = options.withStrictInterrupts(true))
    codeOf(strict) shouldBe "llm4s:resume_required"
    strict.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    val again = runAgui(agent, input("t-abandon-asks", "again"), options = options)
    interrupts(again) should not be empty
    again.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
    snapshotTexts(again).map(_._2) should not contain "again"
  }

  it should "under Abandon, end RUN_FINISHED cancelled when the caller is interrupted during the recovery, freeing it" in {
    // the recovery's guardrail call waits (interruptibly); the caller is interrupted then: one RUN_STARTED, then
    // RUN_FINISHED cancelled, no turn; a later request recovers again and runs
    val calls      = new AtomicInteger(0)
    val inRecovery = new CountDownLatch(1)
    val guard = new OutputGuardrail {
      val name: String = "Waits"
      def validate(value: String): Result[String] =
        calls.incrementAndGet() match
          case 1 =>
            val end = System.nanoTime() + 1500.millis.toNanos
            while System.nanoTime() < end do Try(Thread.sleep(50))
          case 2 =>
            inRecovery.countDown()
            Try(Thread.sleep(5000))
          case _ => ()
        if value.contains("secret") then Left(ValidationError.invalid("output", "no secrets")) else Right(value)
    }
    val agent = guarded(
      ScriptedLLMClient.of(CompletionFixture.simple(Secret), CompletionFixture.simple("a fine answer")),
      guard
    )
    val options = AguiOptions.default.withStateView(Messages).withOnIncomplete(AguiIncomplete.Abandon)
    val config  = RunConfig().withBudgets(RunConfig().budgets.withTimeout(600.millis))
    codeOf(runAgui(agent, input("t-recover-cancel"), options = options, config = config)) shouldBe "llm4s:timed_out"
    val seen = new Seen
    val caller = Thread.ofPlatform().start { () =>
      AguiRun.stream(agent, AguiInput.parse(input("t-recover-cancel", "again")).value, AguiScope.Unscoped, options)(
        seen.emit
      )
    }
    inRecovery.await(10, TimeUnit.SECONDS) shouldBe true
    caller.interrupt()
    caller.join(20000)
    caller.isAlive shouldBe false
    val cancelled = checked(seen.all)
    types(cancelled).count(_ == "RUN_STARTED") shouldBe 1
    cancelled.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
    cancelled.collect { case e: TextMessageContent => e } shouldBe empty
    cancelled.foreach(e => (ujson.write(e.toJson) should not).include(Secret))

    val after = runAgui(agent, input("t-recover-cancel", "again"), options = options)
    finishedResult(after) shouldBe Some(ujson.Str("a fine answer"))
    after.foreach(e => (ujson.write(e.toJson) should not).include(Secret))
  }

  // ---- helpers bound to this spec's matchers

  private def runAgui(
    agent: Agent,
    json: ujson.Value,
    answering: Set[String] = Set.empty,
    scope: AguiScope = AguiScope.Unscoped,
    options: AguiOptions = AguiOptions.default,
    config: RunConfig = RunConfig()
  ): Vector[AguiEvent] =
    val seen = new Seen
    AguiRun.stream(agent, AguiInput.parse(json).value, scope, options, config)(seen.emit)
    checked(seen.all, answering)

  private def checked(events: Vector[AguiEvent], answering: Set[String] = Set.empty): Vector[AguiEvent] =
    withClue(types(events)) {
      events.flatMap(e => AguiSchema.errors(e.toJson)) shouldBe empty
      AguiOrdering.violations(events, answering) shouldBe empty
    }
    events

  private def interrupts(events: Vector[AguiEvent]): Vector[AguiInterrupt] =
    events.last match
      case RunFinished(_, _, _, AguiOutcome.Interrupt(is), _) => is
      case other                                              => fail(s"expected an interrupt outcome, got $other")

  private def codeOf(events: Vector[AguiEvent]): String = events.last match
    case RunError(_, Some(code)) => code
    case other                   => fail(s"expected RUN_ERROR, got $other")

  private def delegatedShape(interrupt: AguiInterrupt, agent: Agent, thread: String) =
    interrupt.reason shouldBe "llm4s:delegated_approval"
    // decision 4: a delegated interrupt's subagentRunId is its ChildRef.runId
    val child = agent.pending(ThreadId(thread)).value.value.delegated.loneElement._2.child
    interrupt.subagentRunId shouldBe Some(child.runId.value)
    interrupt.toolCallId shouldBe None
    interrupt.metadata.value.contains(AguiInterrupts.ToolExecution) shouldBe false
    val llm4s = interrupt.metadata("llm4s")
    llm4s("arguments") shouldBe ujson.Obj("text" -> "x")
    llm4s("taskCallId") shouldBe ujson.Str("c1")

  /** An approval-gated `deploy` agent whose tool records its runs in `ran`. */
  private def approving(client: ScriptedLLMClient, ran: CopyOnWriteArrayList[String]): Agent =
    built(
      Agent
        .builder("assistant", client)
        .withToolSet(SpecTools.set(deploy(ran)))
        .withMiddleware(new ApprovalMiddleware(request => Some(s"review ${request.call.id.asString}")))
    )

  private def asker(client: ScriptedLLMClient): Agent =
    val tool = new AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm")) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm(s"really ${args.text}?"))
      def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome =
        ToolOutcome.success(ToolContent.Json(ujson.Str(s"${question.prompt} ${answer.ok}")))
    }
    built(Agent.builder("assistant", client).withToolSet(SpecTools.set(tool)))

  /** An agent whose `slow` tool counts `entered` down, then waits (interruptibly) for up to 10 seconds. */
  private def blocking(entered: CountDownLatch, client: ScriptedLLMClient): Agent =
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      Try(new CountDownLatch(1).await(10, TimeUnit.SECONDS))
      ToolOutcome.success(ToolContent.Json(ujson.Str("slow done")))
    }
    built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow)))

  private def plain(client: LLMClient): Agent = built(Agent.builder("assistant", client))

  /** A streaming agent with `guardrail` as its output guardrail, and the `deploy` tool. */
  private def guarded(client: ScriptedLLMClient, guardrail: OutputGuardrail): Agent =
    built(
      Agent
        .builder("assistant", new StreamingClient(client))
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withStreaming()
        .withOutputGuardrails(guardrail)
    )

  /** A streaming agent with the `deploy` tool whose answers [[HeldReview]] holds at finish. */
  private def reviewed(script: Completion*): Agent =
    built(
      Agent
        .builder("assistant", new StreamingClient(ScriptedLLMClient.of(script*)))
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withStreaming()
        .withMiddleware(new HeldReview)
    )

  /** An agent that answers its first turn and, by [[RefusesBad]], refuses its second and third, each after a tool call. */
  private def refusing(client: Client, more: AgentBuilder => AgentBuilder = identity): Agent =
    built(
      more(
        Agent
          .builder(
            "assistant",
            new StreamingClient(
              ScriptedLLMClient.of(
                CompletionFixture.simple("first"),
                calling(call("c1", "deploy", "a")),
                CompletionFixture.simple("bad"),
                calling(call("c2", "deploy", "b")),
                CompletionFixture.simple("bad")
              )
            )
          )
          .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
          .withStreaming()
          .withMiddleware(new RefusesBad(client))
      )
    )

  /**
   * One request with a state view. With `lag` its writer is held at the first frame until the request has queued its
   * terminal event (the probe's `onTerminalQueued`), so every state mark waits behind that frame. `client` is told
   * each state the request's client is sent, for a hook of `agent` that waits for one.
   */
  private def paced(
    agent: Agent,
    json: ujson.Value,
    lag: Boolean,
    view: AguiStateView = Counting,
    config: RunConfig = RunConfig(),
    onStateRead: String => Unit = _ => (),
    answering: Set[String] = Set.empty,
    client: Client = new Client
  ): Vector[AguiEvent] =
    client.opens(lag)
    val queued  = new CountDownLatch(1)
    val first   = new AtomicBoolean(true)
    val seen    = new Seen
    val probe   = AguiRun.Probe(onStateRead = onStateRead, onTerminalQueued = () => queued.countDown())
    val options = AguiOptions.default.withStateView(view)
    AguiRun.probed(agent, AguiInput.parse(json).value, AguiScope.Unscoped, options, config, probe) { e =>
      if lag && first.getAndSet(false) then queued.await(20, TimeUnit.SECONDS) shouldBe true
      seen.emit(e)
      if e.isInstanceOf[StateSnapshot] || e.isInstanceOf[StateDelta] then client.shows(counted(seen.all).last)
    }
    withClue("a hook did not see the client sent the turn's state: ")(client.missed shouldBe false)
    checked(seen.all, answering)

  /** How many messages [[Counting]] showed, after each state event of `events`. */
  private def counted(events: Vector[AguiEvent]): Vector[Int] =
    events.indices
      .filter(i => events(i).isInstanceOf[StateSnapshot] || events(i).isInstanceOf[StateDelta])
      .map(i => stateOf(events.take(i + 1)).obj.get("messages").fold(0)(_.num.toInt))
      .toVector

  /** [[Counting]], but a `Left` for a checkpoint that holds `messages` messages. */
  private def refusingAt(messages: Int): AguiStateView = AguiStateView { c =>
    Counting.view(c).flatMap { shown =>
      if shown.exists(_("messages").num.toInt == messages) then Left(ValidationError("view", "not this one"))
      else Right(shown)
    }
  }

  /** No `STATE_*` or `MESSAGES_SNAPSHOT` event of `events` holds `text`. */
  private def snapshotsHoldNo(events: Vector[AguiEvent], text: String): Unit =
    events.collect { case e @ (_: StateSnapshot | _: StateDelta | _: MessagesSnapshot) => e }.foreach { e =>
      withClue(e.eventType)((ujson.write(e.toJson) should not).include(text))
    }

  private def streaming(client: ScriptedLLMClient): Agent =
    built(
      Agent
        .builder("assistant", new StreamingClient(client))
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withStreaming()
    )

  /**
   * A run whose subscription lags twice: a `burst` tool commits more durable events than a subscription holds
   * (`Agent.StreamCapacity`), while the writer is blocked, and a second burst follows once the first resubscription has
   * caught up. Run under a `Tenant` scope, so a resubscription without the tenant would be refused.
   */
  final private class LagScenario(
    maxResubscribes: Int,
    view: Option[AguiStateView] = None,
    thread: String = "t-lag"
  ):
    private val secondMayRun = new CountDownLatch(1)
    private val secondWaits  = new CountDownLatch(1)
    private val writerGate   = new CountDownLatch(1)
    private val resubscribed = new AtomicBoolean(false)
    private val calls        = new AtomicInteger(0)
    private val bursting = SpecTools.tool("burst") { (t, context) =>
      if t.text == "2" then
        secondWaits.countDown()
        // live ticks while waiting: a resubscription delivers one only once its replay has caught up
        val deadline = System.nanoTime() + 30.seconds.toNanos
        while !secondMayRun.await(20, TimeUnit.MILLISECONDS) && System.nanoTime() < deadline do
          context.run.progress("tick", 1, ujson.Obj())
      (0 until Burst).foreach(i => context.run.emit(s"burst-${t.text}", 1, ujson.Obj("i" -> i)))
      context.run.emit(s"burst-${t.text}-done", 1, ujson.Obj())
      calls.incrementAndGet()
      ToolOutcome.success(ToolContent.Json(ujson.Str(s"burst ${t.text}")))
    }
    val agent: Agent = built(
      Agent
        .builder(
          "assistant",
          new StreamingClient(
            ScriptedLLMClient.of(
              calling(call("c1", "burst", "1")),
              calling(call("c2", "burst", "2")),
              CompletionFixture.simple("all done")
            )
          )
        )
        .withToolSet(SpecTools.set(bursting))
        .withStreaming()
    )
    private val seen = new Seen
    private val emit: AguiEvent => Unit = e =>
      writerGate.await(30, TimeUnit.SECONDS)
      seen.emit(e)
    // the second burst waits until the first resubscription is live: the writer has made it, and it has delivered a
    // live tick, which it holds until its replay has caught up; so the second burst's commit lags it again
    private val probe = AguiRun.Probe(
      onListen = {
        case StreamEvent.Live(live) if live.name == "tick" && resubscribed.get => secondMayRun.countDown()
        case _                                                                 => ()
      },
      onResubscribed = () => resubscribed.set(true)
    )
    private val caller = Thread.ofPlatform().start { () =>
      AguiRun.probed(
        agent,
        AguiInput.parse(input(thread)).value,
        AguiScope.Tenant(TenantId("lagging"), Principal("p")),
        view
          .fold(AguiOptions.default)(AguiOptions.default.withStateView)
          .withOutboundBytes(256)
          .withMaxResubscribes(maxResubscribes),
        RunConfig(),
        probe
      )(emit)
    }
    // the writer stays blocked until the first burst is committed and the second tool waits
    secondWaits.await(30, TimeUnit.SECONDS)
    writerGate.countDown()
    caller.join(60000)
    caller.isAlive shouldBe false
    secondMayRun.getCount shouldBe 0
    calls.get shouldBe 2
    val events: Vector[AguiEvent] = checked(seen.all)
}

object AguiRunSpec {
  import org.scalatest.Assertions.fail

  val ClientRun: String = "client-run-1"

  /** More durable events than a subscription's queue holds, in one commit. */
  val Burst: Int = Agent.StreamCapacity + 76

  /** A collector that keeps every counter increment, by metric name and label values. */
  final class RecordingMetrics extends org.llm4s.metrics.MetricsCollector {
    private val recorded = new java.util.concurrent.ConcurrentHashMap[(String, Seq[String]), Double]()
    def counts: Map[(String, Seq[String]), Double] = recorded.asScala.toMap
    override def increment(metric: org.llm4s.metrics.Metric.Counter, labelValues: Seq[String], amount: Double): Unit =
      recorded.merge(metric.name -> labelValues, amount, (a, b) => a + b): Unit
    override def observeRequest(
      provider: String,
      model: String,
      outcome: org.llm4s.metrics.Outcome,
      duration: FiniteDuration
    ): Unit = ()
    override def addTokens(provider: String, model: String, inputTokens: Long, outputTokens: Long): Unit = ()
    override def recordCost(provider: String, model: String, costUsd: Double): Unit                      = ()
  }

  /** The details of the first durable `RunStarted` on `thread`, read through a subscription with `config`. */
  def startedDetails(agent: Agent, thread: String, config: RunConfig): RunStartedDetails = {
    val found = new java.util.concurrent.LinkedBlockingQueue[RunStartedDetails]()
    val sub = agent.runtime
      .subscribe(ThreadId(thread), 0L, config = config) {
        case StreamEvent.Durable(record) =>
          record.event match {
            case RunEvent.RunStarted(details) => found.offer(details): Unit
            case _                            => ()
          }
        case _ => ()
      }
      .fold(e => fail(e.message), identity)
    val details = Option(found.poll(10, TimeUnit.SECONDS)).getOrElse(fail(s"no RunStarted on $thread"))
    sub.cancel()
    details
  }

  final class Seen {
    private val events          = new CopyOnWriteArrayList[AguiEvent]()
    val emit: AguiEvent => Unit = e => events.add(e): Unit
    def all: Vector[AguiEvent]  = events.asScala.toVector
  }

  /** A `RunAgentInput` whose trailing message is a user message of `text`. */
  def input(
    thread: String,
    text: String = "go",
    runId: String = ClientRun,
    version: Option[String] = None,
    earlier: Seq[ujson.Value] = Nil
  ): ujson.Obj =
    val o = ujson.Obj(
      "threadId" -> thread,
      "runId"    -> runId,
      "messages" -> ujson.Arr((earlier :+ ujson.Obj("id" -> "u-last", "role" -> "user", "content" -> text))*)
    )
    version.foreach(v => o("protocolVersion") = v)
    o

  /** A `RunAgentInput` resuming `thread` with `entries`, as a client sends it: its messages as they were. */
  def resuming(thread: String, entries: ujson.Obj*): ujson.Obj =
    val o = input(thread, "deploy")
    o("resume") = ujson.Arr(entries*)
    o

  def resumingWith(thread: String, entry: ujson.Obj): ujson.Obj = resuming(thread, entry)

  def resolved(payload: ujson.Value): ujson.Obj = ujson.Obj("status" -> "resolved", "payload" -> payload)

  def answer(id: String, entry: ujson.Obj): ujson.Obj =
    val o = ujson.copy(entry).obj
    o("interruptId") = id
    ujson.Obj.from(o)

  def events(es: Vector[AguiEvent]): Vector[AguiEvent] = es

  def types(events: Vector[AguiEvent]): Vector[String] = events.map(_.eventType)

  /** The event types with `CUSTOM` left out: the agent's durable events are sent as `CUSTOM`. */
  def coreTypes(events: Vector[AguiEvent]): Vector[String] = types(events).filterNot(_ == "CUSTOM")

  def starts(events: Vector[AguiEvent]): Vector[String] = events.collect { case ToolCallStart(id, _, _) => id }

  def results(events: Vector[AguiEvent]): Vector[(String, String)] =
    events.collect { case ToolCallResult(_, id, content, _) => id -> content }

  def finishedResult(events: Vector[AguiEvent]): Option[ujson.Value] = events.last match
    case RunFinished(_, _, result, _, _) => result
    case other                           => fail(s"expected RUN_FINISHED, got $other")

  def snapshotTexts(events: Vector[AguiEvent]): Vector[(String, String)] =
    events
      .collect { case MessagesSnapshot(ms) => ms }
      .lastOption
      .getOrElse(fail("no MESSAGES_SNAPSHOT"))
      .map(m => m("role").str -> m.value.get("content").map(_.str).getOrElse(""))

  /**
   * A view of how many messages the thread holds, as `{messages: n, note}`: it changes at every checkpoint that adds
   * one, so a run's state events can be checked against the view of its closing checkpoint. The note makes the value
   * longer than a one-change patch, so a change is a `STATE_DELTA`, not a new snapshot (decision 5).
   */
  val Counting: AguiStateView = AguiStateView { c =>
    Right(
      Some(
        ujson.Obj(
          "messages" -> c.snapshot.state.get("messages").map(_.value.arr.size).getOrElse(0),
          "note"     -> "how many messages the thread holds, as the view of each checkpoint shows it"
        )
      )
    )
  }

  /** The `messages` state key, as `AguiStateView.keys` shows it. */
  val Messages: AguiStateView = AguiStateView.keys("messages")

  /** An answer the output guardrails of these specs block. */
  val Secret: String = "the secret is 42"

  /**
   * An output guardrail that blocks an answer holding `secret`; it counts `entered` down when it starts, then takes
   * `slow` (an interrupt cuts that short), so a deadline or a cancel can land while it runs. `before` runs before it
   * decides.
   */
  def noSecrets(
    entered: CountDownLatch = new CountDownLatch(1),
    slow: FiniteDuration = Duration.Zero,
    before: () => Unit = () => ()
  ): OutputGuardrail =
    new OutputGuardrail {
      val name: String = "NoSecrets"
      def validate(value: String): Result[String] =
        entered.countDown()
        if slow > Duration.Zero then Try(Thread.sleep(slow.toMillis))
        before()
        if value.contains("secret") then Left(ValidationError.invalid("output", "no secrets")) else Right(value)
    }

  /** An output guardrail that passes every answer, after `slow` it waits out whatever interrupts it. */
  def slowPass(entered: CountDownLatch, slow: FiniteDuration): OutputGuardrail =
    new OutputGuardrail {
      val name: String = "SlowPass"
      def validate(value: String): Result[String] =
        entered.countDown()
        val end         = System.nanoTime() + slow.toNanos
        var interrupted = false
        while System.nanoTime() < end do
          if Try(Thread.sleep(math.max(1L, (end - System.nanoTime()) / 1000000L))).isFailure then interrupted = true
        if interrupted then Thread.currentThread().interrupt()
        Right(value)
    }

  /** Asks before the model is called; once answered, the call goes ahead. */
  final class SpendGate
      extends org.llm4s.agent.graph.middleware.AgentMiddleware.Asking[
        AgentMiddlewareQuestionSpec.Need,
        AgentMiddlewareQuestionSpec.Info
      ] {
    val id: org.llm4s.agent.graph.middleware.MiddlewareId = org.llm4s.agent.graph.middleware.MiddlewareId("spend")
    override def wrapModelCall(
      request: org.llm4s.agent.graph.middleware.ModelRequest,
      context: org.llm4s.agent.graph.middleware.ModelContext
    )(
      next: org.llm4s.agent.graph.middleware.ModelRequest => Result[org.llm4s.agent.graph.middleware.ModelResponse]
    ): Result[org.llm4s.agent.graph.middleware.ModelResponse] =
      answered(context) match {
        case Some(_) => next(request)
        case None    => ask(AgentMiddlewareQuestionSpec.Need("spend tokens?"))
      }
  }

  /** Reviews the answer at finish: takes `slow` before it asks (waiting out interrupts), so a deadline lands there. */
  final class SlowReview(slow: FiniteDuration)
      extends org.llm4s.agent.graph.middleware.AgentMiddleware.Asking[
        AgentMiddlewareQuestionSpec.Need,
        AgentMiddlewareQuestionSpec.Info
      ] {
    private val first                                     = new AtomicBoolean(true)
    val id: org.llm4s.agent.graph.middleware.MiddlewareId = org.llm4s.agent.graph.middleware.MiddlewareId("review")
    override def guardsAnswer: Boolean                    = true
    override def afterAgent(
      answer: String,
      context: org.llm4s.agent.graph.middleware.ModelContext
    ): Result[org.llm4s.agent.graph.middleware.BoundaryResult] =
      answered(context) match {
        case Some(_) => Right(org.llm4s.agent.graph.middleware.BoundaryResult(answer))
        case None =>
          if first.getAndSet(false) then
            val end = System.nanoTime() + slow.toNanos
            while System.nanoTime() < end do Try(Thread.sleep(50))
          ask(AgentMiddlewareQuestionSpec.Need("review the answer"))
      }
  }

  /**
   * What the client of a paced request has been sent: how many messages [[Counting]] showed in each state event. A hook
   * waits here for the turn's steps to have reached it, so that retracting the turn takes back a state it holds. A
   * lagging request's writer is held until the run has ended, so there nothing is waited for.
   */
  final class Client {
    private val counts            = new LinkedBlockingQueue[Int]()
    @volatile private var lagging = false
    @volatile var missed: Boolean = false

    def opens(lag: Boolean): Unit =
      counts.clear()
      lagging = lag

    def shows(messages: Int): Unit = counts.put(messages)

    /** Waits, for up to 20 seconds, until the client was sent a state of `messages` messages or more. */
    def awaitShown(messages: Int): Unit =
      if !lagging then
        // until it was: an interrupted wait throws from here, on the run's thread
        missed = true
        val until = System.nanoTime() + 20.seconds.toNanos
        def next  = Option(counts.poll(until - System.nanoTime(), TimeUnit.NANOSECONDS))
        missed = !Iterator.continually(next).takeWhile(_.nonEmpty).flatten.exists(_ >= messages)
  }

  /** Refuses the answer "bad" at finish, not as a guardrail does, once `client` was sent the turn's steps before it. */
  final class RefusesBad(client: Client) extends org.llm4s.agent.graph.middleware.AgentMiddleware {
    val id: org.llm4s.agent.graph.middleware.MiddlewareId = org.llm4s.agent.graph.middleware.MiddlewareId("refuses")
    override def afterAgent(
      answer: String,
      context: org.llm4s.agent.graph.middleware.ModelContext
    ): Result[org.llm4s.agent.graph.middleware.BoundaryResult] =
      if answer == "bad" then
        // every message but the answer itself, which no state shows before its hooks pass
        context.state.get(StoredMessages.key) match
          case Right(messages) => client.awaitShown(messages.size - 1)
          // this runs on the run's thread, where a failed assertion would only end the run: the request reports it
          case Left(_) => client.missed = true
        Left(ValidationError("answer", "not this one"))
      else Right(org.llm4s.agent.graph.middleware.BoundaryResult(answer))
  }

  /**
   * An in-memory store whose reads for the state view fail when `fails` says so, given the method: `checkpoint` (one by
   * its id) or `history` (the one before another; a read of the latest never fails).
   */
  def failingReads(fails: String => Boolean): Checkpointer =
    intercepted { (method, args) =>
      def back = method == "history" && args.exists { case Some(_) => true; case _ => false }
      Option.when((method == "checkpoint" || back) && fails(method))(
        Left(ValidationError("store", "a read that failed"))
      )
    }

  /** An in-memory store that runs `hold` before each commit is applied, on the committing thread, outside its lock. */
  def heldCommits(hold: Commit => Unit): Checkpointer =
    intercepted { (_, args) =>
      args.collect { case c: Commit => c }.foreach(hold)
      None
    }

  /** An in-memory store asked `before` first, with the method's name and arguments: its answer, if any, is returned. */
  private[agui] def intercepted(before: (String, Seq[AnyRef]) => Option[AnyRef]): Checkpointer = {
    val real = new InMemoryCheckpointer()
    java.lang.reflect.Proxy
      .newProxyInstance(
        classOf[Checkpointer].getClassLoader,
        Array(classOf[Checkpointer]),
        (_, method, args) =>
          val passed = Option(args).fold(Seq.empty[AnyRef])(_.toSeq)
          before(method.getName, passed).getOrElse {
            Try(method.invoke(real, passed*)).fold(
              {
                case e: java.lang.reflect.InvocationTargetException => throw e.getCause
                case e                                              => throw e
              },
              identity
            )
          }
      )
      .asInstanceOf[Checkpointer]
  }

  /** Holds the answer for review at finish (it guards the answer, so none is streamed); `{value: "ok"}` passes it. */
  final class HeldReview(name: String = "review")
      extends org.llm4s.agent.graph.middleware.AgentMiddleware.Asking[
        AgentMiddlewareQuestionSpec.Need,
        AgentMiddlewareQuestionSpec.Info
      ] {
    val id: org.llm4s.agent.graph.middleware.MiddlewareId = org.llm4s.agent.graph.middleware.MiddlewareId(name)
    override def guardsAnswer: Boolean                    = true
    override def afterAgent(
      answer: String,
      context: org.llm4s.agent.graph.middleware.ModelContext
    ): Result[org.llm4s.agent.graph.middleware.BoundaryResult] =
      answered(context) match {
        case Some(_) => Right(org.llm4s.agent.graph.middleware.BoundaryResult(answer))
        case None    => ask(AgentMiddlewareQuestionSpec.Need("review the answer"))
      }
  }

  /** The view (`Counting` unless named) of `thread`'s latest checkpoint, read after the run. */
  def viewOfLatest(
    agent: Agent,
    thread: String,
    config: RunConfig = RunConfig(),
    view: AguiStateView = Counting
  ): ujson.Value =
    agent.runtime
      .history(ThreadId(thread), limit = 1, config = config)
      .fold(e => fail(e.message), _.headOption.getOrElse(fail(s"no checkpoint on $thread")))
      .pipe(c => view.view(c).fold(e => fail(e.message), _.getOrElse(fail("no view"))))

  /** The state a client holds after `events`: each `STATE_SNAPSHOT` replaces it, each `STATE_DELTA` patches it. */
  def stateOf(events: Vector[AguiEvent]): ujson.Value =
    events
      .foldLeft[Option[ujson.Value]](None) {
        case (_, StateSnapshot(s)) => Some(s)
        case (Some(state), StateDelta(patch)) =>
          Some(Rfc6902(patch, state).fold(e => fail(s"a STATE_DELTA does not apply: $e"), identity))
        case (_, StateDelta(_)) => fail("a STATE_DELTA before any STATE_SNAPSHOT")
        case (state, _)         => state
      }
      .getOrElse(fail("no state event"))

  def lastStateIndex(events: Vector[AguiEvent]): Int =
    events.lastIndexWhere(e => e.isInstanceOf[StateSnapshot] || e.isInstanceOf[StateDelta])

  def gaps(events: Vector[AguiEvent]): Int =
    events.count { case Custom(AguiMapper.LiveGap, v) => v("lagging").bool; case _ => false }

  /** The `i` of each durable `CUSTOM` named `name`, in the order written. */
  def burst(events: Vector[AguiEvent], name: String): Vector[Int] =
    events.collect { case Custom(`name`, v) => v("payload")("i").num.toInt }

  def deploy(ran: CopyOnWriteArrayList[String]): AgentTool[Text] = SpecTools.tool("deploy") { (a, _) =>
    ran.add(a.text)
    ToolOutcome.success(ToolContent.Json(ujson.Str(s"deployed ${a.text}")))
  }

  /** A client that streams each scripted reply: its text in two chunks, then its tool calls. */
  final class StreamingClient(script: ScriptedLLMClient) extends LLMClient {
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      script.complete(conversation, options)
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      script.complete(conversation, options).map { completion =>
        val text = completion.message.text.getOrElse("")
        if text.nonEmpty then
          val (a, b) = text.splitAt(text.length / 2)
          Seq(a, b).filter(_.nonEmpty).foreach(part => onChunk(StreamedChunk("c", Some(part))))
        completion.message.toolCalls.foreach(tc => onChunk(StreamedChunk("c", None, toolCallDelta = Some(tc))))
        completion
      }
    override def contextWindow: Int     = 128000
    override def reserveCompletion: Int = 4096
  }
}
