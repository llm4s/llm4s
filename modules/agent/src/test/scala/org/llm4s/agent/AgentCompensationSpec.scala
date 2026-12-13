package org.llm4s.agent

import org.llm4s.agent.AgentFixture._
import org.llm4s.agent.SpecTools.{ Text, call, calling }
import org.llm4s.agent.graph._
import org.llm4s.agent.graph.middleware.{
  AgentMiddleware,
  ApprovalMiddleware,
  BoundaryResult,
  GuardrailMiddleware,
  GuardrailUnavailable,
  MiddlewareId,
  ModelContext
}
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolCompensation, ToolContent, ToolOutcome }
import org.llm4s.agent.graph.toolloop.{ CompensationRecord, CompensationStatus }
import org.llm4s.agent.guardrails.{ InputGuardrail, OutputGuardrail }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model._
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.toolapi.{ IdempotencyKey, Schema, ToolBuilder, ToolFunction, ToolHints }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._

/**
 * Compensating tool actions (#2454): a tool declares how to undo a successful call; the loop records each such call
 * with its commit, and `Agent.compensate` undoes the thread's latest turn, newest call first, recording each outcome
 * in the thread so nothing is undone twice.
 */
class AgentCompensationSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  /** What a compensation saw: the call's arguments' text, its result, its key and the undo's key. */
  final private case class Undo(text: String, result: ujson.Value, callKey: IdempotencyKey, undoKey: IdempotencyKey)

  private val noSecrets: OutputGuardrail = new OutputGuardrail {
    val name: String = "NoSecrets"
    def validate(value: String): Result[String] =
      if (value.contains("secret")) Left(ValidationError.invalid("output", "response must not contain secrets"))
      else Right(value)
  }

  /**
   * A `book` tool that returns `booked:<text>` and records the key it ran with, whose compensation records what it was
   * given and returns `undo(text)`.
   */
  private def booking(
    undone: ConcurrentLinkedQueue[Undo],
    ranWith: ConcurrentLinkedQueue[IdempotencyKey] = new ConcurrentLinkedQueue(),
    undo: Text => Result[Unit] = _ => Right(())
  ): AgentTool[Text] =
    AgentTool(
      SpecTools
        .spec("book")
        .withCompensation { (args, c) =>
          undone.add(Undo(args.text, c.result, c.call.idempotencyKey, c.idempotencyKey))
          undo(args)
        }
    ) { (args, context) =>
      ranWith.add(context.idempotencyKey)
      ToolOutcome.success(ToolContent.Json(ujson.Str(s"booked:${args.text}")))
    }

  private def agentWith(client: ScriptedLLMClient, store: Checkpointer, tools: AgentTool[?]*): Agent =
    built(
      Agent
        .builder("assistant", client)
        .withToolSet(SpecTools.set(tools*))
        .withMiddleware(new GuardrailMiddleware(Nil, Seq(noSecrets)))
        .withRuntime(new GraphRuntime(store))
    )

  /** Books `a` then `b`, one call per model step, then answers with a secret, which the output guardrail blocks. */
  private def bookingTwiceThenBlocked: ScriptedLLMClient =
    ScriptedLLMClient.of(
      calling(call("c1", "book", "a")),
      calling(call("c2", "book", "b")),
      CompletionFixture.simple("the secret is out")
    )

  private def statuses(records: Vector[CompensationRecord]): Vector[(String, CompensationStatus)] =
    records.map(r => r.toolCallId.asString -> r.status)

  "Agent.compensate" should "undo a blocked turn's calls newest first, with each call's result and a key derived from its own" in {
    val undone  = new ConcurrentLinkedQueue[Undo]()
    val ranWith = new ConcurrentLinkedQueue[IdempotencyKey]()
    val agent   = agentWith(bookingTwiceThenBlocked, new InMemoryCheckpointer, booking(undone, ranWith))
    val thread  = ThreadId("blocked")

    agent.run(thread, "book two").value.status shouldBe a[AgentStatus.Blocked]

    val records = agent.compensate(thread).fold(e => fail(e.message), identity)
    statuses(records) shouldBe Vector("c1" -> CompensationStatus.Compensated, "c2" -> CompensationStatus.Compensated)
    records.map(_.tool).distinct shouldBe Vector("book")
    records.map(_.agent).distinct shouldBe Vector(AgentId.unsafe("assistant"))
    records.map(_.arguments) shouldBe Vector(ujson.Obj("text" -> "a"), ujson.Obj("text" -> "b"))

    val keys = ranWith.asScala.toVector
    undone.asScala.toVector shouldBe Vector(
      Undo("b", ujson.Str("booked:b"), keys(1), ToolCompensation.keyOf(keys(1))),
      Undo("a", ujson.Str("booked:a"), keys(0), ToolCompensation.keyOf(keys(0)))
    )
  }

  it should "record each outcome in the thread, so a second call undoes nothing again" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val store  = new InMemoryCheckpointer
    val agent  = agentWith(bookingTwiceThenBlocked, store, booking(undone))
    val thread = ThreadId("once")
    agent.run(thread, "book two").value.status shouldBe a[AgentStatus.Blocked]

    agent.compensate(thread).map(statuses).map(_.map(_._2).distinct) shouldBe Right(
      Vector(CompensationStatus.Compensated)
    )
    agent.compensate(thread).map(_.size) shouldBe Right(2)
    undone.size shouldBe 2

    // every outcome was committed as a state update of its own, recorded with its event
    val updates = store.eventsAfter(thread, 0L, 100).fold(e => fail(e.message), identity).collect {
      case e if e.event.isInstanceOf[RunEvent.StateUpdated] => e
    }
    updates should have size 2
  }

  it should "stop at a failed compensation, record it, leave the earlier calls standing, and run it again next time" in {
    val undone  = new ConcurrentLinkedQueue[Undo]()
    val refuses = new AtomicInteger(1)
    val agent = agentWith(
      bookingTwiceThenBlocked,
      new InMemoryCheckpointer,
      booking(
        undone,
        undo = args =>
          if (args.text == "b" && refuses.getAndDecrement() > 0) Left(ValidationError("undo", "backend down"))
          else Right(())
      )
    )
    val thread = ThreadId("failing")
    agent.run(thread, "book two").value.status shouldBe a[AgentStatus.Blocked]

    val first = agent.compensate(thread).fold(e => fail(e.message), identity)
    first.map(_.status) match {
      case Vector(CompensationStatus.Pending, CompensationStatus.Failed(message)) =>
        message should include("backend down")
      case other => fail(s"unexpected statuses $other")
    }
    undone.asScala.map(_.text).toVector shouldBe Vector("b")

    statuses(agent.compensate(thread).fold(e => fail(e.message), identity)) shouldBe Vector(
      "c1" -> CompensationStatus.Compensated,
      "c2" -> CompensationStatus.Compensated
    )
    undone.asScala.map(_.text).toVector shouldBe Vector("b", "b", "a")
  }

  it should "record a compensation that throws as failed" in {
    val agent = agentWith(
      ScriptedLLMClient.of(calling(call("c1", "book", "a")), CompletionFixture.simple("a secret")),
      new InMemoryCheckpointer,
      booking(new ConcurrentLinkedQueue(), undo = _ => throw new IllegalStateException("boom"))
    )
    val thread = ThreadId("throws")
    agent.run(thread, "book").value.status shouldBe a[AgentStatus.Blocked]

    agent.compensate(thread).map(_.map(_.status)) match {
      case Right(Vector(CompensationStatus.Failed(message))) => message should include("boom")
      case other                                             => fail(s"unexpected $other")
    }
  }

  it should "survive the runtime that started it: another over the same store finishes the pass, undoing nothing twice" in {
    val store   = new InMemoryCheckpointer
    val undone  = new ConcurrentLinkedQueue[Undo]()
    val refuses = new AtomicInteger(1)
    val first = agentWith(
      bookingTwiceThenBlocked,
      store,
      booking(
        undone,
        undo = args =>
          if (args.text == "a" && refuses.getAndDecrement() > 0) Left(ValidationError("undo", "lost")) else Right(())
      )
    )
    val thread = ThreadId("handed-over")
    first.run(thread, "book two").value.status shouldBe a[AgentStatus.Blocked]
    first.compensate(thread).map(_.map(_.status).last) shouldBe Right(CompensationStatus.Compensated)

    // a second process, over the same store, with the same tools
    val second = agentWith(ScriptedLLMClient.of(), store, booking(undone))
    statuses(second.compensate(thread).fold(e => fail(e.message), identity)).map(_._2).distinct shouldBe Vector(
      CompensationStatus.Compensated
    )
    undone.asScala.map(_.text).toVector shouldBe Vector("b", "a", "a")
  }

  it should "refuse a thread with an incomplete run until it is abandoned, then undo only the calls that committed" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val flaky  = SpecTools.tool("flaky")((_, _) => ToolOutcome.Fatal(ValidationError("flaky", "backend down")))
    val client = ScriptedLLMClient.of(calling(call("c1", "book", "a")), calling(call("x1", "flaky")))
    val agent  = agentWith(client, new InMemoryCheckpointer, booking(undone), flaky)
    val thread = ThreadId("failed-run")
    agent.run(thread, "go").isLeft shouldBe true

    agent.compensate(thread) match {
      case Left(refused: ValidationError) => refused.message should include("abandon")
      case other                          => fail(s"expected a refusal, got $other")
    }
    undone shouldBe empty

    agent.abandon(thread) shouldBe Right(())
    statuses(agent.compensate(thread).fold(e => fail(e.message), identity)) shouldBe Vector(
      "c1" -> CompensationStatus.Compensated
    )
    undone.asScala.map(_.text).toVector shouldBe Vector("a")
  }

  it should "refuse a suspended thread and one that does not exist" in {
    val agent = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "book", "a"))))
        .withToolSet(SpecTools.set(booking(new ConcurrentLinkedQueue())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review")))
    )
    val parked = agent.run("book").value
    agent.compensate(parked.threadId) match {
      case Left(_: GraphError.PendingInterrupts) => succeed
      case other                                 => fail(s"expected PendingInterrupts, got $other")
    }
    agent.compensate(ThreadId("unknown")) shouldBe Left(GraphError.NothingToRecover("unknown"))
  }

  it should "hold only the latest turn's calls: a new turn clears the records" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val client = ScriptedLLMClient.of(
      calling(call("c1", "book", "a")),
      CompletionFixture.simple("booked"),
      CompletionFixture.simple("nothing to book")
    )
    val agent  = agentWith(client, new InMemoryCheckpointer, booking(undone))
    val thread = ThreadId("next-turn")
    agent.run(thread, "book").value.answer shouldBe Some("booked")
    agent.run(thread, "anything else?").value.answer shouldBe Some("nothing to book")

    agent.compensate(thread) shouldBe Right(Vector.empty)
    undone shouldBe empty
  }

  /** Turn 1 books `a` and completes; whatever turn 2 does, the model is not called for it. */
  private def bookedThenRefused(
    undone: ConcurrentLinkedQueue[Undo],
    configure: AgentBuilder => AgentBuilder
  ): Agent =
    built(
      configure(
        Agent
          .builder(
            "assistant",
            ScriptedLLMClient.of(calling(call("c1", "book", "a")), CompletionFixture.simple("booked"))
          )
          .withToolSet(SpecTools.set(booking(undone)))
          .withRuntime(new GraphRuntime(new InMemoryCheckpointer))
      )
    )

  // #3523 review: a turn refused at its input used to leave the turn before it in the journal, so compensating the
  // refused turn - the guide's own pattern for `AgentStatus.Blocked` - undid a completed turn's calls.
  it should "undo nothing of a completed turn after the next turn is blocked by an input guardrail at admission" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val noCards: InputGuardrail = new InputGuardrail {
      val name: String = "NoCards"
      def validate(value: String): Result[String] =
        if (value.contains("card")) Left(ValidationError.invalid("input", "holds a card number")) else Right(value)
    }
    val agent  = bookedThenRefused(undone, _.withInputGuardrails(noCards))
    val thread = ThreadId("blocked-at-admission")
    agent.run(thread, "book").value.answer shouldBe Some("booked")

    agent.run(thread, "my card is 4111").value.status shouldBe a[AgentStatus.Blocked]

    agent.compensate(thread) shouldBe Right(Vector.empty)
    undone shouldBe empty
  }

  it should "undo nothing of a completed turn after a beforeAgent hook blocks the next turn" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val gate = new AgentMiddleware {
      val id: MiddlewareId = MiddlewareId("gate")
      override def beforeAgent(input: String, context: ModelContext): Result[BoundaryResult] =
        if (input.contains("card")) block("holds a card number") else Right(BoundaryResult(input))
    }
    val agent  = bookedThenRefused(undone, _.withMiddleware(gate))
    val thread = ThreadId("blocked-before-agent")
    agent.run(thread, "book").value.answer shouldBe Some("booked")

    agent.run(thread, "my card is 4111").value.status shouldBe a[AgentStatus.Blocked]

    agent.compensate(thread) shouldBe Right(Vector.empty)
    undone shouldBe empty
  }

  it should "undo nothing of a completed turn after a beforeAgent hook blanks the next turn's query" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val blanking = new AgentMiddleware {
      val id: MiddlewareId = MiddlewareId("blanking")
      override def beforeAgent(input: String, context: ModelContext): Result[BoundaryResult] =
        Right(BoundaryResult(if (input.contains("card")) " " else input))
    }
    val agent  = bookedThenRefused(undone, _.withMiddleware(blanking))
    val thread = ThreadId("blank-before-agent")
    agent.run(thread, "book").value.answer shouldBe Some("booked")

    // not a guardrail's block, so the caller's `Left`; the turn is refused all the same, and the thread is at rest
    agent.run(thread, "my card is 4111").left.map(_.message).left.getOrElse("") should include("blank query")

    agent.compensate(thread) shouldBe Right(Vector.empty)
    undone shouldBe empty
  }

  // #3523 review: a run that fails at its input commits nothing, so only its abandon can clear the turn before's
  // records; without that, the guide's abandon-then-compensate undid a completed turn.
  it should "undo nothing of a completed turn after the next turn fails at its input and is abandoned" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val down = new AgentMiddleware {
      val id: MiddlewareId = MiddlewareId("down")
      override def beforeAgent(input: String, context: ModelContext): Result[BoundaryResult] =
        if (input.contains("card")) Left(GuardrailUnavailable("cards", ValidationError("cards", "judge is down")))
        else Right(BoundaryResult(input))
    }
    val agent  = bookedThenRefused(undone, _.withMiddleware(down))
    val thread = ThreadId("failed-at-input")
    agent.run(thread, "book").value.answer shouldBe Some("booked")

    agent.run(thread, "my card is 4111").isLeft shouldBe true

    agent.abandon(thread) shouldBe Right(())
    agent.compensate(thread) shouldBe Right(Vector.empty)
    undone shouldBe empty
  }

  // #3523 review: the journal of a thread outlives the tool that wrote it
  it should "answer a record whose tool is gone, or no longer declares a compensation, Failed" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val store  = new InMemoryCheckpointer
    val client = ScriptedLLMClient.of(calling(call("c1", "book", "a")), CompletionFixture.simple("booked"))
    // another compensating tool keeps the journal in the graph
    val refund = AgentTool(SpecTools.spec("refund").withCompensation((_, _) => Right(())))((_, _) =>
      ToolOutcome.success(ToolContent.Json(ujson.Str("refunded")))
    )
    val thread = ThreadId("tool-gone")
    agentWith(client, store, booking(undone)).run(thread, "book").value.answer shouldBe Some("booked")

    def failure(tools: AgentTool[?]*): String =
      agentWith(ScriptedLLMClient.of(), store, tools*)
        .compensate(thread)
        .fold(e => fail(e.message), identity)
        .map(_.status) match {
        case Vector(CompensationStatus.Failed(message)) => message
        case other                                      => fail(s"unexpected statuses $other")
      }
    failure(refund) should include("has no tool 'book'")
    val plainBook = SpecTools.tool("book")((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("ok"))))
    failure(refund, plainBook) should include("no longer declares a compensation")
    undone shouldBe empty

    // and the tool back, the failed record runs
    statuses(
      agentWith(ScriptedLLMClient.of(), store, booking(undone)).compensate(thread).fold(e => fail(e.message), identity)
    ) shouldBe Vector("c1" -> CompensationStatus.Compensated)
  }

  // The journal is a key of the graph only while a tool of the family declares a compensation, and a snapshot that
  // holds a value for a key its graph lacks does not restore: pinned, since the guide says so.
  it should "be refused, as a turn is, by an agent with no compensating tool on a thread that holds a journal" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val store  = new InMemoryCheckpointer
    val thread = ThreadId("continued-without")
    agentWith(
      ScriptedLLMClient.of(calling(call("c1", "book", "a")), CompletionFixture.simple("booked")),
      store,
      booking(undone)
    ).run(thread, "book").value.answer shouldBe Some("booked")

    val without = built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(CompletionFixture.simple("without the tool")))
        .withRuntime(new GraphRuntime(store))
    )
    val refusal = "state key 'compensations' was removed from this graph"
    without.run(thread, "anything else?").left.map(_.message).left.getOrElse("") should include(refusal)
    without.compensate(thread).left.map(_.message).left.getOrElse("") should include(refusal)
    undone shouldBe empty

    // an agent that still has a compensating tool continues the thread, and its turn clears the records
    val again = agentWith(ScriptedLLMClient.of(CompletionFixture.simple("still here")), store, booking(undone))
    again.run(thread, "anything else?").value.answer shouldBe Some("still here")
    again.compensate(thread) shouldBe Right(Vector.empty)
    undone shouldBe empty

    // the clearing turn removed the key, so the thread now restores into the agent without the tool
    without.run(thread, "and now?").value.answer shouldBe Some("without the tool")
  }

  it should "undo a completed turn when the caller asks, and not record a tool without a compensation" in {
    val undone = new ConcurrentLinkedQueue[Undo]()
    val plain  = SpecTools.tool("plain")((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("ok"))))
    val client =
      ScriptedLLMClient.of(calling(call("c1", "book", "a"), call("p1", "plain")), CompletionFixture.simple("done"))
    val agent  = agentWith(client, new InMemoryCheckpointer, booking(undone), plain)
    val thread = ThreadId("completed")
    agent.run(thread, "go").value.answer shouldBe Some("done")

    statuses(agent.compensate(thread).fold(e => fail(e.message), identity)) shouldBe Vector(
      "c1" -> CompensationStatus.Compensated
    )
  }

  it should "record nothing for a call that failed" in {
    val agent = agentWith(
      ScriptedLLMClient.of(calling(call("c1", "book")), CompletionFixture.simple("a secret")),
      new InMemoryCheckpointer,
      AgentTool(SpecTools.spec("book").withCompensation((_, _) => Right(())))((_, _) => ToolOutcome.Error("sold out"))
    )
    val thread = ThreadId("errored")
    agent.run(thread, "book").value.status shouldBe a[AgentStatus.Blocked]
    agent.compensate(thread) shouldBe Right(Vector.empty)
  }

  it should "carry a fork's records, so the fork's undo sends the source call's key" in {
    val undone  = new ConcurrentLinkedQueue[Undo]()
    val ranWith = new ConcurrentLinkedQueue[IdempotencyKey]()
    val agent = agentWith(
      ScriptedLLMClient.of(calling(call("c1", "book", "a")), CompletionFixture.simple("booked")),
      new InMemoryCheckpointer,
      booking(undone, ranWith)
    )
    val source = ThreadId("source")
    agent.run(source, "book").value.answer shouldBe Some("booked")
    val latest = agent.runtime.history(source, None, 1).fold(e => fail(e.message), identity).head
    agent.runtime.fork(source, latest.id, ThreadId("fork")).isRight shouldBe true

    statuses(agent.compensate(ThreadId("fork")).fold(e => fail(e.message), identity)) shouldBe Vector(
      "c1" -> CompensationStatus.Compensated
    )
    undone.asScala.map(_.undoKey).toVector shouldBe Vector(ToolCompensation.keyOf(ranWith.peek()))
    // the source is left as it was
    agent.compensate(source).map(_.map(_.status)) shouldBe Right(Vector(CompensationStatus.Compensated))
    undone.size shouldBe 2
  }

  it should "run a ToolFunction's compensation with the call as the function saw it" in {
    final case class Booking(seat: String) derives upickle.default.ReadWriter
    val undone = new ConcurrentLinkedQueue[ToolCompensation]()
    val function: ToolFunction[Booking] = ToolBuilder[Booking](
      "reserve",
      "Reserves a seat",
      Schema.`object`[Booking]("args").withRequiredField("seat", Schema.string("Seat"))
    ).withHandler(params => params.getString("seat").map(Booking(_)))
      .build()
      .fold(e => fail(e.message), identity)
    val undo: ToolCompensation => Result[Unit] = { c =>
      undone.add(c)
      Right(())
    }
    val agent = agentWith(
      ScriptedLLMClient.of(
        calling(ToolCall(ToolCallId("r1"), "reserve", ujson.Obj("seat" -> "12A"))),
        CompletionFixture.simple("a secret")
      ),
      new InMemoryCheckpointer,
      AgentTool.fromToolFunction(function, undo)
    )
    val thread = ThreadId("function")
    agent.run(thread, "reserve").value.status shouldBe a[AgentStatus.Blocked]

    statuses(agent.compensate(thread).fold(e => fail(e.message), identity)) shouldBe Vector(
      "r1" -> CompensationStatus.Compensated
    )
    val seen = undone.asScala.toVector
    seen.map(_.call.toolCallId) shouldBe Vector(ToolCallId("r1"))
    seen.map(_.arguments) shouldBe Vector(ujson.Obj("seat" -> "12A"))
    seen.map(_.result) shouldBe Vector(ujson.Obj("seat" -> "12A"))
    seen.map(_.idempotencyKey) shouldBe seen.map(c => ToolCompensation.keyOf(c.call.idempotencyKey))
  }

  it should "leave an agent without a compensating tool with nothing to undo" in {
    val agent  = plain(ScriptedLLMClient.of(CompletionFixture.simple("hi")))
    val thread = ThreadId("plain")
    agent.run(thread, "hello").value.answer shouldBe Some("hi")
    agent.compensate(thread) shouldBe Right(Vector.empty)
  }

  "AgentTool.fromToolFunction" should "put the undo on the adapted tool's spec, beside its hints, and none without one" in {
    val function = ToolBuilder[String]("echo", "Echoes", Schema.`object`[Map[String, String]]("args"))
      .withHandler(_ => Right("done"))
      .build()
      .fold(e => fail(e.message), identity)
    val readOnly = ToolHints.default.withReadOnly(true)
    AgentTool.fromToolFunction(function).spec.compensation shouldBe None
    AgentTool.fromToolFunction(function, (_: ToolCompensation) => Right(())).spec.compensation shouldBe defined
    val both = AgentTool.fromToolFunction(function, readOnly, (_: ToolCompensation) => Right(()))
    both.spec.compensation shouldBe defined
    both.spec.hints shouldBe readOnly
  }

  "ToolCompensation" should "derive one stable undo key per call, and change each field with its setter" in {
    ToolCompensation.keyOf(IdempotencyKey("k1")) shouldBe ToolCompensation.keyOf(IdempotencyKey("k1"))
    ToolCompensation.keyOf(IdempotencyKey("k1")) should not be IdempotencyKey("k1")
    ToolCompensation.keyOf(IdempotencyKey("k1")) should not be ToolCompensation.keyOf(IdempotencyKey("k2"))
    val call = org.llm4s.toolapi.ToolCallInfo(ToolCallId("c1"), IdempotencyKey("k1"))
    val c    = ToolCompensation(call, ujson.Obj(), ujson.Null, IdempotencyKey("u"))
    c.withArguments(ujson.Obj("a" -> 1)).arguments shouldBe ujson.Obj("a" -> 1)
    c.withResult(ujson.Str("r")).result shouldBe ujson.Str("r")
    c.withIdempotencyKey(IdempotencyKey("v")).idempotencyKey shouldBe IdempotencyKey("v")
    c.withCall(call.withToolCallId(ToolCallId("c2"))).call.toolCallId shouldBe ToolCallId("c2")
  }

  "AgentToolSpec.withCompensation" should "be removable, and survive the spec's other setters" in {
    val spec: AgentToolSpec[Text] = SpecTools.spec("book").withCompensation((_, _) => Right(()))
    spec.withTimeout(scala.concurrent.duration.FiniteDuration(1, "second")).compensation shouldBe defined
    spec.withName("renamed").compensation shouldBe defined
    spec.withCompensation(None).compensation shouldBe None
  }
}
