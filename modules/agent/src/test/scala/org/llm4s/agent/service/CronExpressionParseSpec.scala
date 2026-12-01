package org.llm4s.agent.service

import org.llm4s.error.ValidationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Instant, ZoneOffset }

/**
 * `CronExpression.parse` (#2446, slice C1 of `docs/superpowers/specs/2026-11-22-scheduled-runs-design.md`, decision
 * 5): five fields, each `*`, a number, a range, a list or a step; three-letter month and day names in any case; day of
 * week 0 to 7 with 0 and 7 both Sunday. Everything else, and an expression that can never fire, is a `ValidationError`
 * naming the field, never an exception. Expected values are worked out from the dialect, by hand.
 */
class CronExpressionParseSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def cron(text: String): CronExpression = CronExpression.parse(text).value
  private def at(text: String): Instant          = Instant.parse(text)

  private def fires(text: String, after: String, n: Int): Vector[Instant] =
    val c = cron(text)
    Vector.iterate(c.next(at(after), ZoneOffset.UTC), n)(c.next(_, ZoneOffset.UTC))

  private def refused(text: String, field: String, mentions: String*): Unit =
    val error = CronExpression.parse(text).left.value
    withClue(s"'$text': ${error.message}: ") {
      error shouldBe a[ValidationError]
      error.asInstanceOf[ValidationError].field shouldBe field
      mentions.foreach(m => error.message should include(m))
    }

  // ---- accepted forms, each checked by the times it fires ----

  "parse" should "accept a number in every field" in {
    fires("5 9 15 6 1", "2026-01-01T00:00:00Z", 2) shouldBe Vector(
      // day of month 15 or Monday (both restricted: either), in June 2026, which starts on a Monday
      at("2026-06-01T09:05:00Z"),
      at("2026-06-08T09:05:00Z")
    )
  }

  it should "accept a step over the whole field, */n" in {
    fires("*/15 * * * *", "2026-01-01T00:07:00Z", 4) shouldBe Vector(
      at("2026-01-01T00:15:00Z"),
      at("2026-01-01T00:30:00Z"),
      at("2026-01-01T00:45:00Z"),
      at("2026-01-01T01:00:00Z")
    )
  }

  it should "accept a step over a range, a-b/n" in {
    fires("5-20/5 * * * *", "2026-01-01T00:00:00Z", 5) shouldBe Vector(
      at("2026-01-01T00:05:00Z"),
      at("2026-01-01T00:10:00Z"),
      at("2026-01-01T00:15:00Z"),
      at("2026-01-01T00:20:00Z"),
      at("2026-01-01T01:05:00Z")
    )
  }

  it should "accept lists and ranges" in {
    fires("0,30 8-9 * * *", "2026-01-01T00:00:00Z", 5) shouldBe Vector(
      at("2026-01-01T08:00:00Z"),
      at("2026-01-01T08:30:00Z"),
      at("2026-01-01T09:00:00Z"),
      at("2026-01-01T09:30:00Z"),
      at("2026-01-02T08:00:00Z")
    )
  }

  it should "accept a list whose elements are numbers, ranges and stepped ranges" in {
    fires("1,10-11,20-40/10 0 1 1 *", "2026-01-01T00:00:00Z", 6) shouldBe Vector(
      at("2026-01-01T00:01:00Z"),
      at("2026-01-01T00:10:00Z"),
      at("2026-01-01T00:11:00Z"),
      at("2026-01-01T00:20:00Z"),
      at("2026-01-01T00:30:00Z"),
      at("2026-01-01T00:40:00Z")
    )
  }

  it should "accept a step on months" in {
    fires("0 0 1 */3 *", "2026-01-15T00:00:00Z", 4) shouldBe Vector(
      at("2026-04-01T00:00:00Z"),
      at("2026-07-01T00:00:00Z"),
      at("2026-10-01T00:00:00Z"),
      at("2027-01-01T00:00:00Z")
    )
  }

  it should "accept month and day names in any case, in lists and ranges" in {
    // January and July, weekdays; 2026-01-01 is a Thursday
    fires("0 9 * JAN,jul mon-FRI", "2026-01-01T00:00:00Z", 3) shouldBe Vector(
      at("2026-01-01T09:00:00Z"),
      at("2026-01-02T09:00:00Z"),
      at("2026-01-05T09:00:00Z")
    )
    fires("0 9 * jul MON-fri", "2026-01-01T00:00:00Z", 1) shouldBe Vector(at("2026-07-01T09:00:00Z"))
  }

  it should "read day of week 0, 7 and SUN as Sunday" in {
    val sundays = fires("0 9 * * 0", "2026-01-01T00:00:00Z", 3)
    sundays shouldBe Vector(at("2026-01-04T09:00:00Z"), at("2026-01-11T09:00:00Z"), at("2026-01-18T09:00:00Z"))
    fires("0 9 * * 7", "2026-01-01T00:00:00Z", 3) shouldBe sundays
    fires("0 9 * * sun", "2026-01-01T00:00:00Z", 3) shouldBe sundays
  }

  it should "accept a day-of-week range ending at 7" in {
    fires("0 0 * * 5-7", "2026-01-01T00:00:00Z", 4) shouldBe Vector(
      at("2026-01-02T00:00:00Z"), // Friday
      at("2026-01-03T00:00:00Z"), // Saturday
      at("2026-01-04T00:00:00Z"), // Sunday
      at("2026-01-09T00:00:00Z")
    )
  }

  it should "accept leading zeros, tabs and repeated spaces" in {
    fires(" 05\t09  * * * ", "2026-01-01T00:00:00Z", 1) shouldBe Vector(at("2026-01-01T09:05:00Z"))
  }

  it should "accept the extremes of each field" in {
    cron("0 0 1 1 0").toString shouldBe "0 0 1 1 0"
    cron("59 23 31 12 7").toString shouldBe "59 23 31 12 7"
    cron("*/60 */24 */31 */12 */7").toString shouldBe "*/60 */24 */31 */12 */7"
  }

  // ---- equality and text ----

  "a CronExpression" should "print, compare and hash by its normalised text" in {
    val a = cron("0  9 * * mon-fri")
    val b = cron("0 9 * * MON-FRI")
    a.toString shouldBe "0 9 * * MON-FRI"
    a shouldBe b
    a.hashCode shouldBe b.hashCode
    a should not be cron("0 9 * * 1-5")
  }

  it should "parse its own text back to an equal expression" in {
    for text <- Seq("*/15 * * * *", "0 9 * jan,JUL mon-fri", "5-20/5 0 1,15 * *", "0 0 29 2 *") do
      val c = cron(text)
      CronExpression.parse(c.toString).value shouldBe c
  }

  // ---- refusals: a ValidationError naming the field, never an exception ----

  "parse" should "refuse anything but five fields" in {
    refused("", "cron", "5 fields", "found 0")
    refused("   ", "cron", "5 fields", "found 0")
    refused("* * * *", "cron", "5 fields", "found 4")
    refused("0 * * * * *", "cron", "5 fields", "found 6")
    refused("0 0 12 * * ? 2026", "cron", "5 fields", "found 7")
  }

  it should "refuse @ macros" in {
    refused("@daily", "cron", "@daily", "not supported")
    refused("@hourly", "cron", "@hourly", "not supported")
    refused("@reboot", "cron", "@reboot", "not supported")
  }

  it should "refuse a number outside its field" in {
    refused("60 * * * *", "minute", "'60'", "0 to 59")
    refused("* 24 * * *", "hour", "'24'", "0 to 23")
    refused("* * 0 * *", "day-of-month", "'0'", "1 to 31")
    refused("* * 32 * *", "day-of-month", "'32'", "1 to 31")
    refused("* * * 0 *", "month", "'0'", "1 to 12")
    refused("* * * 13 *", "month", "'13'", "1 to 12")
    refused("* * * * 8", "day-of-week", "'8'", "0 to 7")
    refused("0-60 * * * *", "minute", "'60'", "0 to 59")
  }

  it should "refuse a number too long for an Int as out of range, not with an exception" in {
    refused("99999999999 * * * *", "minute", "'99999999999'", "0 to 59")
    refused("*/99999999999 * * * *", "minute", "99999999999", "1 to 60")
  }

  it should "refuse a range that runs backwards" in {
    refused("5-1 * * * *", "minute", "'5-1'", "backwards")
    refused("* * * * SAT-SUN", "day-of-week", "'SAT-SUN'", "backwards")
    refused("* * * DEC-JAN *", "month", "'DEC-JAN'", "backwards")
  }

  it should "refuse a step of zero or one larger than the field" in {
    refused("*/0 * * * *", "minute", "'*/0'", "1 to 60")
    refused("*/61 * * * *", "minute", "'*/61'", "1 to 60")
    refused("* */25 * * *", "hour", "'*/25'", "1 to 24")
    refused("* * */32 * *", "day-of-month", "'*/32'", "1 to 31")
    refused("* * * */13 *", "month", "'*/13'", "1 to 12")
    refused("* * * * */8", "day-of-week", "'*/8'", "1 to 7")
    refused("*/x * * * *", "minute", "'x'", "not a number")
  }

  it should "refuse a step after a single number or a second step" in {
    refused("5/15 * * * *", "minute", "'5/15'", "*/n or a-b/n")
    refused("*/2/3 * * * *", "minute", "'*/2/3'", "more than one step")
  }

  it should "refuse malformed lists and ranges" in {
    refused("1,,2 * * * *", "minute", "'1,,2'", "empty list element")
    refused("1, * * * *", "minute", "'1,'", "empty list element")
    refused("1, 2 * * * *", "cron", "5 fields", "found 6")
    refused("1,2, * * * *", "minute", "'1,2,'", "empty list element")
    refused(",1 * * * *", "minute", "',1'", "empty list element")
    refused("-1 * * * *", "minute", "'-1'", "not a range a-b")
    refused("1- * * * *", "minute", "'1-'", "not a range a-b")
    refused("1-2-3 * * * *", "minute", "'1-2-3'", "not a range a-b")
    refused("*,5 * * * *", "minute", "'*,5'", "cannot be part of a list")
    refused("5,*/2 * * * *", "minute", "'5,*/2'", "cannot be part of a list")
    refused("*-5 * * * *", "minute", "'*-5'", "not a number")
  }

  it should "refuse Quartz and other dialects' characters" in {
    refused("* * ? * *", "day-of-month", "'?'")
    refused("* * L * *", "day-of-month", "'L'", "not a number")
    refused("* * 15W * *", "day-of-month", "'15W'", "not a number")
    refused("* * * * 5#3", "day-of-week", "'5#3'")
    refused("* * * * 5L", "day-of-week", "'5L'", "not a number or a day name")
    refused("0.5 * * * *", "minute", "'0.5'")
  }

  it should "refuse a name in the wrong field or not three letters" in {
    refused("* * * FOO *", "month", "'FOO'", "not a number or a month name")
    refused("* * * MON *", "month", "'MON'", "not a number or a month name")
    refused("* * * * JAN", "day-of-week", "'JAN'", "not a number or a day name")
    refused("* * * * Monday", "day-of-week", "'Monday'", "not a number or a day name")
    refused("JAN * * * *", "minute", "'JAN'", "not a number")
    refused("* MON * * *", "hour", "'MON'", "not a number")
  }

  it should "refuse digits that are not ASCII" in {
    refused("٣ * * * *", "minute", "'٣'", "not a number")
  }

  it should "refuse names with letters that only upper-case to English ones" in {
    // the long s and the dotless i upper-case to S and I under Locale.ROOT
    refused("0 0 * * ſun", "day-of-week", "'ſun'", "not a number or a day name")
    refused("0 0 * * frı", "day-of-week", "'frı'", "not a number or a day name")
    refused("0 0 * ıan *", "month", "not a number or a month name")
  }

  it should "read a number by its value however many leading zeros it has" in {
    fires("0000000005 * * * *", "2026-01-01T00:00:00Z", 1) shouldBe Vector(at("2026-01-01T00:05:00Z"))
    fires("*/00000000030 * * * *", "2026-01-01T00:00:00Z", 1) shouldBe Vector(at("2026-01-01T00:30:00Z"))
    refused("00000000000060 * * * *", "minute", "'00000000000060'", "0 to 59")
  }

  it should "refuse an expression that can never fire, naming the day of the month" in {
    refused("0 0 31 2 *", "day-of-month", "never fires")
    refused("0 0 30 2 *", "day-of-month", "never fires")
    refused("0 0 31 4,6,9,11 *", "day-of-month", "never fires")
    refused("0 0 30-31 2 *", "day-of-month", "never fires")
    // a day of week that starts with * keeps the day fields joined by "and" (Vixie cron): still never
    refused("0 0 31 2 */7", "day-of-month", "never fires")
  }

  it should "accept a day that exists only in leap years, and a restricted day of week beside an impossible day" in {
    CronExpression.parse("0 0 29 2 *").isRight shouldBe true
    // both day fields restricted: day 31 of February or any Monday in February - Mondays exist
    CronExpression.parse("0 0 31 2 1").isRight shouldBe true
    // a day list with one possible day
    CronExpression.parse("0 0 30,31 1,2 *").isRight shouldBe true
  }
}
