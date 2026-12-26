package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * What `CompareInteger` reads as an integer (`IntegerMetadata`), checked over the SQLite store (#4284).
 * `MetadataFilterMatrix.integerCases` run the same filters against every store; this spec lists the forms of text.
 */
class IntegerMetadataSpec extends AnyWordSpec with Matchers {

  private def idsOf(values: Seq[String], filter: MetadataFilter): Set[String] = {
    val store = SQLiteVectorStore.inMemory().fold(e => fail(e.formatted), identity)
    try {
      val records = values.zipWithIndex.map { case (v, i) =>
        VectorRecord(s"r$i", Array(1f, 0f), None, Map("n" -> v))
      }
      store.upsertBatch(records).fold(e => fail(e.formatted), identity)
      store.list(limit = 100, filter = Some(filter)).fold(e => fail(e.formatted), _.map(r => r.metadata("n")).toSet)
    } finally store.close()
  }

  private def compare(op: Comparison, value: Long): MetadataFilter = CompareInteger("n", op, value)

  /** The values read as exactly `number`. */
  private def readAs(number: Long, values: Seq[String]): Set[String] =
    idsOf(values, And(compare(Comparison.Gte, number), compare(Comparison.Lte, number)))

  private val anyInteger = Or(compare(Comparison.Lt, 0), compare(Comparison.Gte, 0))

  "An integer filter" should {
    "read digits with an optional minus sign, and any leading zeros" in {
      readAs(7, Seq("7", "007", "0" * 400 + "7")) should have size 3
      readAs(-7, Seq("-7", "-007")) should have size 2
      readAs(0, Seq("0", "-0", "000")) should have size 3
    }

    "tell apart neighbours that are one double" in {
      val around = Seq("9007199254740991", "9007199254740992", "9007199254740993")
      around.foreach(n => withClue(n)(readAs(n.toLong, around) shouldBe Set(n)))
      idsOf(around, compare(Comparison.Gt, 9007199254740992L)) shouldBe Set("9007199254740993")
      // the number ranges compare doubles, which cannot
      idsOf(around, Gt("n", 9007199254740992d)) shouldBe empty

      val negative = around.map("-" + _)
      negative.foreach(n => withClue(n)(readAs(n.toLong, negative) shouldBe Set(n)))
    }

    "read every Long, and no number beyond one" in {
      val (min, max) = (Long.MinValue.toString, Long.MaxValue.toString)
      val ends       = Seq(min, (Long.MinValue + 1).toString, "0", (Long.MaxValue - 1).toString, max)
      val beyond =
        Seq("9223372036854775808", "-9223372036854775809", "9999999999999999999", "-10000000000000000000", "9" * 400)
      idsOf(ends ++ beyond, anyInteger) shouldBe ends.toSet
      idsOf(ends ++ beyond, compare(Comparison.Gte, Long.MinValue)) shouldBe ends.toSet
      idsOf(ends ++ beyond, compare(Comparison.Lte, Long.MaxValue)) shouldBe ends.toSet
      idsOf(ends ++ beyond, Not(anyInteger)) shouldBe beyond.toSet
    }

    "keep both ends of a Long exact, with every operator" in {
      val (min, max) = (Long.MinValue.toString, Long.MaxValue.toString)
      val ends       = Seq(min, "0", max)
      idsOf(ends, compare(Comparison.Gt, Long.MaxValue)) shouldBe empty
      idsOf(ends, compare(Comparison.Gt, Long.MaxValue - 1)) shouldBe Set(max)
      idsOf(ends, compare(Comparison.Gte, Long.MaxValue)) shouldBe Set(max)
      idsOf(ends, compare(Comparison.Lt, Long.MinValue)) shouldBe empty
      idsOf(ends, compare(Comparison.Lt, Long.MinValue + 1)) shouldBe Set(min)
      idsOf(ends, compare(Comparison.Lte, Long.MinValue)) shouldBe Set(min)
    }

    "not read anything else as an integer" in {
      val text = Seq(
        "",
        " ",
        "-",
        "--1",
        "1-2",
        "5-",
        "abc",
        "true",
        "12.5",
        "7.0",
        "5.",
        ".5",
        "1e3",
        "+5",
        " 5",
        "5 ",
        "5\n",
        "1,000",
        "1_000",
        "0x10",
        "5L",
        "\u0663",
        "infinity",
        "NaN",
        "2026-01-01T00:00:00Z"
      )
      idsOf(text, anyInteger) shouldBe empty
      idsOf(text, Not(anyInteger)) shouldBe text.toSet
    }

    "not read text cut short by a NUL character" in {
      idsOf(Seq("5\u0000", "5\u0000abc"), anyInteger) shouldBe empty
    }

    "be recognised through And, Or and Not by a store that has to refuse it" in {
      val nested = Not(Or(Equals("a", "b"), And(All, compare(Comparison.Gt, 1))))
      MetadataFilter.refuseComparisons("A store", Some(nested)).map(_.message).getOrElse("") should include(
        "CompareInteger"
      )
      MetadataFilter.usesTime(nested) shouldBe false
    }
  }
}
