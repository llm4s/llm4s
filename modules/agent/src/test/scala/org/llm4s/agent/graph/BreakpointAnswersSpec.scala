package org.llm4s.agent.graph

import org.llm4s.testutil.TestTimeLimit

import org.llm4s.agent.graph.GraphTestSupport.*
import org.scalatest.{ EitherValues, LoneElement }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Skipping a task a breakpoint holds, or editing its input (#1749): `Breakpoint.skip` and `Breakpoint.edit`. */
class BreakpointAnswersSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with LoneElement {

  private val log     = StateKey.appending[String]("log")
  private val results = StateKey.appending[String]("results")
  private val summary = StateKey.appending[String]("summary")
  private val thread  = ThreadId("t")

  private def nodes(ids: String*): Set[NodeId] = ids.map(NodeId(_)).toSet

  private def answer(id: String, value: ujson.Value): Map[InterruptId, ujson.Value] = Map(InterruptId(id) -> value)

  /**
   * `start(n)` logs `start:n` and goes to `middle`, which logs `middle` and goes to `end`; `middle` also has a static
   * edge to `tail`. Each node's runs are counted.
   */
  final private class Chain {
    val runs                      = new ConcurrentHashMap[String, AtomicInteger]()
    def runsOf(node: String): Int = Option(runs.get(node)).fold(0)(_.get)
    private def ran(node: String) = runs.computeIfAbsent(node, _ => new AtomicInteger()).incrementAndGet()

    val (graph, start) = {
      val b = GraphBuilder("chain", "v1")
      val end = b.node[Unit]("end", writes = Set(log)) { (_, _, _) =>
        ran("end"); continue(Command.empty.update(log, "end"))
      }
      val tail = b.node[Unit]("tail", writes = Set(log)) { (_, _, _) =>
        ran("tail"); continue(Command.empty.update(log, "tail"))
      }
      val middle = b.node[Unit]("middle", writes = Set(log)) { (_, _, _) =>
        ran("middle"); continue(Command.empty.update(log, "middle").goto(end))
      }
      b.edge(middle, tail)
      val start = b.node[Int]("start", writes = Set(log)) { (n, _, _) =>
        ran("start"); continue(Command.empty.update(log, s"start:$n").goto(middle))
      }
      (b.compile(start)(_.get(log)).value, start)
    }
  }

  /** `plan` fans its items out to `worker` (dynamic join -> `summarize`); `ask...` items suspend at `approve`. */
  final private class FanOut {
    val runs                      = new ConcurrentHashMap[String, AtomicInteger]()
    def runsOf(item: String): Int = Option(runs.get(item)).fold(0)(_.get)

    val (graph, worker, approve) = {
      val b       = GraphBuilder("fan-out", "v1")
      val approve = b.declareResume[String, String]("approve")
      b.implement(approve.node, writes = Set(results)) { (resumed, _, _) =>
        continue(Command.empty.update(results, s"${resumed.question}:${resumed.answer}"))
      }
      val worker = b.node[String]("worker", writes = Set(results)) { (item, _, _) =>
        runs.computeIfAbsent(item, _ => new AtomicInteger()).incrementAndGet()
        if item.startsWith("ask") then NodeResult.Suspend(StateUpdate.empty, item, approve)
        else continue(Command.empty.update(results, item.toUpperCase))
      }
      val summarize = b.node[Unit]("summarize", writes = Set(summary)) { (_, state, _) =>
        NodeResult.fromResult(state.get(results).map(r => Command.empty.update(summary, r.sorted.mkString(","))))
      }
      val join = b.dynamicJoin("workers", summarize)
      val plan = b.node[Vector[String]]("plan", writes = Set(log)) { (items, _, _) =>
        continue(Command.empty.update(log, "planned").fanOut(join, worker, items))
      }
      (b.compile(plan)(_.get(summary)).value, worker, approve)
    }
  }

  "Skipping a task held before it runs" should "not run its node or make its routes, but fire its static edges" in {
    val chain   = new Chain
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptBefore = nodes("middle"))
    runtime.start(thread, chain.graph, 1, config).awaited.value.suspended

    val (_, output) =
      runtime.resume(thread, chain.graph, answer("1.0", Breakpoint.skip), config).awaited.value.completed
    // `middle` neither logged nor went to `end`; its static edge to `tail` was made
    output shouldBe Vector("start:1", "tail")
    (chain.runsOf("middle"), chain.runsOf("end"), chain.runsOf("tail")) shouldBe ((0, 0, 1))
  }

  it should "make its join arrival, so a barrier waiting for it is released" in {
    val f       = new FanOut
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptBefore = nodes("worker"))
    runtime.start(thread, f.graph, Vector("a", "b"), config).awaited.value.suspended

    val answers = answer("1.0", Breakpoint.skip) ++ answer("1.1", Breakpoint.proceed)
    runtime.resume(thread, f.graph, answers, config).awaited.value.completed._2 shouldBe Vector("B")
    (f.runsOf("a"), f.runsOf("b")) shouldBe ((0, 1))
  }

  "Skipping a task held after it ran" should "keep its update and drop its routes, firing its static edges" in {
    val chain   = new Chain
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptAfter = nodes("middle"))
    runtime.start(thread, chain.graph, 2, config).awaited.value.suspended

    val (_, output) =
      runtime.resume(thread, chain.graph, answer("1.0", Breakpoint.skip), config).awaited.value.completed
    output shouldBe Vector("start:2", "middle", "tail")
    (chain.runsOf("middle"), chain.runsOf("end")) shouldBe ((1, 0))
  }

  it should "not be held again by a breakpoint before the same node" in {
    val chain   = new Chain
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptBefore = nodes("middle"), interruptAfter = nodes("middle"))
    runtime.start(thread, chain.graph, 3, config).awaited.value.suspended
    // skipped before it ran: the after-hold has nothing to hold
    runtime.resume(thread, chain.graph, answer("1.0", Breakpoint.skip), config).awaited.value.completed._2 shouldBe
      Vector("start:3", "tail")
  }

  "Editing a task held before it runs" should "run its node once with the edited input, unheld" in {
    val chain   = new Chain
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptBefore = nodes("start"))
    val held    = runtime.start(thread, chain.graph, 7, config).awaited.value.suspended
    held.interrupts.map(_.question) shouldBe Vector(ujson.Num(7))

    val edited = answer("0.0", Breakpoint.edit(ujson.Num(9)))
    runtime.resume(thread, chain.graph, edited, config).awaited.value.completed._2 shouldBe
      Vector("start:9", "middle", "tail", "end")
    chain.runsOf("start") shouldBe 1
  }

  it should "take a typed input written with the node's codec" in {
    val f       = new FanOut
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptBefore = nodes("worker"))
    runtime.start(thread, f.graph, Vector("a", "b"), config).awaited.value.suspended

    val answers = answer("1.0", Breakpoint.edit(f.worker, "c")) ++ answer("1.1", Breakpoint.proceed)
    runtime.resume(thread, f.graph, answers, config).awaited.value.completed._2 shouldBe Vector("B,C")
    (f.runsOf("a"), f.runsOf("b"), f.runsOf("c")) shouldBe ((0, 1, 1))
  }

  it should "keep the edited input in the checkpoint, so a restored execution runs it" in {
    val chain  = new Chain
    val config = RunConfig(interruptBefore = nodes("start"))
    val held   = drive(chain.graph, chain.graph.start(1), config).suspended
    val edited = chain.graph.resume(held.execution, answer("0.0", Breakpoint.edit(chain.start, 5))).value

    val snapshot = chain.graph.snapshot(edited).value
    snapshot.frontier.map(t => (t.nodeId, t.input.value, t.passedBefore)) shouldBe Vector(("start", ujson.Num(5), true))
    val restored = chain.graph.restore(upickle.default.read[GraphSnapshot](upickle.default.write(snapshot))).value
    drive(chain.graph, restored, config).completed._2 shouldBe Vector("start:5", "middle", "tail", "end")
  }

  it should "give an edited resume node's continuation another identity than the one it was held with" in {
    val f      = new FanOut
    val config = RunConfig(interruptBefore = nodes("approve"))
    val asked  = drive(f.graph, f.graph.start(Vector("ask")), config).suspended
    val held = drive(
      f.graph,
      f.graph.resume(asked.execution, Map(InterruptId("1.0") -> f.approve.answer("ok"))).value,
      config
    ).suspended
    val id = held.interrupts.head.id.value
    held.interrupts.head.question shouldBe ujson.Obj("question" -> "ask", "answer" -> "ok")

    def digestAfter(answers: Map[InterruptId, ujson.Value]): Option[String] =
      f.graph.snapshot(f.graph.resume(held.execution, answers).value).value.frontier.head.resumeDigest

    val proceeded = digestAfter(answer(id, Breakpoint.proceed))
    val edited    = digestAfter(answer(id, Breakpoint.edit(ujson.Obj("question" -> "ask", "answer" -> "no"))))
    val again     = digestAfter(answer(id, Breakpoint.edit(ujson.Obj("question" -> "ask", "answer" -> "no"))))
    proceeded shouldBe defined
    edited shouldBe defined
    edited should not be proceeded
    edited shouldBe again // taken from the answer as given: the same edit is the same resume

    val resumed =
      f.graph.resume(held.execution, answer(id, Breakpoint.edit(ujson.Obj("question" -> "ask", "answer" -> "no"))))
    drive(f.graph, resumed.value, config).completed._2 shouldBe Vector("ask:no")
  }

  "A breakpoint answer" should "be refused, changing nothing, when it is not proceed, skip or edit" in {
    val chain   = new Chain
    val cp      = new InMemoryCheckpointer
    val runtime = new GraphRuntime(cp)
    val config  = RunConfig(interruptBefore = nodes("middle"))
    runtime.start(thread, chain.graph, 1, config).awaited.value.suspended
    val before = cp.latest(thread).value.get.checkpoint.id

    Seq[ujson.Value](
      ujson.Str("go"),
      ujson.Obj("breakpoint" -> "jump"),
      ujson.Obj("breakpoint" -> "skip", "input" -> 1),
      ujson.Obj("breakpoint" -> "edit")
    ).foreach { bad =>
      runtime.resume(thread, chain.graph, answer("1.0", bad), config).left.value shouldBe GraphError.InvalidResume(
        "chain",
        List("the answer to breakpoint '1.0' must be Breakpoint.proceed (null), Breakpoint.skip or Breakpoint.edit")
      )
    }
    cp.latest(thread).value.get.checkpoint.id shouldBe before
    chain.runsOf("middle") shouldBe 0
  }

  it should "refuse an edited input that does not decode for the held node" in {
    val chain   = new Chain
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptBefore = nodes("start"))
    runtime.start(thread, chain.graph, 1, config).awaited.value.suspended

    val refused = runtime.resume(thread, chain.graph, answer("0.0", Breakpoint.edit(ujson.Str("nine"))), config)
    val problem = refused.left.value.asInstanceOf[GraphError.InvalidResume].problems.loneElement
    problem should startWith("the edited input of breakpoint '0.0' does not decode for node 'start'")
    chain.runsOf("start") shouldBe 0
  }

  it should "refuse to edit a task held after it ran" in {
    val chain   = new Chain
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptAfter = nodes("start"))
    runtime.start(thread, chain.graph, 1, config).awaited.value.suspended

    runtime.resume(thread, chain.graph, answer("0.0", Breakpoint.edit(ujson.Num(2))), config).left.value shouldBe
      GraphError.InvalidResume(
        "chain",
        List("breakpoint '0.0' holds a task after it ran: skip or proceed, and change its update with updateState")
      )
  }

  it should "take only proceed on a graph whose breakpoints are proceed-only" in {
    val chain   = new Chain
    val graph   = chain.graph.withProceedOnlyBreakpoints
    val runtime = GraphRuntime.inMemory()
    val config  = RunConfig(interruptBefore = nodes("start"))
    runtime.start(thread, graph, 1, config).awaited.value.suspended

    Seq(Breakpoint.skip, Breakpoint.edit(ujson.Num(2))).foreach { refused =>
      runtime.resume(thread, graph, answer("0.0", refused), config).left.value shouldBe GraphError.InvalidResume(
        "chain",
        List(
          "the answer to breakpoint '0.0' must be Breakpoint.proceed (null): graph 'chain' does not skip or edit a held task"
        )
      )
    }
    runtime.resume(thread, graph, answer("0.0", Breakpoint.proceed), config).awaited.value.completed._2 shouldBe
      Vector("start:1", "middle", "tail", "end")
  }

  "The run's events" should "name the skipped and edited breakpoints in RunResumed, never the edited input" in {
    val f       = new FanOut
    val cp      = new InMemoryCheckpointer
    val runtime = new GraphRuntime(cp)
    val config  = RunConfig(interruptBefore = nodes("worker"))
    runtime.start(thread, f.graph, Vector("a", "b", "c"), config).awaited.value.suspended

    val answers =
      answer("1.0", Breakpoint.skip) ++ answer("1.1", Breakpoint.edit(f.worker, "secret")) ++
        answer("1.2", Breakpoint.proceed)
    runtime.resume(thread, f.graph, answers, config).awaited.value.completed._2 shouldBe Vector("C,SECRET")

    val resumed = cp.eventsAfter(thread, 0L, 100).value.map(_.event).collect { case RunEvent.RunResumed(d) => d }
    resumed.map(d => (d.answered, d.skipped, d.edited)) shouldBe
      Vector((Vector("1.0", "1.1", "1.2"), Vector("1.0"), Vector("1.1")))
    (upickle.default.write(RunEvent.RunResumed(resumed.head)) should not).include("secret")
  }
}
