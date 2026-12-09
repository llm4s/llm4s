package org.llm4s.agent.agui

import org.llm4s.agent.{ AgentStatus, Suspension }
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.agui.AguiFixtures.*
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.toolloop.{ ApprovalRequest, ApprovalSource }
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
    val msgs = Seq(
      UserMessage(Vector(ContentPart.Text("look"), inline, url)),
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

  // ---- a turn whose answer its afterAgent hooks have not passed (AguiTurns)

  private def pending(node: String) =
    GraphSnapshot.PendingTask("t9", node, VersionedJson(1, ujson.Null), None, None, None, None)

  /** A continuation a finish task raised: an afterAgent question resumes at its own asked node. */
  private def parkedAt(node: String) =
    GraphSnapshot.ParkedContinuation(
      "i9",
      "assistant/asked/review/afterAgent",
      VersionedJson(1, ujson.Null),
      "t9",
      node,
      None,
      None
    )

  /** A checkpoint holding `messages` and a finish task (or a continuation parked at finish), as a model step leaves it. */
  private def atFinish(messages: Seq[Message], parked: Boolean = false): Checkpoint =
    val c = checkpoint(messages)
    val s =
      if parked then c.snapshot.withParked(Vector(parkedAt("assistant/finish")))
      else c.snapshot.withFrontier(Vector(pending("assistant/finish")))
    c.withSnapshot(s)

  "AguiTurns.isFinish" should "know an agent's finish node by ToolLoop.finishNode, and nothing else" in {
    AguiTurns.isFinish("assistant/finish") shouldBe true
    AguiTurns.isFinish("expert-2/finish") shouldBe true
    AguiTurns.isFinish("assistant/model") shouldBe false
    AguiTurns.isFinish("assistant/finished") shouldBe false
    AguiTurns.isFinish("/finish") shouldBe false
    AguiTurns.isFinish("a/b/finish") shouldBe false
    AguiTurns.isFinish("not an id!/finish") shouldBe false
  }

  "A checkpoint whose finish has not run" should "show no state: the view is not called, the last state stands" in {
    var called = 0
    val m = started(AguiStateView { _ =>
      called += 1; Right(Some(ujson.Obj("pad" -> long, "n" -> called)))
    })
    m.stateDelta(atFinish(Seq(UserMessage("q"), AssistantMessage("the answer")))) shouldBe empty
    m.stateDelta(atFinish(Seq(UserMessage("q"), AssistantMessage("the answer")), parked = true)) shouldBe empty
    called shouldBe 0
    m.stateDelta(checkpoint(Seq(UserMessage("q")))).map(_.eventType) shouldBe Vector("STATE_SNAPSHOT")
    called shouldBe 1
  }

  it should "leave its unpassed answer out of the closing MESSAGES_SNAPSHOT, keeping the user's own message" in {
    val msgs = Seq(UserMessage("earlier"), AssistantMessage("kept"), UserMessage("q"), AssistantMessage("the answer"))
    valid(mapper().finished(Right(result(AgentStatus.Completed("x"))), Some(atFinish(msgs)))).head shouldBe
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

  it should "give an interrupt ending the last state sent, never its own view" in {
    val m = started(todos, Some(ujson.Obj("todos" -> ujson.Arr("kept"))))
    val closing = atFinish(Nil, parked = true).withSnapshot(
      atFinish(Nil, parked = true).snapshot.withState(Map("todos" -> VersionedJson(1, ujson.Arr("unpassed"))))
    )
    m.finished(Right(result(AgentStatus.Suspended(approval))), Some(closing)).head shouldBe
      StateSnapshot(ujson.Obj("todos" -> ujson.Arr("kept")))
  }

  it should "be found by a frontier task a finish task raised (a resumed afterAgent question re-running the hooks)" in {
    // the resumed continuation runs on the middleware's asked node, the finish node only its origin
    val resumed = GraphSnapshot.PendingTask(
      "t9",
      "assistant/asked/review/afterAgent",
      VersionedJson(1, ujson.Null),
      None,
      None,
      Some("t8"),
      Some("assistant/finish")
    )
    val c = checkpoint(Seq(UserMessage("q"), AssistantMessage("the answer")))
    AguiTurns.unfinished(c.withSnapshot(c.snapshot.withFrontier(Vector(resumed)))) shouldBe true
    AguiTurns.unfinished(c.withSnapshot(c.snapshot.withFrontier(Vector(pending("assistant/model"))))) shouldBe false
  }

  it should "be found by a breakpoint before a finish task, which parks to resume at the finish node itself" in {
    val beforeFinish = GraphSnapshot.ParkedContinuation(
      "i9",
      "assistant/finish",
      VersionedJson(1, ujson.Null),
      "t8",
      "assistant/model",
      None,
      None,
      Some(BreakpointPhase.Before)
    )
    val c = checkpoint(Seq(UserMessage("q"), AssistantMessage("the answer")))
    AguiTurns.unfinished(c.withSnapshot(c.snapshot.withParked(Vector(beforeFinish)))) shouldBe true
  }

  "The MESSAGES_SNAPSHOT fallback to the result's messages" should "leave out an answer a suspension holds for review" in {
    // used when the closing checkpoint cannot be read: the result of a run suspended by an afterAgent question, or
    // held before its finish, carries the answer its hooks have not passed
    val msgs = Seq(UserMessage("q"), AssistantMessage("the answer"))
    val asked = Suspension(middlewareQuestions =
      Vector(
        InterruptId("i1") -> org.llm4s.agent.graph.toolloop.MiddlewareQuestionRequest(
          org.llm4s.agent.AgentId.unsafe("assistant"),
          org.llm4s.agent.graph.middleware.MiddlewareId("review"),
          org.llm4s.agent.graph.toolloop.MiddlewareHook.AfterAgent,
          ujson.Obj("what" -> "review")
        )
      )
    )
    val held = Suspension(breakpoints =
      Vector(
        InterruptId("i1") -> org.llm4s.agent.graph.toolloop.BreakpointRequest(
          NodeId("assistant/finish"),
          BreakpointPhase.Before
        )
      )
    )
    Seq(asked, held).foreach { s =>
      val out = valid(mapper().finished(Right(result(AgentStatus.Suspended(s), msgs)), None))
      out.collect { case MessagesSnapshot(ms) => ms }.head shouldBe
        Vector(ujson.Obj("id" -> "t1.0", "role" -> "user", "content" -> "q"))
    }
    // an approval holds no answer: the result's messages as they are
    valid(mapper().finished(Right(result(AgentStatus.Suspended(approval), msgs)), None)).collect {
      case MessagesSnapshot(ms) => ms
    }.head should have size 2
  }
