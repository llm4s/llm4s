package org.llm4s.trace

import org.llm4s.error.SimpleError
import org.llm4s.llmconnect.model.TokenUsage
import org.llm4s.security.KnownSecrets
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable.ArrayBuffer

/**
 * The two routes an event takes through core's wrapping tracers deliver the same event to every part (#3459):
 * `traceEvent`, and [[UsageAccounting.trace]], which descends into each wrapper to leave an agent step's usage off
 * the parts the agent's tracer reaches (#3438). What a wrapper does to an event - a filter's predicate, a transform,
 * the scrubbing of registered credentials - holds on both, in the same order; the only difference the second route
 * may make is a completion's usage, on a reached part, and a placed event's placement, on an unreached one - these
 * events are unplaced; `TracingPartsSpec` has the placed ones. A route that skipped a wrapper's step would hand a
 * backend an unscrubbed event.
 */
class UsageAccountingPathSpec extends AnyFlatSpec with Matchers {
  import TraceLeakFixtures.*

  /** A backend's tracer: records what it is handed, and scrubs nothing itself. */
  final private class Recording(val name: String) extends Tracing {
    val seen                                        = ArrayBuffer.empty[TraceEvent]
    def traceEvent(event: TraceEvent): Result[Unit] = { seen += event; Right(()) }
    def taken(): Seq[TraceEvent]                    = { val events = seen.toVector; seen.clear(); events }
  }

  private val usage = TokenUsage(10, 5, 15)

  /**
   * One event of each kind, the credential in every string field; the completion carries a usage. Built once:
   * both routes are handed the same events, timestamps and all.
   */
  private val allEvents: Seq[TraceEvent] = events(Credential).map {
    case completion: TraceEvent.CompletionReceived => completion.withUsage(usage)
    case other                                     => other
  }

  /** Everything an event holds, as text, and a completion's usage: what two deliveries are compared by. */
  private def shown(event: TraceEvent): (String, Option[TokenUsage]) = event match {
    case completion: TraceEvent.CompletionReceived => (dump(completion), completion.usage)
    case other                                     => (dump(other), None)
  }

  private def withoutUsage(event: TraceEvent): TraceEvent = event match {
    case completion: TraceEvent.CompletionReceived => completion.withUsage(None)
    case other                                     => other
  }

  // a transform that marks what it saw, so its place in the order of steps shows in the delivered event
  private def marking(mark: String): TraceEvent => TraceEvent = {
    case completion: TraceEvent.CompletionReceived => completion.withContent(s"$mark(${completion.content})")
    case custom: TraceEvent.CustomEvent            => custom.withName(s"$mark(${custom.name})")
    case other                                     => other
  }

  // a transform that puts the credential back: only a scrubbing step after it keeps the credential from the part
  private val leaking: TraceEvent => TraceEvent = {
    case completion: TraceEvent.CompletionReceived => completion.withContent(s"${completion.content} again $Credential")
    case other                                     => other
  }

  private val notTools: TraceEvent => Boolean  = !_.isInstanceOf[TraceEvent.ToolExecuted]
  private val notErrors: TraceEvent => Boolean = !_.isInstanceOf[TraceEvent.ErrorOccurred]

  /** A client's tracer, the parts it ends in, and the tracers inside it an agent's tracer may be. */
  final private case class Topology(root: Tracing, parts: Seq[Recording], inner: Map[String, Tracing] = Map.empty) {
    def part(name: String): Recording = parts.find(_.name == name).get
  }

  private def scrubbed(): Topology = {
    val a = new Recording("a")
    Topology(TraceScrubbing.wrap(a), Seq(a))
  }

  private def filtered(): Topology = {
    val a = new Recording("a")
    Topology(TracingComposer.filter(a)(notTools), Seq(a))
  }

  private def transformed(): Topology = {
    val a = new Recording("a")
    Topology(TracingComposer.transform(a)(marking("t")), Seq(a))
  }

  private def combined(): Topology = {
    val a = new Recording("a")
    val b = new Recording("b")
    Topology(TracingComposer.combine(a, b), Seq(a, b))
  }

  // scrubbing after the transform that leaks, and before it: the order of a wrapper's steps is the route's own
  private def ordered(): Topology = {
    val a = new Recording("a")
    val b = new Recording("b")
    Topology(
      TracingComposer.combine(
        TracingComposer.transform(TraceScrubbing.wrap(a))(leaking),
        TraceScrubbing.wrap(TracingComposer.transform(b)(leaking))
      ),
      Seq(a, b)
    )
  }

  // every wrapper inside every other, and a composed tracer inside a composed tracer
  private def nested(): Topology = {
    val a      = new Recording("a")
    val b      = new Recording("b")
    val c      = new Recording("c")
    val d      = new Recording("d")
    val left   = TracingComposer.filter(TraceScrubbing.wrap(a))(notTools)
    val deep   = TraceScrubbing.wrap(TracingComposer.filter(c)(notErrors))
    val middle = TracingComposer.transform(TracingComposer.combine(b, deep))(marking("m"))
    val right  = TracingComposer.transform(TracingComposer.filter(TraceScrubbing.wrap(d))(notErrors))(marking("r"))
    Topology(
      TracingComposer.combine(left, middle, right),
      Seq(a, b, c, d),
      Map("left" -> left, "deep" -> deep, "middle" -> middle, "right" -> right)
    )
  }

  private val topologies: Seq[(String, () => Topology)] = Seq(
    "a scrubbing wrapper"                -> (() => scrubbed()),
    "a filter"                           -> (() => filtered()),
    "a transform"                        -> (() => transformed()),
    "a composed tracer"                  -> (() => combined()),
    "scrubbing on either side of a leak" -> (() => ordered()),
    "nested wrappers"                    -> (() => nested())
  )

  /**
   * What each part of `topology` is handed for [[allEvents]] by `traceEvent`, then by the usage-accounting route with
   * `accountedBy` as the agent's tracer: the same, but for the usage on the parts named in `reached`.
   */
  private def assertSameDelivery(topology: Topology, accountedBy: Tracing, reached: Set[String]): Unit = {
    allEvents.foreach(topology.root.traceEvent(_) shouldBe Right(()))
    val normal = topology.parts.map(part => part.name -> part.taken())
    allEvents.foreach(UsageAccounting.trace(topology.root, _, accountedBy) shouldBe Right(()))
    normal.foreach { case (name, events) =>
      withClue(s"part $name: ") {
        val expected = if (reached(name)) events.map(withoutUsage) else events
        topology.part(name).taken().map(shown) shouldBe expected.map(shown)
      }
    }
  }

  topologies.foreach { case (name, build) =>
    s"The usage-accounting route through $name" should "deliver what traceEvent delivers, to every part" in
      KnownSecrets.isolated {
        register()
        val topology = build()
        // an agent's tracer that reaches nothing of the client's: a second backend
        assertSameDelivery(topology, new Recording("agent"), reached = Set.empty)
        // every part is handed something, or the comparison proves nothing
        allEvents.foreach(topology.root.traceEvent)
        topology.parts.foreach(part => withClue(part.name)(part.taken() should not be empty))
      }

    it should "differ only in the usage, on each part the agent's tracer is" in KnownSecrets.isolated {
      register()
      val topology = build()
      topology.parts.foreach(part => assertSameDelivery(topology, part, reached = Set(part.name)))
    }

    it should "differ in nothing but the usage when the agent's tracer is the client's own" in KnownSecrets.isolated {
      register()
      val topology = build()
      assertSameDelivery(topology, topology.root, reached = topology.parts.map(_.name).toSet)
    }
  }

  "The usage-accounting route through nested wrappers" should "differ only in the usage under a wrapper the agent's tracer is, or composes" in
    KnownSecrets.isolated {
      register()
      val topology = nested()
      assertSameDelivery(topology, topology.inner("left"), reached = Set("a"))
      assertSameDelivery(topology, topology.inner("deep"), reached = Set("c"))
      assertSameDelivery(topology, topology.inner("middle"), reached = Set("b", "c"))
      assertSameDelivery(topology, topology.inner("right"), reached = Set("d"))
      // the agent composes parts from different branches of the client's tracer, behind wrappers of its own
      val agent = TracingComposer.combine(
        TraceScrubbing.wrap(topology.part("a")),
        TracingComposer.filter(topology.part("d"))(_ => false)
      )
      assertSameDelivery(topology, agent, reached = Set("a", "d"))
    }

  "Either route" should "hand a part no registered credential a scrubbing wrapper stands before" in
    KnownSecrets.isolated {
      register()
      // a route, by the agent's tracer it accounts the usage to: `None` is `traceEvent`
      val routes: Seq[(String, Topology => Option[Tracing])] = Seq(
        "traceEvent"                        -> (_ => None),
        "usage accounting, nothing reached" -> (_ => Some(new Recording("agent"))),
        "usage accounting, the first part"  -> (t => Some(t.parts.head)),
        "usage accounting, the last part"   -> (t => Some(t.parts.last)),
        "usage accounting, the whole"       -> (t => Some(t.root))
      )
      def trace(topology: Topology, agent: Topology => Option[Tracing]): Unit = {
        val accountedBy = agent(topology)
        allEvents.foreach { event =>
          accountedBy.fold(topology.root.traceEvent(event))(UsageAccounting.trace(topology.root, event, _))
        }
      }
      routes.foreach { case (route, agent) =>
        withClue(s"$route: ") {
          val topology = nested()
          trace(topology, agent)
          // a, c and d stand behind a scrubbing wrapper; b does not, and is handed the credential on every route
          Seq("a", "c", "d").foreach { name =>
            val seen = topology.part(name).taken()
            seen should not be empty
            withClue(s"part $name: ")(seen.flatMap(e => leaks(dump(e))) shouldBe empty)
          }
          topology.part("b").taken().flatMap(e => leaks(dump(e))) should not be empty
          // scrubbing after a leaking transform holds; scrubbing before it does not, on either route
          val order = ordered()
          trace(order, agent)
          order.part("a").taken().flatMap(e => leaks(dump(e))) shouldBe empty
          order.part("b").taken().flatMap(e => leaks(dump(e))) should not be empty
        }
      }
    }

  it should "fail only when every part of a composed tracer fails, with the first failure" in {
    val first                   = SimpleError("first")
    val second                  = SimpleError("second")
    def failing(e: SimpleError) = new Tracing { def traceEvent(event: TraceEvent): Result[Unit] = Left(e) }
    val ok                      = new Recording("ok")
    val event                   = allEvents.head
    val agent                   = new Recording("agent")
    val some                    = TracingComposer.combine(failing(first), ok)
    val none                    = TracingComposer.combine(failing(first), failing(second))
    some.traceEvent(event) shouldBe Right(())
    UsageAccounting.trace(some, event, agent) shouldBe Right(())
    UsageAccounting.trace(some, event, ok) shouldBe Right(())
    none.traceEvent(event) shouldBe Left(first)
    UsageAccounting.trace(none, event, agent) shouldBe Left(first)
  }
}
