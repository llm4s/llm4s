package org.llm4s.agent.agui

import org.llm4s.agent.{ AgentStatus, Suspension }
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.agui.AguiFixtures.*
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.toolloop.{ ApprovalRequest, ApprovalSource, TurnOutcome }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.*
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.toolapi.IdempotencyKey
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import java.time.Instant

/**
 * Slice U3 of #2451, the mapper's side (design, decision 5): [[AguiStateView]], [[AguiMapper.stateDelta]], the state
 * of an interrupt ending, and the closing `MESSAGES_SNAPSHOT`'s content parts. Expected events come from decision 5
 * ("snapshot then deltas", "a new `STATE_SNAPSHOT` when the patch is larger than the value"), decision 4 ("the view's
 * value, or `{}`") and the 1.0 schema's message shapes. Every event is validated against the schema.
 */
class AguiStateSpec extends AnyFlatSpec with Matchers with EitherValues:

  private def valid(events: Vector[AguiEvent]): Vector[AguiEvent] =
    events.foreach(e => withClue(e.toJson)(AguiSchema.errors(e.toJson) shouldBe Nil))
    events

  /** A checkpoint whose state holds `keys`, each at version 1. */
  private def withState(id: String, keys: (String, ujson.Value)*): Checkpoint =
    val snapshot = GraphSnapshot(
      "g",
      "1",
      "f",
      1,
      keys.map((k, v) => k -> VersionedJson(1, v)).toMap,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      false
    )
    Checkpoint(1, id, None, Thread.value, Llm4sRun.value, CheckpointStatus.Running, Instant.EPOCH, snapshot)

  /** A view showing the state key `todos` as `{todos: ...}`, nothing when it is absent. */
  private val todos: AguiStateView = AguiStateView.keys("todos")

  /** A long string, so a small change's patch is shorter than the value and is sent as a delta (decision 5). */
  private val long: String = "a todo long enough that a patch of one change is shorter than the whole value"

  private def viewing(view: AguiStateView): AguiOptions = AguiOptions.default.withStateView(view)

  private def started(view: AguiStateView, state: Option[ujson.Value] = None): AguiMapper =
    val m = fresh(viewing(view))
    m.started(state)
    m

  // ---- AguiStateView

  "AguiStateView.none" should "show nothing, and be the default" in {
    AguiStateView.none.view(withState("c", "todos" -> ujson.Arr(1))) shouldBe Right(None)
    AguiOptions.default.stateView shouldBe AguiStateView.none
  }

  "AguiStateView.keys" should "show the named keys' stored JSON as one object, leaving out absent keys" in {
    val c = withState("c", "todos" -> ujson.Arr("a"), "files" -> ujson.Obj("x" -> 1), "secret" -> ujson.Str("s"))
    AguiStateView.keys("todos", "files", "absent").view(c) shouldBe
      Right(Some(ujson.Obj("todos" -> ujson.Arr("a"), "files" -> ujson.Obj("x" -> 1))))
    AguiStateView.keys().view(c) shouldBe Right(Some(ujson.Obj()))
  }

  it should "not share the checkpoint's JSON: changing what it answers leaves the checkpoint as it was" in {
    val c   = withState("c", "todos" -> ujson.Arr("a"))
    val out = todos.view(c).value.get
    out("todos").arr += ujson.Str("b")
    c.snapshot.state("todos").value shouldBe ujson.Arr("a")
  }

  // ---- stateDelta

  "stateDelta" should "answer nothing without a view, whatever the checkpoint holds" in {
    val m = mapper()
    m.stateDelta(withState("c1", "todos" -> ujson.Arr("a"))) shouldBe empty
  }

  it should "answer nothing before started" in {
    fresh(viewing(todos)).stateDelta(withState("c1", "todos" -> ujson.Arr("a"))) shouldBe empty
  }

  it should "answer STATE_SNAPSHOT for the first value when started had none, then STATE_DELTAs" in {
    val m = started(todos)
    valid(m.stateDelta(withState("c1", "todos" -> ujson.Arr(long)))) shouldBe
      Vector(StateSnapshot(ujson.Obj("todos" -> ujson.Arr(long))))
    val delta = valid(m.stateDelta(withState("c2", "todos" -> ujson.Arr(long, "b"))))
    delta shouldBe Vector(StateDelta(Vector(ujson.Obj("op" -> "add", "path" -> "/todos/1", "value" -> "b"))))
  }

  it should "diff against the state started sent" in {
    val m = started(todos, Some(ujson.Obj("todos" -> ujson.Arr(long, "a"))))
    valid(m.stateDelta(withState("c1", "todos" -> ujson.Arr(long, "b")))) shouldBe
      Vector(StateDelta(Vector(ujson.Obj("op" -> "replace", "path" -> "/todos/1", "value" -> "b"))))
  }

  it should "answer nothing when the view did not change, nor when it shows nothing" in {
    val m = started(todos, Some(ujson.Obj("todos" -> ujson.Arr(long))))
    m.stateDelta(withState("c1", "todos" -> ujson.Arr(long), "other" -> ujson.Num(1))) shouldBe empty
    started(AguiStateView(_ => Right(None))).stateDelta(withState("c3", "todos" -> ujson.Arr("a"))) shouldBe empty
  }

  it should "keep the last value it sent when the view then shows nothing" in {
    var shown: Option[ujson.Value] = Some(ujson.Obj("n" -> 1, "pad" -> long))
    val m                          = started(AguiStateView(_ => Right(shown)))
    m.stateDelta(withState("c1")).map(_.eventType) shouldBe Vector("STATE_SNAPSHOT")
    shown = None
    m.stateDelta(withState("c2")) shouldBe empty
    shown = Some(ujson.Obj("n" -> 2, "pad" -> long))
    m.stateDelta(withState("c3")) shouldBe
      Vector(StateDelta(Vector(ujson.Obj("op" -> "replace", "path" -> "/n", "value" -> 2))))
  }

  it should "answer STATE_SNAPSHOT when the patch is larger than the value" in {
    val m = started(AguiStateView(c => Right(Some(c.snapshot.state("v").value))))
    m.stateDelta(withState("c1", "v" -> ujson.Obj("a" -> 1, "b" -> 2, "c" -> 3))).map(_.eventType) shouldBe
      Vector("STATE_SNAPSHOT")
    // three removes and an add are longer than {"d":4}
    valid(m.stateDelta(withState("c2", "v" -> ujson.Obj("d" -> 4)))) shouldBe
      Vector(StateSnapshot(ujson.Obj("d" -> 4)))
    // a root of another kind is a replace at "", always larger than the value
    valid(m.stateDelta(withState("c3", "v" -> ujson.Arr(1)))) shouldBe Vector(StateSnapshot(ujson.Arr(1)))
    // a member removed, leaving {}: the remove is longer than {}
    val t = started(todos, Some(ujson.Obj("todos" -> ujson.Arr(long))))
    valid(t.stateDelta(withState("c4"))) shouldBe Vector(StateSnapshot(ujson.Obj()))
  }

  it should "answer nothing, and not throw, when the view returns Left or throws; the next value diffs as before" in {
    var mode = 0
    val view = AguiStateView { c =>
      mode match
        case 1 => Left(ValidationError("view", "no"))
        case 2 => throw new IllegalStateException("bug in the view")
        case _ => Right(Some(c.snapshot.state("v").value))
    }
    val m = started(view, Some(ujson.Obj("n" -> 1, "pad" -> long)))
    mode = 1
    m.stateDelta(withState("c1", "v" -> ujson.Obj("n" -> 2, "pad" -> long))) shouldBe empty
    mode = 2
    m.stateDelta(withState("c2", "v" -> ujson.Obj("n" -> 3, "pad" -> long))) shouldBe empty
    mode = 0
    m.stateDelta(withState("c3", "v" -> ujson.Obj("n" -> 4, "pad" -> long))) shouldBe
      Vector(StateDelta(Vector(ujson.Obj("op" -> "replace", "path" -> "/n", "value" -> 4))))
  }

  it should "still answer after finished, for a checkpoint committed before the run's end (the writer's last batch)" in {
    val m = started(todos, Some(ujson.Obj("todos" -> ujson.Arr(long))))
    m.finished(Right(result(AgentStatus.Completed("x"))), None) should not be empty
    m.stateDelta(withState("c1", "todos" -> ujson.Arr(long, "a"))).map(_.eventType) shouldBe Vector("STATE_DELTA")
  }

  // ---- what the listener does with a checkpoint record

  "A durable record naming a checkpoint" should "close the open text message when a view is set, so a state event may follow" in {
    val m = mapper(viewing(todos))
    m.onEvent(textDelta("hello"))
    val withCheckpoint = StreamEvent.Durable(record(RunEvent.CheckpointCommitted(1)).withCheckpointId(Some("c1")))
    m.onEvent(withCheckpoint) shouldBe Vector(TextMessageEnd("r1.task-1.1"))
  }

  it should "give nothing without a view, the text message left open" in {
    val m = mapper()
    m.onEvent(textDelta("hello"))
    m.onEvent(StreamEvent.Durable(record(RunEvent.CheckpointCommitted(1)).withCheckpointId(Some("c1")))) shouldBe empty
  }

  // ---- an interrupt ending (decision 4)

  private def approval = Suspension(
    Vector(
      InterruptId("i1") -> ApprovalRequest(
        "am",
        ToolCall(ToolCallId("c1"), "rm", ujson.Obj()),
        "why",
        ApprovalSource.Tool,
        IdempotencyKey("k")
      )
    )
  )

  "An interrupt ending with a view" should "send the view of the closing checkpoint as its STATE_SNAPSHOT" in {
    val closing = withState("c9", "todos" -> ujson.Arr("x"))
    val out     = valid(started(todos).finished(Right(result(AgentStatus.Suspended(approval))), Some(closing)))
    out.map(_.eventType) shouldBe Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
    out.head shouldBe StateSnapshot(ujson.Obj("todos" -> ujson.Arr("x")))
  }

  it should "send the last state it sent when the closing checkpoint cannot be read or viewed, else {}" in {
    val m = started(todos, Some(ujson.Obj("todos" -> ujson.Arr("kept"))))
    m.finished(Right(result(AgentStatus.Suspended(approval))), None).head shouldBe
      StateSnapshot(ujson.Obj("todos" -> ujson.Arr("kept")))
    started(AguiStateView(_ => Left(ValidationError("v", "no"))))
      .finished(Right(result(AgentStatus.Suspended(approval))), Some(withState("c")))
      .head shouldBe StateSnapshot(ujson.Obj())
  }

  "An ending that is not an interrupt" should "send no STATE_SNAPSHOT, with or without a view" in {
    started(todos)
      .finished(Right(result(AgentStatus.Completed("x"))), Some(withState("c", "todos" -> ujson.Arr("a"))))
      .map(_.eventType) shouldBe Vector("MESSAGES_SNAPSHOT", "RUN_FINISHED")
  }

  // ---- MESSAGES_SNAPSHOT content parts

  "MESSAGES_SNAPSHOT" should "send a user or tool message with media as AG-UI parts, and a text-only one as a string" in {
    val png    = MediaType.fromMimeType("image/png").get.asInstanceOf[org.llm4s.media.ImageMediaType]
    val pdf    = MediaType.fromMimeType("application/pdf").get.asInstanceOf[org.llm4s.media.DocumentMediaType]
    val bytes  = IArray[Byte](1, 2, 3)
    val inline = ContentPart.image(MediaSource.Inline(bytes), png).toOption.get
    val url    = ContentPart.image(MediaSource.Url(URI.create("https://example.com/a.png")), png).toOption.get
    val file   = ContentPart.document(MediaSource.ProviderFile("openai", "file-1"), pdf).toOption.get
    val audio  = ContentPart.audio(MediaSource.Url(URI.create("https://example.com/a.wav")), MediaType.Wav).toOption.get
    val msgs = Seq(
      UserMessage(Vector(ContentPart.Text("look"), inline, url, audio)),
      AssistantMessage(None, Seq(ToolCall(ToolCallId("c1"), "fetch", ujson.Obj()))),
      ToolMessage(Vector(ContentPart.Text("got it"), file), ToolCallId("c1")),
      UserMessage(Vector(ContentPart.Text("a"), ContentPart.Text("b")))
    )
    val snapshot = valid(mapper().finished(Right(result(AgentStatus.Completed("x"), msgs)), None)).head
    val ms       = snapshot.asInstanceOf[MessagesSnapshot].messages
    ms(0)("content") shouldBe ujson.Arr(
      ujson.Obj("type" -> "text", "text" -> "look"),
      ujson.Obj(
        "type"   -> "image",
        "source" -> ujson.Obj("type" -> "data", "value" -> "AQID", "mimeType" -> "image/png")
      ),
      ujson.Obj(
        "type"   -> "image",
        "source" -> ujson.Obj("type" -> "url", "value" -> "https://example.com/a.png", "mimeType" -> "image/png")
      ),
      ujson.Obj(
        "type"   -> "audio",
        "source" -> ujson.Obj("type" -> "url", "value" -> "https://example.com/a.wav", "mimeType" -> "audio/wav")
      )
    )
    ms(2)("content") shouldBe ujson.Arr(
      ujson.Obj("type" -> "text", "text" -> "got it"),
      ujson.Obj(
        "type" -> "document",
        "source" -> ujson
          .Obj("type" -> "file", "value" -> "file-1", "provider" -> "openai", "mimeType" -> "application/pdf")
      )
    )
    ms(2)("toolCallId") shouldBe ujson.Str("c1")
    // text parts only: the string Message.content gives, as before
    ms(3)("content") shouldBe ujson.Str("a\nb")
  }

  it should "parse back through AguiInput to the same parts, for a user message" in {
    val png = MediaType.fromMimeType("image/png").get.asInstanceOf[org.llm4s.media.ImageMediaType]
    val user = UserMessage(
      Vector(ContentPart.Text("look"), ContentPart.image(MediaSource.Inline(IArray[Byte](9.toByte)), png).toOption.get)
    )
    val ms   = AguiMessages.of(Thread, Seq(user))
    val back = AguiInput.parse(ujson.Obj("threadId" -> "t", "runId" -> "r", "messages" -> ujson.Arr(ms*))).value
    back.message shouldBe Some(user)
  }

  // ---- an answer its afterAgent hooks have not passed (AguiTurns): decided from the content

  private def answered = Seq(UserMessage("q"), AssistantMessage("the answer"))

  /** A checkpoint whose turn has no outcome yet: its trailing answer has not passed the hooks. */
  private def unpassedAt(messages: Seq[Message]): Checkpoint = checkpoint(messages, outcome = None)

  "AguiTurns.unpassed" should "hold a trailing answer only when the turn's outcome is Completed or Truncated" in {
    AguiTurns.unpassed(checkpoint(answered)) shouldBe false
    AguiTurns.unpassed(checkpoint(answered, Some(TurnOutcome.Truncated))) shouldBe false
    AguiTurns.unpassed(unpassedAt(answered)) shouldBe true
    // a limit is no pass: an answer trailing there was never checked
    AguiTurns.unpassed(checkpoint(answered, Some(TurnOutcome.StepLimitReached))) shouldBe true
    AguiTurns.unpassed(checkpoint(answered, Some(TurnOutcome.TokenLimitReached))) shouldBe true
  }

  it should "hold nothing back when the trailing message is not an answer" in {
    val call = AssistantMessage(None, Seq(ToolCall(ToolCallId("c1"), "deploy", ujson.Obj())))
    AguiTurns.unpassed(unpassedAt(Seq(UserMessage("q"), call))) shouldBe false
    AguiTurns.unpassed(unpassedAt(Seq(UserMessage("q"), call, ToolMessage("done", ToolCallId("c1"))))) shouldBe false
    AguiTurns.unpassed(unpassedAt(Seq(UserMessage("q")))) shouldBe false
  }

  it should "take the answer after a block, whose turn was retracted, as passed, but not after an abandon" in {
    val failed = unpassedAt(answered).withStatus(CheckpointStatus.Failed)
    AguiTurns.unpassed(failed.withOutcome(RunOutcome.Blocked("NoSecrets"))) shouldBe false
    AguiTurns.unpassed(failed.withOutcome(RunOutcome.OutputInvalid(Vector("x")))) shouldBe false
    // a Failed outcome cannot vouch for a retraction: settlements that keep the answer write one too (below), so a
    // block for another reason (a blank answer) holds its earlier answer back, on the safe side
    AguiTurns.unpassed(failed.withOutcome(RunOutcome.Failed("ValidationError", "blank"))) shouldBe true
    AguiTurns.unpassed(failed.withOutcome(RunOutcome.Failed(org.llm4s.agent.Agent.AbandonedKind, "x"))) shouldBe true
    // a Running checkpoint naming no outcome: not a block
    AguiTurns.unpassed(unpassedAt(answered).withOutcome(RunOutcome.Blocked("g"))) shouldBe true
  }

  it should "hold a trailing answer back when the turn key or the messages do not decode, on the safe side" in {
    val c = checkpoint(answered)
    val broken =
      c.withSnapshot(c.snapshot.withState(c.snapshot.state.updated("turn", VersionedJson(1, ujson.Str("?")))))
    AguiTurns.unpassed(broken) shouldBe true
    val noTurn = c.withSnapshot(c.snapshot.withState(c.snapshot.state - "turn"))
    AguiTurns.unpassed(noTurn) shouldBe true
  }

  "A checkpoint holding an unpassed answer" should "show no state: the view is not called, the last state stands" in {
    var called = 0
    val m = started(AguiStateView { _ =>
      called += 1; Right(Some(ujson.Obj("pad" -> long, "n" -> called)))
    })
    m.stateDelta(unpassedAt(answered)) shouldBe empty
    called shouldBe 0
    m.stateDelta(checkpoint(answered)).map(_.eventType) shouldBe Vector("STATE_SNAPSHOT")
    called shouldBe 1
  }

  it should "leave only the answer out of the closing MESSAGES_SNAPSHOT, keeping the user's own message" in {
    val msgs = Seq(UserMessage("earlier"), AssistantMessage("kept"), UserMessage("q"), AssistantMessage("the answer"))
    valid(mapper().finished(Right(result(AgentStatus.Completed("x"))), Some(unpassedAt(msgs)))).head shouldBe
      MessagesSnapshot(
        Vector(
          ujson.Obj("id" -> "t1.0", "role" -> "user", "content"      -> "earlier"),
          ujson.Obj("id" -> "t1.1", "role" -> "assistant", "content" -> "kept"),
          ujson.Obj("id" -> "t1.2", "role" -> "user", "content"      -> "q")
        )
      )
    valid(mapper().finished(Right(result(AgentStatus.Completed("x"))), Some(checkpoint(msgs)))).head
      .asInstanceOf[MessagesSnapshot]
      .messages should have size 4
  }

  it should "keep a turn's tool call and result, leaving out only its answer" in {
    // W3: User, Assistant(toolCalls), Tool, Assistant(answer), not passed: the first three kept
    val call = AssistantMessage(None, Seq(ToolCall(ToolCallId("c1"), "deploy", ujson.Obj())))
    val msgs = Seq(UserMessage("q"), call, ToolMessage("done", ToolCallId("c1")), AssistantMessage("the answer"))
    val ms = valid(mapper().finished(Right(result(AgentStatus.Completed("x"))), Some(unpassedAt(msgs)))).head
      .asInstanceOf[MessagesSnapshot]
      .messages
    ms.map(_("role").str) shouldBe Vector("user", "assistant", "tool")
    ms(1)("toolCalls")(0)("id").str shouldBe "c1"
  }

  it should "give an interrupt ending the last state sent, never its own view" in {
    val m = started(todos, Some(ujson.Obj("todos" -> ujson.Arr("kept"))))
    val c = unpassedAt(answered)
    val closing =
      c.withSnapshot(c.snapshot.withState(c.snapshot.state + ("todos" -> VersionedJson(1, ujson.Arr("unpassed")))))
    m.finished(Right(result(AgentStatus.Suspended(approval))), Some(closing)).head shouldBe
      StateSnapshot(ujson.Obj("todos" -> ujson.Arr("kept")))
  }

  "The MESSAGES_SNAPSHOT fallback to the result's messages" should "keep a trailing answer only for a turn that passed" in {
    // used when the closing checkpoint cannot be read: a suspended run's answer, whatever holds it, has not passed
    def snapshotOf(status: AgentStatus, msgs: Seq[Message]) =
      valid(mapper().finished(Right(result(status, msgs)), None)).collect { case MessagesSnapshot(ms) => ms }.head
    snapshotOf(AgentStatus.Suspended(approval), answered) shouldBe
      Vector(ujson.Obj("id" -> "t1.0", "role" -> "user", "content" -> "q"))
    snapshotOf(AgentStatus.StepLimitReached, answered) should have size 1
    snapshotOf(AgentStatus.Completed("the answer"), answered) should have size 2
    snapshotOf(AgentStatus.Truncated("the answer"), answered) should have size 2
    // after a block the turn is retracted: a trailing answer is an earlier turn's
    snapshotOf(AgentStatus.Blocked("g", None), answered) should have size 2
    // a suspension on a tool call: its call is not an answer, and is kept
    val call = AssistantMessage(None, Seq(ToolCall(ToolCallId("c1"), "rm", ujson.Obj())))
    snapshotOf(AgentStatus.Suspended(approval), Seq(UserMessage("q"), call)) should have size 2
  }

  "A settlement that keeps the turn's answer" should "leave it unpassed: a worker's stop, an exhausted entry, a child's" in {
    // the shapes AgentWorker and the runtime write (closeSettled, settleQueued, settleChild): a Failed checkpoint whose
    // outcome is RunOutcome.Failed, its turn's tool calls closed by SettledTurn.closing, the answer and the turn's
    // empty outcome kept
    val settled = unpassedAt(answered).withStatus(CheckpointStatus.Failed)
    Seq(
      org.llm4s.agent.service.AgentWorker.CancelledKind   -> "the run was cancelled",
      org.llm4s.agent.service.AgentWorker.InterruptedKind -> "interrupted by worker-2",
      "AttemptsExhausted"                                 -> "attempts exhausted: queue entry e1 made 3 attempts",
      "abandoned"                                         -> "the child was abandoned",
      org.llm4s.agent.Agent.AbandonedKind                 -> "abandoned"
    ).foreach { (kind, message) =>
      withClue(kind) {
        val c = settled.withOutcome(RunOutcome.Failed(kind, message))
        AguiTurns.unpassed(c) shouldBe true
        valid(mapper().finished(Right(result(AgentStatus.Completed("x"))), Some(c))).head shouldBe
          MessagesSnapshot(Vector(ujson.Obj("id" -> "t1.0", "role" -> "user", "content" -> "q")))
      }
    }
  }
