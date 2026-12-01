package org.llm4s.agent.service

import org.llm4s.error.ValidationError
import org.scalacheck.Gen
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.time.{ Instant, LocalDate, LocalDateTime, ZoneId, ZoneOffset }

/**
 * Properties of `CronExpression` over generated expressions (#2446, slice C1): `next` is strictly increasing and every
 * time it returns matches the expression (or is the transition that stands for a skipped fixed time); in UTC it skips
 * no matching minute; and `parse` refuses exactly the expressions that can never fire. The oracle here is a separate,
 * naive reading of the dialect: each generated field carries the set of values it means, worked out in the generator.
 */
class CronExpressionPropertySpec extends AnyFlatSpec with Matchers with EitherValues with ScalaCheckPropertyChecks {

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 300)

  /** One field: its text and the values it means (day of week 7 already read as 0). */
  final case class Field(text: String, values: Set[Int])

  final case class Expr(minute: Field, hour: Field, dom: Field, month: Field, dow: Field):
    val text: String = Seq(minute, hour, dom, month, dow).map(_.text).mkString(" ")

    /** Vixie cron: when either day field starts with `*`, both must match; otherwise either. */
    private val bothDays = dom.text.startsWith("*") || dow.text.startsWith("*")

    def dayMatches(d: LocalDate): Boolean =
      val byDom = dom.values.contains(d.getDayOfMonth)
      val byDow = dow.values.contains(d.getDayOfWeek.getValue % 7)
      month.values.contains(d.getMonthValue) && (if bothDays then byDom && byDow else byDom || byDow)

    def matches(t: LocalDateTime): Boolean =
      val onTheMinute = t.getSecond == 0 && t.getNano == 0
      onTheMinute && minute.values.contains(t.getMinute) && hour.values.contains(t.getHour) && dayMatches(t.toLocalDate)

    /** Some month it names has some day it names; every (month, day) that exists falls on every weekday. */
    def canFire: Boolean =
      !bothDays || month.values.exists(m => dom.values.exists(d => d <= java.time.Month.of(m).maxLength))

    val fixedHour: Boolean = !hour.text.startsWith("*")

  private def fieldGen(min: Int, max: Int, starMax: Int): Gen[Field] =
    def norm(vs: Iterable[Int]): Set[Int] = vs.map(v => if max == 7 && v == 7 then 0 else v).toSet
    val number                            = Gen.choose(min, max).map(v => Field(v.toString, norm(Seq(v))))
    val range = for
      a <- Gen.choose(min, max)
      b <- Gen.choose(a, max)
    yield Field(s"$a-$b", norm(a to b))
    val rangeStep = for
      a <- Gen.choose(min, max)
      b <- Gen.choose(a, max)
      n <- Gen.choose(1, starMax - min + 1)
    yield Field(s"$a-$b/$n", norm(a to b by n))
    val star     = Gen.const(Field("*", norm(min to starMax)))
    val starStep = Gen.choose(1, starMax - min + 1).map(n => Field(s"*/$n", norm(min to starMax by n)))
    val list = Gen
      .choose(2, 3)
      .flatMap(k => Gen.listOfN(k, Gen.oneOf(number, range, rangeStep)))
      .map(fs => Field(fs.map(_.text).mkString(","), fs.flatMap(_.values).toSet))
    Gen.frequency(3 -> star, 3 -> number, 2 -> range, 2 -> starStep, 1 -> rangeStep, 2 -> list)

  private val exprGen: Gen[Expr] = for
    mi <- fieldGen(0, 59, 59)
    h  <- fieldGen(0, 23, 23)
    dm <- fieldGen(1, 31, 31)
    mo <- fieldGen(1, 12, 12)
    dw <- fieldGen(0, 7, 6)
  yield Expr(mi, h, dm, mo, dw)

  private val firingGen: Gen[Expr] = exprGen.suchThat(_.canFire)

  private val FirstSecond = Instant.parse("1971-01-01T00:00:00Z").getEpochSecond
  private val LastSecond  = Instant.parse("2099-01-01T00:00:00Z").getEpochSecond

  private val instantGen: Gen[Instant] =
    Gen
      .choose(FirstSecond, LastSecond)
      .flatMap(s => Gen.choose(0, 999999999).map(n => Instant.ofEpochSecond(s, n.toLong)))

  private val zoneGen: Gen[ZoneId] = Gen.oneOf(
    ZoneOffset.UTC,
    ZoneId.of("Europe/London"),
    ZoneId.of("America/New_York"),
    ZoneId.of("Australia/Lord_Howe"),
    ZoneId.of("Asia/Kolkata")
  )

  /** The first matching minute after `after` at a fixed offset (no transitions), minute by minute within each day. */
  private def oracleNext(e: Expr, after: Instant, offset: ZoneOffset = ZoneOffset.UTC): Instant =
    val start = LocalDateTime.ofInstant(after, offset).toLocalDate
    Iterator
      .iterate(start)(_.plusDays(1))
      .take(400 * 366)
      .filter(e.dayMatches)
      .flatMap(d =>
        (0 to 23).iterator.filter(e.hour.values.contains).flatMap { h =>
          (0 to 59).iterator.filter(e.minute.values.contains).map(m => d.atTime(h, m).toInstant(offset))
        }
      )
      .find(_.isAfter(after))
      .getOrElse(fail(s"oracle found no fire time for '${e.text}'"))

  "parse" should "accept an expression exactly when it can fire, and refuse the rest naming the day of the month" in {
    forAll(exprGen) { e =>
      val parsed = CronExpression.parse(e.text)
      if e.canFire then parsed.isRight shouldBe true
      else
        val err = parsed.left.value
        err shouldBe a[ValidationError]
        err.asInstanceOf[ValidationError].field shouldBe "day-of-month"
    }
  }

  "next in UTC" should "be the first matching minute after its argument" in {
    forAll(firingGen, instantGen) { (e, after) =>
      CronExpression.parse(e.text).value.next(after, ZoneOffset.UTC) shouldBe oracleNext(e, after)
    }
  }

  "next at a fixed offset" should "be the first matching local minute after its argument" in {
    // offsets at both extremes, and a half hour: the local date can be a day either side of the UTC date
    val offsetGen = Gen.oneOf(ZoneOffset.ofHours(14), ZoneOffset.ofHours(-12), ZoneOffset.ofHoursMinutes(5, 30))
    forAll(firingGen, instantGen, offsetGen) { (e, after, offset) =>
      CronExpression.parse(e.text).value.next(after, offset) shouldBe oracleNext(e, after, offset)
    }
  }

  "next in any zone" should "be strictly increasing, each time matching or standing for a skipped fixed time" in {
    forAll(firingGen, instantGen, zoneGen) { (e, after, zone) =>
      val c     = CronExpression.parse(e.text).value
      val rules = zone.getRules
      val times = Vector.iterate(c.next(after, zone), 5)(c.next(_, zone))
      (after +: times).zip(times).foreach((a, b) => b.isAfter(a) shouldBe true)
      times.foreach { t =>
        val local = LocalDateTime.ofInstant(t, zone)
        val ok =
          if e.matches(local) then true
          else
            // only a fixed-time schedule fires off its local time: at a gap's start, for a matching time inside it
            val transition = rules.previousTransition(t.plusNanos(1))
            e.fixedHour && transition != null && transition.getInstant == t && transition.isGap &&
            Iterator
              .iterate(transition.getDateTimeBefore)(_.plusMinutes(1))
              .takeWhile(_.isBefore(transition.getDateTimeAfter))
              .exists(e.matches)
        withClue(s"'${e.text}' in $zone after $after gave $t ($local): ")(ok shouldBe true)
      }
    }
  }
}
