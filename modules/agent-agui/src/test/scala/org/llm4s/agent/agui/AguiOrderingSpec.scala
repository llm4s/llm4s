package org.llm4s.agent.agui

import org.llm4s.agent.AgentStatus
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.agui.AguiFixtures.*
import org.llm4s.agent.graph.{ DisconnectReason, RunEvent, StreamEvent }
import org.llm4s.llmconnect.model.ToolCallId
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

/**
 * The mapper's whole-run sequences against [[AguiOrdering]], the checker written from AG-UI's rules: the cases the
 * design's test column names, then random interleavings of every live and durable event kind.
 */
class AguiOrderingSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:

  private val genEvent: Gen[StreamEvent] =
    val task    = Gen.oneOf("t1", "t2")
    val attempt = Gen.choose(1, 3)
    val text    = Gen.oneOf("", "a", "bc", "line\nbreak")
    val call    = Gen.oneOf("c1", "c2", "c3", "c4")
    Gen.frequency(
      4 -> (for
        t <- task
        a <- attempt
        x <- text
      yield textDelta(x, a, t)),
      3 -> (for
        t <- task
        a <- attempt
        x <- text
      yield thinking(x, a, t)),
      2 -> (for
        t <- task
        a <- attempt
      yield modelCall(a, t)),
      2 -> call.map(toolStarted(_)),
      2 -> call.map(toolResult(_)),
      1 -> Gen.choose(0, 9).map(StreamEvent.LiveGap(_)),
      1 -> Gen.const(live("my.progress", ujson.Obj("p" -> 1))),
      1 -> Gen.const(durable(RunEvent.Custom("my.event", 1, ujson.Obj()))),
      1 -> Gen.const(handedOff("a", "b")),
      1 -> Gen.const(durable(RunEvent.CheckpointCommitted(1))),
      1 -> Gen.const(StreamEvent.Disconnected(1, DisconnectReason.Lagging))
    )

  private def run(events: Seq[StreamEvent], answering: Set[String]): Vector[AguiEvent] =
    val m = fresh(answering = answering.map(ToolCallId(_)))
    m.started(None) ++ events.flatMap(m.onEvent) ++ m.finished(Right(result(AgentStatus.Completed("done"))), None)

  private def ordered(events: Seq[StreamEvent], answering: Set[String] = Set.empty) =
    val out = run(events, answering)
    AguiOrdering.violations(out, answering) shouldBe empty
    out.foreach(e => AguiSchema.errors(e.toJson) shouldBe Nil)
    out

  "The checker" should "catch broken sequences, so that its silence means something" in {
    val start = RunStarted("t", "r", None)
    val done  = RunFinished("t", "r", None, AguiOutcome.Success, Vector.empty)
    AguiOrdering.violations(
      Vector(
        start,
        ToolCallStart("c", "t", None),
        ToolCallArgs("c", ""),
        ToolCallEnd("c"),
        ToolCallResult("x", "c", "r", false),
        ToolCallResult("x", "c", "r", false),
        done
      )
    ) should not be empty
    AguiOrdering.violations(Vector(start, TextMessageStart("m"), ToolCallEnd("c"), done)) should not be empty
    AguiOrdering.violations(Vector(start, TextMessageContent("m", "x"), done)) should not be empty
    AguiOrdering.violations(
      Vector(start, TextMessageStart("m"), TextMessageContent("m", ""), TextMessageEnd("m"), done)
    ) should not be empty
    AguiOrdering.violations(Vector(start, ToolCallResult("x", "c", "r", false), done)) should not be empty
    AguiOrdering.violations(
      Vector(start, ToolCallStart("c", "t", None), ToolCallArgs("c", ""), ToolCallEnd("c"), done),
      answering = Set("c")
    ) should not be empty
    AguiOrdering.violations(Vector(start, done, RunError("x", None))) should not be empty
    AguiOrdering.violations(
      Vector(start, RunFinished("t", "r", None, AguiOutcome.Interrupt(Vector(AguiInterrupt("i", "x"))), Vector.empty))
    ) should not be empty
  }

  it should "fail a pending client call never started, and an interrupt beside one with no snapshots before it" in {
    val start = RunStarted("t", "r", None)
    val call  = Vector(ToolCallStart("c", "t", None), ToolCallArgs("c", ""), ToolCallEnd("c"))
    def done(interrupts: AguiInterrupt*) =
      RunFinished("t", "r", None, AguiOutcome.ClientTools(Vector("c"), interrupts.toVector), Vector.empty)
    AguiOrdering.violations((start +: call) :+ done()) shouldBe empty
    AguiOrdering.violations(Vector(start, done())) should not be empty
    // an id used again: the earlier call's start is not the pending one's, and a second start needs the first's result
    val result = ToolCallResult("m", "c", "x", false)
    AguiOrdering.violations((start +: call) :+ result :+ done()) should not be empty
    AguiOrdering.violations(((start +: call) :+ result) ++ call :+ done()) shouldBe empty
    AguiOrdering.violations((start +: call) ++ call :+ done()) should not be empty
    // only the pending call itself starts the id again
    val again = ToolCallResult("m2", "c", "y", false)
    AguiOrdering.violations((((start +: call) :+ result) ++ call :+ again) ++ call :+ done()) should not be empty
    val plain = RunFinished("t", "r", None, AguiOutcome.Success, Vector.empty)
    AguiOrdering.violations(((start +: call) :+ result) ++ call :+ plain) should not be empty
    AguiOrdering.violations((start +: call) :+ done(AguiInterrupt("i", "x"))) should not be empty
  }

  "Text, then a tool call, then text" should "be well ordered" in {
    ordered(
      Seq(
        modelCall(),
        textDelta("a"),
        toolStarted("c1"),
        toolResult("c1"),
        modelCall(task = "t2"),
        textDelta("b", task = "t2")
      )
    )
  }

  "Two attempts" should "be well ordered" in {
    ordered(Seq(modelCall(1), textDelta("a"), modelCall(2), textDelta("b", attempt = 2)))
  }

  "A LiveGap" should "be well ordered" in {
    ordered(Seq(textDelta("a"), StreamEvent.LiveGap(5), textDelta("b")))
  }

  "Reasoning between texts" should "be well ordered" in {
    ordered(Seq(textDelta("a"), thinking("r"), textDelta("b"), thinking("s")))
  }

  "Empty deltas" should "be dropped" in {
    ordered(Seq(textDelta(""), thinking(""), textDelta("a"), textDelta(""))).collect { case TextMessageContent(_, d) =>
      d
    } shouldBe Vector("a")
  }

  "A resumed run" should "send only results for the calls it answers" in {
    ordered(
      Seq(toolStarted("c1"), toolResult("c1"), toolResult("c2"), toolStarted("c3"), toolResult("c3")),
      answering = Set("c1", "c2")
    )
  }

  "An interrupt ending" should "be well ordered" in {
    val m = fresh()
    import org.llm4s.agent.Suspension
    import org.llm4s.agent.graph.InterruptId
    import org.llm4s.agent.graph.toolloop.{ ApprovalRequest, ApprovalSource }
    import org.llm4s.llmconnect.model.ToolCall
    import org.llm4s.toolapi.IdempotencyKey
    val req = ApprovalRequest(
      "am",
      ToolCall(ToolCallId("c1"), "rm", ujson.Obj()),
      "why",
      ApprovalSource.Tool,
      IdempotencyKey("k")
    )
    val out = m.started(None) ++ m.onEvent(textDelta("a")) ++ m.onEvent(toolStarted("c1")) ++
      m.finished(Right(result(AgentStatus.Suspended(Suspension(Vector(InterruptId("i1") -> req))))), None)
    AguiOrdering.violations(out) shouldBe empty
  }

  "Nothing" should "follow a RUN_ERROR" in {
    val m = fresh()
    val out = m.started(None) ++ Seq(
      textDelta("a"),
      StreamEvent.Disconnected(1, DisconnectReason.ListenerFailed(new RuntimeException)),
      textDelta("b")
    )
      .flatMap(m.onEvent) ++ m.finished(Right(result(AgentStatus.Completed("x"))), None)
    AguiOrdering.violations(out) shouldBe empty
    out.last shouldBe a[RunError]
  }

  "Any interleaving of events" should "give a well-ordered, schema-valid run" in {
    forAll(Gen.listOf(genEvent), Gen.someOf("c1", "c2"))((events, answering) => ordered(events, answering.toSet))
  }
