package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant

/**
 * What `CompareTime` reads as a time (`TimeMetadata`), checked over the SQLite store (#4284).
 * `MetadataFilterMatrix.timeCases` run the same filters against every store; this spec lists the forms of text.
 */
class TimeMetadataSpec extends AnyWordSpec with Matchers {

  private def idsOf(values: Seq[String], filter: MetadataFilter): Set[String] = {
    val store = SQLiteVectorStore.inMemory().fold(e => fail(e.formatted), identity)
    try {
      val records = values.zipWithIndex.map { case (v, i) =>
        VectorRecord(s"r$i", Array(1f, 0f), None, Map("t" -> v))
      }
      store.upsertBatch(records).fold(e => fail(e.formatted), identity)
      store.list(limit = 100, filter = Some(filter)).fold(e => fail(e.formatted), _.map(r => r.metadata("t")).toSet)
    } finally store.close()
  }

  /** The values read as exactly `time`, in whole milliseconds. */
  private def readAs(time: Instant, values: Seq[String]): Set[String] =
    idsOf(values, MetadataFilter.between("t", time, time))

  private val anyTime = Or(MetadataFilter.before("t", Instant.EPOCH), CompareTime("t", Comparison.Gte, Instant.EPOCH))

  "A time filter" should {
    "read digits with an optional minus sign as epoch milliseconds" in {
      readAs(Instant.ofEpochMilli(1767225600000L), Seq("1767225600000", "0001767225600000")) should have size 2
      readAs(Instant.EPOCH, Seq("0", "-0", "000")) should have size 3
      readAs(Instant.ofEpochMilli(-86400001L), Seq("-86400001")) should have size 1
    }

    "read every Long as epoch milliseconds, and no number beyond one" in {
      val longs = Seq(Long.MaxValue.toString, Long.MinValue.toString)
      idsOf(longs ++ Seq("9223372036854775808", "-9223372036854775809", "9" * 400), anyTime) shouldBe longs.toSet
      idsOf(longs, MetadataFilter.after("t", Instant.ofEpochMilli(Long.MaxValue - 1))) shouldBe Set(
        Long.MaxValue.toString
      )
      idsOf(longs, MetadataFilter.before("t", Instant.ofEpochMilli(Long.MinValue + 1))) shouldBe Set(
        Long.MinValue.toString
      )
    }

    "read a value in epoch seconds as milliseconds, so as a date in January 1970" in {
      idsOf(Seq("1767225600"), between1970January) shouldBe Set("1767225600")
    }

    "read UTC ISO-8601 text, with Z or +00:00 and up to nine decimals of a second" in {
      val second = Seq("2026-01-01T00:00:00Z", "2026-01-01T00:00:00+00:00", "2026-01-01T00:00:00.0Z")
      readAs(Instant.parse("2026-01-01T00:00:00Z"), second) shouldBe second.toSet
      val half = Seq("2026-01-01T00:00:00.5Z", "2026-01-01T00:00:00.50Z", "2026-01-01T00:00:00.500000000+00:00")
      readAs(Instant.parse("2026-01-01T00:00:00.5Z"), half) shouldBe half.toSet
      (1 to 9).foreach { decimals =>
        val text = s"2026-01-01T00:00:00.${"123456789".take(decimals)}Z"
        withClue(text)(readAs(Instant.parse(text), Seq(text)) shouldBe Set(text))
      }
    }

    "read a leap day, and the first and last dates ISO-8601 text can name" in {
      Seq("2024-02-29T12:00:00Z", "2000-02-29T00:00:00Z", "0001-01-01T00:00:00Z", "9999-12-31T23:59:59.999Z").foreach {
        text => withClue(text)(readAs(Instant.parse(text), Seq(text)) shouldBe Set(text))
      }
    }

    "not read anything else as a time" in {
      val text = Seq(
        "",
        " ",
        "-",
        "--1",
        "1-2",
        "abc",
        "now",
        "12.5",
        "5.",
        "1e3",
        "+5",
        " 5",
        "5 ",
        "5\n",
        "1,000",
        "1_000",
        "0x10",
        "\u0663",
        "infinity",
        // dates and times that do not exist
        "2026-02-30T00:00:00Z",
        "2025-02-29T00:00:00Z",
        "1900-02-29T00:00:00Z",
        "2026-04-31T00:00:00Z",
        "2026-00-01T00:00:00Z",
        "2026-13-01T00:00:00Z",
        "2026-01-00T00:00:00Z",
        "2026-01-32T00:00:00Z",
        "2026-01-01T24:00:00Z",
        "2026-01-01T00:60:00Z",
        "2026-12-31T23:59:60Z",
        "0000-01-01T00:00:00Z",
        // another zone, or none
        "2026-01-01T00:00:00",
        "2026-01-01T01:00:00+01:00",
        "2026-01-01T00:00:00-00:00",
        "2026-01-01T00:00:00+0000",
        "2026-01-01T00:00:00+00",
        "2026-01-01T00:00:00ZZ",
        "2026-01-01T00:00:00Z+00:00",
        "2026-01-01T00:00:00 UTC",
        // other forms
        "2026-01-01",
        "2026-01-01T00:00Z",
        "20260101T000000Z",
        "2026-1-1T00:00:00Z",
        "2026-01-01 00:00:00Z",
        "2026-01-01t00:00:00z",
        "2026-01-01T00:00:00.Z",
        "2026-01-01T00:00:00,5Z",
        "2026-01-01T00:00:00.1234567890Z",
        "2026-01-01T00:00:00.5.5Z",
        "2026-01-01T00:00:00.-5Z",
        "+2026-01-01T00:00:00Z",
        "-2026-01-01T00:00:00Z",
        "10000-01-01T00:00:00Z",
        " 2026-01-01T00:00:00Z",
        "2026-01-01T00:00:00Z ",
        "2026-01-01T00:00:00Z\n",
        "Thu, 01 Jan 2026 00:00:00 GMT"
      )
      idsOf(text, anyTime) shouldBe empty
      idsOf(text, Not(anyTime)) shouldBe text.toSet
    }

    "not read text cut short by a NUL character" in {
      idsOf(Seq("5\u0000", "5\u0000abc", "2026-01-01T00:00:00Z\u0000"), anyTime) shouldBe empty
    }

    "compare both sides in whole milliseconds, before 1970 as after it" in {
      val stored = Seq("2026-01-01T00:00:00.0019Z", "1767225600001")
      val fine   = Instant.parse("2026-01-01T00:00:00.001999999Z")
      idsOf(stored, CompareTime("t", Comparison.Gte, fine)) shouldBe stored.toSet
      idsOf(stored, MetadataFilter.before("t", fine)) shouldBe empty
      idsOf(stored, MetadataFilter.after("t", Instant.parse("2026-01-01T00:00:00.000999999Z"))) shouldBe stored.toSet
      val old = Seq("1969-12-31T23:59:59.9981Z", "-2")
      readAs(Instant.parse("1969-12-31T23:59:59.998999999Z"), old) shouldBe old.toSet
    }

    "take a bound that no Long of milliseconds can hold as beyond every value" in {
      val values = Seq(Long.MaxValue.toString, "0", Long.MinValue.toString)
      Seq[MetadataFilter](
        MetadataFilter.before("t", Instant.MAX),
        CompareTime("t", Comparison.Lte, Instant.MAX),
        MetadataFilter.after("t", Instant.MIN),
        CompareTime("t", Comparison.Gte, Instant.MIN)
      ).foreach(f => withClue(f)(idsOf(values, f) shouldBe values.toSet))
      Seq[MetadataFilter](
        MetadataFilter.after("t", Instant.MAX),
        CompareTime("t", Comparison.Gte, Instant.MAX),
        MetadataFilter.before("t", Instant.MIN),
        CompareTime("t", Comparison.Lte, Instant.MIN)
      ).foreach(f => withClue(f)(idsOf(values, f) shouldBe empty))
    }

    "be recognised by usesTime through And, Or and Not, and not by usesRange" in {
      val time = MetadataFilter.after("t", Instant.EPOCH)
      MetadataFilter.usesTime(Not(Or(Equals("a", "b"), And(All, time)))) shouldBe true
      MetadataFilter.usesTime(And(Gt("t", 1), Equals("a", "b"))) shouldBe false
      MetadataFilter.usesRange(time) shouldBe false
    }
  }

  private def between1970January: MetadataFilter =
    MetadataFilter.between("t", Instant.EPOCH, Instant.parse("1970-01-31T00:00:00Z"))
}
