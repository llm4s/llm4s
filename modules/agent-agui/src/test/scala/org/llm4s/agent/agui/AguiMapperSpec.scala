package org.llm4s.agent.agui

import org.llm4s.agent.AgentStatus
import org.llm4s.agent.AgentId
import org.llm4s.agent.Suspension
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.agui.AguiFixtures.*
import org.llm4s.agent.delegation.{ ChildInterrupt, ChildRef, DelegatedRequest }
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.MiddlewareId
import org.llm4s.agent.graph.toolloop.*
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.*
import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The mapping, one design row at a time (design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`: decision
 * 2's table, decision 3's ids, decision 4's interrupt table, decision 6's terminal table). Expected events come from
 * those tables. Every event the mapper answers is also validated against AG-UI's 1.0 schema.
 */
class AguiMapperSpec extends AnyFlatSpec with Matchers:

  /** `events`, after checking each against the published schema. */
  private def valid(events: Vector[AguiEvent]): Vector[AguiEvent] =
    events.foreach(e => withClue(e.toJson)(AguiSchema.errors(e.toJson) shouldBe Nil))
    events

  extension (m: AguiMapper)
    private def on(events: StreamEvent*): Vector[AguiEvent] = valid(events.toVector.flatMap(m.onEvent))
    private def end(r: org.llm4s.types.Result[org.llm4s.agent.AgentResult], c: Option[Checkpoint] = None) =
      valid(m.finished(r, c))

  private val text1 = "r1.task-1.1"

  private val history = Seq(UserMessage("hi"), AssistantMessage("hello"))
  private val snapshot = MessagesSnapshot(
    Vector(
      ujson.Obj("id" -> "t1.0", "role" -> "user", "content"      -> "hi"),
      ujson.Obj("id" -> "t1.1", "role" -> "assistant", "content" -> "hello")
    )
  )

  private val call    = ToolCall(ToolCallId("c1"), "rm", ujson.Obj("path" -> "/tmp/x"))
  private val idemKey = IdempotencyKey("k")
  private val child =
    ChildRef(ThreadId("child-t"), RunId("child-run"), AgentId.unsafe("helper"), Some(ToolCallId("g1")), 2)
  private val approv = ApprovalRequest("am", call, "deletes a file", ApprovalSource.Tool, idemKey)

  // ---- the run's start ----

  "started" should "write RUN_STARTED with the client's runId and the llm4s run in metadata" in {
    valid(fresh().started(None)) shouldBe Vector(RunStarted("t1", Run, Some("r1")))
  }

  it should "follow it with STATE_SNAPSHOT when a state is given" in {
    valid(fresh().started(Some(ujson.Obj("a" -> 1)))) shouldBe
      Vector(RunStarted("t1", Run, Some("r1")), StateSnapshot(ujson.Obj("a" -> 1)))
  }

  it should "write nothing when called again" in {
    val m = fresh()
    m.started(None) should have size 1
    m.started(None) shouldBe empty
  }

  "onEvent and finished" should "answer nothing before started, so no event precedes RUN_STARTED" in {
    val m = fresh()
    m.onEvent(textDelta("early")) shouldBe empty
    m.onEvent(toolStarted("c1")) shouldBe empty
    m.finished(Right(result(AgentStatus.Completed("x"))), None) shouldBe empty
    m.started(None) shouldBe Vector(RunStarted("t1", Run, Some("r1")))
    m.onEvent(textDelta("now")) shouldBe Vector(TextMessageStart(text1), TextMessageContent(text1, "now"))
  }

  "started" should "send no llm4s run when none starts" in {
    new AguiMapper(Thread, Run, None, AguiOptions.default, Set.empty).started(None) shouldBe
      Vector(RunStarted("t1", Run, None))
  }

  // ---- text and reasoning ----

  "A TextDelta" should "open one assistant message per task and attempt, then stream its content" in {
    mapper().on(textDelta("Hel"), textDelta("lo")) shouldBe
      Vector(TextMessageStart(text1), TextMessageContent(text1, "Hel"), TextMessageContent(text1, "lo"))
  }

  it should "give nothing when its text is empty, and so must a ThinkingDelta" in {
    mapper().on(textDelta(""), thinking("")) shouldBe empty
  }

  "A ThinkingDelta" should "open a reasoning span and message with one id, and close both before other events" in {
    val r = "r1.task-1.1r"
    mapper().on(thinking("hmm"), thinking("..."), textDelta("Hi")) shouldBe Vector(
      ReasoningStart(r),
      ReasoningMessageStart(r),
      ReasoningMessageContent(r, "hmm"),
      ReasoningMessageContent(r, "..."),
      ReasoningMessageEnd(r),
      ReasoningEnd(r),
      TextMessageStart(text1),
      TextMessageContent(text1, "Hi")
    )
  }

  "Text interrupted by reasoning in one model call" should "continue in a new message with a numbered id" in {
    val events = mapper().on(textDelta("a"), thinking("b"), textDelta("c"))
    events.collect { case TextMessageStart(id) => id } shouldBe Vector(text1, s"$text1.2")
    events.collect { case ReasoningStart(id) => id } shouldBe Vector("r1.task-1.1r")
  }

  "A ModelCallStarted" should "give nothing" in {
    mapper().on(modelCall()) shouldBe empty
  }

  it should "end the old attempt's open message and say it was discarded when a higher attempt starts" in {
    mapper().on(modelCall(1), textDelta("draft"), modelCall(2), textDelta("final", attempt = 2)) shouldBe Vector(
      TextMessageStart(text1),
      TextMessageContent(text1, "draft"),
      TextMessageEnd(text1),
      Custom(AguiMapper.AttemptDiscarded, ujson.Obj("messageId" -> text1)),
      TextMessageStart("r1.task-1.2"),
      TextMessageContent("r1.task-1.2", "final")
    )
  }

  it should "say nothing for a retried attempt that wrote no text" in {
    mapper().on(modelCall(1), modelCall(2)) shouldBe empty
  }

  "A delta of a higher attempt whose ModelCallStarted was lost" should "discard the earlier attempt's text" in {
    mapper().on(textDelta("draft"), StreamEvent.LiveGap(1), textDelta("final", attempt = 2)).drop(2) shouldBe Vector(
      TextMessageEnd(text1),
      Custom(AguiMapper.LiveGap, ujson.Obj("dropped" -> 1, "lagging" -> false)),
      Custom(AguiMapper.AttemptDiscarded, ujson.Obj("messageId" -> text1)),
      TextMessageStart("r1.task-1.2"),
      TextMessageContent("r1.task-1.2", "final")
    )
  }

  "A state that could not be read in its place" should "close the message opened since, and only for a state" in {
    val viewing = AguiOptions.default.withStateView(AguiStateView(c => Right(Some(ujson.Obj("checkpoint" -> c.id)))))
    val last    = checkpoint(history)
    val m       = mapper(viewing)
    m.on(textDelta("a"))
    valid(m.lateState(last)) shouldBe
      Vector(TextMessageEnd(text1), StateSnapshot(ujson.Obj("checkpoint" -> last.id)))
    // the text goes on in a message of its own; the same state again is none, and ends nothing
    m.on(textDelta("b"))
    m.lateState(last) shouldBe empty
    m.on(textDelta("c")) shouldBe Vector(TextMessageContent(s"$text1.2", "c"))
  }

  // ---- a queued run's next attempt: another run, doing again the task the last one did not commit (#3458) ----

  /** `event`, as run `r2` sends it, of `task`. */
  private def next(event: StreamEvent, task: String = "task-1"): StreamEvent = event match {
    case StreamEvent.Live(e) => live(e.name, e.payload, task, run = "r2")
    case other               => other
  }

  "Another run's text for a task" should "discard what the run before it wrote for that task" in {
    val again = Vector(
      TextMessageEnd(text1),
      Custom(AguiMapper.AttemptDiscarded, ujson.Obj("messageId" -> text1)),
      TextMessageStart("r2.task-1.1"),
      TextMessageContent("r2.task-1.1", "whole")
    )
    mapper().on(modelCall(1), textDelta("dra"), next(modelCall(1)), next(textDelta("whole"))).drop(2) shouldBe again
    // the same when its ModelCallStarted was lost
    mapper().on(textDelta("dra"), next(textDelta("whole"))).drop(2) shouldBe again
  }

  it should "be shown when the run before it had tried its model call more often" in {
    val events = mapper().on(
      modelCall(1),
      modelCall(2),
      textDelta("dra", attempt = 2),
      next(modelCall(1)),
      next(textDelta("whole"))
    )
    events.collect { case Custom(AguiMapper.AttemptDiscarded, v) => v("messageId").str } shouldBe Vector("r1.task-1.2")
    events.last shouldBe TextMessageContent("r2.task-1.1", "whole")
  }

  it should "leave the text of the tasks that run did not do again" in {
    val other = next(textDelta("whole"), task = "task-2")
    mapper().on(textDelta("kept"), other).collect { case Custom(name, _) => name } shouldBe empty
  }

  "A late delta of an attempt a later one replaced" should "give nothing, as the runtime discards it" in {
    mapper().on(modelCall(1), modelCall(2), textDelta("stale", attempt = 1), thinking("stale", attempt = 1)) shouldBe
      empty
  }

  // ---- tool calls ----

  "A ToolCallStarted" should "be START, one ARGS with the arguments as JSON, END, parented to the call's text" in {
    mapper().on(modelCall(), textDelta("Let me look."), toolStarted("c1")) shouldBe Vector(
      TextMessageStart(text1),
      TextMessageContent(text1, "Let me look."),
      TextMessageEnd(text1),
      ToolCallStart("c1", "search", Some(text1)),
      ToolCallArgs("c1", """{"q":"x"}"""),
      ToolCallEnd("c1")
    )
  }

  it should "have no parentMessageId when its model call wrote no text" in {
    mapper().on(modelCall(), toolStarted("c1")).head shouldBe ToolCallStart("c1", "search", None)
  }

  it should "not take the text of an earlier model call as its parent (cleared on ModelCallStarted)" in {
    mapper()
      .on(modelCall(), textDelta("first"), modelCall(task = "task-2"), toolStarted("c1"))
      .collect { case s: ToolCallStart => s } shouldBe Vector(ToolCallStart("c1", "search", None))
  }

  it should "have no parentMessageId after a LiveGap, which may have lost the next ModelCallStarted" in {
    mapper()
      .on(modelCall(), textDelta("first"), StreamEvent.LiveGap(1), toolStarted("c1"))
      .collect { case s: ToolCallStart => s } shouldBe Vector(ToolCallStart("c1", "search", None))
    mapper()
      .on(textDelta("first"), StreamEvent.Disconnected(1, DisconnectReason.Lagging), toolStarted("c1"))
      .collect { case s: ToolCallStart => s } shouldBe Vector(ToolCallStart("c1", "search", None))
  }

  it should "give nothing for a call in answering: the run that suspended sent it" in {
    mapper(answering = Set(ToolCallId("c1"))).on(toolStarted("c1")) shouldBe empty
  }

  it should "give nothing for a call already started in the run" in {
    mapper().on(toolStarted("c1"), toolStarted("c1")).count(_.isInstanceOf[ToolCallStart]) shouldBe 1
  }

  "A ToolCallResult" should "be TOOL_CALL_RESULT, its id derived from the run and the call, isError kept" in {
    mapper().on(toolStarted("c1"), toolResult("c1", "boom", isError = true)).last shouldBe
      ToolCallResult("r1.c1.result", "c1", "boom", isError = true)
  }

  it should "mint a new tool message id for a second result of one call" in {
    mapper().on(toolStarted("c1"), toolResult("c1", "first"), toolResult("c1", "second")).takeRight(2) shouldBe Vector(
      ToolCallResult("r1.c1.result", "c1", "first", false),
      ToolCallResult("r1.c1.result.2", "c1", "second", false)
    )
  }

  it should "be only TOOL_CALL_RESULT for a call in answering, whether or not it was started again" in {
    val m = mapper(answering = Set(ToolCallId("c1"), ToolCallId("c2")))
    m.on(toolStarted("c1"), toolResult("c1")) shouldBe Vector(ToolCallResult("r1.c1.result", "c1", "found", false))
    m.on(toolResult("c2", "Rejected: no")) shouldBe Vector(ToolCallResult("r1.c2.result", "c2", "Rejected: no", false))
  }

  it should "go on with a second run: the open text closed, the first run's attempts not held against its tasks" in {
    val m = mapper()
    m.on(modelCall(attempt = 2))
    types(m.on(textDelta("first", attempt = 2))) shouldBe Vector("TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT")
    types(m.nextRun()) shouldBe Vector("TEXT_MESSAGE_END")
    m.nextRun() shouldBe empty
    // the same task id in the next run, at its first attempt
    m.on(modelCall(attempt = 1)) shouldBe empty
    m.on(textDelta("second", attempt = 1)).collect { case TextMessageContent(_, d) => d } shouldBe Vector("second")
  }

  it should "make up an <unknown> start with empty arguments when its call was never seen and is not answered" in {
    mapper().on(toolResult("c9")) shouldBe Vector(
      ToolCallStart("c9", AguiMapper.UnknownTool, None),
      ToolCallArgs("c9", ""),
      ToolCallEnd("c9"),
      ToolCallResult("r1.c9.result", "c9", "found", false)
    )
  }

  // ---- other live events and the stream's own events ----

  "Any other live event" should "be CUSTOM with its payload" in {
    mapper().on(live("my.progress", ujson.Obj("pct" -> 50))) shouldBe
      Vector(Custom("my.progress", ujson.Obj("pct" -> 50)))
  }

  "A LiveGap" should "be CUSTOM llm4s.live_gap with the count dropped, after closing the open message" in {
    mapper().on(textDelta("a"), StreamEvent.LiveGap(3)).drop(2) shouldBe
      Vector(TextMessageEnd(text1), Custom(AguiMapper.LiveGap, ujson.Obj("dropped" -> 3, "lagging" -> false)))
  }

  "A Nested event" should "give nothing" in {
    val child = ChildRef(ThreadId("c"), RunId("cr"), AgentId.unsafe("b"), None, 1)
    mapper().on(StreamEvent.Nested(child, textDelta("child text"))) shouldBe empty
  }

  "Disconnected" should "be CUSTOM llm4s.live_gap when the subscription lagged" in {
    mapper().on(StreamEvent.Disconnected(4, DisconnectReason.Lagging)) shouldBe
      Vector(Custom(AguiMapper.LiveGap, ujson.Obj("dropped" -> ujson.Null, "lagging" -> true)))
  }

  it should "be RUN_ERROR llm4s:stream_failed when the listener failed, and nothing is written after it" in {
    val m = mapper()
    m.on(textDelta("a"), StreamEvent.Disconnected(4, DisconnectReason.ListenerFailed(new RuntimeException("x"))))
      .drop(2) shouldBe Vector(TextMessageEnd(text1), RunError("the event stream failed", Some("llm4s:stream_failed")))
    m.on(textDelta("more"), toolStarted("c1")) shouldBe empty
    m.finished(Right(result(AgentStatus.Completed("x"))), None) shouldBe empty
    m.started(None) shouldBe empty
  }

  it should "give nothing for a replay failure, a deleted thread or another tenant's thread" in {
    val m = mapper()
    m.on(
      StreamEvent.Disconnected(1, DisconnectReason.ReplayFailed(ValidationError("x", "y"))),
      StreamEvent.Disconnected(1, DisconnectReason.ThreadDeleted),
      StreamEvent.Disconnected(1, DisconnectReason.TenantMismatch)
    ) shouldBe empty
  }

  // ---- durable events ----

  "A durable Custom" should "be CUSTOM with its version and payload" in {
    mapper().on(durable(RunEvent.Custom("my.event", 2, ujson.Obj("k" -> "v")))) shouldBe
      Vector(Custom("my.event", ujson.Obj("version" -> 2, "payload" -> ujson.Obj("k" -> "v"))))
  }

  "A durable HandedOff" should "be CUSTOM llm4s.handed_off with the two agent ids" in {
    mapper().on(handedOff("triage", "physics")) shouldBe
      Vector(Custom(AguiMapper.HandedOff, ujson.Obj("from" -> "triage", "to" -> "physics")))
  }

  "A durable agent.handed_off that does not decode" should "give nothing, not a CUSTOM with its payload" in {
    mapper().on(durable(RunEvent.Custom(AgentEvents.HandedOff.name, 1, ujson.Str("not an object")))) shouldBe empty
  }

  "CheckpointCommitted" should "give nothing (state deltas are the writer's, slice U3)" in {
    mapper(AguiOptions(raw = true)).on(durable(RunEvent.CheckpointCommitted(1))) shouldBe empty
  }

  "Other durable events" should "give nothing by default" in {
    mapper().on(durable(RunEvent.RunCompleted), durable(RunEvent.TaskFailed("secret text"))) shouldBe empty
  }

  they should "be RAW with source llm4s and the record's JSON when raw is set" in {
    val out = mapper(AguiOptions(raw = true)).on(durable(RunEvent.RunCompleted, seq = 7))
    out shouldBe Vector(Raw(upickle.default.writeJs(record(RunEvent.RunCompleted, seq = 7))))
    out.head.toJson("source").str shouldBe "llm4s"
  }

  they should "carry the fixed message for TaskFailed and RunFailed unless exposeErrors is set" in {
    def messages(options: AguiOptions) =
      mapper(options)
        .on(
          durable(RunEvent.TaskFailed("quoted user text")),
          durable(RunEvent.RunFailed(RunFailedDetails("quoted user text")))
        )
        .map(e => ujson.write(e.toJson))
    val hidden = messages(AguiOptions(raw = true))
    hidden should have size 2
    hidden.foreach { j =>
      j should include("the run failed")
      (j should not).include("quoted user text")
    }
    messages(AguiOptions(raw = true, exposeErrors = true)).foreach(_ should include("quoted user text"))
  }

  "A durable event" should "never yield a content event or field, whatever the options" in {
    val durables = Vector(
      durable(RunEvent.RunCompleted),
      durable(RunEvent.TaskFailed("m")),
      durable(RunEvent.RunFailed(RunFailedDetails("m"))),
      durable(RunEvent.CheckpointCommitted(1)),
      durable(RunEvent.RunSuspended(Vector("i1"))),
      durable(RunEvent.Custom("n", 1, ujson.Obj())),
      handedOff("a", "b")
    )
    for options <- Seq(AguiOptions.default, AguiOptions(raw = true), AguiOptions(raw = true, exposeErrors = true)) do
      val out = mapper(options).on(durables*)
      out.map(_.eventType).toSet should contain noneOf (
        "TEXT_MESSAGE_START",
        "TEXT_MESSAGE_CONTENT",
        "REASONING_MESSAGE_CONTENT",
        "TOOL_CALL_ARGS",
        "TOOL_CALL_RESULT",
        "MESSAGES_SNAPSHOT"
      )
      out.foreach(e => e.toJson.value.keySet should contain noneOf ("delta", "content", "messages"))
  }

  // ---- the terminal events (decision 6) ----

  "finished" should "close the open message, send MESSAGES_SNAPSHOT, then RUN_FINISHED success with the answer" in {
    val m = mapper()
    m.on(textDelta("hello"))
    m.end(Right(result(AgentStatus.Completed("hello"), history))) shouldBe Vector(
      TextMessageEnd(text1),
      snapshot,
      RunFinished("t1", Run, Some(ujson.Str("hello")), AguiOutcome.Success, Vector.empty)
    )
  }

  it should "give the run's usage per model as TokenUsage" in {
    val usage = UsageSummary().withByModel(
      Map(
        ModelName("m-b") -> ModelUsage(inputTokens = 10, outputTokens = 5, thinkingTokens = 2, cachedTokens = 4),
        ModelName("m-a") -> ModelUsage(inputTokens = 1, outputTokens = 1, cacheCreationTokens = 3)
      )
    )
    mapper().end(Right(result(AgentStatus.Completed("x"), runUsage = usage))).last shouldBe RunFinished(
      "t1",
      Run,
      Some(ujson.Str("x")),
      AguiOutcome.Success,
      Vector(
        ujson.Obj(
          "model"                 -> "m-a",
          "inputTokens"           -> 1,
          "outputTokens"          -> 1,
          "totalTokens"           -> 2,
          "cacheWriteInputTokens" -> 3
        ),
        ujson.Obj(
          "model"             -> "m-b",
          "inputTokens"       -> 10,
          "outputTokens"      -> 5,
          "totalTokens"       -> 15,
          "reasoningTokens"   -> 2,
          "cachedInputTokens" -> 4
        )
      )
    )
  }

  it should "say truncated, step_limit_reached and token_limit_reached as a success with a status result" in {
    def last(s: AgentStatus) = mapper().end(Right(result(s))).last
    last(AgentStatus.Truncated("cut")) shouldBe RunFinished(
      "t1",
      Run,
      Some(ujson.Obj("status" -> "truncated", "partialAnswer" -> "cut")),
      AguiOutcome.Success,
      Vector.empty
    )
    last(AgentStatus.StepLimitReached) shouldBe
      RunFinished("t1", Run, Some(ujson.Obj("status" -> "step_limit_reached")), AguiOutcome.Success, Vector.empty)
    last(AgentStatus.TokenLimitReached) shouldBe
      RunFinished("t1", Run, Some(ujson.Obj("status" -> "token_limit_reached")), AguiOutcome.Success, Vector.empty)
  }

  it should "be RUN_ERROR llm4s:blocked naming the guardrail only" in {
    val out = mapper().end(Right(result(AgentStatus.Blocked("pii", Some("contains the user's card number")))))
    out.last shouldBe RunError("the turn was blocked by guardrail 'pii'", Some("llm4s:blocked"))
    (ujson.write(out.last.toJson) should not).include("card number")
  }

  it should "be RUN_FINISHED cancelled for a cancel, RUN_ERROR llm4s:timed_out for a deadline" in {
    mapper().end(Left(GraphError.Cancelled(Some("t1"), None))) shouldBe
      Vector(RunFinished("t1", Run, None, AguiOutcome.Cancelled, Vector.empty))
    mapper().end(Left(GraphError.DeadlineExceeded("t1", None))) shouldBe
      Vector(RunError("the run timed out", Some("llm4s:timed_out")))
  }

  it should "be RUN_ERROR llm4s:failed with the fixed message, the error's own only with exposeErrors" in {
    val error = ValidationError("x", "the user's secret")
    mapper().end(Left(error)) shouldBe Vector(RunError("the run failed", Some("llm4s:failed")))
    mapper(AguiOptions(exposeErrors = true)).end(Left(error)) shouldBe
      Vector(RunError(error.message, Some("llm4s:failed")))
  }

  it should "send the closing snapshot from the closing checkpoint, also for a failed run" in {
    mapper().end(Left(GraphError.Cancelled(Some("t1"), None)), Some(checkpoint(history))) shouldBe
      Vector(snapshot, RunFinished("t1", Run, None, AguiOutcome.Cancelled, Vector.empty))
  }

  it should "fall back to the result's messages when the checkpoint's do not decode" in {
    val broken = checkpoint(Nil).withSnapshot(
      checkpoint(Nil).snapshot.withState(Map("messages" -> VersionedJson(2, ujson.Str("not a list"))))
    )
    mapper().end(Right(result(AgentStatus.Completed("hello"), history)), Some(broken)).head shouldBe snapshot
    mapper().end(Left(GraphError.Cancelled(Some("t1"), None)), Some(broken)) shouldBe
      Vector(RunFinished("t1", Run, None, AguiOutcome.Cancelled, Vector.empty))
  }

  it should "map user, assistant (text and tool calls) and tool messages, leave out system ones, ids by position" in {
    val call = ToolCall(ToolCallId("c1"), "search", ujson.Obj("q" -> "x"))
    val msgs = Seq(
      UserMessage("q"),
      AssistantMessage(None, Seq(call)),
      ToolMessage("found", ToolCallId("c1")),
      SystemMessage("never shown"),
      AssistantMessage("done")
    )
    mapper().end(Right(result(AgentStatus.Completed("done"), msgs))).head shouldBe MessagesSnapshot(
      Vector(
        ujson.Obj("id" -> "t1.0", "role" -> "user", "content" -> "q"),
        ujson.Obj(
          "id"   -> "t1.1",
          "role" -> "assistant",
          "toolCalls" -> ujson.Arr(
            ujson.Obj(
              "id"       -> "c1",
              "type"     -> "function",
              "function" -> ujson.Obj("name" -> "search", "arguments" -> """{"q":"x"}""")
            )
          )
        ),
        ujson.Obj("id" -> "t1.2", "role" -> "tool", "content"      -> "found", "toolCallId" -> "c1"),
        ujson.Obj("id" -> "t1.4", "role" -> "assistant", "content" -> "done")
      )
    )
  }

  it should "write nothing when called again" in {
    val m = mapper()
    m.finished(Right(result(AgentStatus.Completed("x"))), None) should not be empty
    m.finished(Right(result(AgentStatus.Completed("x"))), None) shouldBe empty
    m.onEvent(textDelta("late")) shouldBe empty
  }

  "failed and completedUnread" should "answer nothing before started or after the terminal event" in {
    val endings = Seq[AguiMapper => Vector[AguiEvent]](_.failed("no", AguiMapper.Codes.Failed), _.completedUnread())
    endings.foreach { end =>
      end(fresh()) shouldBe empty
      val m = mapper()
      valid(end(m)) should have size 1
      endings.foreach(again => again(m) shouldBe empty)
    }
  }

  // ---- interrupts (decision 4) ----

  private def interruptsOf(s: Suspension): Vector[AguiInterrupt] =
    mapper().end(Right(result(AgentStatus.Suspended(s)))).last match
      case RunFinished(_, _, None, AguiOutcome.Interrupt(is), _) => is
      case other                                                 => fail(s"not an interrupt outcome: $other")

  "An interrupt ending" should "be STATE_SNAPSHOT {}, MESSAGES_SNAPSHOT, RUN_FINISHED interrupt" in {
    val out =
      mapper().end(Right(result(AgentStatus.Suspended(Suspension(Vector(InterruptId("i1") -> approv))), history)))
    out.map(_.eventType) shouldBe Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
    out.head shouldBe StateSnapshot(ujson.Obj())
  }

  "An approval" should "be tool_call, bound to its call, with the approval schema and the server marker" in {
    interruptsOf(Suspension(Vector(InterruptId("i1") -> approv))) shouldBe Vector(
      AguiInterrupt(
        "i1",
        "tool_call",
        message = Some("deletes a file"),
        toolCallId = Some("c1"),
        responseSchema = Some(AguiInterrupt.approvalSchema),
        metadata = ujson.Obj("ag-ui:tool-execution" -> "server", "llm4s" -> ujson.Obj("tool" -> "rm"))
      )
    )
  }

  it should "not repeat the call's arguments" in {
    (ujson.write(interruptsOf(Suspension(Vector(InterruptId("i1") -> approv))).head.toJson) should not)
      .include("/tmp/x")
  }

  "A tool question" should "be input_required, bound to its call, its question in metadata, no schema" in {
    val q = ToolQuestionRequest("am", call, ujson.Obj("ask" -> "which?"), idemKey)
    interruptsOf(Suspension(questions = Vector(InterruptId("q1") -> q))) shouldBe Vector(
      AguiInterrupt(
        "q1",
        "input_required",
        toolCallId = Some("c1"),
        metadata = ujson.Obj("llm4s" -> ujson.Obj("tool" -> "rm", "question" -> ujson.Obj("ask" -> "which?")))
      )
    )
  }

  it should "carry its tool's answer schema as responseSchema, a delegated one too (RFC 0016)" in {
    val schema = ujson.Obj("type" -> "object", "properties" -> ujson.Obj("ok" -> ujson.Obj("type" -> "boolean")))
    val plain  = ToolQuestionRequest("am", call, ujson.Obj("ask" -> "which?"), idemKey)
    def of(q: ToolQuestionRequest) = interruptsOf(
      Suspension(
        questions = Vector(InterruptId("q1") -> q),
        delegated = Vector(InterruptId("p~q") -> DelegatedRequest(child, ChildInterrupt.Question(InterruptId("q"), q)))
      )
    )
    val declared = of(plain.withAnswerSchema(schema))
    declared.map(_.responseSchema) shouldBe Vector(Some(schema), Some(schema))
    declared.foreach(_.toJson("responseSchema") shouldBe schema)
    // nothing else of the interrupt changes, and without a schema the key is left out
    declared.map(_.withResponseSchema(None)) shouldBe of(plain)
    of(plain).foreach(_.toJson.obj.keySet should not contain "responseSchema")
  }

  "A middleware question" should "be llm4s:middleware_question, bound to its call only when raised around one" in {
    val around = MiddlewareQuestionRequest(
      AgentId.unsafe("a"),
      MiddlewareId("guard"),
      MiddlewareHook.WrapToolCall,
      ujson.Str("sure?"),
      call = Some(ToolTask("am", call, idemKey))
    )
    val before = around.withCall(None).withHook(MiddlewareHook.BeforeAgent)
    interruptsOf(
      Suspension(middlewareQuestions = Vector(InterruptId("m1") -> around, InterruptId("m2") -> before))
    ) shouldBe Vector(
      AguiInterrupt(
        "m1",
        "llm4s:middleware_question",
        toolCallId = Some("c1"),
        metadata = ujson.Obj("llm4s" -> ujson.Obj("middleware" -> "guard", "question" -> "sure?"))
      ),
      AguiInterrupt(
        "m2",
        "llm4s:middleware_question",
        metadata = ujson.Obj("llm4s" -> ujson.Obj("middleware" -> "guard", "question" -> "sure?"))
      )
    )
  }

  "A breakpoint" should "be llm4s:breakpoint, bound to the call it holds before it runs" in {
    val held  = BreakpointRequest(NodeId("a/call-tool"), BreakpointPhase.Before, Some(call))
    val after = BreakpointRequest(NodeId("a/model"), BreakpointPhase.After)
    interruptsOf(Suspension(breakpoints = Vector(InterruptId("b1") -> held, InterruptId("b2") -> after))) shouldBe
      Vector(
        AguiInterrupt(
          "b1",
          "llm4s:breakpoint",
          toolCallId = Some("c1"),
          metadata = ujson.Obj("llm4s" -> ujson.Obj("node" -> "a/call-tool", "phase" -> "before"))
        ),
        AguiInterrupt(
          "b2",
          "llm4s:breakpoint",
          metadata = ujson.Obj("llm4s" -> ujson.Obj("node" -> "a/model", "phase" -> "after"))
        )
      )
  }

  "A delegated approval" should "carry subagentRunId and the child's call in metadata, with no binding or marker" in {
    val s = Suspension(
      delegated =
        Vector(InterruptId("p~c~g") -> DelegatedRequest(child, ChildInterrupt.Approval(InterruptId("g"), approv))),
      taskCalls = Map(InterruptId("p") -> ToolCallId("c-root"))
    )
    interruptsOf(s) shouldBe Vector(
      AguiInterrupt(
        "p~c~g",
        "llm4s:delegated_approval",
        message = Some("deletes a file"),
        responseSchema = Some(AguiInterrupt.approvalSchema),
        subagentRunId = Some("child-run"),
        metadata = ujson.Obj(
          "llm4s" -> ujson.Obj(
            "toolCallId" -> "c1",
            "tool"       -> "rm",
            "arguments"  -> ujson.Obj("path" -> "/tmp/x"),
            "threadId"   -> "child-t",
            "agent"      -> "helper",
            "taskCallId" -> "c-root"
          )
        )
      )
    )
  }

  "Other delegated interrupts" should "take their kind's reason, unbound, with the child's thread and root call" in {
    val q = ToolQuestionRequest("am", call, ujson.Str("which?"), idemKey)
    val b = BreakpointRequest(NodeId("helper/model"), BreakpointPhase.After)
    val m = MiddlewareQuestionRequest(
      AgentId.unsafe("helper"),
      MiddlewareId("mw"),
      MiddlewareHook.BeforeAgent,
      ujson.Str("?")
    )
    val s = Suspension(
      delegated = Vector(
        InterruptId("p~q") -> DelegatedRequest(child, ChildInterrupt.Question(InterruptId("q"), q)),
        InterruptId("p~b") -> DelegatedRequest(child, ChildInterrupt.Breakpoint(InterruptId("b"), b)),
        InterruptId("x~m") -> DelegatedRequest(child, ChildInterrupt.MiddlewareQuestion(InterruptId("m"), m))
      ),
      taskCalls = Map(InterruptId("p") -> ToolCallId("c-root"))
    )
    val where = Seq("threadId" -> ujson.Str("child-t"), "agent" -> ujson.Str("helper"))
    interruptsOf(s) shouldBe Vector(
      AguiInterrupt(
        "p~q",
        "input_required",
        subagentRunId = Some("child-run"),
        metadata = ujson.Obj(
          "llm4s" -> ujson.Obj.from(
            Seq("tool" -> ujson.Str("rm"), "question" -> ujson.Str("which?"), "toolCallId" -> ujson.Str("c1")) ++
              where :+ ("taskCallId" -> ujson.Str("c-root"))
          )
        )
      ),
      AguiInterrupt(
        "p~b",
        "llm4s:breakpoint",
        subagentRunId = Some("child-run"),
        metadata = ujson.Obj(
          "llm4s" -> ujson.Obj.from(
            Seq("node" -> ujson.Str("helper/model"), "phase" -> ujson.Str("after")) ++
              where :+ ("taskCallId" -> ujson.Str("c-root"))
          )
        )
      ),
      // no taskCalls entry for its root interrupt: no taskCallId
      AguiInterrupt(
        "x~m",
        "llm4s:middleware_question",
        subagentRunId = Some("child-run"),
        metadata = ujson.Obj(
          "llm4s" -> ujson.Obj.from(Seq("middleware" -> ujson.Str("mw"), "question" -> ujson.Str("?")) ++ where)
        )
      )
    )
  }

  they should "name the child's call in metadata when raised around one, and resume by their kind" in {
    val held = BreakpointRequest(NodeId("helper/call-tool"), BreakpointPhase.Before, Some(call))
    val around = MiddlewareQuestionRequest(
      AgentId.unsafe("helper"),
      MiddlewareId("mw"),
      MiddlewareHook.WrapToolCall,
      ujson.Str("?"),
      call = Some(ToolTask("am", call, idemKey))
    )
    val q = ToolQuestionRequest("am", call, ujson.Str("which?"), idemKey)
    val s = Suspension(
      delegated = Vector(
        InterruptId("p~q") -> DelegatedRequest(child, ChildInterrupt.Question(InterruptId("q"), q)),
        InterruptId("p~b") -> DelegatedRequest(child, ChildInterrupt.Breakpoint(InterruptId("b"), held)),
        InterruptId("p~m") -> DelegatedRequest(child, ChildInterrupt.MiddlewareQuestion(InterruptId("m"), around))
      )
    )
    val interrupts = interruptsOf(s)
    interrupts.map(_.toolCallId) shouldBe Vector(None, None, None)
    interrupts.map(_.metadata("llm4s")("toolCallId")) shouldBe Vector.fill(3)(ujson.Str("c1"))
    // a question takes the payload as its answer; a breakpoint only goes on, whatever the payload
    AguiResumes.answers(s, interrupts.map(i => AguiResume.Resolved(i.id, Some(ujson.Str("yes"))))) shouldBe Right(
      Map(
        InterruptId("p~q") -> ujson.Str("yes"),
        InterruptId("p~b") -> Breakpoint.proceed,
        InterruptId("p~m") -> ujson.Str("yes")
      )
    )
  }

  "Interrupts of every kind" should "be listed approvals, questions, middleware, breakpoints, delegated" in {
    val s = Suspension(
      approvals = Vector(InterruptId("a") -> approv),
      questions = Vector(InterruptId("q") -> ToolQuestionRequest("am", call, ujson.Null, idemKey)),
      middlewareQuestions = Vector(
        InterruptId("m") -> MiddlewareQuestionRequest(
          AgentId.unsafe("a"),
          MiddlewareId("mw"),
          MiddlewareHook.AfterAgent,
          ujson.Null
        )
      ),
      breakpoints = Vector(InterruptId("b") -> BreakpointRequest(NodeId("n"), BreakpointPhase.After)),
      delegated =
        Vector(InterruptId("d~x") -> DelegatedRequest(child, ChildInterrupt.Approval(InterruptId("x"), approv)))
    )
    interruptsOf(s).map(_.id) shouldBe Vector("a", "q", "m", "b", "d~x")
  }

  "A suspension with nothing pending" should "be RUN_ERROR llm4s:failed: an interrupt outcome needs one" in {
    mapper().end(Right(result(AgentStatus.Suspended(Suspension())))).last shouldBe
      RunError("the run failed", Some("llm4s:failed"))
  }
