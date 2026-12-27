package org.llm4s.vectorstore

import org.llm4s.rag.permissions.SearchIndex
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.vectorstore.PgKeywordRanking.{ Terms, Weighed }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** How a PostgreSQL keyword query is split and which terms choose its documents (#4291); the SQL runs in `modules/it`. */
class PgKeywordRankingSpec extends AnyFlatSpec with Matchers with EitherValues {

  "PgKeywordRanking.terms" should "split a query into words, phrases and exclusions" in {
    PgKeywordRanking.terms("refund \"charged twice\" zephyr -draft -\"old invoice\"") shouldBe
      Terms(Seq("refund", "charged twice", "zephyr"), Seq("draft", "old invoice"))
  }

  it should "drop the word or, repeated words and what holds no letter or digit" in {
    PgKeywordRanking.terms("scala OR java or scala - -- & \"!\" \"\"") shouldBe Terms(Seq("scala", "java"), Seq.empty)
  }

  it should "read an unpaired quote as a space, and a hyphen inside a word as part of it" in {
    PgKeywordRanking.terms("a 5\" state-of-the-art pipe") shouldBe
      Terms(Seq("a", "5", "state-of-the-art", "pipe"), Seq.empty)
    PgKeywordRanking.terms("\"big dog\" and \"cat") shouldBe Terms(Seq("big dog", "and", "cat"), Seq.empty)
    PgKeywordRanking.terms("word-\"a phrase\"") shouldBe Terms(Seq("word-", "a phrase"), Seq.empty)
  }

  it should "find nothing in a blank query" in {
    PgKeywordRanking.terms("  \t ") shouldBe Terms(Seq.empty, Seq.empty)
  }

  private def weighed(documents: Double*): Seq[Weighed] = documents.map(d => Weighed(s"t$d", d, 1.0))

  "PgKeywordRanking.selection" should "take the rarest terms while their documents fit, and always one" in {
    val terms = weighed(10, 40, 50, 1000)
    PgKeywordRanking.selection(terms, 1, 100) shouldBe terms.splitAt(3)
    PgKeywordRanking.selection(terms, 1, 99) shouldBe terms.splitAt(2)
    PgKeywordRanking.selection(terms, 1, 5) shouldBe terms.splitAt(1)
    PgKeywordRanking.selection(terms, 1, 5000) shouldBe ((terms, Seq.empty))
  }

  it should "leave out the terms no document with enough of them needs" in {
    val terms = weighed(10, 40, 50, 1000)
    PgKeywordRanking.selection(terms, 2, 5000) shouldBe ((terms.take(3), Seq.empty))
    PgKeywordRanking.selection(terms, 2, 20) shouldBe ((terms.take(1), terms.slice(1, 3)))
    PgKeywordRanking.selection(terms, 4, 5000) shouldBe ((terms.take(1), Seq.empty))
  }

  private def options = PgKeywordSearchOptions()

  "PgKeywordSearchOptions" should "compare by value and keep what is not set" in {
    options shouldBe PgKeywordSearchOptions.default
    options.matching shouldBe KeywordMatch.AllTerms
    val set = options
      .withMatching(KeywordMatch.AtLeast(2))
      .withMaxCandidates(7)
      .withLengthNormalization(0.5)
    (set.matching, set.maxCandidates, set.lengthNormalization) shouldBe ((KeywordMatch.AtLeast(2), 7, 0.5))
    set shouldBe options.withLengthNormalization(0.5).withMaxCandidates(7).withMatching(KeywordMatch.AtLeast(2))
    set.hashCode shouldBe options
      .withLengthNormalization(0.5)
      .withMaxCandidates(7)
      .withMatching(KeywordMatch.AtLeast(2))
      .hashCode
    Seq(options, set.withMaxCandidates(8), set.withLengthNormalization(0), set.withMatching(KeywordMatch.AnyTerm), "x")
      .foreach(other => (set should not).equal(other))
    set.toString shouldBe "PgKeywordSearchOptions(matching=AtLeast(2), maxCandidates=7, lengthNormalization=0.5)"
  }

  it should "be refused by both indexes when a value is out of range" in {
    Seq(
      options.withMatching(KeywordMatch.AtLeast(0)) -> "at least 1 term, not 0",
      options.withMaxCandidates(0)                  -> "maxCandidates must be at least 1, not 0",
      options.withLengthNormalization(-0.1)         -> "between 0 and 1, not -0.1",
      options.withLengthNormalization(1.1)          -> "between 0 and 1, not 1.1",
      options.withLengthNormalization(Double.NaN)   -> "between 0 and 1, not NaN"
    ).foreach { case (bad, problem) =>
      withClue(bad) {
        val db = new ScriptedDb(_ => Seq.empty)
        PgKeywordIndex(db.dataSource, "docs", "english", bad).left.value.message should include(problem)
        PgSearchIndex.fromDataSource(db.dataSource, "docs", bad).left.value.message should include(problem)
        PgSearchIndex(SearchIndex.PgConfig(keywordSearch = bad)).left.value.message should include(problem)
      }
    }
  }

  it should "be set through PgKeywordIndex.Config" in {
    val set = options.withMaxCandidates(9)
    PgKeywordIndex.Config().searchOptions shouldBe options
    PgKeywordIndex.Config().withSearchOptions(set).searchOptions shouldBe set
  }
}
