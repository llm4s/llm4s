package org.llm4s.agent.service

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Instant, ZoneId }

/**
 * The two DST rules of decision 5 (`docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`, #2446, slice C1):
 *
 *   - hour field `*` or `*` + `/n`: the timeline. A local time that does not exist does not fire; one that happens
 *     twice fires both times.
 *   - any other hour field: each matching local time fires exactly once. A skipped one fires at the instant of the
 *     transition (several skipped ones once between them); a repeated one at its first occurrence only.
 *
 * The 2026 transitions, from the tz database (`ZoneRules.nextTransition`):
 *   - Europe/London: gap 29 March at 01:00Z (01:00 GMT -> 02:00 BST); overlap 25 October at 01:00Z (02:00 BST ->
 *     01:00 GMT), so 01:00-01:59 local happens twice.
 *   - America/New_York: gap 8 March at 07:00Z (02:00 EST -> 03:00 EDT); overlap 1 November at 06:00Z (02:00 EDT ->
 *     01:00 EST).
 *   - Australia/Lord_Howe, a 30-minute shift: overlap 5 April at 2026-04-04T15:00Z (02:00 +11:00 -> 01:30 +10:30);
 *     gap 4 October at 2026-10-03T15:30Z (02:00 +10:30 -> 02:30 +11:00).
 */
class CronExpressionDstSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val London   = ZoneId.of("Europe/London")
  private val NewYork  = ZoneId.of("America/New_York")
  private val LordHowe = ZoneId.of("Australia/Lord_Howe")

  private def cron(text: String): CronExpression = CronExpression.parse(text).value
  private def at(text: String): Instant          = Instant.parse(text)

  private def fires(text: String, after: String, n: Int, zone: ZoneId): Vector[Instant] =
    val c = cron(text)
    Vector.iterate(c.next(at(after), zone), n)(c.next(_, zone))

  private def countIn(text: String, zone: ZoneId, from: String, until: String): Int =
    val c   = cron(text)
    val end = at(until)
    Iterator.iterate(c.next(at(from), zone))(c.next(_, zone)).takeWhile(_.isBefore(end)).size

  // ---- Europe/London ----

  "a fixed-time schedule in Europe/London" should "fire a skipped time once, at the transition" in {
    fires("30 1 * * *", "2026-03-28T00:00:00Z", 3, London) shouldBe Vector(
      at("2026-03-28T01:30:00Z"), // 01:30 GMT
      at("2026-03-29T01:00:00Z"), // 01:30 does not exist: the transition
      at("2026-03-30T00:30:00Z")  // 01:30 BST
    )
  }

  it should "fire a repeated time at its first occurrence only" in {
    fires("30 1 * * *", "2026-10-24T12:00:00Z", 2, London) shouldBe Vector(
      at("2026-10-25T00:30:00Z"), // 01:30 BST, the first
      at("2026-10-26T01:30:00Z")  // not 2026-10-25T01:30Z, 01:30 GMT the second time
    )
  }

  it should "fire once a day all year" in {
    countIn("30 1 * * *", London, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z") shouldBe 365
  }

  "an hourly schedule in Europe/London" should "follow the timeline: no fire in the gap, two in the overlap" in {
    fires("30 * * * *", "2026-03-29T00:00:00Z", 2, London) shouldBe Vector(
      at("2026-03-29T00:30:00Z"), // 00:30 GMT
      at("2026-03-29T01:30:00Z")  // 02:30 BST; 01:30 local did not exist
    )
    fires("30 * * * *", "2026-10-24T23:00:00Z", 4, London) shouldBe Vector(
      at("2026-10-24T23:30:00Z"), // 00:30 BST
      at("2026-10-25T00:30:00Z"), // 01:30 BST
      at("2026-10-25T01:30:00Z"), // 01:30 GMT
      at("2026-10-25T02:30:00Z")  // 02:30 GMT
    )
  }

  it should "fire every real hour of the year" in {
    // 8760 hours in 2026; the gap loses local 01:30 once, the overlap gives it twice
    countIn("30 * * * *", London, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z") shouldBe 8760
  }

  // ---- America/New_York ----

  "a fixed-time schedule in America/New_York" should "fire a skipped time once, at the transition" in {
    fires("30 2 * * *", "2026-03-07T12:00:00Z", 2, NewYork) shouldBe Vector(
      at("2026-03-08T07:00:00Z"), // 02:30 does not exist
      at("2026-03-09T06:30:00Z")  // 02:30 EDT
    )
  }

  it should "fire several skipped times once between them" in {
    fires("*/15 2 * * *", "2026-03-08T06:50:00Z", 2, NewYork) shouldBe Vector(
      at("2026-03-08T07:00:00Z"), // 02:00, 02:15, 02:30 and 02:45 all skipped: one fire
      at("2026-03-09T06:00:00Z")  // 02:00 EDT
    )
    fires("0,30 2 * * *", "2026-03-08T00:00:00Z", 2, NewYork) shouldBe Vector(
      at("2026-03-08T07:00:00Z"),
      at("2026-03-09T06:00:00Z")
    )
  }

  it should "fire skipped times and a real time at the transition instant as one" in {
    // 02:00 and 02:30 are skipped (the transition, 07:00Z), and 03:00 EDT is that same instant
    fires("0,30 2,3 * * *", "2026-03-08T06:00:00Z", 3, NewYork) shouldBe Vector(
      at("2026-03-08T07:00:00Z"),
      at("2026-03-08T07:30:00Z"), // 03:30 EDT
      at("2026-03-09T06:00:00Z")  // 02:00 EDT the next day
    )
  }

  it should "fire once a day all year, the day clocks go forward included" in {
    // the design's example: `30 2 * * *` runs once on every day of the year
    countIn("30 2 * * *", NewYork, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z") shouldBe 365
  }

  it should "fire a repeated time at its first occurrence, also when asked from inside the overlap" in {
    fires("30 1 * * *", "2026-11-01T00:00:00Z", 2, NewYork) shouldBe Vector(
      at("2026-11-01T05:30:00Z"), // 01:30 EDT
      at("2026-11-02T06:30:00Z")  // 01:30 EST the next day
    )
    // 05:45Z is 01:45 EDT: 01:30 EST (06:30Z) is coming, but it is the second occurrence
    fires("30 1 * * *", "2026-11-01T05:45:00Z", 1, NewYork) shouldBe Vector(at("2026-11-02T06:30:00Z"))
  }

  it should "keep 9 a.m. on weekdays local across the end of DST" in {
    fires("0 9 * * MON-FRI", "2026-10-29T14:00:00Z", 3, NewYork) shouldBe Vector(
      at("2026-10-30T13:00:00Z"), // Friday 09:00 EDT
      at("2026-11-02T14:00:00Z"), // Monday 09:00 EST
      at("2026-11-03T14:00:00Z")
    )
  }

  "an hourly schedule in America/New_York" should "follow the timeline" in {
    fires("30 * * * *", "2026-03-08T06:30:00Z", 1, NewYork) shouldBe Vector(
      at("2026-03-08T07:30:00Z") // 03:30 EDT: 02:30 did not exist
    )
    fires("30 * * * *", "2026-11-01T04:45:00Z", 3, NewYork) shouldBe Vector(
      at("2026-11-01T05:30:00Z"), // 01:30 EDT
      at("2026-11-01T06:30:00Z"), // 01:30 EST
      at("2026-11-01T07:30:00Z")  // 02:30 EST
    )
    // from inside the overlap, the second 01:30 is still to come
    fires("30 * * * *", "2026-11-01T05:45:00Z", 1, NewYork) shouldBe Vector(at("2026-11-01T06:30:00Z"))
  }

  it should "treat a stepped wildcard hour, */n, as the timeline too" in {
    // even hours: 02:00 does not exist on 8 March, so 00:00 EST then 04:00 EDT
    fires("0 */2 * * *", "2026-03-08T04:00:00Z", 2, NewYork) shouldBe Vector(
      at("2026-03-08T05:00:00Z"), // 00:00 EST
      at("2026-03-08T08:00:00Z")  // 04:00 EDT
    )
  }

  it should "treat a range over every hour, 0-23, as fixed times" in {
    // not * or */n: 02:30 is a named time of day and fires at the transition
    fires("30 0-23 * * *", "2026-03-08T06:30:00Z", 2, NewYork) shouldBe Vector(
      at("2026-03-08T07:00:00Z"), // 02:30 skipped: the transition
      at("2026-03-08T07:30:00Z")  // 03:30 EDT
    )
  }

  // ---- Australia/Lord_Howe: a 30-minute shift ----

  "a fixed-time schedule in Australia/Lord_Howe" should "fire a time in the 30-minute gap at the transition" in {
    fires("15 2 * * *", "2026-10-02T12:00:00Z", 3, LordHowe) shouldBe Vector(
      at("2026-10-02T15:45:00Z"), // 3 October 02:15 +10:30
      at("2026-10-03T15:30:00Z"), // 4 October 02:15 does not exist
      at("2026-10-04T15:15:00Z")  // 5 October 02:15 +11:00
    )
  }

  it should "fire a skipped time and the real time at the transition instant as one" in {
    // 4 October: 02:00 is skipped (the transition, 15:30Z on the 3rd), and 02:30 +11:00 is that same instant
    fires("0,30 2 * * *", "2026-10-03T12:00:00Z", 2, LordHowe) shouldBe Vector(
      at("2026-10-03T15:30:00Z"),
      at("2026-10-04T15:00:00Z") // 5 October 02:00 +11:00
    )
  }

  it should "fire a time in the 30-minute overlap at its first occurrence" in {
    fires("45 1 * * *", "2026-04-04T00:00:00Z", 2, LordHowe) shouldBe Vector(
      at("2026-04-04T14:45:00Z"), // 5 April 01:45 +11:00
      at("2026-04-05T15:15:00Z")  // 6 April 01:45 +10:30
    )
  }

  it should "fire once a day all year" in {
    countIn("15 2 * * *", LordHowe, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z") shouldBe 365
  }

  "an hourly schedule in Australia/Lord_Howe" should "follow the timeline through the half-hour shifts" in {
    fires("15 * * * *", "2026-10-03T14:45:00Z", 1, LordHowe) shouldBe Vector(
      at("2026-10-03T16:15:00Z") // 03:15 +11:00; 02:15 did not exist
    )
    fires("45 * * * *", "2026-04-04T14:00:00Z", 3, LordHowe) shouldBe Vector(
      at("2026-04-04T14:45:00Z"), // 01:45 +11:00
      at("2026-04-04T15:15:00Z"), // 01:45 +10:30
      at("2026-04-04T16:15:00Z")  // 02:45 +10:30
    )
  }

  it should "count the year's firings by the shifts" in {
    // :15 falls in the gap (02:00-02:29) once and never in the overlap (01:30-01:59)
    countIn("15 * * * *", LordHowe, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z") shouldBe 8759
    // :45 falls in the overlap once and never in the gap
    countIn("45 * * * *", LordHowe, "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z") shouldBe 8761
  }
}
