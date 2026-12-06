package org.llm4s.agent

import org.llm4s.testutil.TestTimeLimit

import org.llm4s.agent.AgentFixture._
import org.llm4s.agent.SpecTools.{ call, calling, Text }
import org.llm4s.agent.graph.{ GraphError, InterruptId, RunConfig, StreamEvent, TenantId, ThreadId }
import org.llm4s.agent.graph.middleware.{ AgentMiddleware, ApprovalMiddleware, MiddlewareId, ToolCallRequest }
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolContext, ToolOutcome }
import org.llm4s.agent.graph.toolloop.ApprovalRequest
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model._
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter

import java.net.URI
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import scala.jdk.CollectionConverters._

/**
 * AG-UI slice U0 (#2451, RFC 0012): `Agent.pending`, the public read of a suspended thread's `Suspension`, its new
 * `taskCalls` field when nothing is delegated, and the `stream` overload that takes a `UserMessage` and a `history`.
 */
class AgentPendingSpec extends AnyFlatSpec with TestTimeLimit with Matchers {
  import AgentPendingSpec._

  private val deploy = SpecTools.tool("deploy") { (a, _) =>
    ToolOutcome.success(ToolContent.Json(ujson.Str(s"deployed ${a.text}")))
  }

  private def approving(client: ScriptedLLMClient): Agent =
    built(
      Agent
        .builder("assistant", client)
        .withToolSet(SpecTools.set(deploy))
        .withMiddleware(new ApprovalMiddleware(request => Some(s"review ${request.call.id}")))
    )

  private def suspensionOf(result: AgentResult): Suspension = result.status match {
    case AgentStatus.Suspended(s) => s
    case other                    => fail(s"expected Suspended, got $other")
  }

  private def pendingOf(agent: Agent, thread: ThreadId, config: RunConfig = RunConfig()): Option[Suspension] =
    agent.pending(thread, config).fold(e => fail(s"expected Right, got ${e.message}"), identity)

  // ---- Agent.pending

  "Agent.pending" should "be None for a thread that does not exist" in {
    pendingOf(plain(ScriptedLLMClient.of()), ThreadId("never-started")) shouldBe None
  }

  it should "be None for a completed thread" in {
    val agent = plain(ScriptedLLMClient.of(CompletionFixture.simple("hi")))
    val done  = agent.run(ThreadId("done"), "hello").value
    done.answer shouldBe Some("hi")
    pendingOf(agent, ThreadId("done")) shouldBe None
  }

  it should "be None while a turn is running on the thread" in {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      release.await(10, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("slow done")))
    }
    val client = ScriptedLLMClient.of(
      CompletionFixture.simple("first"),
      calling(call("c1", "slow")),
      CompletionFixture.simple("second")
    )
    val agent  = built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow)))
    val thread = ThreadId("busy")
    agent.run(thread, "one").value.answer shouldBe Some("first")

    val run = agent.start(thread, "two").fold(e => fail(e.message), identity)
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    pendingOf(agent, thread) shouldBe None
    release.countDown()
    run.await().fold(e => fail(e.message), identity).answer shouldBe Some("second")
    pendingOf(agent, thread) shouldBe None
  }

  it should "give the suspended thread's approvals, as the suspending run's result has them" in {
    val agent  = approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("ok")))
    val parked = agent.run(ThreadId("approve"), "deploy").value
    val live   = suspensionOf(parked)
    live.approvals.map(_._2.call.id) shouldBe Vector(ToolCallId("c1"))

    pendingOf(agent, ThreadId("approve")) shouldBe Some(live)
  }

  it should "give a tool's question, a middleware's question and a breakpoint, each as the suspending run has it" in {
    val asker = new AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm")) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm(s"really ${args.text}?"))
      def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome =
        ToolOutcome.success(ToolContent.Json(ujson.Str(s"${question.prompt} ${answer.ok}")))
    }
    val questioned = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "confirm", "go"))))
        .withToolSet(SpecTools.set(asker))
    )
    val q = suspensionOf(questioned.run(ThreadId("question"), "ask").value)
    q.questions should have size 1
    pendingOf(questioned, ThreadId("question")) shouldBe Some(q)

    val gated = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "deploy", "eu"))))
        .withToolSet(SpecTools.set(deploy))
        .withMiddleware(new EnvGate)
    )
    val m = suspensionOf(gated.run(ThreadId("middleware"), "deploy").value)
    m.middlewareQuestions should have size 1
    pendingOf(gated, ThreadId("middleware")) shouldBe Some(m)

    val held = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "deploy", "one"))))
        .withToolSet(SpecTools.set(deploy))
        .withInterruptBefore(AgentNode.Tool)
    )
    val b = suspensionOf(held.run(ThreadId("breakpoint"), "deploy").value)
    b.breakpoints should have size 1
    pendingOf(held, ThreadId("breakpoint")) shouldBe Some(b)
  }

  it should "follow the thread: what is left after a partial resume, and None once it completes" in {
    val script = calling(call("c1", "deploy", "one"), call("c2", "deploy", "two"))
    val agent  = approving(ScriptedLLMClient.of(script, CompletionFixture.simple("ok")))
    val thread = ThreadId("partial")
    val parked = agent.run(thread, "deploy both").value
    val ids    = suspensionOf(parked).approvals.map(_._1)
    ids should have size 2

    val partly = agent.resume(thread, Map(parked.approve(ids.head))).value
    pendingOf(agent, thread).map(_.approvals.map(_._1)) shouldBe Some(Vector(ids(1)))
    pendingOf(agent, thread) shouldBe Some(suspensionOf(partly))

    agent.resume(thread, Map(partly.approve(ids(1)))).value.answer shouldBe Some("ok")
    pendingOf(agent, thread) shouldBe None
  }

  it should "be None for a failed thread, not the suspension the failure ended" in {
    // one scripted reply: the approved call runs, then the next model call has nothing scripted and fails
    val agent  = approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "one"))))
    val thread = ThreadId("failed")
    val parked = agent.run(thread, "deploy one").value
    val id     = suspensionOf(parked).approvals.map(_._1).head
    pendingOf(agent, thread) should not be empty

    agent.resume(thread, Map(parked.approve(id))) shouldBe a[Left[?, ?]]
    pendingOf(agent, thread) shouldBe None
  }

  it should "be None for a blocked thread" in {
    val refusing = new AgentMiddleware {
      val id: MiddlewareId = MiddlewareId("refusing")
      override def admit(query: String, context: org.llm4s.agent.graph.middleware.AdmissionContext): Result[String] =
        block("not today")
    }
    val agent  = built(Agent.builder("assistant", ScriptedLLMClient.of()).withMiddleware(refusing))
    val thread = ThreadId("blocked")
    agent.run(thread, "hello").value.status shouldBe AgentStatus.Blocked("refusing", Some("not today"))
    pendingOf(agent, thread) shouldBe None
  }

  it should "refuse another tenant's suspended thread with TenantMismatch" in {
    val agent   = approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))))
    val thread  = ThreadId("tenant-a")
    val tenantA = RunConfig().withTenantId(TenantId("a"))
    agent.run(thread, "deploy", tenantA, Nil).value

    agent.pending(thread, RunConfig().withTenantId(TenantId("b"))).left.toOption.get shouldBe
      a[GraphError.TenantMismatch]
    pendingOf(agent, thread, tenantA) shouldBe defined
  }

  // ---- Suspension.taskCalls with nothing delegated

  "Suspension.taskCalls" should "be empty when no interrupt is delegated, in the run's result and in pending" in {
    val agent  = approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))))
    val parked = agent.run(ThreadId("no-delegation"), "deploy").value
    suspensionOf(parked).taskCalls shouldBe empty
    pendingOf(agent, ThreadId("no-delegation")).map(_.taskCalls) shouldBe Some(Map.empty)
  }

  it should "be empty by default, set by withTaskCalls, and empty from the 1.0 five-argument apply" in {
    Suspension().taskCalls shouldBe empty
    val calls = Map(InterruptId("p") -> ToolCallId("c1"))
    Suspension().withTaskCalls(calls).taskCalls shouldBe calls
    Suspension(taskCalls = calls).taskCalls shouldBe calls
    val approvals = Vector.empty[(InterruptId, ApprovalRequest)]
    Suspension(approvals, Vector.empty, Vector.empty, Vector.empty, Vector.empty).taskCalls shouldBe empty
    Suspension(approvals, Vector.empty, Vector.empty, Vector.empty, Vector.empty).withTaskCalls(calls) shouldBe
      Suspension(taskCalls = calls)
  }

  // ---- Agent.stream(threadId, message: UserMessage, config, history, nested)

  "Agent.stream with a UserMessage and a history" should "seed a new thread, sending the history before the message, media kept" in {
    val client  = ScriptedLLMClient.of(CompletionFixture.simple("a chart, Ada"))
    val agent   = plain(client)
    val history = Seq(UserMessage("my name is Ada"), AssistantMessage("Hello Ada"))
    val message = UserMessage(Vector(ContentPart.Text("What is this?"), chart))
    val heard   = new CopyOnWriteArrayList[StreamEvent]()

    val result = agent
      .stream(ThreadId("seeded"), message, RunConfig(), history, false)(e => heard.add(e))
      .flatMap(_.await())
      .value

    result.answer shouldBe Some("a chart, Ada")
    client.sent.head shouldBe (history.toVector :+ message)
    result.messages shouldBe (history.toVector ++ Vector(message, AssistantMessage("a chart, Ada")))
    heard.asScala should not be empty
  }

  it should "refuse a history on an existing thread with a ValidationError, starting nothing and hearing nothing" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("one"), CompletionFixture.simple("two"))
    val agent  = plain(client)
    val thread = ThreadId("existing")
    agent.run(thread, "first").value
    val heard   = new CopyOnWriteArrayList[StreamEvent]()
    val history = Seq(UserMessage("late history"))

    val refused = agent.stream(thread, UserMessage("second"), RunConfig(), history, false)(e => heard.add(e))
    refused shouldBe Left(ValidationError("history", "history is imported only into a new thread"))
    heard.asScala shouldBe empty
    client.callCount shouldBe 1

    // the thread is unchanged and takes the turn without a history
    agent
      .stream(thread, UserMessage("second"), RunConfig(), Nil, false)(_ => ())
      .flatMap(_.await())
      .value
      .messages should have size 4
  }

  it should "resolve each stream overload by its arguments, the new one with no ambiguity" in {
    val client = ScriptedLLMClient.of((1 to 6).map(i => CompletionFixture.simple(s"a$i"))*)
    val agent  = plain(client)

    val none: StreamEvent => Unit                     = _ => ()
    def answer(run: Result[AgentRun]): Option[String] = run.flatMap(_.await()).value.answer

    answer(agent.stream(ThreadId("o1"), "q")(none)) shouldBe Some("a1")
    answer(agent.stream(ThreadId("o2"), "q", RunConfig(), Nil, false)(none)) shouldBe Some("a2")
    answer(agent.stream(ThreadId("o3"), "q", nested = true)(none)) shouldBe Some("a3")
    answer(agent.stream(ThreadId("o4"), UserMessage("q"), RunConfig(), false)(none)) shouldBe Some("a4")
    answer(agent.stream(ThreadId("o5"), UserMessage("q"), RunConfig(), Nil, false)(none)) shouldBe Some("a5")
    answer(
      agent.stream(ThreadId("o6"), UserMessage("q"), RunConfig(), history = Seq(UserMessage("h")), nested = true)(none)
    ) shouldBe Some("a6")
    client.sent.last.head shouldBe UserMessage("h")
  }
}

object AgentPendingSpec {
  val chart: ContentPart = ContentPart
    .image(MediaSource.Url(URI.create("https://example.com/chart.png")), MediaType.Png)
    .fold(e => throw new AssertionError(e.message), identity)

  final case class Confirm(prompt: String) derives ReadWriter
  final case class Answer(ok: Boolean) derives ReadWriter
  final case class Need(ask: String) derives ReadWriter
  final case class Info(env: String) derives ReadWriter

  /** Asks which environment each tool call is for, and runs it once answered. */
  final class EnvGate extends AgentMiddleware.Asking[Need, Info] {
    val id: MiddlewareId = MiddlewareId("env")
    override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome =
      answered(context).fold(askAbout(Need("env?")))(_ => next())
  }
}
