package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * What a range filter reads as a number (`NumericMetadata`), checked over the SQLite store, where the rule is spelt in
 * GLOB. `MetadataFilterMatrix.rangeCases` run the same filters against every store; this spec lists the forms of text.
 */
class NumericMetadataSpec extends AnyWordSpec with Matchers {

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

  // every value below is below 1000000, so a filter "n above -1000000" selects exactly the values read as numbers
  private val all = Gt("n", -1000000)

  "A range filter" should {
    "read an optional minus sign, digits and one decimal point as a number" in {
      val numbers = Seq("0", "7", "-7", "10", "2.5", "-2.5", ".5", "-.5", "5.", "007")
      idsOf(numbers, all) shouldBe numbers.toSet
    }

    "not read anything else as a number" in {
      val text = Seq(
        "",
        "-",
        ".",
        "-.",
        "abc",
        "+1",
        "1e3",
        "1E3",
        "1,000",
        " 5",
        "5 ",
        "1.2.3",
        "--1",
        "1-2",
        "5-",
        "٣",
        "NaN",
        "Infinity",
        "0x10"
      )
      idsOf(text, all) shouldBe empty
    }

    "read a number of at most 300 characters, and no longer text, so a huge or tiny value never fails the query" in {
      val longest = "9" * NumericMetadata.MaxLength
      idsOf(Seq(longest), Gt("n", 1e299)) shouldBe Set(longest)
      val tooLong = Seq("9" * (NumericMetadata.MaxLength + 1), "0." + "0" * 398 + "1", "-" + "9" * 400)
      idsOf(tooLong, Gt("n", -1e300)) shouldBe empty
      idsOf(tooLong ++ Seq("7"), Gt("n", 1)) shouldBe Set("7")
    }

    "compare as numbers, not as text" in {
      idsOf(Seq("9", "10", "100"), Gt("n", 9)) shouldBe Set("10", "100")
      idsOf(Seq("9", "10", "100"), Lt("n", 10)) shouldBe Set("9")
    }

    "include both ends in between" in {
      idsOf(Seq("1", "2", "3", "4"), MetadataFilter.between("n", 2, 3)) shouldBe Set("2", "3")
    }

    "select nothing for a bound that is NaN or infinite, whatever the operator" in {
      val values = Seq("1", "-1")
      Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity).foreach { bound =>
        Seq[MetadataFilter](Gt("n", bound), Gte("n", bound), Lt("n", bound), Lte("n", bound)).foreach { f =>
          withClue(f)(idsOf(values, f) shouldBe empty)
        }
      }
    }

    "keep a value that is not a number under Not, like a missing key" in {
      idsOf(Seq("1", "abc"), Not(Gt("n", 0))) shouldBe Set("abc")
    }

    "be recognised by usesRange through And, Or and Not" in {
      MetadataFilter.usesRange(Equals("a", "b")) shouldBe false
      MetadataFilter.usesRange(Not(Or(Equals("a", "b"), And(All, Lte("n", 1))))) shouldBe true
    }
  }
}
