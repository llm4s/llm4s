package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.channels.spi.AbstractInterruptibleChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

/**
 * What a timed-out repeat records does not depend on how fast its work returns once interrupted (gate review of slice
 * (g)). `Gate` holds the runner inside `work.cancel(true)` until the worker has left the runner's work, so a late
 * output or score always lands before the runner would read it: the runner must have read what it records first.
 */
class TimeoutOrderSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def dataset: Dataset[String, String] =
    Dataset[String, String](
      id = DatasetId("d"),
      name = "set",
      description = "",
      examples = List(Example[String, String](ExampleId("a"), "x", None)),
      createdAt = Instant.EPOCH
    )

  private val echo = Target.fn[String, String]("echo", "1")(s => Right(s))

  /** Holds the interrupting thread (the runner, inside work.cancel(true)) until the worker has left Runner's work. */
  final private class Gate extends AbstractInterruptibleChannel {
    val worker = new AtomicReference[Thread]()
    val go     = new CountDownLatch(1)
    def await(): Unit = {
      worker.set(Thread.currentThread())
      begin() // no end(): it would wait on the runner, which waits here
      // scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
      try go.await(1, TimeUnit.MINUTES)
      catch { case _: InterruptedException => () }
      // scalafix:on DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
      ()
    }
    protected def implCloseChannel(): Unit = {
      go.countDown()
      val w = worker.get
      // when the deadline passed before the worker reached await, begin() runs this on the worker itself: no wait then
      if (w ne Thread.currentThread())
        while (w.getStackTrace.exists(_.getClassName.startsWith("org.llm4s.eval.Runner"))) Thread.onSpinWait()
    }
  }

  "A timed-out repeat" should "be a timeout even if its target stores an output once interrupted" in {
    val gate = new Gate
    val target = new Target[String, String] {
      val fingerprint: TargetFingerprint            = TargetFingerprint("gated", "1")
      def cacheKey(input: String): String           = s"gated/$input"
      def promptHash(input: String): Option[String] = None
      def run(input: String, context: CaseContext): Result[TargetOutput[String]] = {
        gate.await()
        Right(TargetOutput("late", Duration.Zero))
      }
    }
    val run = Eval
      .run(dataset, target, Seq(Scorers.exactMatch[String]), EvalOptions().withCaseTimeout(100.millis))
      .value
    run.cases.head.error shouldBe Some("timed out after 100 milliseconds")
    run.cases.head.outputs shouldBe Vector.empty
  }

  it should "record a scorer in flight at the deadline as timed out, even if it returns once interrupted" in {
    // a 1 s timeout leaves echo time to finish on a slow runner; the gate returns on the interrupt
    val gate = new Gate
    val judge = new Scorer[String, String, String] {
      def name: String                                     = "judge"
      def kind: ScorerKind                                 = ScorerKind.Judge
      def fingerprint: ScorerFingerprint                   = ScorerFingerprint(name, "1")
      def named(n: String): Scorer[String, String, String] = this
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] = {
        gate.await()
        Left(ValidationError("judge", "interrupted"))
      }
    }
    val run = Eval.run(dataset, echo, Seq(judge), EvalOptions().withCaseTimeout(1.second)).value
    run.cases.head.outputs shouldBe Vector(ujson.Str("x"))
    run.cases.head.error shouldBe None
    run.cases.head.scores shouldBe Map("judge" -> Vector(Left("timed out after 1 second")))
  }

  it should "not cache a score that a timed-out scorer returns late, so a later repeat never reads it" in {
    // a 1 s timeout leaves repeat 0 time to reach the judge on a slow runner; the gate returns on the interrupt
    // repeat 0's judge is in flight at the deadline and returns 0.25 once interrupted; the gate holds the runner until
    // that worker is done, so a late cache write would land before repeat 1, with the same output, looks the score up
    val gate  = new Gate
    val calls = new AtomicInteger
    val judge = new Scorer[String, String, String] {
      def name: String                                     = "judge"
      def kind: ScorerKind                                 = ScorerKind.Judge
      def fingerprint: ScorerFingerprint                   = ScorerFingerprint(name, "1")
      def named(n: String): Scorer[String, String, String] = this
      override private[eval] def cacheable: Boolean        = true
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        if (calls.incrementAndGet() == 1) { gate.await(); Score.of(0.25) }
        else Score.of(0.75)
    }
    // the directory is deleted even when an assertion fails
    given Using.Releasable[Path] =
      dir => Using.resource(Files.walk(dir))(_.iterator().asScala.toVector.reverse.foreach(Files.delete))
    Using.resource(Files.createTempDirectory("eval-timeout-cache")) { dir =>
      val run = Eval
        .run(dataset, echo, Seq(judge), EvalOptions().withRepeats(2).withOutputCache(dir).withCaseTimeout(1.second))
        .value
      run.cases.head.scores("judge").map(_.map(_.value)) shouldBe
        Vector(Left("timed out after 1 second"), Right(0.75))
      calls.get shouldBe 2
      val cached = Using.resource(Files.walk(dir.resolve("scores"))) {
        _.iterator().asScala
          .filter(Files.isRegularFile(_))
          .map(f => ujson.read(new String(Files.readAllBytes(f), StandardCharsets.UTF_8))("value")("value").num)
          .toVector
      }
      cached shouldBe Vector(0.75)
    }
  }

  "A timed-out case scorer" should "be recorded as timed out in every slot, even if it returns once interrupted" in {
    // a 1 s timeout leaves echo time to finish on a slow runner; the gate returns on the interrupt
    val gate = new Gate
    val consistency = new CaseScorer[String, String, String] {
      def name: String                                         = "consistency"
      def kind: ScorerKind                                     = ScorerKind.Deterministic
      def fingerprint: ScorerFingerprint                       = ScorerFingerprint(name, "1")
      def named(n: String): CaseScorer[String, String, String] = this
      def scoreCase(e: Example[String, String], outputs: Vector[String], c: CaseContext): Result[Score] = {
        gate.await()
        Right(Score.pass())
      }
    }
    val run = Eval
      .run(dataset, echo, Seq(consistency), EvalOptions().withRepeats(2).withCaseTimeout(1.second))
      .value
    run.cases.head.outputs.size shouldBe 2
    run.cases.head.scores shouldBe Map("consistency" -> Vector.fill(2)(Left("timed out after 1 second")))
  }
}
