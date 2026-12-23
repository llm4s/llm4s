package org.llm4s.agent.graph

import org.llm4s.error.ValidationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.*

class RetentionSweepSpec extends AnyFlatSpec with Matchers with EitherValues {

  "SweepPolicy" should "change nothing by default and refuse limits outside its bounds" in {
    SweepPolicy() shouldBe SweepPolicy.keepAll
    SweepPolicy.keepAll.retention shouldBe RetentionPolicy.keepAll
    SweepPolicy.keepAll.tombstoneAge shouldBe None
    SweepPolicy.keepAll.batchSize shouldBe SweepPolicy.DefaultBatchSize
    SweepPolicy.of(batchSize = 0).isLeft shouldBe true
    SweepPolicy.of(batchSize = SweepPolicy.MaxBatchSize + 1).isLeft shouldBe true
    SweepPolicy.of(tombstoneAge = Some(0.seconds)).isLeft shouldBe true
    SweepPolicy.of(tombstoneAge = Some(1.day), batchSize = SweepPolicy.MaxBatchSize).value.batchSize shouldBe 1000
    an[IllegalArgumentException] should be thrownBy SweepPolicy.keepAll.withBatchSize(0)
    SweepPolicy.keepAll.withTombstoneAge(1.day).withTombstoneAge(None).tombstoneAge shouldBe None
    SweepPolicy.keepAll.withRetention(RetentionPolicy(maxCheckpoints = Some(2))).retention.maxCheckpoints shouldBe
      Some(2)
  }

  it should "remove no thread by default, set threadAge through its setters and refuse a non-positive one" in {
    SweepPolicy.keepAll.threadAge shouldBe None

    val base = SweepPolicy(RetentionPolicy(maxCheckpoints = Some(2)), Some(7.days), 50)
    base.withThreadAge(90.days) shouldBe SweepPolicy(base.retention, Some(7.days), 50, Some(90.days))
    base.withThreadAge(90.days).withThreadAge(None) shouldBe base

    Seq(Duration.Zero, -1.second).foreach { age =>
      val error = SweepPolicy.of(threadAge = Some(age)).left.value
      error shouldBe a[ValidationError]
      error.message should include("threadAge")
    }
    SweepPolicy.of(threadAge = Some(1.second)).value.threadAge shouldBe Some(1.second)

    val all = SweepPolicy.of(batchSize = 0, tombstoneAge = Some(0.seconds), threadAge = Some(0.seconds)).left.value
    all.message should (include("batchSize").and(include("tombstoneAge")).and(include("threadAge")))

    an[IllegalArgumentException] should be thrownBy SweepPolicy(threadAge = Some(0.seconds))
    an[IllegalArgumentException] should be thrownBy SweepPolicy.keepAll.withThreadAge(0.seconds)
  }

  "SweepGuard.of" should "answer only for the threads it is asked about" in {
    val guard = SweepGuard.of(Map(ThreadId("a") -> Set(RunId("r")), ThreadId("b") -> Set.empty))
    guard.retained(Vector(ThreadId("a"), ThreadId("c"))).value shouldBe Map(ThreadId("a") -> Set(RunId("r")))
    SweepGuard.none.retained(Vector(ThreadId("a"))).value shouldBe empty
  }

  "RetentionSweep.kept" should "keep what the policy keeps, then the newest checkpoint of each protected run" in {
    val at      = Instant.parse("2026-10-21T00:00:00Z")
    val history = Vector("a1" -> "a", "a2" -> "a", "b1" -> "b", "c1" -> "c")
    val (byPolicy, evidence) =
      RetentionSweep.kept(history, RetentionPolicy(maxCheckpoints = Some(1)), None, _ => at, _._2, Set(RunId("a")))
    byPolicy.map(_._1) shouldBe Vector("c1")
    evidence.map(_._1) shouldBe Vector("a2")
    // a protected run whose newest checkpoint the policy keeps adds nothing
    RetentionSweep.kept(history, RetentionPolicy.keepAll, None, _ => at, _._2, Set(RunId("c")))._2 shouldBe empty
    RetentionSweep.kept(
      Vector.empty[(String, String)],
      RetentionPolicy.keepAll,
      None,
      _ => at,
      _._2,
      Set.empty
    ) shouldBe
      ((Vector.empty, Vector.empty))
  }

  "RetentionSweep.next" should "name the page's last thread only when another follows" in {
    val ids = Vector("a", "b", "c").map(ThreadId(_))
    RetentionSweep.next(ids, 2) shouldBe Some(ThreadId("b"))
    RetentionSweep.next(ids, 3) shouldBe None
  }

  "SweepPage" should "set each field on its own" in {
    val page = SweepPage(3, 1, None)
    page.withExamined(5) shouldBe SweepPage(5, 1, None)
    page.withReclaimed(2) shouldBe SweepPage(3, 2, None)
    page.withNext(ThreadId("t")).next shouldBe Some(ThreadId("t"))
    page.withNext(ThreadId("t")).withNext(None) shouldBe page
  }
}
