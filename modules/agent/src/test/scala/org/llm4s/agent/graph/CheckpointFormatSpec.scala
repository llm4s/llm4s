package org.llm4s.agent.graph

import org.llm4s.agent.AgentId
import org.llm4s.agent.delegation.DelegationKeys
import org.llm4s.agent.graph.GraphTestSupport.*
import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

class CheckpointFormatSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private val renameField: ujson.Value => Result[ujson.Value] = json => Right(ujson.Obj("name" -> json("label")))
  private val wrap: ujson.Value => Result[ujson.Value]        = json => Right(ujson.Arr(json))

  "SchemaVersion" should "migrate one step at a time up to the current version" in {
    val v3 = SchemaVersion(3)(1 -> renameField, 2 -> wrap)
    v3.upgrade(1, ujson.Obj("label" -> "x")).value shouldBe ujson.Arr(ujson.Obj("name" -> "x"))
    v3.upgrade(2, ujson.Obj("name" -> "y")).value shouldBe ujson.Arr(ujson.Obj("name" -> "y"))
    v3.upgrade(3, ujson.Str("as-is")).value shouldBe ujson.Str("as-is")
  }

  it should "refuse newer, invalid and unmigratable versions" in {
    val v3 = SchemaVersion(3)(2 -> wrap)
    v3.upgrade(4, ujson.Null).left.value.message should include("version 4 cannot be read by a codec at version 3")
    v3.upgrade(0, ujson.Null).left.value.message should include("version 0 cannot be read")
    v3.upgrade(1, ujson.Null).left.value.message should include("no migration from version 1 to 2")
  }

  "A restore" should "migrate state values and pending inputs written by older codecs" in {
    final case class Item(name: String) derives upickle.default.ReadWriter
    val items = StateKey
      .appending[Item]("items")
      .withStateVersion(SchemaVersion(2)(1 -> { json =>
        Right(ujson.Arr.from(json.arr.map(old => ujson.Obj("name" -> old("label")))))
      }))
    val b = GraphBuilder("migrating", "v1")
    val sink = b.node[Item]("sink", writes = Set(items), inputVersion = SchemaVersion(2)(1 -> renameField)) {
      (item, _, _) => continue(Command.empty.update(items, item))
    }
    val graph = b.compile(sink)(_.get(items)).value

    val written = GraphSnapshot(
      graph.id,
      graph.version,
      graph.fingerprint,
      superstep = 3,
      state = Map("items" -> VersionedJson(1, ujson.Arr(ujson.Obj("label" -> "old")))),
      frontier = Vector(
        GraphSnapshot
          .PendingTask("3.0", "sink", VersionedJson(1, ujson.Obj("label" -> "pending")), None, None, None, None)
      ),
      staticJoins = Vector.empty,
      dynamicJoins = Vector.empty,
      parked = Vector.empty,
      paused = false
    )
    drive(graph, graph.restore(written).value).completed._2 shouldBe Vector(Item("old"), Item("pending"))

    val resnapshot = graph.snapshot(graph.restore(written).value).value
    resnapshot.state("items").version shouldBe 2
    resnapshot.frontier.head.input shouldBe VersionedJson(2, ujson.Obj("name" -> "pending"))
  }

  "Checkpoint" should "round-trip through JSON" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val checkpoint = Checkpoint(
      Checkpoint.CurrentFormat,
      "run-1/1",
      Some("run-0/4"),
      "thread",
      "run-1",
      CheckpointStatus.Running,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value
    )
    Checkpoint.fromJson(Checkpoint.toJson(checkpoint)).value shouldBe checkpoint
  }

  it should "restore a pre-B2 format-10 background checkpoint without a collection key" in {
    val builder = GraphBuilder("background-collection-format", "v1")
    val start = builder.node[Unit]("start", writes = Set(DelegationKeys.collected)) { (_, _, _) =>
      continue(Command.empty)
    }
    val graph = builder.compile(start)(_ => Right(())).value
    val origin = RunOrigin(
      ThreadId("legacy-parent"),
      IdempotencyKey("legacy-call"),
      AgentId.unsafe("researcher"),
      Instant.parse("2026-12-01T00:00:00Z"),
      1,
      None,
      Some(AgentId.unsafe("lead"))
    )
    val old = Checkpoint(
      Checkpoint.CurrentFormat,
      "legacy-run/1",
      None,
      "legacy-parent/~task/researcher/0123456789abcdef01234567",
      "legacy-run",
      CheckpointStatus.Completed,
      Instant.parse("2026-12-01T00:00:01Z"),
      graph.snapshot(graph.start(())).value,
      origin = Some(origin),
      outcome = Some(RunOutcome.Answered)
    )
    val oldJson = Checkpoint.toJson(old)
    oldJson("formatVersion").num shouldBe 10
    oldJson("snapshot")("state").obj.keySet should not contain DelegationKeys.collected.id.value
    old.snapshot.state.contains(DelegationKeys.collected.id.value) shouldBe false

    val restoredCheckpoint = Checkpoint.fromJson(oldJson).value
    val restored           = graph.restoreStored(restoredCheckpoint).value
    restored.state.get(DelegationKeys.collected).value shouldBe None
    restoredCheckpoint.runId shouldBe "legacy-run"
    restoredCheckpoint.outcome shouldBe Some(RunOutcome.Answered)
    restoredCheckpoint.origin shouldBe Some(origin)

    val marked = graph
      .edit(restored, StateUpdate.update(DelegationKeys.collected, Some(IdempotencyKey("collector"))), None)
      .value
    val markedSnapshot = graph.snapshot(marked).value
    markedSnapshot.state(DelegationKeys.collected.id.value).value shouldBe ujson.Str("collector")
    val markedCheckpoint = Checkpoint.fromJson(Checkpoint.toJson(old.withSnapshot(markedSnapshot))).value
    graph.restoreStored(markedCheckpoint).value.state.get(DelegationKeys.collected).value shouldBe Some(
      IdempotencyKey("collector")
    )

    val oldBuilder = GraphBuilder("background-collection-format", "v1")
    val oldStart   = oldBuilder.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val oldGraph   = oldBuilder.compile(oldStart)(_ => Right(())).value
    oldGraph.restoreStored(markedCheckpoint).left.value.message should include(DelegationKeys.collected.id.value)
  }

  it should "set its parent from an id or an Option" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val checkpoint = Checkpoint(
      Checkpoint.CurrentFormat,
      "run-1/1",
      None,
      "thread",
      "run-1",
      CheckpointStatus.Running,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value
    )
    checkpoint.withParent("run-0/4").parent shouldBe Some("run-0/4")
    checkpoint.withParent("run-0/4").withParent(None).parent shouldBe None
  }

  it should "migrate a format-1 checkpoint, written before suspension existed" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val formatOne = ujson.Obj(
      "formatVersion" -> 1,
      "id"            -> "run-1/1",
      "parent"        -> upickle.default.writeJs(Option.empty[String]),
      "threadId"      -> "thread",
      "runId"         -> "run-1",
      "status"        -> upickle.default.writeJs[CheckpointStatus](CheckpointStatus.Running),
      "createdAt"     -> "2026-10-02T12:00:00Z",
      "snapshot" -> ujson.Obj(
        "graphId"      -> graph.id,
        "graphVersion" -> graph.version,
        "fingerprint"  -> graph.fingerprint,
        "superstep"    -> 0,
        "state"        -> ujson.Obj(),
        "frontier" -> ujson.Arr(
          ujson.Obj(
            "taskId"     -> "0.0",
            "nodeId"     -> "start",
            "input"      -> upickle.default.writeJs(VersionedJson(1, ujson.Null)),
            "joinId"     -> upickle.default.writeJs(Option.empty[String]),
            "fanOutTask" -> upickle.default.writeJs(Option.empty[String])
          )
        ),
        "staticJoins"  -> ujson.Arr(),
        "dynamicJoins" -> ujson.Arr()
      )
    )
    val migrated = Checkpoint.fromJson(formatOne).value
    migrated.formatVersion shouldBe Checkpoint.CurrentFormat
    migrated.tenantId shouldBe None
    migrated.snapshot.parked shouldBe empty
    migrated.snapshot.paused shouldBe false
    drive(graph, graph.restore(migrated.snapshot).value).completed
  }

  it should "migrate a format-2 checkpoint, written before tenants existed" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val current = Checkpoint(
      2,
      "run-1/1",
      None,
      "thread",
      "run-1",
      CheckpointStatus.Running,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value
    )
    val formatTwo = ujson.copy(Checkpoint.toJson(current))
    formatTwo.obj.remove("tenantId")
    val migrated = Checkpoint.fromJson(formatTwo).value
    migrated.formatVersion shouldBe Checkpoint.CurrentFormat
    migrated.tenantId shouldBe None
    migrated shouldBe current.withFormatVersion(Checkpoint.CurrentFormat)
  }

  it should "migrate a format-3 checkpoint, written before the Failed status existed" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val current = Checkpoint(
      3,
      "run-1/1",
      None,
      "thread",
      "run-1",
      CheckpointStatus.Completed,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value
    )
    val migrated = Checkpoint.fromJson(Checkpoint.toJson(current)).value
    migrated shouldBe current.withFormatVersion(Checkpoint.CurrentFormat)
  }

  it should "migrate a format-4 checkpoint, written before claims, as fenced by no token" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val current = Checkpoint(
      4,
      "run-1/1",
      None,
      "thread",
      "run-1",
      CheckpointStatus.Failed,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value,
      Some("tenant")
    )
    val formatFour = ujson.copy(Checkpoint.toJson(current))
    formatFour.obj.remove("fencingToken")
    val migrated = Checkpoint.fromJson(formatFour).value
    migrated.fencingToken shouldBe None
    migrated shouldBe current.withFormatVersion(Checkpoint.CurrentFormat)
    // and through 5 -> 6, as not held at a breakpoint
    migrated.snapshot.frontier.head.passedBefore shouldBe false
    migrated.snapshot.frontier.head.replay shouldBe None
  }

  it should "round-trip the token of the claim that wrote it" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val fenced = Checkpoint(
      Checkpoint.CurrentFormat,
      "run-1/1",
      None,
      "thread",
      "run-1",
      CheckpointStatus.Running,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value
    ).withFencingToken(FencingToken(42L))
    Checkpoint.toJson(fenced)("fencingToken") shouldBe upickle.default.writeJs(Option(42L))
    Checkpoint.fromJson(Checkpoint.toJson(fenced)).value shouldBe fenced
  }

  it should "migrate a format-5 checkpoint, written before static breakpoints existed" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val current = Checkpoint(
      5,
      "run-1/1",
      None,
      "thread",
      "run-1",
      CheckpointStatus.Running,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value
    ).withFencingToken(FencingToken(7L))
    // a format-5 pending task has none of the breakpoint fields: they read as not passed and not replayed
    val written = Checkpoint.toJson(current)
    written("snapshot")("frontier")(0).obj.keySet should contain noneOf ("passedBefore", "replay")
    val migrated = Checkpoint.fromJson(written).value
    migrated shouldBe current.withFormatVersion(Checkpoint.CurrentFormat)
    migrated.fencingToken shouldBe Some(FencingToken(7L))
    migrated.snapshot.frontier.head.passedBefore shouldBe false
    migrated.snapshot.frontier.head.replay shouldBe None
    Checkpoint.CurrentFormat shouldBe 10
  }

  it should "read a format-6 checkpoint, written before task lineages, with every task of an empty lineage" in {
    val b   = GraphBuilder("g", "v1")
    val n   = b.node[Unit]("n")((_, _, _) => NodeResult.Continue(Command.empty))
    val g   = b.compile(n)(_ => Right(())).value
    val now = g.snapshot(g.start(())).value
    val json = Checkpoint.toJson(
      Checkpoint(Checkpoint.CurrentFormat, "c", None, "t", "r", CheckpointStatus.Running, Instant.EPOCH, now)
    )
    json("formatVersion") = 6
    json("snapshot")("frontier").arr.foreach(t => t.obj.remove("lineage"): Unit)
    val read = Checkpoint.fromJson(json).value
    read.formatVersion shouldBe Checkpoint.CurrentFormat
    read.snapshot.frontier.map(_.lineage) shouldBe Vector("")
    val restored = g.restore(read.snapshot).value
    restored.frontier.map(_.lineage) shouldBe Vector(Task.Unstamped)
    // format 6 never shipped, so its task is stamped like one of a fresh run: a root lineage of the claim
    restored.stampedBy(3L).frontier.map(_.lineage) shouldBe Vector(Task.rootLineage(3L, TaskId("0.0")))
  }

  it should "give a continuation or question saved without its identity one of its stored encoding" in {
    val b      = GraphBuilder("g", "v1")
    val review = b.declareResume[String, String]("review")
    b.implement(review.node)((_, _, _) => NodeResult.Continue(Command.empty))
    val act = b.node[Unit]("act")((_, _, _) => NodeResult.Suspend(StateUpdate.empty, "ok?", review))
    val g   = b.compile(act)(_ => Right(())).value
    val parked = g.step(ThreadId("t"), g.start(()), RunConfig()) match
      case Step.Next(next) => next
      case other           => fail(s"did not step: $other")
    val saved = g.snapshot(parked).value
    saved.parked.head.questionDigest shouldBe defined
    val question = saved.parked.head.question
    g.restore(saved.withParked(saved.parked.map(_.withQuestionDigest(None)))).value.parked.head.questionDigest shouldBe
      Some(CompiledGraph.questionDigest(Some(question)))
    val resumed = g.resume(parked, Map(InterruptId("0.0") -> review.answer("yes"))).value
    val pending = g.snapshot(resumed).value
    pending.frontier.head.resumeDigest shouldBe resumed.frontier.head.resumeDigest
    pending.frontier.head.resumeDigest shouldBe defined
    g.restore(pending.withFrontier(pending.frontier.map(_.withResumeDigest(None))))
      .value
      .frontier
      .head
      .resumeDigest shouldBe Some(CompiledGraph.storedDigest(pending.frontier.head.input))
  }

  it should "round-trip the terminal Failed status" in {
    val b     = GraphBuilder("g", "v1")
    val start = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val failed = Checkpoint(
      Checkpoint.CurrentFormat,
      "run-1/2",
      Some("run-1/1"),
      "thread",
      "run-1",
      CheckpointStatus.Failed,
      Instant.parse("2026-10-02T12:00:00Z"),
      graph.snapshot(graph.start(())).value
    )
    Checkpoint.toJson(failed)("status") shouldBe upickle.default.writeJs[CheckpointStatus](CheckpointStatus.Failed)
    Checkpoint.fromJson(Checkpoint.toJson(failed)).value shouldBe failed
  }

  it should "refuse a format it does not know" in {
    val newer = ujson.Obj("formatVersion" -> 11, "id" -> "x")
    Checkpoint.fromJson(newer).left.value shouldBe GraphError.UnsupportedCheckpointFormat(11, Checkpoint.CurrentFormat)
    Checkpoint.fromJson(ujson.Obj("id" -> "x")).left.value shouldBe
      GraphError.UnsupportedCheckpointFormat(0, Checkpoint.CurrentFormat)
  }

  "A pending write" should "encode a command as data and rebind it to the graph" in {
    val b      = GraphBuilder("writes", "v1")
    val log    = StateKey.appending[String]("log")
    val count  = StateKey.replace[Int]("count", 0)
    val worker = b.node[String]("worker")((_, _, _) => continue(Command.empty))
    val unit   = b.node[Unit]("unit")((_, _, _) => continue(Command.empty))
    val join   = b.dynamicJoin("j", unit)
    val start  = b.node[Unit]("start", writes = Set(log, count))((_, _, _) => continue(Command.empty))
    val graph  = b.compile(start)(_ => Right(())).value

    val command = Command.empty
      .update(log, "a")
      .remove(count)
      .update(count, 2)
      .goto(unit)
      .send(worker, "w")
      .fanOut(join, worker, Vector("x", "y"))
    val task  = Task(TaskId("0.0"), start.id, (), None)
    val write = graph.encodeWrite("cp", task, TaskResult.Done(command)).value
    upickle.default.read[PendingWrite](upickle.default.write(write)) shouldBe write
    graph.decodeWrite(write).value match {
      case TaskResult.Done(decoded) =>
        decoded.routes shouldBe command.routes
        decoded.update.operations shouldBe command.update.operations
      case other => fail(other.toString)
    }
  }

  it should "report keys, nodes, joins and payloads the graph does not know" in {
    val b                            = GraphBuilder("writes", "v1")
    val start                        = b.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val graph                        = b.compile(start)(_ => Right(())).value
    def problem(write: PendingWrite) = graph.decodeWrite(write).left.value.message
    val base                         = PendingWrite("cp", "0.0", "start", Vector.empty, Vector.empty)

    problem(base.withOperations(Vector(EncodedOperation.Remove("ghost")))) should include(
      "unknown state key 'ghost'"
    )
    problem(base.withRoutes(Vector(EncodedRoute.Goto("ghost")))) should include("unknown node 'ghost'")
    problem(base.withRoutes(Vector(EncodedRoute.FanOut("ghost", "start", Vector.empty)))) should
      include("unknown dynamic join 'ghost'")
    problem(base.withRoutes(Vector(EncodedRoute.Send("start", VersionedJson(1, ujson.Arr(1)))))) should
      include("input for 'start' does not decode")
  }

  it should "report an update its key cannot decode" in {
    val b     = GraphBuilder("writes", "v1")
    val count = StateKey.replace[Int]("count", 0)
    val start = b.node[Unit]("start", writes = Set(count))((_, _, _) => continue(Command.empty))
    val graph = b.compile(start)(_ => Right(())).value
    val write = PendingWrite(
      "cp",
      "0.0",
      "start",
      Vector(EncodedOperation.Update("count", VersionedJson(1, ujson.Str("nope")))),
      Vector.empty
    )
    graph.decodeWrite(write).left.value.message should include("update to 'count' does not decode")
  }

  "EventRecord" should "round-trip through JSON" in {
    val record = EventRecord(
      "thread",
      7L,
      "run",
      FencingToken(3L),
      Some("run/1"),
      Some("1.0"),
      Some("worker"),
      Instant.parse("2026-10-02T12:00:00Z"),
      RunEvent.Custom("progress", 1, ujson.Obj("done" -> 3))
    )
    upickle.default.read[EventRecord](upickle.default.write(record)) shouldBe record
  }

  it should "read a record written before tokens were recorded as FencingToken(0), which no store issues (#1918)" in {
    val json =
      """{"threadId":"t","seq":1,"runId":"r","checkpointId":null,"taskId":null,"nodeId":null,""" +
        """"timestamp":"2026-10-02T12:00:00Z","event":{"$type":"TaskCompleted"}}"""
    val record = upickle.default.read[EventRecord](json)
    record.token shouldBe FencingToken(0L)
    record.event shouldBe RunEvent.TaskCompleted
  }
}
