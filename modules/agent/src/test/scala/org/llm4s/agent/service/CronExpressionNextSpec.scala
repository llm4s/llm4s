package org.llm4s.agent.service

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Instant, ZoneId, ZoneOffset }

/**
 * `CronExpression.next` away from DST (#2446, slice C1, decision 5 of
 * `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`): known sequences across month ends and leap years,
 * Vixie cron's rule for the two day fields, sparse expressions far apart, and the edges of `Instant`. Expected values
 * are worked out by hand from the calendar (weekdays checked against `java.time.LocalDate`, not against this code).
 */
class CronExpressionNextSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def cron(text: String): CronExpression = CronExpression.parse(text).value
  private def at(text: String): Instant          = Instant.parse(text)

  private def fires(text: String, after: String, n: Int, zone: ZoneId = ZoneOffset.UTC): Vector[Instant] =
    val c = cron(text)
    Vector.iterate(c.next(at(after), zone), n)(c.next(_, zone))

  "next" should "be strictly after its argument, even when that is a fire time" in {
    val hourly = cron("0 * * * *")
    hourly.next(at("2026-01-01T00:00:00Z"), ZoneOffset.UTC) shouldBe at("2026-01-01T01:00:00Z")
    hourly.next(at("2026-01-01T00:59:59.999999999Z"), ZoneOffset.UTC) shouldBe at("2026-01-01T01:00:00Z")
    hourly.next(at("2026-01-01T01:00:00.000000001Z"), ZoneOffset.UTC) shouldBe at("2026-01-01T02:00:00Z")
  }

  it should "fire every minute for * * * * *" in {
    fires("* * * * *", "2026-12-31T23:58:30Z", 3) shouldBe Vector(
      at("2026-12-31T23:59:00Z"),
      at("2027-01-01T00:00:00Z"),
      at("2027-01-01T00:01:00Z")
    )
  }

  it should "skip months without the day: the 31st" in {
    fires("0 0 31 * *", "2026-04-01T00:00:00Z", 4) shouldBe Vector(
      at("2026-05-31T00:00:00Z"),
      at("2026-07-31T00:00:00Z"),
      at("2026-08-31T00:00:00Z"),
      at("2026-10-31T00:00:00Z")
    )
  }

  it should "skip February for the 30th" in {
    fires("59 23 30 * *", "2026-01-31T00:00:00Z", 2) shouldBe Vector(
      at("2026-03-30T23:59:00Z"),
      at("2026-04-30T23:59:00Z")
    )
  }

  it should "roll over the end of a year" in {
    fires("0 0 1 1 *", "2026-06-01T00:00:00Z", 2) shouldBe Vector(
      at("2027-01-01T00:00:00Z"),
      at("2028-01-01T00:00:00Z")
    )
  }

  it should "fire on 29 February only in leap years, skipping 2100" in {
    fires("0 12 29 2 *", "2026-03-01T00:00:00Z", 2) shouldBe Vector(
      at("2028-02-29T12:00:00Z"),
      at("2032-02-29T12:00:00Z")
    )
    fires("0 12 29 2 *", "2096-03-01T00:00:00Z", 1) shouldBe Vector(at("2104-02-29T12:00:00Z"))
  }

  it should "match either day field when both are restricted (Vixie cron)" in {
    // the 13th or a Friday; April 2026: Fridays 3, 10, 17, 24; the 13th is a Monday
    fires("0 0 13 * 5", "2026-04-10T00:00:00Z", 3) shouldBe Vector(
      at("2026-04-13T00:00:00Z"),
      at("2026-04-17T00:00:00Z"),
      at("2026-04-24T00:00:00Z")
    )
  }

  it should "match both day fields when one of them starts with * (Vixie cron)" in {
    // days 1, 11, 21, 31 that are Mondays: none from January to April 2026, then 11 May
    fires("0 0 */10 * 1", "2026-01-01T00:00:00Z", 1) shouldBe Vector(at("2026-05-11T00:00:00Z"))
  }

  it should "fire on the restricted day of week when the day of month never exists" in {
    // day 31 of February, or a Monday in February: 1 February 2027 is a Monday
    fires("0 0 31 2 1", "2026-03-01T00:00:00Z", 2) shouldBe Vector(
      at("2027-02-01T00:00:00Z"),
      at("2027-02-08T00:00:00Z")
    )
  }

  it should "find a fire time decades away: 29 February on a Sunday" in {
    // `*/7` on the day of week is Sunday alone, and starts with *, so both day fields must match
    fires("0 0 29 2 */7", "2026-01-01T00:00:00Z", 3) shouldBe Vector(
      at("2032-02-29T00:00:00Z"),
      at("2060-02-29T00:00:00Z"),
      at("2088-02-29T00:00:00Z")
    )
    // 2100 is not a leap year: the next one is 40 years on
    fires("0 0 29 2 */7", "2088-03-01T00:00:00Z", 1) shouldBe Vector(at("2128-02-29T00:00:00Z"))
  }

  it should "read the fields in the zone given" in {
    // Asia/Kolkata is +05:30 all year
    fires("0 9 * * *", "2026-01-01T00:00:00Z", 2, ZoneId.of("Asia/Kolkata")) shouldBe Vector(
      at("2026-01-01T03:30:00Z"),
      at("2026-01-02T03:30:00Z")
    )
    fires("0 9 * * *", "2026-01-01T00:00:00Z", 1, ZoneOffset.ofHours(-5)) shouldBe Vector(at("2026-01-01T14:00:00Z"))
  }

  it should "find a fire time on a local date before the UTC date of its argument" in {
    // 2026-01-01T02:00Z is 21:00 EST on 31 December: 22:00 EST that evening is still to come
    fires("0 22 * * *", "2026-01-01T02:00:00Z", 2, ZoneId.of("America/New_York")) shouldBe Vector(
      at("2026-01-01T03:00:00Z"),
      at("2026-01-02T03:00:00Z")
    )
  }

  it should "return without an exception at the ends of Instant" in {
    val daily = cron("0 0 * * *")
    daily.next(Instant.MAX, ZoneOffset.UTC) shouldBe Instant.MAX
    daily.next(Instant.MAX.minusSeconds(86400), ZoneId.of("Europe/London")) shouldBe Instant.MAX
    val early = daily.next(Instant.MIN, ZoneOffset.UTC)
    early.isAfter(Instant.MIN) shouldBe true
    daily.next(Instant.MIN, ZoneId.of("America/New_York")).isAfter(Instant.MIN) shouldBe true
  }

  it should "answer a sparse expression quickly, the search being bounded" in {
    val c       = cron("0 0 29 2 */7")
    val started = System.nanoTime()
    (1 to 20).foreach(_ => c.next(at("2088-03-01T00:00:00Z"), ZoneId.of("Europe/London")))
    val elapsedMillis = (System.nanoTime() - started) / 1000000
    elapsedMillis should be < 10000L
  }
}
