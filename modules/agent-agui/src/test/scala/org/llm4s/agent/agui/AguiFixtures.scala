package org.llm4s.agent.agui

import com.networknt.schema.{ InputFormat, SchemaRegistry, SpecificationVersion }
import org.llm4s.agent.{ AgentId, AgentResult, AgentStatus }
import org.llm4s.agent.events.{
  AgentEvents,
  HandedOff,
  ModelCallStarted,
  TextDelta,
  ThinkingDelta,
  ToolCallResult,
  ToolCallStarted
}
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.toolloop.StoredMessage
import org.llm4s.llmconnect.model.{ Message, ToolCallId, UsageSummary }

import java.time.Instant
import scala.jdk.CollectionConverters.*

/** Builders for the stream events, results and checkpoints the mapper specs feed it. */
object AguiFixtures:

  val Thread: ThreadId = ThreadId("t1")
  val Run: String      = "client-run"
  val Llm4sRun: RunId  = RunId("r1")

  /** A mapper whose run has not been started: it answers nothing but `started`. */
  def fresh(
    options: AguiOptions = AguiOptions.default,
    answering: Set[ToolCallId] = Set.empty
  ): AguiMapper = new AguiMapper(Thread, Run, Some(Llm4sRun), options, answering)

  /** A mapper whose `started` has been called (its events dropped), ready for `onEvent` and `finished`. */
  def mapper(
    options: AguiOptions = AguiOptions.default,
    answering: Set[ToolCallId] = Set.empty
  ): AguiMapper =
    val m = fresh(options, answering)
    m.started(None)
    m

  def live(name: String, payload: ujson.Value, task: String = "task-1", run: String = Llm4sRun.value): StreamEvent =
    StreamEvent.Live(LiveEvent(Thread.value, run, FencingToken(1), task, "agent/model", name, 1, payload))

  def modelCall(attempt: Int = 1, task: String = "task-1"): StreamEvent =
    live(AgentEvents.ModelCallStarted.name, AgentEvents.ModelCallStarted.encode(ModelCallStarted("a", attempt)), task)

  def textDelta(text: String, attempt: Int = 1, task: String = "task-1"): StreamEvent =
    live(AgentEvents.TextDelta.name, AgentEvents.TextDelta.encode(TextDelta(attempt, text)), task)

  def thinking(text: String, attempt: Int = 1, task: String = "task-1"): StreamEvent =
    live(AgentEvents.ThinkingDelta.name, AgentEvents.ThinkingDelta.encode(ThinkingDelta(attempt, text)), task)

  def toolStarted(id: String, tool: String = "search", args: ujson.Value = ujson.Obj("q" -> "x")): StreamEvent =
    live(
      AgentEvents.ToolCallStarted.name,
      AgentEvents.ToolCallStarted.encode(ToolCallStarted(ToolCallId(id), tool, args)),
      "tool-" + id
    )

  def toolResult(id: String, content: String = "found", isError: Boolean = false): StreamEvent =
    live(
      AgentEvents.ToolCallResult.name,
      AgentEvents.ToolCallResult.encode(ToolCallResult(ToolCallId(id), content, isError)),
      "tool-" + id
    )

  def record(event: RunEvent, seq: Long = 1L): EventRecord =
    EventRecord(Thread.value, seq, Llm4sRun.value, FencingToken(1), None, None, None, Instant.EPOCH, event)

  def durable(event: RunEvent, seq: Long = 1L): StreamEvent = StreamEvent.Durable(record(event, seq))

  def handedOff(from: String, to: String): StreamEvent =
    durable(RunEvent.Custom(AgentEvents.HandedOff.name, 1, AgentEvents.HandedOff.encode(HandedOff(from, to))))

  def result(status: AgentStatus, messages: Seq[Message] = Nil, runUsage: UsageSummary = UsageSummary()): AgentResult =
    AgentResult(Thread, Llm4sRun, AgentId.unsafe("a"), status, messages, UsageSummary(), runUsage)

  /**
   * A checkpoint holding `messages`, its turn's outcome `outcome`: by default `Completed`, as a turn whose finish
   * passed leaves it (the tool loop's `turn` key); `None` for a turn whose answer the hooks have not passed.
   */
  def checkpoint(
    messages: Seq[Message],
    outcome: Option[org.llm4s.agent.graph.toolloop.TurnOutcome] = Some(
      org.llm4s.agent.graph.toolloop.TurnOutcome.Completed
    )
  ): Checkpoint =
    import org.llm4s.agent.graph.toolloop.{ LoopKeys, TurnState }
    val stored = messages.toVector.zipWithIndex.map((m, i) => StoredMessage(s"m$i", m))
    val turn = VersionedJson(
      LoopKeys.turn.stateVersion.current,
      upickle.default.writeJs(TurnState(1, outcome))(using LoopKeys.turn.stateCodec)
    )
    val state = Map("messages" -> VersionedJson(2, upickle.default.writeJs(stored)), LoopKeys.turn.id.value -> turn)
    val snapshot =
      GraphSnapshot("g", "1", "f", 1, state, Vector.empty, Vector.empty, Vector.empty, Vector.empty, false)
    Checkpoint(1, "c1", None, Thread.value, Llm4sRun.value, CheckpointStatus.Completed, Instant.EPOCH, snapshot)

  def json(events: Vector[AguiEvent]): Vector[ujson.Obj] = events.map(_.toJson)

  def types(events: Vector[AguiEvent]): Vector[String] = events.map(_.eventType)

/**
 * AG-UI's published 1.0 JSON Schema (draft 2020-12), copied unchanged from the AG-UI repository at tag
 * `release/2026-12-03`: https://github.com/ag-ui-protocol/ag-ui/blob/release/2026-12-03/docs/spec/1.0/schema.json
 * (`$id` `https://ag-ui.com/spec/1.0/schema.json`; the same bytes as at `release/2026-12-01`, which the design read).
 * Its root is `#/$defs/Event`, any AG-UI event. Updating it is a deliberate change: copy the new release's file
 * under its tag's name and point this at it.
 */
object AguiSchema:

  val Resource: String = "/agui/schema-1.0-release-2026-12-03.json"

  private lazy val schema =
    val text = scala.io.Source.fromInputStream(getClass.getResourceAsStream(Resource), "UTF-8").mkString
    SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(text, InputFormat.JSON)

  /** The schema's complaints about `event`'s JSON; empty when it is a valid AG-UI event. */
  def errors(event: ujson.Value): List[String] =
    schema.validate(ujson.write(event), InputFormat.JSON).asScala.toList.map(_.toString)
