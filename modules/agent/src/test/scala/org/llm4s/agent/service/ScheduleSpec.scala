package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.error.ValidationError
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Instant, ZoneId, ZoneOffset }
import scala.concurrent.duration.*

/**
 * `ScheduleId` and `Schedule` (#2446, slice C2 of `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`,
 * §Public API): an id is 1 to 64 characters of `A-Z a-z 0-9 _ . -`; a schedule's defaults are a fresh thread kept 7
 * days, UTC, no tenant, `Reject` and `FireOnce`, unstored (revision 0, no times). The store's behaviour is
 * `ScheduleStoreContract`'s, in `llm4s-agent-testkit`.
 */
class ScheduleSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private val agent = AgentId.of("reporter").value
  private val cron  = CronExpression.parse("0 9 * * MON-FRI").value
  private val id    = ScheduleId.of("daily.report_1-a").value

  "ScheduleId.of" should "accept 1 to 64 characters of A-Z a-z 0-9 _ . -" in {
    ScheduleId.of("a").value.value shouldBe "a"
    ScheduleId.of("x" * 64).value.value shouldBe "x" * 64
    ScheduleId.of("Az09_.-").value.value shouldBe "Az09_.-"
  }

  it should "refuse an empty id, one longer than 64 characters, and any other character" in {
    for bad <- Vector("", "x" * 65, "has space", "slash/", "colon:", "é", "llm4s:schedule") do
      withClue(s"'$bad': ") {
        val error = ScheduleId.of(bad).left.value
        error shouldBe a[ValidationError]
        error.asInstanceOf[ValidationError].field shouldBe "scheduleId"
      }
  }

  it should "order ids by their text" in {
    val ids = Vector("b", "a", "c").map(ScheduleId.of(_).value)
    ids.sorted.map(_.value) shouldBe Vector("a", "b", "c")
  }

  "Schedule.apply" should "default to a fresh thread kept 7 days, UTC, no tenant, Reject and FireOnce, unstored" in {
    val s = Schedule(id, agent, cron, QueuedInput.query("report"))
    s.id shouldBe id
    s.agentId shouldBe agent
    s.cron shouldBe cron
    s.input shouldBe QueuedInput.query("report")
    s.target shouldBe ScheduleTarget.FreshThread(Some(7.days))
    s.tenantId shouldBe None
    s.zone shouldBe ZoneOffset.UTC
    s.busy shouldBe BusyThreadPolicy.Reject
    s.missed shouldBe MissedFirings.FireOnce
    s.paused shouldBe false
    s.revision shouldBe 0L
    s.createdAt shouldBe None
    s.updatedAt shouldBe None
    s.nextFireAt shouldBe None
  }

  "Schedule's with* setters" should "each change their own field only" in {
    val s      = Schedule(id, agent, cron, QueuedInput.query("report"))
    val thread = ThreadId("reports")
    val other  = AgentId.of("other").value
    val hourly = CronExpression.parse("0 * * * *").value
    val zone   = ZoneId.of("America/New_York")
    s.withTarget(ScheduleTarget.Thread(thread)).target shouldBe ScheduleTarget.Thread(thread)
    s.withTenantId(TenantId("t")).tenantId shouldBe Some(TenantId("t"))
    s.withTenantId(TenantId("t")).withTenantId(None).tenantId shouldBe None
    s.withZone(zone).zone shouldBe zone
    s.withBusy(BusyThreadPolicy.Enqueue).busy shouldBe BusyThreadPolicy.Enqueue
    s.withMissed(MissedFirings.Skip(5.minutes)).missed shouldBe MissedFirings.Skip(5.minutes)
    s.withAgentId(other).agentId shouldBe other
    s.withCron(hourly).cron shouldBe hourly
    s.withInput(QueuedInput.query("other")).input shouldBe QueuedInput.query("other")
    s.withPaused(true).paused shouldBe true
    s.withPaused(true).withPaused(false) shouldBe s
  }

  "Firing.claimed" should "set a deletion deadline keepFor after the claim for a fresh thread with one, and only then" in {
    val at      = Instant.parse("2026-11-22T09:00:00Z")
    val claimed = at.plusSeconds(2)
    val thread  = ThreadId("t-1")
    val fresh   = Schedule(id, agent, cron, QueuedInput.query("r"), target = ScheduleTarget.FreshThread(Some(1.hour)))
    Firing.claimed(fresh, at, thread, claimed, 0).deleteThreadAt shouldBe Some(claimed.plusSeconds(3600))
    Firing
      .claimed(fresh.withTarget(ScheduleTarget.FreshThread(None)), at, thread, claimed, 0)
      .deleteThreadAt shouldBe None
    Firing.claimed(fresh.withTarget(ScheduleTarget.Thread(thread)), at, thread, claimed, 0).deleteThreadAt shouldBe None
  }

  "Firing.settled" should "drop the deletion deadline for an outcome that made no thread, and keep it otherwise" in {
    val at      = Instant.parse("2026-11-22T09:00:00Z")
    val thread  = ThreadId("t-1")
    val fresh   = Schedule(id, agent, cron, QueuedInput.query("r"), target = ScheduleTarget.FreshThread(Some(1.hour)))
    val firing  = Firing.claimed(fresh, at, thread, at, 0)
    val settle  = at.plusSeconds(5)
    val entryId = EntryId.of(1L).value
    firing.settled(FiringOutcome.SkippedMissed, settle).deleteThreadAt shouldBe None
    firing.settled(FiringOutcome.Refused("no"), settle).deleteThreadAt shouldBe None
    for kept <- Vector(FiringOutcome.Abandoned, FiringOutcome.Submitted(entryId), FiringOutcome.SkippedBusy) do
      val settled = firing.settled(kept, settle)
      settled.deleteThreadAt shouldBe firing.deleteThreadAt
      settled.outcome shouldBe Some(kept)
      settled.settledAt shouldBe Some(settle)
  }

  "Schedule.claimedUpTo" should "move the next fire time only, never the revision or updatedAt" in {
    val at     = Instant.parse("2026-11-22T09:00:00Z")
    val stored = Schedule(id, agent, cron, QueuedInput.query("r")).stored(4L, at, at, at)
    val moved  = stored.claimedUpTo(at.plusSeconds(60))
    moved.nextFireAt shouldBe Some(at.plusSeconds(60))
    moved.revision shouldBe 4L
    moved.updatedAt shouldBe Some(at)
  }
}
