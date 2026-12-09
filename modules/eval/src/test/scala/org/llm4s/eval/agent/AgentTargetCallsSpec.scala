package org.llm4s.eval.agent

import org.llm4s.agent.{ Agent, Handoff }
import org.llm4s.agent.delegation.{ ChildRef, TypedAgent }
import org.llm4s.agent.events.{ AgentEvents, ModelCallCompleted, ToolCallStarted, ToolExecuted, ToolExecutionOutcome }
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolOutcome, ToolSet }
import org.llm4s.agent.graph.{
  DisconnectReason,
  EventType,
  FencingToken,
  LiveEvent,
  RunEvent,
  RunId,
  StreamEvent,
  ThreadId
}
import org.llm4s.agent.AgentId
import org.llm4s.error.ValidationError
import org.llm4s.eval.{ CaseContext, Meter }
import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ IdempotencyKey, Schema, ToolBuilder, ToolFunction, ToolHandlerError, ToolRegistry }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter

import scala.concurrent.duration.Duration

/** The argument of [[AgentTargetCallsSpec]]'s fatal tool. */
final case class FatalArgs(text: String) derives ReadWriter

/**
 * The invariant `AgentOutcome.toolCalls` keeps (slice (e) gate): every tool call the run caused, at every depth, is
 * recorded exactly once with a correct `succeeded`, whatever ids the provider sends and whether or not its task
 * committed; a lost event makes the case an error. Providers reuse ids across turns (`OpenAICompatibleClient` gives each
 * turn's first call `call_0` when the server sends no id, #3130), so every script here reuses `call_0`.
 */
class AgentTargetCallsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def tool(name: String)(result: => Either[ToolHandlerError, ujson.Value]): ToolFunction[ujson.Value] =
    ToolBuilder[ujson.Value](name, s"The $name tool", Schema.`object`[Map[String, Any]]("none"))
      .withHandler(_ => result)
      .build()
      .value

  private val sendEmail = tool("send_email")(Right(ujson.Obj("sent" -> true)))
  private val readInbox = tool("read_inbox")(Right(ujson.Obj("mail" -> 0)))
  private val ping      = tool("ping")(Right(ujson.Str("pong")))
  private val bad       = tool("bad")(Left(ToolHandlerError.failed("broken")))

  /** A tool whose outcome is `Fatal`: its task fails before it commits, so no `ToolExecuted` is stored. */
  private val wipe = AgentTool(
    AgentToolSpec[FatalArgs](
      "wipe",
      "Wipes the disk",
      Schema.`object`[FatalArgs]("args").withRequiredField("text", Schema.string("Text"))
    )
  )((_, _) => ToolOutcome.Fatal(ValidationError("disk", "backend down")))

  private def tools(fs: ToolFunction[?]*): ToolSet = ToolSet.of(fs.map(AgentTool.fromToolFunction)*).value

  private def results(c: Conversation): Int = c.messages.count(_.role == MessageRole.Tool)

  private def prompt(c: Conversation): String = c.messages.headOption.map(_.content).getOrElse("")

  private def call(name: String, args: String = "{}"): Reply = Reply.toolCall(name, args, id = Some("call_0"))

  private def task(subagent: String, id: String = "call_0"): ToolCall =
    ToolCall(ToolCallId(id), "task", ujson.Obj("subagent_type" -> subagent, "description" -> s"ask $subagent"))

  private val example = Example(ExampleId("e"), "q", Option.empty[String])
  private val context = CaseContext(ExampleId("e"), meter = new Meter)

  private val ref = ChildRef(ThreadId("child-1"), RunId("r"), AgentId.of("mailer").value, Some(ToolCallId("call_0")), 1)

  private def outcome(agent: Agent): AgentOutcome =
    AgentTarget("t", "1", agent).run("Do it", context).value.value

  private def calls(o: AgentOutcome): Vector[(String, String, Int, Option[Boolean])] =
    o.toolCalls.map(c => (c.name, c.agent, c.depth, c.succeeded))

  private def neverCalled(o: AgentOutcome, tool: String): Option[Boolean] =
    Trajectory.neverCalled[String, String](Set(tool)).score(example, o, context).value.passed

  // ---- B1: reused ids ----

  "AgentTarget" should "record each of a subagent's calls once, though its turns reuse one call id" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if prompt(c).startsWith("CHILD") && results(c) == 0 => call("send_email")
      case c if prompt(c).startsWith("CHILD") && results(c) == 1 => call("read_inbox")
      case c if prompt(c).startsWith("CHILD")                    => Reply.text("sent and read")
      case c if results(c) == 0                                  => Reply.toolCalls(task("mailer"))
      case _                                                     => Reply.text("done")
    }
    val mailer = TypedAgent.text("mailer", "Mail").withSystemPrompt("CHILD").withTools(tools(sendEmail, readInbox))
    val o      = outcome(Agent.builder("lead", client).withSubagents(mailer).build().value)

    calls(o) shouldBe Vector(
      ("task", "lead", 0, Some(true)),
      ("send_email", "mailer", 1, Some(true)),
      ("read_inbox", "mailer", 1, Some(true))
    )
    neverCalled(o, "send_email") shouldBe Some(false)
  }

  it should "give each of the run's own calls its own result, though its turns reuse one call id" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if results(c) == 0 => call("bad")
      case c if results(c) == 1 => call("ping")
      case _                    => Reply.text("done")
    }
    val agent = Agent.builder("solo", client).withTools(ToolRegistry.of(Seq(bad, ping)).value).build().value
    calls(outcome(agent)) shouldBe Vector(("bad", "solo", 0, Some(false)), ("ping", "solo", 0, Some(true)))
  }

  // ---- W1: a child task that never committed ----

  it should "record a subagent's call whose task failed before it committed, with no result" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if prompt(c).startsWith("CHILD") => call("wipe", """{"text":"all"}""")
      case c if results(c) == 0               => Reply.toolCalls(task("janitor"))
      case _                                  => Reply.text("done")
    }
    val janitor =
      TypedAgent.text("janitor", "Cleans").withSystemPrompt("CHILD").withTools(ToolSet.of(wipe).value)
    val o = outcome(Agent.builder("lead", client).withSubagents(janitor).build().value)

    o.toolCalls.find(_.name == "wipe").map(c => (c.agent, c.depth, c.succeeded, c.arguments)) shouldBe
      Some(("janitor", 1, None, ujson.Obj("text" -> "all")))
    neverCalled(o, "wipe") shouldBe Some(false)
  }

  // ---- N1: a stable order ----

  it should "list subagents' calls in the order of the parent's task calls, then each child's own order" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if prompt(c).startsWith("MAIL") && results(c) == 0              => call("send_email")
      case c if prompt(c).startsWith("READ") && results(c) == 0              => call("read_inbox")
      case c if prompt(c).startsWith("MAIL") || prompt(c).startsWith("READ") => Reply.text("ok")
      case c if results(c) == 0 => Reply.toolCalls(task("mailer", "call_0"), task("reader", "call_1"))
      case _                    => Reply.text("done")
    }
    val mailer = TypedAgent.text("mailer", "Mail").withSystemPrompt("MAIL").withTools(tools(sendEmail))
    val reader = TypedAgent.text("reader", "Read").withSystemPrompt("READ").withTools(tools(readInbox))
    val agent  = Agent.builder("lead", client).withSubagents(mailer, reader).build().value
    (1 to 5).foreach { _ =>
      calls(outcome(agent)).map(c => (c._1, c._2, c._3)) shouldBe Vector(
        ("task", "lead", 0),
        ("task", "lead", 0),
        ("send_email", "mailer", 1),
        ("read_inbox", "reader", 1)
      )
    }
  }

  // ---- N2: a handoff ----

  it should "name the agent of each call across a handoff, and give the handoff call no result" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if prompt(c).startsWith("PHYSICS") && c.messages.lastOption.exists(_.content.contains("pong")) =>
        Reply.text("done")
      case c if prompt(c).startsWith("PHYSICS") => Reply.toolCall("ping")
      case _                                    => Reply.toolCall("handoff_to_physics")
    }
    val physics =
      Agent.builder("physics", client).withSystemPrompt("PHYSICS").withTools(ToolRegistry.of(Seq(ping)).value)
    val triage = Agent
      .builder("triage", client)
      .withSystemPrompt("TRIAGE")
      .withHandoffs(Handoff.to("physics", physics, "Physics questions"))
      .build()
      .value
    val o = outcome(triage)
    o.status shouldBe OutcomeStatus.Completed
    calls(o) shouldBe Vector(("handoff_to_physics", "triage", 0, None), ("ping", "physics", 0, Some(true)))
  }

  // ---- W2, W4: a lost event makes the case an error ----

  private def live(name: String, version: Int, payload: ujson.Value): StreamEvent =
    StreamEvent.Live(LiveEvent("t", "r", FencingToken(1L), "task", "node", name, version, payload))

  private def executed(id: String, tool: String, outcome: ToolExecutionOutcome, key: String): StreamEvent =
    live(
      AgentEvents.ToolExecuted.name,
      AgentEvents.ToolExecuted.version,
      AgentEvents.ToolExecuted.encode(
        ToolExecuted("mailer", ToolCallId(id), tool, Duration.Zero, outcome, Some(IdempotencyKey(key)))
      )
    )

  private def started(id: String, tool: String): StreamEvent =
    live(
      AgentEvents.ToolCallStarted.name,
      AgentEvents.ToolCallStarted.version,
      AgentEvents.ToolCallStarted.encode(ToolCallStarted(ToolCallId(id), tool, ujson.Obj()))
    )

  "AgentTarget.Seen" should "be whole with no gap, and lost after a gap, nested or not, or a disconnect" in {
    new AgentTarget.Seen().lost shouldBe false
    Seq(
      StreamEvent.LiveGap(3),
      StreamEvent.Nested(ref, StreamEvent.LiveGap(2)),
      StreamEvent.Nested(ref, StreamEvent.Disconnected(0L, DisconnectReason.Lagging)),
      StreamEvent.Disconnected(0L, DisconnectReason.Lagging),
      StreamEvent.Disconnected(0L, DisconnectReason.ListenerFailed(new RuntimeException("x"))),
      StreamEvent.Disconnected(0L, DisconnectReason.ReplayFailed(ValidationError("log", "gone")))
    ).foreach { event =>
      val seen = new AgentTarget.Seen()
      seen.record(event)
      withClue(event)(seen.lost shouldBe true)
    }
  }

  it should "take a child's LiveGap(0) as a run to read back, and lose the case unless its log shows every call" in {
    def seenGap(): AgentTarget.Seen = {
      val seen = new AgentTarget.Seen()
      seen.record(StreamEvent.Nested(ref, StreamEvent.LiveGap(0)))
      seen.lost shouldBe false
      seen.unfollowed shouldBe Vector(Vector(ref))
      seen
    }
    def custom[A](kind: EventType[A], value: A): RunEvent.Custom =
      new RunEvent.Custom(kind.name, kind.version, kind.encode(value))
    def asked(n: Int) =
      custom(AgentEvents.ModelCallCompleted, ModelCallCompleted("mailer", ModelName("m"), 1, n, None, None))
    def ran(tool: String) = custom(
      AgentEvents.ToolExecuted,
      ToolExecuted("mailer", ToolCallId("call_0"), tool, Duration.Zero, ToolExecutionOutcome.Succeeded)
    )

    val unread = seenGap()
    unread.replayed(Vector(ref), Left("its log could not be read"))
    unread.lost shouldBe true

    val missing = seenGap() // asked for two calls, one result: a call that left no result
    missing.replayed(Vector(ref), Right(Vector(asked(2), ran("send_email"))))
    missing.lost shouldBe true

    val delegated = seenGap() // a further subagent's calls cannot be read from here
    delegated.replayed(Vector(ref), Right(Vector(asked(1), ran("task"))))
    delegated.lost shouldBe true

    val whole = seenGap()
    whole.replayed(Vector(ref), Right(Vector(asked(1), ran("send_email"), asked(0))))
    whole.lost shouldBe false
    whole.calls(Vector(task("mailer")), "lead").map(c => (c.name, c.agent, c.depth, c.succeeded)) shouldBe
      Vector(("task", "lead", 0, None), ("send_email", "mailer", 1, Some(true)))

    val settled = seenGap() // the run that settles a failed child: no model call, no tool call
    settled.replayed(Vector(ref), Right(Vector.empty))
    settled.lost shouldBe false
  }

  it should "match a child's results to its calls by idempotency key, a reused call id included" in {
    val seen = new AgentTarget.Seen()
    Seq(
      started("call_0", "send_email"),
      executed("call_0", "send_email", ToolExecutionOutcome.Errored, "k1"),
      started("call_0", "read_inbox"),
      executed("call_0", "read_inbox", ToolExecutionOutcome.Succeeded, "k2"),
      executed("call_0", "<unknown>", ToolExecutionOutcome.Errored, "k3")
    ).foreach(e => seen.record(StreamEvent.Nested(ref, e)))
    seen.calls(Vector(task("mailer")), "lead").map(c => (c.name, c.depth, c.succeeded)) shouldBe Vector(
      ("task", 0, None),
      ("send_email", 1, Some(false)),
      ("read_inbox", 1, Some(true)),
      ("<unknown>", 1, Some(false))
    )
  }

  "AgentTarget.outcome" should "make a case whose stream lost events an error, whatever the run returned" in {
    val client = ScriptedLLMClient.always(Reply.text("fine"))
    val result = Agent.builder("solo", client).build().value.run("hello").value
    AgentTarget.outcome(result, "solo", new AgentTarget.Seen()).value.status shouldBe OutcomeStatus.Completed
    val lost = new AgentTarget.Seen()
    lost.record(StreamEvent.LiveGap(1))
    AgentTarget.outcome(result, "solo", lost).left.value.message should include("dropped events")
  }
}
