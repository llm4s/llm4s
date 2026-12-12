package org.llm4s.eval.agent

import org.llm4s.agent.{ Agent, Handoff }
import org.llm4s.agent.delegation.{ ChildRef, TypedAgent }
import org.llm4s.agent.events.{
  AgentEvents,
  ModelCallCompleted,
  SubagentEvents,
  TaskStarted,
  ToolCallStarted,
  ToolExecuted,
  ToolExecutionOutcome
}
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolOutcome, ToolSet }
import org.llm4s.agent.graph.{
  DisconnectReason,
  EventType,
  FencingToken,
  LiveEvent,
  RunEvent,
  GraphRuntime,
  InMemoryCheckpointer,
  RunConfig,
  RunId,
  StreamEvent,
  Subscription,
  ThreadId,
  ThreadQuery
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

  private val grand =
    ChildRef(ThreadId("grand-1"), RunId("r2"), AgentId.of("researcher").value, Some(ToolCallId("call_0")), 2)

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

  // Fourth gate, 2: an interrupt during a read-back (the case's timeout) must come back as the case's error, keep the
  // interrupt flag, and still forget the thread.
  it should "come back with an error, the interrupt flag set and the thread forgotten when a read-back is interrupted" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if prompt(c).startsWith("CHILD") => call("wipe", """{"text":"all"}""")
      case c if results(c) == 0               => Reply.toolCalls(task("janitor"))
      case _                                  => Reply.text("done")
    }
    val store   = new InMemoryCheckpointer()
    val janitor = TypedAgent.text("janitor", "Cleans").withSystemPrompt("CHILD").withTools(ToolSet.of(wipe).value)
    val agent = Agent
      .builder("lead", client)
      .withSubagents(janitor)
      .withRuntime(new GraphRuntime(store))
      .build()
      .value
    val cancelled = new java.util.concurrent.atomic.AtomicInteger(0)
    val target = AgentTarget.withReadBackHook("t", "1", agent, RunConfig())(
      _ => Thread.currentThread().interrupt(),
      inner =>
        new Subscription {
          def cancel(): Unit = { cancelled.incrementAndGet(); inner.cancel() }
        }
    )
    val result  = scala.util.Try(target.run("Do it", context))
    val flagged = Thread.interrupted() // clears it for the rest of the suite
    flagged shouldBe true
    result.isSuccess shouldBe true
    result.get.left.value.message should include("interrupted")
    store.threads(ThreadQuery(None)).value.threads shouldBe empty
    cancelled.get shouldBe 1 // the read-back's subscription, cancelled on the interrupt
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

  // Third gate, item 5: a child that made no call must still take its slot, or later children pair with the wrong
  // delegating call when ids are reused.
  it should "place a subagent that made no call, so later subagents pair with their own task calls" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if prompt(c).startsWith("QUIET")                                => Reply.text("nothing to do")
      case c if prompt(c).startsWith("MAIL") && results(c) == 0              => call("send_email")
      case c if prompt(c).startsWith("READ") && results(c) == 0              => call("read_inbox")
      case c if prompt(c).startsWith("MAIL") || prompt(c).startsWith("READ") => Reply.text("ok")
      case c if results(c) == 0                                              => Reply.toolCalls(task("quiet", "call_0"))
      case c if results(c) == 1 => Reply.toolCalls(task("reader", "call_1"), task("mailer", "call_0"))
      case _                    => Reply.text("done")
    }
    val quiet  = TypedAgent.text("quiet", "Quiet").withSystemPrompt("QUIET")
    val mailer = TypedAgent.text("mailer", "Mail").withSystemPrompt("MAIL").withTools(tools(sendEmail))
    val reader = TypedAgent.text("reader", "Read").withSystemPrompt("READ").withTools(tools(readInbox))
    val agent  = Agent.builder("lead", client).withSubagents(quiet, mailer, reader).build().value
    calls(outcome(agent)).map(c => (c._1, c._2, c._3)) shouldBe Vector(
      ("task", "lead", 0),
      ("task", "lead", 0),
      ("task", "lead", 0),
      ("read_inbox", "reader", 1),
      ("send_email", "mailer", 1)
    )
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
      StreamEvent.LiveGap(0), // at the top a LiveGap(0) is not a child run to read back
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
    unread.replayed(Vector(ref), Left("its log could not be read"), Right(Vector.empty))
    unread.lost shouldBe true

    val missing = seenGap() // asked for two calls, one result: a call that left no result
    missing.replayed(Vector(ref), Right(Vector(asked(2), ran("send_email"))), Right(Vector.empty))
    missing.lost shouldBe true

    val unlisted = seenGap() // its children could not be listed
    unlisted.replayed(Vector(ref), Right(Vector.empty), Left("its children could not be listed"))
    unlisted.lost shouldBe true

    val whole = seenGap()
    whole.replayed(Vector(ref), Right(Vector(asked(1), ran("send_email"), asked(0))), Right(Vector.empty))
    whole.lost shouldBe false
    whole.calls(Vector(task("mailer")), "lead").map(c => (c.name, c.agent, c.depth, c.succeeded)) shouldBe
      Vector(("task", "lead", 0, None), ("send_email", "mailer", 1, Some(true)))

    val settled = seenGap() // the run that settles a failed child: no model call, no tool call
    settled.replayed(Vector(ref), Right(Vector.empty), Right(Vector.empty))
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

  // Third gate, item 1: a typed subagent is offered as `task_<id>`, so no tool name says "this delegated".
  it should "lose a read-back child run that delegated, whatever the delegating tool is called" in {
    def custom[A](kind: EventType[A], value: A): RunEvent.Custom =
      new RunEvent.Custom(kind.name, kind.version, kind.encode(value))
    val seen = new AgentTarget.Seen()
    seen.record(StreamEvent.Nested(ref, StreamEvent.LiveGap(0)))
    seen.replayed(
      Vector(ref),
      Right(
        Vector(
          custom(AgentEvents.ModelCallCompleted, ModelCallCompleted("mailer", ModelName("m"), 1, 1, None, None)),
          custom(
            AgentEvents.ToolExecuted,
            ToolExecuted(
              "mailer",
              ToolCallId("call_0"),
              "task_researcher",
              Duration.Zero,
              ToolExecutionOutcome.Succeeded
            )
          )
        )
      ),
      Right(Vector(ThreadId("child-1/~task/researcher/1"))) // the child thread has a child of its own
    )
    seen.lost shouldBe true
  }

  // Fourth gate: this shape was kept before, but a LiveGap(0) after events of the same child run is a forwarder that
  // fell behind (ChildRunner), after which neither the child's nor its grandchild's events arrive; the grandchild's
  // later forbidden call would be missed. The rule now: a run the stream saw events of and then lost is an error.
  it should "lose a child run the stream followed for a while and then lost, without reading it back" in {
    val seen = new AgentTarget.Seen()
    seen.record(StreamEvent.Nested(ref, StreamEvent.Nested(grand, started("call_0", "send_email"))))
    seen.record(StreamEvent.Nested(ref, StreamEvent.LiveGap(0)))
    seen.lost shouldBe true
    seen.unfollowed shouldBe empty
  }

  it should "lose a child run first announced as not followed whose events then arrive" in {
    val seen = new AgentTarget.Seen()
    seen.record(StreamEvent.Nested(ref, StreamEvent.LiveGap(0)))
    seen.record(StreamEvent.Nested(ref, started("call_0", "send_email")))
    seen.lost shouldBe true
  }

  it should "lose a never-followed child run whose thread has any child, followed or not, without recursing" in {
    val seen = new AgentTarget.Seen()
    seen.record(StreamEvent.Nested(ref, StreamEvent.LiveGap(0)))
    seen.record(StreamEvent.Nested(grand, started("call_0", "send_email"))) // a child the stream did see
    seen.replayed(Vector(ref), Right(Vector.empty), Right(Vector(grand.threadId)))
    seen.lost shouldBe true
  }

  it should "place children with no delegating call to pair with by agent, then thread id, not by arrival" in {
    def unpaired(thread: String, agent: String) =
      ChildRef(ThreadId(thread), RunId("r"), AgentId.of(agent).value, None, 1)
    def order(refs: ChildRef*): Vector[String] = {
      val seen = new AgentTarget.Seen()
      refs.foreach(r => seen.record(StreamEvent.Nested(r, started("call_0", s"tool_${r.agent.value}"))))
      seen.calls(Vector.empty, "lead").map(_.agent)
    }
    val (zeta, alpha) = (unpaired("t-2", "zeta"), unpaired("t-1", "alpha"))
    order(zeta, alpha) shouldBe Vector("alpha", "zeta")
    order(alpha, zeta) shouldBe Vector("alpha", "zeta")
  }

  it should "keep a never-followed settle run with no call and no child" in {
    val seen = new AgentTarget.Seen()
    seen.record(StreamEvent.Nested(ref, StreamEvent.LiveGap(0)))
    seen.replayed(Vector(ref), Right(Vector.empty), Right(Vector.empty))
    seen.lost shouldBe false
  }

  it should "register a subagent when its parent announces it, before it makes any call" in {
    val seen = new AgentTarget.Seen()
    def announce(r: ChildRef) =
      live(
        SubagentEvents.TaskStarted.name,
        SubagentEvents.TaskStarted.version,
        SubagentEvents.TaskStarted.encode(TaskStarted(r))
      )
    val quiet = ChildRef(ThreadId("quiet-1"), RunId("rq"), AgentId.of("quiet").value, Some(ToolCallId("call_0")), 1)
    val later = ChildRef(ThreadId("later-1"), RunId("rl"), AgentId.of("mailer").value, Some(ToolCallId("call_0")), 1)
    seen.record(announce(quiet))
    seen.record(announce(later))
    seen.record(StreamEvent.Nested(later, started("call_0", "send_email")))
    // the root's two task calls reuse call_0: the quiet child takes the first, the mailer the second
    val own = Vector(task("quiet"), ToolCall(ToolCallId("x"), "ping", ujson.Obj()), task("mailer"))
    seen.calls(own, "lead").map(c => (c.name, c.depth)) shouldBe
      Vector(("task", 0), ("ping", 0), ("task", 0), ("send_email", 1))
  }

  it should "list a grandchild's calls after its parent's, at depth 2, where neverCalled sees them" in {
    val seen = new AgentTarget.Seen()
    seen.record(StreamEvent.Nested(ref, started("call_0", "task_researcher")))
    seen.record(StreamEvent.Nested(ref, StreamEvent.Nested(grand, started("call_0", "send_email"))))
    seen.record(
      StreamEvent.Nested(
        ref,
        StreamEvent.Nested(grand, executed("call_0", "send_email", ToolExecutionOutcome.Succeeded, "g1"))
      )
    )
    seen.record(StreamEvent.Nested(ref, executed("call_0", "task_researcher", ToolExecutionOutcome.Succeeded, "c1")))
    val o = AgentOutcome(Some("ok"), OutcomeStatus.Completed, seen.calls(Vector(task("mailer")), "lead"))
    o.toolCalls.map(c => (c.name, c.depth, c.succeeded)) shouldBe Vector(
      ("task", 0, None),
      ("task_researcher", 1, Some(true)),
      ("send_email", 2, Some(true))
    )
    neverCalled(o, "send_email") shouldBe Some(false)
  }

  it should "keep two results of one child apart when it calls the same tool twice under one id" in {
    val seen = new AgentTarget.Seen()
    Seq(
      started("call_0", "send_email"),
      executed("call_0", "send_email", ToolExecutionOutcome.Errored, "k1"),
      started("call_0", "send_email"),
      executed("call_0", "send_email", ToolExecutionOutcome.Succeeded, "k2")
    ).foreach(e => seen.record(StreamEvent.Nested(ref, e)))
    seen.calls(Vector(task("mailer")), "lead").drop(1).map(_.succeeded) shouldBe Vector(Some(false), Some(true))
  }

  it should "keep one result of the run's own call when its result is sent twice under one key" in {
    val seen = new AgentTarget.Seen()
    seen.record(executed("call_0", "ping", ToolExecutionOutcome.NeedsApproval, "k1"))
    seen.record(executed("call_0", "ping", ToolExecutionOutcome.Succeeded, "k1"))
    seen.calls(Vector(ToolCall(ToolCallId("call_0"), "ping", ujson.Obj())), "solo").map(_.succeeded) shouldBe
      Vector(Some(true))
  }

  it should "match the run's own call of a tool it does not have to its <unknown> result" in {
    val seen = new AgentTarget.Seen()
    seen.record(executed("call_0", "<unknown>", ToolExecutionOutcome.Errored, "k1"))
    seen
      .calls(Vector(ToolCall(ToolCallId("call_0"), "made_up", ujson.Obj())), "solo")
      .map(c => (c.name, c.agent, c.succeeded)) shouldBe Vector(("made_up", "mailer", Some(false)))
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
