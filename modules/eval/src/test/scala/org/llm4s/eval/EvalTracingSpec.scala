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
import java.util.concurrent.ConcurrentLinkedQueue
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
}
