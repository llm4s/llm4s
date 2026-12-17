package org.llm4s.eval

import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import scala.jdk.CollectionConverters._

/**
 * Tracing (docs/design/llm4s-eval.md, "Tracing, Java and Kotlin"; "Choices made in slice (g)"): `Eval.run` emits one
 * `CustomEvent("llm4s.eval.case", ...)` per case of the record, whatever its repeats, and one `"llm4s.eval.run"` after
 * the last; no output text is in either; a tracing that fails or throws never fails the run.
 */
class EvalTracingSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def dataset(cases: (String, String, Option[String])*): Dataset[String, String] =
    Dataset[String, String](
      id = DatasetId("d"),
      name = "set",
      description = "",
      examples = cases.toList.map { case (id, in, ref) => Example[String, String](ExampleId(id), in, ref) },
      createdAt = Instant.EPOCH
    )

  /** A tracing that keeps every event, as `TraceCollectorTracing` does. */
  final private class Recording extends Tracing {
    val events                                      = new ConcurrentLinkedQueue[TraceEvent]()
    def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }
    def custom: Vector[TraceEvent.CustomEvent] = events.asScala.toVector.collect { case c: TraceEvent.CustomEvent => c }
    def named(name: String): Vector[ujson.Value] = custom.filter(_.name == name).map(_.data)
  }

  private val target = Target.fn[String, String]("secret", "1")(s =>
    if (s == "fail") Left(ValidationError("t", "down")) else Right(s"secret-$s")
  )

  private val three = dataset(("a", "x", Some("secret-x")), ("b", "y", Some("other")), ("c", "fail", None))

  "Eval.run's tracing" should "emit one llm4s.eval.case event per case and one llm4s.eval.run event, last" in {
    val tracing = new Recording
    val run     = Eval.run(three, target, Seq(Scorers.exactMatch[String]), tracing = tracing).value
    val cases   = tracing.named("llm4s.eval.case")
    cases.map(_("exampleId").str).sorted shouldBe Vector("a", "b", "c")
    tracing.named("llm4s.eval.run").size shouldBe 1
    tracing.custom.last.name shouldBe "llm4s.eval.run"

    val a = cases.find(_("exampleId").str == "a").get
    a("repeats").num shouldBe 1
    a("outputs").num shouldBe 1
    a("cached").num shouldBe 0
    a("error") shouldBe ujson.Null
    a("scores")("exact_match") shouldBe ujson.Obj("errors" -> 0, "mean" -> 1, "passed" -> true)
    val b = cases.find(_("exampleId").str == "b").get
    b("scores")("exact_match") shouldBe ujson.Obj("errors" -> 0, "mean" -> 0, "passed" -> false)
    val c = cases.find(_("exampleId").str == "c").get
    c("outputs").num shouldBe 0
    c("error").str shouldBe "Invalid t: down"
    c("scores") shouldBe ujson.Obj()

    val r = tracing.named("llm4s.eval.run").head
    r("dataset").str shouldBe "set"
    r("datasetVersion").str shouldBe run.header.dataset.version.value
    r("cases").num shouldBe 3
    r("repeats").num shouldBe 1
    r("outcome").str shouldBe "Complete"
    r("cacheHits").num shouldBe 0
    r("calls").num shouldBe 0
    r("embeddingCalls").num shouldBe 0
    r("totalCost").str shouldBe "0"
    r("metrics")("exact_match") shouldBe ujson.Obj(
      "errors"   -> 0,
      "mean"     -> 0.5,
      "missing"  -> 1,
      "n"        -> 2,
      "passRate" -> 0.5
    )
  }

  it should "emit one case event per case, not per repeat" in {
    val tracing = new Recording
    Eval
      .run(three, target, Seq(Scorers.exactMatch[String]), EvalOptions().withRepeats(3), tracing)
      .value
    val cases = tracing.named("llm4s.eval.case")
    cases.size shouldBe 3
    cases.map(_("repeats").num).distinct shouldBe Vector(3)
    cases.find(_("exampleId").str == "a").get("outputs").num shouldBe 3
    cases.find(_("exampleId").str == "c").get("error").str shouldBe "repeat 0: Invalid t: down"
    tracing.named("llm4s.eval.run").head("repeats").num shouldBe 3
  }

  it should "emit a case event for a case a limit left out, and say the run is partial" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    val prompt = Target.prompt[String]("p", "1", client, ModelName("m"), CompletionOptions())(q =>
      Conversation(Seq(UserMessage(q)))
    )
    val tracing = new Recording
    Eval
      .run(three, prompt, Seq(Scorers.exactMatch[String]), EvalOptions().withConcurrency(1).withMaxCalls(1L), tracing)
      .value
    val cases = tracing.named("llm4s.eval.case")
    cases.size shouldBe 3
    cases.filter(_("exampleId").str != "a").map(_("error").str) shouldBe Vector.fill(2)("not run: maxCalls 1 reached")
    tracing.named("llm4s.eval.run").head("outcome") shouldBe ujson.Obj("partial" -> "maxCalls 1 reached")
  }

  it should "carry no output text" in {
    val tracing = new Recording
    Eval.run(three, target, Seq(Scorers.exactMatch[String]), tracing = tracing).value
    tracing.custom.foreach(e => (ujson.write(e.data) should not).include("secret-"))
  }

  it should "never fail the run when the tracing throws or returns a Left, and record the same run" in {
    val throwing = new Tracing {
      def traceEvent(event: TraceEvent): Result[Unit] = throw new IllegalStateException("collector down")
    }
    val failing = new Tracing {
      def traceEvent(event: TraceEvent): Result[Unit] = Left(ProcessingError("trace", "collector down"))
    }
    val plain = Eval.run(three, target, Seq(Scorers.exactMatch[String]), EvalOptions().withRepeats(2)).value
    for (tracing <- Seq(throwing, failing)) {
      val run = Eval.run(three, target, Seq(Scorers.exactMatch[String]), EvalOptions().withRepeats(2), tracing).value
      run.header shouldBe plain.header
      run.metrics shouldBe plain.metrics
      run.cases shouldBe plain.cases
    }
  }

  // Review of #3971: the event used to be sent while the case held its concurrency slot, so a slow backend held back
  // the next case. Here the backend does not take case a's event until case c has started, at concurrency 1.
  it should "start the next cases while a slow tracing takes an event, and still send the run's event last" in {
    val started      = new CountDownLatch(1)
    val unblocked    = new AtomicBoolean(false)
    val taken        = new AtomicReference[Option[Instant]](None)
    val runSent      = new CountDownLatch(1)
    val runSentFirst = new AtomicBoolean(false)
    val tracing      = new Recording
    val slow = new Tracing {
      def traceEvent(event: TraceEvent): Result[Unit] = {
        event match {
          case e: TraceEvent.CustomEvent if e.name == "llm4s.eval.case" && e.data("exampleId").str == "a" =>
            unblocked.set(started.await(10, TimeUnit.SECONDS))
            // the reading sits 20 ms from c's start and from b's send, so a small step of the clock does not cross it
            Thread.sleep(20)
            taken.set(Some(Instant.now()))
            Thread.sleep(20)
          // held until the run's event arrives, which a run that waits for its cases' events sends only after this one, so
          // such a run waits the second out; one that does not wait sends its own first, or ends with this one unsent
          case e: TraceEvent.CustomEvent if e.name == "llm4s.eval.case" && e.data("exampleId").str == "c" =>
            runSentFirst.set(runSent.await(1, TimeUnit.SECONDS))
          case e: TraceEvent.CustomEvent if e.name == "llm4s.eval.run" => runSent.countDown()
          case _                                                       => ()
        }
        tracing.traceEvent(event)
      }
    }
    val signalling = Target.fn[String, String]("signalling", "1") { s =>
      if (s == "z") started.countDown()
      Right(s)
    }
    val cases = dataset(("a", "x", None), ("b", "y", None), ("c", "z", None))
    Eval.run(cases, signalling, Seq(Scorers.exactMatch[String]), EvalOptions().withConcurrency(1), slow).value
    unblocked.get shouldBe true
    runSentFirst.get shouldBe false
    tracing.custom.map(e => e.name -> e.data.obj.get("exampleId").map(_.str)) shouldBe Vector(
      "llm4s.eval.case" -> Some("a"),
      "llm4s.eval.case" -> Some("b"),
      "llm4s.eval.case" -> Some("c"),
      "llm4s.eval.run"  -> None
    )
    // b had finished before c started, so its event, sent after a's, still carries the earlier time. The event's
    // timestamp is what is under test, so this compares two wall-clock readings, not a counter or nanoTime
    tracing.custom(1).timestamp.isAfter(taken.get.get) shouldBe false
  }

  // "Tracing": a fatal error, such as a backend's missing class, is not caught. The run is then a `Left`, so no case
  // starts once the error has landed. Any started before that still run, paid calls whose results are dropped; this
  // backend throws at once, so far fewer than all 500 do.
  it should "end the run as a Left and start no case once a fatal error of the tracing has landed" in {
    val broken = new Tracing {
      def traceEvent(event: TraceEvent): Result[Unit] = throw new NoClassDefFoundError("backend linkage")
    }
    val calls = new AtomicInteger
    val counting = Target.fn[String, String]("counting", "1") { s =>
      calls.incrementAndGet()
      Thread.sleep(5)
      Right(s)
    }
    val many = dataset((1 to 500).map(i => (f"c$i%03d", "x", None))*)
    Eval
      .run(many, counting, Seq(Scorers.exactMatch[String]), EvalOptions().withConcurrency(1), broken)
      .left
      .value
      .message should include("backend linkage")
    calls.get should be < 500
  }
}
