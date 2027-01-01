package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/**
 * `EvalOptions.repeats` (docs/design/llm4s-eval.md, "The runner", "The run record", "Choices made in slice (g)"): each
 * case runs `repeats` times, each repeat with its own `CaseContext.repeat` and seed; outputs, cache flags and scores
 * are listed per repeat; a case passes only if every repeat passed; a case keeps its outputs only when every repeat
 * produced one.
 */
class RepeatsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def dataset(cases: (String, String, Option[String])*): Dataset[String, String] =
    Dataset[String, String](
      id = DatasetId("d"),
      name = "set",
      description = "",
      examples = cases.toList.map { case (id, in, ref) => Example[String, String](ExampleId(id), in, ref) },
      createdAt = Instant.EPOCH
    )

  /** A target whose output depends on the repeat: `f(input, repeat)`. Counts its runs per (input, repeat). */
  final private class ByRepeat(f: (String, Int) => Result[String], opaque: Boolean = true)
      extends Target[String, String] {
    val runs                            = new ConcurrentHashMap[(String, Int), AtomicInteger]()
    val contexts                        = new ConcurrentHashMap[(String, Int), CaseContext]()
    val fingerprint: TargetFingerprint  = TargetFingerprint("by-repeat", "1")
    def cacheKey(input: String): String = s"by-repeat/$input"
    def promptHash(input: String): Option[String] =
      if (opaque) None else Some(Hashing.sha256Hex(ujson.Str(input)))
    def run(input: String, context: CaseContext): Result[TargetOutput[String]] = {
      runs.computeIfAbsent((input, context.repeat), _ => new AtomicInteger).incrementAndGet()
      contexts.put((input, context.repeat), context)
      f(input, context.repeat).map(TargetOutput(_, Duration.Zero))
    }
    def count(input: String, repeat: Int): Int = Option(runs.get((input, repeat))).fold(0)(_.get)
    def total: Int                             = runs.values.asScala.map(_.get).sum
  }

  private val exact = Scorers.exactMatch[String]

  private def scorer(n: String, judged: Boolean = false)(
    f: (Example[String, String], String, CaseContext) => Result[Score]
  ): Scorer[String, String, String] =
    new Scorer[String, String, String] {
      def name: String     = n
      def kind: ScorerKind = if (judged) ScorerKind.Judge else ScorerKind.Deterministic
      def fingerprint: ScorerFingerprint =
        ScorerFingerprint(n, "1", if (judged) Some(JudgeRecord(ModelName("judge"), "rubric")) else None)
      def named(m: String): Scorer[String, String, String] = scorer(m, judged)(f)
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        f(example, output, context)
    }

  private def seedOf(text: String): Long =
    ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))).getLong

  // ---- the option ----

  "EvalOptions.repeats" should "default to 1, and a run with it lists one entry per case as before slice (g)" in {
    EvalOptions().repeats shouldBe 1
    EvalOptions().withRepeats(3).repeats shouldBe 3
    val run = Eval.run(dataset(("a", "x", Some("x"))), new ByRepeat((s, _) => Right(s)), Seq(exact)).value
    run.header.repeats shouldBe 1
    run.cases.head.outputs shouldBe Vector(ujson.Str("x"))
  }

  it should "be refused below 1 and above 100 as a Left, before any call" in {
    for (bad <- Seq(0, -1, 101, Int.MaxValue)) {
      val target = new ByRepeat((s, _) => Right(s))
      val result = Eval.run(dataset(("a", "x", None)), target, Seq(exact), EvalOptions().withRepeats(bad))
      result.left.value shouldBe a[ValidationError]
      result.left.value.message should include("repeats")
      target.total shouldBe 0
    }
    Eval.run(dataset(), new ByRepeat((s, _) => Right(s)), Seq(exact), EvalOptions().withRepeats(100)).isRight shouldBe
      true
  }

  // ---- the record ----

  it should "run every case `repeats` times and list outputs, cache flags and scores per repeat" in {
    val target = new ByRepeat((s, r) => Right(if (r == 1) s"$s!" else s))
    val run = Eval
      .run(dataset(("a", "x", Some("x")), ("b", "y", Some("y"))), target, Seq(exact), EvalOptions().withRepeats(3))
      .value
    run.header.repeats shouldBe 3
    run.cases.map(_.outputs) shouldBe Vector(
      Vector(ujson.Str("x"), ujson.Str("x!"), ujson.Str("x")),
      Vector(ujson.Str("y"), ujson.Str("y!"), ujson.Str("y"))
    )
    run.cases.map(_.cached) shouldBe Vector.fill(2)(Vector(false, false, false))
    run.cases.map(_.scores("exact_match").map(_.map(_.passed))) shouldBe Vector.fill(2)(
      Vector(Right(Some(true)), Right(Some(false)), Right(Some(true)))
    )
    run.cost.cases.map(_.latencies.size) shouldBe Vector(3, 3)
    for {
      in <- Seq("x", "y")
      r  <- 0 until 3
    } target.count(in, r) shouldBe 1
  }

  it should "take a metric's mean over every repeat, and pass a case only if every repeat passed" in {
    // a passes every repeat; b passes repeats 0 and 2 and fails repeat 1
    val target = new ByRepeat((s, r) => Right(if (s == "b" && r == 1) "wrong" else s))
    val run = Eval
      .run(dataset(("a", "a", Some("a")), ("b", "b", Some("b"))), target, Seq(exact), EvalOptions().withRepeats(3))
      .value
    val m = run.metric("exact_match").get
    m.n shouldBe 2
    m.mean.get shouldBe (5.0 / 6.0 +- 1e-12)
    m.passRate shouldBe Some(0.5)
  }

  it should "count a case one of whose repeats a scorer erred on under errors, out of n and the pass rate" in {
    val flaky = scorer("flaky") { (_, _, context) =>
      if (context.repeat == 2) Left(ValidationError("flaky", "no verdict")) else Right(Score.pass())
    }
    val run = Eval
      .run(
        dataset(("a", "a", None), ("b", "b", None)),
        new ByRepeat((s, _) => Right(s)),
        Seq(flaky),
        EvalOptions().withRepeats(3)
      )
      .value
    val m = run.metric("flaky").get
    m.errors shouldBe 2
    m.n shouldBe 0
    m.passRate shouldBe None
    m.mean shouldBe Some(1.0) // the four scores that are scores
  }

  // ---- seeds ----

  it should "give each repeat a seed drawn from the run seed, the example id and the repeat, repeat 0 keeping slice (b)'s" in {
    val target = new ByRepeat((s, _) => Right(s))
    Eval.run(dataset(("a", "x", None)), target, Seq(exact), EvalOptions().withRepeats(3).withSeed(42L)).value
    val seeds = (0 until 3).map(r => target.contexts.get(("x", r)).seed)
    seeds(0) shouldBe seedOf("42\u0000a")
    seeds(1) shouldBe seedOf("42\u0000a\u00001")
    seeds(2) shouldBe seedOf("42\u0000a\u00002")
    seeds.distinct.size shouldBe 3
    (0 until 3).map(r => target.contexts.get(("x", r)).repeat) shouldBe Vector(0, 1, 2)
    (0 until 3).map(r => target.contexts.get(("x", r)).exampleId) shouldBe Vector.fill(3)(ExampleId("a"))
  }

  it should "hand the scorers each repeat's context" in {
    val seen = new ConcurrentHashMap[Int, Long]()
    val recording = scorer("ctx") { (_, _, context) =>
      seen.put(context.repeat, context.seed); Right(Score.pass())
    }
    Eval.run(dataset(("a", "x", None)), new ByRepeat((s, _) => Right(s)), Seq(recording), EvalOptions().withRepeats(2))
    seen.asScala.toMap shouldBe Map(0 -> seedOf("0\u0000a"), 1 -> seedOf("0\u0000a\u00001"))
  }

  it should "write the same record for the same seed, whatever the concurrency, apart from cost" in {
    val data = dataset((1 to 6).map(i => (s"c$i", s"in$i", Some(s"in$i")))*)
    val target = new ByRepeat((s, r) => {
      Thread.sleep((7 * r + s.length) % 5L)
      Right(if ((s.hashCode + r) % 3 == 0) "other" else s)
    })
    def once(concurrency: Int) =
      Eval
        .run(
          data,
          target,
          Seq(exact, SelfConsistency.jaccard[String, String]()),
          EvalOptions().withRepeats(3).withConcurrency(concurrency).withSeed(7L)
        )
        .value
    val a = once(1)
    val b = once(4)
    a.header.withLlm4sVersion("") shouldBe b.header.withLlm4sVersion("")
    a.metrics shouldBe b.metrics
    a.cases shouldBe b.cases
  }

  // ---- failing, timed-out and stopped repeats ----

  it should "record a case one of whose repeats failed with that repeat's error and no output, and run no later repeat" in {
    val target = new ByRepeat((s, r) => if (s == "x" && r == 1) Left(ValidationError("flaky", "down")) else Right(s))
    val run = Eval
      .run(
        dataset(("a", "x", Some("x")), ("b", "y", Some("y"))),
        target,
        Seq(exact, SelfConsistency.jaccard[String, String]()),
        EvalOptions().withRepeats(3)
      )
      .value
    val a = run.cases.head
    a.error shouldBe Some("repeat 1: Invalid flaky: down")
    a.outputs shouldBe Vector.empty
    a.cached shouldBe Vector.empty
    a.scores shouldBe Map.empty
    target.count("x", 2) shouldBe 0
    run.cost.cases.head.latencies shouldBe Vector.empty
    // missing for every metric, self-consistency included: never a comparison of fewer outputs
    run.metric("exact_match").get.missing shouldBe 1
    run.metric("consistency.jaccard").get.missing shouldBe 1
    run.metric("consistency.jaccard").get.errors shouldBe 0
    run.metric("consistency.jaccard").get.n shouldBe 1
    run.cases(1).outputs.size shouldBe 3
  }

  it should "keep a failing case's error as it was with one repeat" in {
    val target = new ByRepeat((_, _) => Left(ValidationError("flaky", "down")))
    val run    = Eval.run(dataset(("a", "x", None)), target, Seq(exact)).value
    run.cases.head.error shouldBe Some("Invalid flaky: down")
  }

  it should "bound each repeat, not the whole case, by caseTimeout" in {
    // three repeats of 1 s each: the case takes 3 s, each repeat well under 2.5 s
    val target = new ByRepeat((s, _) => { Thread.sleep(1000); Right(s) })
    val run = Eval
      .run(dataset(("a", "x", None)), target, Seq(exact), EvalOptions().withRepeats(3).withCaseTimeout(2500.millis))
      .value
    run.cases.head.error shouldBe None
    run.cases.head.outputs.size shouldBe 3
  }

  it should "record a timed-out repeat as the case's error, interrupt it and run no later repeat" in {
    val interrupted = new AtomicBoolean(false)
    val target = new ByRepeat((s, r) =>
      if (s == "slow" && r == 1) {
        val until = System.nanoTime() + 30.seconds.toNanos
        while (!Thread.currentThread().isInterrupted && System.nanoTime() < until)
          java.util.concurrent.locks.LockSupport.parkNanos(10000000L)
        interrupted.set(Thread.currentThread().isInterrupted)
        Right(s)
      } else Right(s)
    )
    val started = System.nanoTime()
    val run = Eval
      .run(
        dataset(("a", "slow", None), ("b", "fast", None)),
        target,
        Seq(exact),
        // the fast case has this limit too, so it leaves room for a slow machine
        EvalOptions().withRepeats(3).withCaseTimeout(2.seconds)
      )
      .value
    (System.nanoTime() - started).nanos should be < 10.seconds
    run.cases.head.error shouldBe Some("repeat 1: timed out after 2 seconds")
    run.cases.head.outputs shouldBe Vector.empty
    target.count("slow", 2) shouldBe 0
    run.cases(1).outputs.size shouldBe 3
    eventually(interrupted.get shouldBe true)
  }

  it should "stop a case at the repeat a limit is reached, list it as not run and end Partial" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    val target = Target.prompt[String]("p", "1", client, ModelName("m"), CompletionOptions())(q =>
      Conversation(Seq(UserMessage(q)))
    )
    val run = Eval
      .run(
        dataset(("c1", "q1", Some("x")), ("c2", "q2", Some("x")), ("c3", "q3", Some("x"))),
        target,
        Seq(exact),
        EvalOptions().withRepeats(3).withConcurrency(1).withMaxCalls(4L)
      )
      .value
    client.callCount shouldBe 4
    run.header.outcome shouldBe RunOutcome.Partial("maxCalls 4 reached")
    run.cases.head.outputs.size shouldBe 3
    val c2 = run.cases(1)
    c2.outputs shouldBe Vector.empty
    c2.scores shouldBe Map.empty
    c2.error.get should startWith("not run: maxCalls 4 reached")
    c2.error.get should include("repeat 1")
    run.cases(2).error shouldBe Some("not run: maxCalls 4 reached")
    run.metric("exact_match").get.missing shouldBe 2
  }

  // ---- the output cache ----

  it should "cache outputs per (cache key, repeat): a hit on one repeat fills no other" in {
    val dir   = Files.createTempDirectory("eval-repeats-cache")
    val first = new ByRepeat((s, _) => Right(s), opaque = false)
    Eval.run(dataset(("a", "x", Some("x"))), first, Seq(exact), EvalOptions().withOutputCache(dir)).value
    first.total shouldBe 1

    val second = new ByRepeat((s, _) => Right(s), opaque = false)
    val run = Eval
      .run(dataset(("a", "x", Some("x"))), second, Seq(exact), EvalOptions().withOutputCache(dir).withRepeats(3))
      .value
    run.cases.head.cached shouldBe Vector(true, false, false)
    second.count("x", 0) shouldBe 0
    second.count("x", 1) shouldBe 1
    second.count("x", 2) shouldBe 1
    run.header.cacheHits shouldBe 1

    val third = new ByRepeat((s, _) => Right(s), opaque = false)
    val again = Eval
      .run(dataset(("a", "x", Some("x"))), third, Seq(exact), EvalOptions().withOutputCache(dir).withRepeats(3))
      .value
    again.cases.head.cached shouldBe Vector(true, true, true)
    third.total shouldBe 0
    again.header.cacheHits shouldBe 3 // outputs read from the cache, not cases
  }

  it should "share one judge score between repeats with the same output when the cache is set" in {
    val rubric      = Rubric("helpfulness", "Does it help?", JudgeScale.Graded(5))
    def judgeClient = ScriptedLLMClient.always(Reply.text("""{"reasoning": "fine", "score": 4}"""))
    val cached      = judgeClient
    val dir         = Files.createTempDirectory("eval-repeats-judge")
    val run = Eval
      .run(
        dataset(("a", "x", Some("x"))),
        new ByRepeat((_, _) => Right("same"), opaque = false),
        Seq(JudgeScorer.graded(cached, ModelName("judge"), rubric)),
        EvalOptions().withRepeats(3).withOutputCache(dir)
      )
      .value
    cached.callCount shouldBe 1
    run.cases.head.scores("judge.helpfulness").map(_.map(_.value)) shouldBe Vector.fill(3)(Right(0.75))

    val uncached = judgeClient
    Eval
      .run(
        dataset(("a", "x", Some("x"))),
        new ByRepeat((_, _) => Right("same")),
        Seq(JudgeScorer.graded(uncached, ModelName("judge"), rubric)),
        EvalOptions().withRepeats(3)
      )
      .value
    uncached.callCount shouldBe 3
  }

  // ---- interrupts ----

  it should "return a Left and start no later repeat when the caller is interrupted mid-repeat" in {
    val started = new CountDownLatch(1)
    val target = new ByRepeat((s, r) => {
      if (r == 1) {
        started.countDown()
        while (!Thread.currentThread().isInterrupted) java.util.concurrent.locks.LockSupport.parkNanos(10000000L)
      }
      Right(s)
    })
    val result      = new AtomicReference[Option[Result[EvalRun]]](None)
    val interrupted = new AtomicBoolean(false)
    // The run's pools take their threads from the caller's group, so the group lists every thread that could start a repeat.
    val group = new ThreadGroup("interrupted-run")
    val caller = new Thread(
      group,
      () => {
        result.set(Some(Eval.run(dataset(("a", "x", None)), target, Seq(exact), EvalOptions().withRepeats(3))))
        interrupted.set(Thread.currentThread().isInterrupted)
      }
    )
    caller.start()
    started.await(10, TimeUnit.SECONDS) shouldBe true
    val threads = new Array[Thread](64)
    val ofRun   = threads.take(group.enumerate(threads)).toVector.filterNot(_ eq caller)
    // the case's thread and the one running repeat 1
    ofRun.size should be >= 2
    caller.interrupt()
    caller.join(10000)
    caller.isAlive shouldBe false
    result.get.map(_.isLeft) shouldBe Some(true)
    interrupted.get shouldBe true
    // Once every thread of the run has ended no repeat can start, so the count below is final (review of #3971).
    ofRun.foreach(_.join(10000))
    ofRun.filter(_.isAlive) shouldBe Vector.empty
    group.activeCount shouldBe 0
    target.count("x", 2) shouldBe 0
  }

  // ---- the baseline output ----

  "EvalRun.baselineOutput" should "pick repeat 0 of a run with repeats" in {
    val run = Eval
      .run(dataset(("a", "x", None)), new ByRepeat((s, r) => Right(s"$s-$r")), Seq(exact), EvalOptions().withRepeats(3))
      .value
    EvalRun.baselineOutput(run)(ExampleId("a")) shouldBe Some("x-0")
  }

  private def eventually(check: => Unit): Unit = {
    val deadline = System.nanoTime() + 10.seconds.toNanos
    var last     = Option.empty[Throwable]
    var done     = false
    while (!done && System.nanoTime() < deadline)
      scala.util.Try(check) match {
        case scala.util.Success(_) => done = true
        case scala.util.Failure(e) => last = Some(e); Thread.sleep(20)
      }
    if (!done) throw last.get
  }
}
