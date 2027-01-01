package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  Completion,
  CompletionOptions,
  Conversation,
  StreamedChunk,
  TokenUsage,
  UserMessage
}
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.trace.NoOpTracing
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{ AtomicInteger, AtomicLong, AtomicReference }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/** `Eval.run` (docs/design/llm4s-eval.md, "The runner" and "The run record"). */
class EvalSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def dataset(cases: (String, String, Option[String])*): Dataset[String, String] =
    Dataset[String, String](
      id = DatasetId("d"),
      name = "set",
      description = "",
      examples = cases.toList.map { case (id, in, ref) => Example[String, String](ExampleId(id), in, ref) },
      createdAt = Instant.EPOCH
    )

  private def echo = Target.fn[String, String]("echo", "1")(s => Right(s))

  private val exact = Scorers.exactMatch[String]

  /** A deterministic scorer with no pass flag: the output's length over 10, capped at 1. */
  final private class Length(val name: String = "length") extends Scorer[String, String, String] {
    def kind: ScorerKind               = ScorerKind.Deterministic
    def fingerprint: ScorerFingerprint = ScorerFingerprint(name, "1")
    def named(n: String): Length       = new Length(n)
    def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
      Score.of(math.min(1.0, output.length / 10.0))
  }

  /** A scorer built from a function, for the specs that need one to fail or record. */
  private def scorer(n: String)(
    f: (Example[String, String], String, CaseContext) => Result[Score]
  ): Scorer[String, String, String] =
    new Scorer[String, String, String] {
      def name: String                                     = n
      def kind: ScorerKind                                 = ScorerKind.Deterministic
      def fingerprint: ScorerFingerprint                   = ScorerFingerprint(n, "1")
      def named(m: String): Scorer[String, String, String] = scorer(m)(f)
      def score(example: Example[String, String], output: String, context: CaseContext): Result[Score] =
        f(example, output, context)
    }

  /** A client whose every completion costs `cost` USD. */
  final private class PricedClient(cost: BigDecimal) extends LLMClient {
    val calls = new AtomicInteger
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      calls.incrementAndGet()
      Right(
        Completion(
          id = "p",
          created = Instant.EPOCH,
          model = ModelName("priced"),
          message = AssistantMessage("x"),
          usage = Some(TokenUsage(1, 1, 2)),
          estimatedCost = Some(cost)
        )
      )
    }
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 1000
    def reserveCompletion: Int = 100
  }

  private def promptOn(client: LLMClient) =
    Target.prompt[String]("p", "1", client, ModelName("m"), CompletionOptions())(q => Conversation(Seq(UserMessage(q))))

  private def five = dataset((1 to 5).map(i => (s"c$i", s"in$i", Some(s"in$i")))*)

  "Eval.run" should "score every case and list the cases sorted by id, whatever the dataset's order" in {
    val run = Eval.run(dataset(("b", "x", Some("x")), ("a", "y", Some("z"))), echo, Seq(exact)).value
    run.cases.map(_.exampleId.value) shouldBe Vector("a", "b")
    run.cases.map(_.outputs) shouldBe Vector(Vector(ujson.Str("y")), Vector(ujson.Str("x")))
    run.cases.map(_.cached) shouldBe Vector(Vector(false), Vector(false))
    run.cases.map(_.scores("exact_match").map(_.map(_.passed))) shouldBe Vector(
      Vector(Right(Some(false))),
      Vector(Right(Some(true)))
    )
    run.header.outcome shouldBe RunOutcome.Complete
  }

  it should "pin the dataset, target, scorers, models, seed, labels and version in the header" in {
    val data   = dataset(("a", "q", Some("ok")))
    val client = ScriptedLLMClient.always(Reply.text("ok").withModel("answered-by"))
    val run = Eval
      .run(
        data,
        promptOn(client),
        Seq(new Length(), exact),
        EvalOptions().withSeed(7L).withLabels(Map("git" -> "abc"))
      )
      .value
    val header = run.header
    header.dataset.name shouldBe "set"
    header.dataset.version shouldBe DatasetVersion.of(data)
    header.dataset.cases shouldBe 1
    header.target shouldBe promptOn(client).fingerprint
    header.models shouldBe Vector(ModelName("answered-by"))
    header.scorers.map(_.name) shouldBe Vector("exact_match", "length")
    header.seed shouldBe 7L
    header.repeats shouldBe 1
    header.cacheHits shouldBe 0
    header.labels shouldBe Map("git" -> "abc")
    header.llm4sVersion should not be empty
  }

  it should "store each case's prompt hash" in {
    val target = promptOn(ScriptedLLMClient.always(Reply.text("x")))
    val run    = Eval.run(dataset(("a", "q", None)), target, Seq(new Length())).value
    run.cases.head.promptHash shouldBe target.promptHash("q")
    Eval.run(dataset(("a", "q", None)), echo, Seq(new Length())).value.cases.head.promptHash shouldBe None
  }

  it should "refuse a scorer name outside [a-z0-9_.-]+ before any call" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    Seq("Exact", "", "a b", "é", "a/b").foreach { bad =>
      Eval.run(dataset(("a", "q", None)), promptOn(client), Seq(new Length(bad))).isLeft shouldBe true
    }
    client.callCount shouldBe 0
    Eval.run(dataset(("a", "q", None)), echo, Seq(new Length("judge.helpful-2_x"))).isRight shouldBe true
  }

  it should "refuse two scorers with one name before any call" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    val result = Eval.run(dataset(("a", "q", Some("x"))), promptOn(client), Seq(exact, new Length("exact_match")))
    result.left.value.message should include("exact_match")
    client.callCount shouldBe 0
  }

  it should "refuse a dataset with a repeated example id before any call" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    Eval.run(dataset(("a", "q", None), ("a", "r", None)), promptOn(client), Seq(new Length())).isLeft shouldBe true
    client.callCount shouldBe 0
  }

  it should "refuse options it cannot run with" in {
    val data = dataset(("a", "q", None))
    Eval.run(data, echo, Seq(new Length()), EvalOptions().withConcurrency(0)).isLeft shouldBe true
    Eval.run(data, echo, Seq(new Length()), EvalOptions().withCaseTimeout(Duration.Zero)).isLeft shouldBe true
    Eval.run(data, echo, Seq(new Length()), EvalOptions().withMaxCalls(-1L)).isLeft shouldBe true
    Eval.run(data, echo, Seq(new Length()), EvalOptions().withMaxCost(BigDecimal(-1))).isLeft shouldBe true
  }

  it should "record a failed target as the case's error, and count the case as missing for every metric" in {
    val target =
      Target.fn[String, String]("f", "1")(s => if (s == "bad") Left(ValidationError("input", "refused")) else Right(s))
    val run = Eval.run(dataset(("a", "ok", Some("ok")), ("b", "bad", Some("bad"))), target, Seq(exact)).value
    val b   = run.cases.find(_.exampleId.value == "b").get
    b.error shouldBe Some("Invalid input: refused")
    b.outputs shouldBe Vector.empty
    b.scores shouldBe Map.empty
    val m = run.metric("exact_match").get
    (m.n, m.errors, m.missing) shouldBe ((1, 0, 1))
    m.mean shouldBe Some(1.0)
  }

  it should "record a target that throws as the case's error, not fail the run" in {
    val target = Target.fn[String, String]("f", "1")(_ => throw new IllegalStateException("kaboom"))
    val run    = Eval.run(dataset(("a", "q", None)), target, Seq(new Length())).value
    run.cases.head.error.get should include("kaboom")
    run.metric("length").get.missing shouldBe 1
  }

  it should "count a scorer's Left as an error, left out of the mean, never a zero" in {
    val flaky = scorer("flaky")((example, _, _) =>
      if (example.id.value == "b") Left(ValidationError("judge", "unreadable")) else Score.of(1.0)
    )
    val run = Eval.run(dataset(("a", "x", None), ("b", "y", None)), echo, Seq(flaky)).value
    val m   = run.metric("flaky").get
    (m.n, m.errors, m.missing) shouldBe ((1, 1, 0))
    m.mean shouldBe Some(1.0)
    run.cases.find(_.exampleId.value == "b").get.scores("flaky") shouldBe Vector(Left("Invalid judge: unreadable"))
  }

  it should "count a scorer that throws as an error" in {
    val throwing = scorer("throws")((_, _, _) => throw new RuntimeException("bad scorer"))
    val run      = Eval.run(dataset(("a", "x", None)), echo, Seq(throwing, new Length())).value
    run.metric("throws").get.errors shouldBe 1
    run.cases.head.scores("throws").head.left.value should include("bad scorer")
    run.metric("length").get.n shouldBe 1
  }

  it should "give the pass rate over the cases with a pass flag, and none when no score has one" in {
    val data = dataset(("a", "x", Some("x")), ("b", "y", Some("y")), ("c", "z", Some("z")), ("d", "w", Some("v")))
    val run  = Eval.run(data, echo, Seq(exact, new Length())).value
    run.metric("exact_match").get.passRate shouldBe Some(0.75)
    run.metric("exact_match").get.mean shouldBe Some(0.75)
    run.metric("length").get.passRate shouldBe None
  }

  it should "give no mean for a metric no case was scored on" in {
    val target = Target.fn[String, String]("f", "1")(_ => Left(ValidationError("x", "no")))
    val m      = Eval.run(dataset(("a", "q", None)), target, Seq(new Length())).value.metric("length").get
    m.mean shouldBe None
    m.passRate shouldBe None
    (m.n, m.errors, m.missing) shouldBe ((0, 0, 1))
  }

  it should "list every metric, sorted by name, for an empty dataset" in {
    val run = Eval.run(dataset(), echo, Seq(new Length("z"), new Length("a"))).value
    run.cases shouldBe Vector.empty
    run.metrics.map(_.name) shouldBe Vector("a", "z")
    run.header.outcome shouldBe RunOutcome.Complete
  }

  it should "start no case once maxCalls is reached, and end Partial, listing the cases it did not run" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    val run = Eval
      .run(five, promptOn(client), Seq(exact), EvalOptions().withConcurrency(1).withMaxCalls(2L))
      .value
    client.callCount shouldBe 2
    run.header.outcome shouldBe RunOutcome.Partial("maxCalls 2 reached")
    run.cases.map(_.exampleId.value) shouldBe Vector("c1", "c2", "c3", "c4", "c5")
    run.cases.drop(2).map(_.error) shouldBe Vector.fill(3)(Some("not run: maxCalls 2 reached"))
    run.metric("exact_match").get.missing shouldBe 3
    run.cost.calls shouldBe 2
  }

  it should "end Partial(\"cost unknown\") at the first unpriced call when maxCost is set" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    val run = Eval
      .run(five, promptOn(client), Seq(exact), EvalOptions().withConcurrency(1).withMaxCost(BigDecimal(100)))
      .value
    client.callCount shouldBe 1
    run.header.outcome shouldBe RunOutcome.Partial("cost unknown")
  }

  it should "end Partial once the cost reaches maxCost" in {
    val client = new PricedClient(BigDecimal("0.01"))
    val run = Eval
      .run(five, promptOn(client), Seq(exact), EvalOptions().withConcurrency(1).withMaxCost(BigDecimal("0.03")))
      .value
    client.calls.get shouldBe 3
    run.header.outcome shouldBe RunOutcome.Partial("maxCost 0.03 reached")
    run.cost.usage.totalCost shouldBe BigDecimal("0.03")
    run.cost.unpricedCalls shouldBe 0
  }

  it should "not count a failed call as unpriced, so failures never end a maxCost run" in {
    val client = ScriptedLLMClient.always(Reply.failure(ValidationError("m", "down")))
    val run = Eval
      .run(five, promptOn(client), Seq(exact), EvalOptions().withConcurrency(1).withMaxCost(BigDecimal(1)))
      .value
    client.callCount shouldBe 5
    run.header.outcome shouldBe RunOutcome.Complete
    run.cost.calls shouldBe 5
    run.cost.unpricedCalls shouldBe 0
  }

  it should "read the limits and the totals from the run meter when one is set, scorer calls included" in {
    val runMeter = new Meter
    val judge    = Eval.meter(ScriptedLLMClient.always(Reply.text("1")), runMeter)
    val judging = scorer("judged")((_, out, _) =>
      judge.complete(Conversation(Seq(UserMessage(out))), CompletionOptions()).flatMap(_ => Score.of(1.0))
    )
    val run = Eval
      .run(five, echo, Seq(judging), EvalOptions().withConcurrency(1).withMaxCalls(2L).withMeter(runMeter))
      .value
    run.header.outcome shouldBe RunOutcome.Partial("maxCalls 2 reached")
    run.metric("judged").get.n shouldBe 2
    run.cost.calls shouldBe 2
    run.cost.calls shouldBe runMeter.calls
  }

  it should "sum the case meters when no run meter is set, and attribute each case's calls to it" in {
    val client = ScriptedLLMClient.always(Reply.text("x").withUsage(TokenUsage(3, 1, 4)))
    val run    = Eval.run(dataset(("a", "q", None), ("b", "r", None)), promptOn(client), Seq(new Length())).value
    run.cost.calls shouldBe 2
    run.cost.usage.inputTokens shouldBe 6
    run.cost.unpricedCalls shouldBe 2
    run.cost.cases.map(c => (c.exampleId.value, c.calls, c.usage.inputTokens)) shouldBe Vector(("a", 1, 3), ("b", 1, 3))
    run.cost.cases.map(_.latencies.size) shouldBe Vector(1, 1)
    run.cost.startedAt.isAfter(run.cost.finishedAt) shouldBe false
  }

  it should "end a case that runs past caseTimeout with an error, interrupting it, and go on" in {
    val target = Target.fn[String, String]("slow", "1") { s =>
      if (s == "slow") Thread.sleep(30000)
      Right(s)
    }
    val started = System.nanoTime()
    val run = Eval
      .run(
        dataset(("a", "slow", None), ("b", "fast", None)),
        target,
        Seq(new Length()),
        EvalOptions().withCaseTimeout(200.millis)
      )
      .value
    (System.nanoTime() - started).nanos should be < 10.seconds
    run.cases.head.error.get should include("timed out")
    run.cases.head.outputs shouldBe Vector.empty
    run.cases(1).outputs shouldBe Vector(ujson.Str("fast"))
    run.metric("length").get.missing shouldBe 1
  }

  it should "keep a timed-out case's output and mark the scorers that had not finished as errors" in {
    val slow = scorer("slow") { (_, _, _) =>
      Thread.sleep(30000); Score.of(1.0)
    }
    val run = Eval
      .run(dataset(("a", "x", None)), echo, Seq(slow), EvalOptions().withCaseTimeout(200.millis))
      .value
    run.cases.head.outputs shouldBe Vector(ujson.Str("x"))
    run.cases.head.scores("slow").head.left.value should include("timed out")
    run.metric("slow").get.errors shouldBe 1
  }

  it should "run at most `concurrency` cases at once" in {
    val running = new AtomicInteger
    val most    = new AtomicInteger
    val target = Target.fn[String, String]("t", "1") { s =>
      val now = running.incrementAndGet()
      most.accumulateAndGet(now, math.max)
      Thread.sleep(40)
      running.decrementAndGet()
      Right(s)
    }
    val data = dataset((1 to 12).map(i => (f"c$i%02d", "x", None))*)
    Eval.run(data, target, Seq(new Length()), EvalOptions().withConcurrency(3)).isRight shouldBe true
    most.get should be <= 3
    most.get should be >= 2
    most.set(0)
    Eval.run(data, target, Seq(new Length()), EvalOptions().withConcurrency(1)).isRight shouldBe true
    most.get shouldBe 1
  }

  it should "return a Left, interrupt its case's worker and keep the interrupt flag when the caller is interrupted" in {
    val started       = new java.util.concurrent.CountDownLatch(1)
    val workerStopped = new java.util.concurrent.CountDownLatch(1)
    val target = Target.fn[String, String]("blocks", "1") { s =>
      started.countDown()
      while (!Thread.currentThread().isInterrupted) java.util.concurrent.locks.LockSupport.parkNanos(10000000L)
      workerStopped.countDown()
      Right(s)
    }
    val result      = new AtomicReference[Option[Result[EvalRun]]](None)
    val interrupted = new java.util.concurrent.atomic.AtomicBoolean(false)
    val caller = new Thread(() => {
      result.set(Some(Eval.run(dataset(("a", "x", None)), target, Seq(new Length()))))
      interrupted.set(Thread.currentThread().isInterrupted)
    })
    caller.start()
    started.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    caller.interrupt()
    caller.join(10000)
    caller.isAlive shouldBe false
    result.get.map(_.isLeft) shouldBe Some(true)
    interrupted.get shouldBe true
    workerStopped.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
  }

  it should "end a case whose target ignores interrupts at caseTimeout, and return" in {
    val release = new java.util.concurrent.atomic.AtomicBoolean(false)
    val target = Target.fn[String, String]("busy", "1") { s =>
      val cap = System.nanoTime() + 30.seconds.toNanos
      while (!release.get && System.nanoTime() < cap) {}
      Right(s)
    }
    val started = System.nanoTime()
    val run =
      // scalafix:off DisableSyntax.NoKeywordFinally
      try
        Eval
          .run(dataset(("a", "x", None)), target, Seq(new Length()), EvalOptions().withCaseTimeout(200.millis))
          .value
      finally release.set(true)
      // scalafix:on DisableSyntax.NoKeywordFinally
    (System.nanoTime() - started).nanos should be < 10.seconds
    run.cases.head.error.get should include("timed out")
    run.metric("length").get.missing shouldBe 1
  }

  /** A string output whose writer throws `error` for the input `"bad"`, and writes any other. */
  final private case class Fragile(text: String)
  private def fragile(error: () => Throwable): upickle.default.ReadWriter[Fragile] =
    upickle.default
      .readwriter[String]
      .bimap[Fragile](f => if (f.text == "bad") throw error() else f.text, Fragile(_))

  private def fragileScorer: Scorer[String, String, Fragile] = new Scorer[String, String, Fragile] {
    def name: String                                      = "fragile"
    def kind: ScorerKind                                  = ScorerKind.Deterministic
    def fingerprint: ScorerFingerprint                    = ScorerFingerprint(name, "1")
    def named(n: String): Scorer[String, String, Fragile] = this
    def score(example: Example[String, String], output: Fragile, context: CaseContext): Result[Score] = Score.of(1.0)
  }

  /** Runs on a thread of its own, so a run that hangs fails the spec instead of blocking it. */
  private def runAside(run: => Result[EvalRun]): Option[Result[EvalRun]] = {
    val result = new AtomicReference[Option[Result[EvalRun]]](None)
    val caller = new Thread(() => result.set(Some(run)))
    // a daemon: a run that hangs must not keep sbt's JVM alive
    caller.setDaemon(true)
    caller.start()
    caller.join(10000)
    result.get
  }

  it should "record an output whose writer overflows the stack as that case's error, and score the others" in {
    given upickle.default.ReadWriter[Fragile] = fragile(() => new StackOverflowError("writer recursed"))
    val target                                = Target.fn[String, Fragile]("fragile", "1")(s => Right(Fragile(s)))
    val run = runAside(
      Eval.run(
        dataset(("a", "bad", None), ("b", "good", None)),
        target,
        Seq(fragileScorer),
        EvalOptions().withConcurrency(1)
      )
    ).getOrElse(fail("Eval.run did not return")).value
    run.header.outcome shouldBe RunOutcome.Complete
    val a = run.cases.find(_.exampleId.value == "a").get
    a.error.get should include("cannot be written")
    a.error.get should include("writer recursed")
    a.outputs shouldBe Vector.empty
    val b = run.cases.find(_.exampleId.value == "b").get
    b.outputs shouldBe Vector(ujson.Str("good"))
    b.scores("fragile").head.isRight shouldBe true
    val m = run.metric("fragile").get
    (m.n, m.missing) shouldBe ((1, 1))
  }

  it should "release a case's slot when another fatal error ends it, so the run returns instead of hanging" in {
    given upickle.default.ReadWriter[Fragile] = fragile(() => new NoClassDefFoundError("writer linkage"))
    val target                                = Target.fn[String, Fragile]("fragile", "1")(s => Right(Fragile(s)))
    val result = runAside(
      Eval.run(
        dataset(("a", "bad", None), ("b", "good", None)),
        target,
        Seq(fragileScorer),
        EvalOptions().withConcurrency(1)
      )
    )
    result.getOrElse(fail("Eval.run did not return")).left.value.message should include("writer linkage")
  }

  // #3678 merge review: a fatal writer error used to surface only after every remaining case had run (and paid).
  it should "start no case after an output writer's fatal error, and return a Left" in {
    given upickle.default.ReadWriter[Fragile] = fragile(() => new NoClassDefFoundError("writer linkage"))
    val calls                                 = new AtomicInteger
    val target = Target.fn[String, Fragile]("fragile", "1") { s =>
      calls.incrementAndGet()
      Right(Fragile(s))
    }
    val result = runAside(
      Eval.run(
        dataset(("a", "bad", None), ("b", "good", None), ("c", "good", None), ("d", "good", None)),
        target,
        Seq(fragileScorer),
        EvalOptions().withConcurrency(1)
      )
    )
    result.getOrElse(fail("Eval.run did not return")).left.value.message should include("writer linkage")
    calls.get shouldBe 1
  }

  it should "run no case when maxCalls or maxCost is 0" in {
    val client  = ScriptedLLMClient.always(Reply.text("x"))
    val byCalls = Eval.run(five, promptOn(client), Seq(exact), EvalOptions().withMaxCalls(0L)).value
    byCalls.header.outcome shouldBe RunOutcome.Partial("maxCalls 0 reached")
    val byCost = Eval.run(five, promptOn(client), Seq(exact), EvalOptions().withMaxCost(BigDecimal(0))).value
    byCost.header.outcome shouldBe RunOutcome.Partial("maxCost 0 reached")
    client.callCount shouldBe 0
    Seq(byCalls, byCost).foreach { run =>
      run.cases.flatMap(_.outputs) shouldBe Vector.empty
      run.metric("exact_match").get.missing shouldBe 5
    }
  }

  // Expected values from the design's formula ("Reproducibility": the first 8 bytes, big-endian, of the sha-256 of
  // "<run seed>\u0000<example id>"), computed with Python's hashlib, not with this code.
  it should "draw a case's seed from the sha-256 of the run seed and the example id" in {
    Runner.caseSeed(0L, ExampleId("a")) shouldBe 6852966567523245171L
    Runner.caseSeed(7L, ExampleId("fr")) shouldBe 7219897509903975444L
    Runner.caseSeed(-3L, ExampleId("case-é")) shouldBe -4910477467664410487L
  }

  // Eval.run's contract: a Left only for what it can refuse before any call; the dataset's version is pinned in the
  // header, so a dataset that cannot be hashed is such a refusal.
  it should "refuse a dataset whose writer throws before any target call" in {
    import EvalSpec.Picky
    val calls = new AtomicInteger
    val target = Target.fn[Picky, String]("t", "1") { p =>
      calls.incrementAndGet(); Right(p.text)
    }
    val data = Dataset[Picky, String](
      id = DatasetId("d"),
      name = "picky",
      description = "",
      examples = List(Example(ExampleId("a"), Picky("ok"), None), Example(ExampleId("b"), Picky("boom"), None)),
      createdAt = Instant.EPOCH
    )
    val scorer = new Scorer[Picky, String, String] {
      def name: String                                    = "s"
      def kind: ScorerKind                                = ScorerKind.Deterministic
      def fingerprint: ScorerFingerprint                  = ScorerFingerprint(name, "1")
      def named(n: String): Scorer[Picky, String, String] = this
      def score(example: Example[Picky, String], output: String, context: CaseContext): Result[Score] = Score.of(1.0)
    }
    Eval.run(data, target, Seq(scorer)).left.value.message should include("boom")
    calls.get shouldBe 0
  }

  // The design ("The runner"): a case past caseTimeout is interrupted and recorded as timed out. Its scorers, which in
  // slice (c) may be paid judge calls, must not run for it afterwards, outside the run's totals and limits.
  it should "not score a timed-out case whose target ignores the interrupt and returns late" in {
    // The target blocks until this test releases it, so it returns only once Eval.run has returned and the supervisor
    // has certainly acted on the timeout. It ignores the interrupt the timeout sends and reports it, so the test waits
    // on signals rather than on the clock: the case timeout is only long enough that the case's worker has started.
    val started     = new java.util.concurrent.CountDownLatch(1)
    val interrupted = new java.util.concurrent.CountDownLatch(1)
    val release     = new java.util.concurrent.CountDownLatch(1)
    val returned    = new java.util.concurrent.CountDownLatch(1)
    // scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
    def released(): Boolean =
      try { release.await(); true }
      catch { case _: InterruptedException => interrupted.countDown(); false }
    // scalafix:on DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
    val target = Target.fn[String, String]("late", "1") { s =>
      started.countDown()
      while (!released()) {}
      returned.countDown()
      Right(s)
    }
    val scored     = new AtomicInteger
    val scoredOnce = new java.util.concurrent.CountDownLatch(1)
    val counting = scorer("counting") { (_, _, _) =>
      scored.incrementAndGet(); scoredOnce.countDown(); Score.of(1.0)
    }
    val run = Eval
      .run(
        dataset(("a", "x", None)),
        target,
        Seq(counting, new Length()),
        EvalOptions().withCaseTimeout(2.seconds)
      )
      .value
    started.await(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    interrupted.await(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    run.cases.head.error.get should include("timed out")
    release.countDown()
    returned.await(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    // the score that must never arrive: waiting for it can only fail the test when the runner does score the case
    scoredOnce.await(1, java.util.concurrent.TimeUnit.SECONDS) shouldBe false
    scored.get shouldBe 0
  }

  // RFC 0013 item 3: a Set is written as a sorted array, in an output as anywhere in the record.
  it should "write an output's Set as a sorted array, whatever its iteration order" in {
    val target = Target.fn[String, Set[String]]("sets", "1")(s => Right(if (s == "a") Set("y", "x") else Set("x", "y")))
    val run = Eval
      .run(
        dataset(("a", "a", None), ("b", "b", None)),
        target,
        Seq(scorer("any")((_, _, _) => Score.of(1.0)).on[Set[String]](_.mkString))
      )
      .value
    run.cases.map(_.outputs) shouldBe Vector(Vector(ujson.Arr("x", "y")), Vector(ujson.Arr("x", "y")))
  }

  it should "give each case a seed drawn from the run seed and its id, whatever the concurrency" in {
    def seeds(options: EvalOptions): Map[String, Long] = {
      val seen = new ConcurrentHashMap[String, Long]()
      val recording = scorer("seed") { (example, _, context) =>
        seen.put(example.id.value, context.seed)
        Score.of(1.0)
      }
      Eval.run(five, echo, Seq(recording), options).value
      seen.asScala.toMap
    }
    val one  = seeds(EvalOptions().withConcurrency(1))
    val four = seeds(EvalOptions().withConcurrency(4))
    one shouldBe four
    one.values.toSet.size shouldBe 5
    seeds(EvalOptions().withSeed(1L)) should not be one
  }

  it should "hand every case the run's tracing, its id and repeat 0" in {
    val tracing = new NoOpTracing()
    val seen    = new AtomicLong
    val checking = scorer("ctx") { (example, _, context) =>
      if ((context.tracing eq tracing) && context.exampleId == example.id && context.repeat == 0) seen.incrementAndGet()
      Score.of(1.0)
    }
    Eval.run(five, echo, Seq(checking), tracing = tracing).value
    seen.get shouldBe 5
  }
}

object EvalSpec {

  /** An input whose writer throws for the text `boom`, as a custom `Writer` may. */
  final case class Picky(text: String)
  object Picky {
    given upickle.default.ReadWriter[Picky] = upickle.default
      .readwriter[String]
      .bimap[Picky](
        p => if (p.text == "boom") throw new IllegalArgumentException("cannot write boom") else p.text,
        Picky(_)
      )
  }
}
