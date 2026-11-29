package org.llm4s.agent.graph

import org.llm4s.error.CancelledError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }

/**
 * #3323: a stop that lands between an unverifiable effect's intent write and the effect. The effect does not run,
 * and the begun record stays; recovery cannot tell that window from a stop during the effect, so it treats the effect
 * as one that may have run: refused for the model to decide on, or run again only when the tool is idempotent.
 */
class StopAfterIntentSpec extends AnyFlatSpec with Matchers with EitherValues {

  /** A journal that records a stop as soon as an intent is written: the stop lands right after the write. */
  final private class StopOnIntent(stop: AtomicBoolean) extends EffectJournal:
    private val inner                                        = EffectJournal.local()
    def lookup(key: EffectKey): Result[Option[EffectRecord]] = inner.lookup(key)
    def write(record: EffectRecord): Result[Unit] =
      if record.body.isInstanceOf[EffectBody.Begun] then stop.set(true)
      inner.write(record)

  private type Result[A] = org.llm4s.types.Result[A]

  private def context(journal: EffectJournal, stop: AtomicBoolean): RunContext =
    new RunContext(
      RunConfig(),
      RunPosition(ThreadId("t"), RunId("r"), "", TaskId("task"), NodeId("node"), 0),
      NodeEventSink.none,
      journal = journal,
      stopped = () => stop.get
    )

  private def attempt(ctx: RunContext, idempotent: Boolean, ran: AtomicInteger): Result[Int] =
    ReplayGuard.unverifiable[Int](ctx, ctx.effectKey("log.append", "log"), idempotent)(Right(ran.incrementAndGet()))

  "A stop between an unverifiable effect's intent and the effect" should "not run it, and leave its intent begun" in {
    val stop    = new AtomicBoolean(false)
    val journal = new StopOnIntent(stop)
    val ran     = new AtomicInteger()
    attempt(context(journal, stop), idempotent = false, ran).left.value shouldBe a[CancelledError]
    ran.get shouldBe 0
    val key = context(journal, stop).effectKey("log.append", "log")
    journal.lookup(key).value.map(_.body) shouldBe Some(EffectBody.Begun(EffectIntent.Unverifiable))
  }

  it should "be refused on recovery, as an effect that may have run, unless the tool is idempotent" in {
    val stop    = new AtomicBoolean(false)
    val journal = new StopOnIntent(stop)
    val ran     = new AtomicInteger()
    attempt(context(journal, stop), idempotent = false, ran).isLeft shouldBe true
    stop.set(false)
    // recovery: the same task, the same key, no stop
    val recovered = new AtomicBoolean(false)
    attempt(context(journal, recovered), idempotent = false, ran).left.value shouldBe a[GraphError.EffectReplayRefused]
    ran.get shouldBe 0
    attempt(context(journal, recovered), idempotent = true, ran).value shouldBe 1
  }
}
