package org.llm4s.vectorstore

import org.llm4s.it.tags.Docker
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.DriverManager
import scala.util.Using

/** How many of a query's terms a document must hold, and what a search ranks and how, on PostgreSQL (#4291). */
@Docker
class PgKeywordMatchSpec extends AnyFlatSpec with Matchers {

  private val options = PgKeywordSearchOptions().withMatching(KeywordMatch.AnyTerm)

  private def withIndex[A](search: PgKeywordSearchOptions, docs: Seq[(String, String)])(f: PgKeywordIndex => A): A = {
    val index = PgContractTables.open("m", base => Seq(s"${base}_keyword")) { (url, table) =>
      val config = PgKeywordIndex.Config
        .fromJdbc(url, PgContractTables.user, PgContractTables.password, table)
        .withSearchOptions(search)
      PgKeywordIndex(config).fold(e => fail(e.formatted), identity)
    }
    Using.resource(new AutoCloseable {
      override def close(): Unit = { index.close(); PgContractTables.drop(index) }
    }) { _ =>
      index.indexBatch(docs.map { case (id, text) => KeywordDocument(id, text) }) shouldBe Right(())
      f(index)
    }
  }

  private def ids(index: KeywordIndex, query: String, topK: Int = 10, filter: Option[MetadataFilter] = None) =
    index.search(query, topK, filter).fold(e => fail(e.formatted), _.map(_.id))

  private def execute(sql: String): Unit =
    Using.resource(
      DriverManager.getConnection(
        PgContractTables.requireUrl(),
        PgContractTables.user,
        PgContractTables.password.reveal
      )
    )(conn => Using.resource(conn.createStatement())(_.execute(sql)))

  private val animals = Seq(
    "all"   -> "the red fox and the brown bear met a grey wolf",
    "two"   -> "a red fox is a small animal; the brown one sleeps",
    "apart" -> "brown grass where a bear slept",
    "one"   -> "a wolf at the door",
    "none"  -> "nothing of interest"
  )

  "KeywordMatch.AnyTerm" should "find documents with any word or phrase, those with more of them first" in
    withIndex(options, animals) { index =>
      ids(index, "red bear wolf") should contain theSameElementsAs Seq("all", "two", "apart", "one")
      ids(index, "red bear wolf").head shouldBe "all"
      ids(index, "\"brown bear\"") shouldBe Seq("all")
      ids(index, "\"brown bear\" door") should contain theSameElementsAs Seq("all", "one")
      ids(index, "wolf OR animal") should contain theSameElementsAs Seq("all", "one", "two")
    }

  it should "leave out documents holding an excluded word or phrase" in
    withIndex(options, animals) { index =>
      ids(index, "red wolf bear -door") should contain theSameElementsAs Seq("all", "two", "apart")
      ids(index, "red wolf bear -\"brown bear\"") should contain theSameElementsAs Seq("two", "apart", "one")
      ids(index, "-wolf") should contain theSameElementsAs Seq("two", "apart", "none")
      ids(index, "the of and") shouldBe empty
    }

  "KeywordMatch.AtLeast" should "require that many of the words and phrases, or all when there are fewer" in
    withIndex(options.withMatching(KeywordMatch.AtLeast(2)), animals) { index =>
      ids(index, "red bear wolf") shouldBe Seq("all")
      ids(index, "red brown bear") should contain theSameElementsAs Seq("all", "two", "apart")
      ids(index, "\"red fox\" \"brown bear\" sleeps") should contain theSameElementsAs Seq("all", "two")
      ids(index, "red brown bear -grass") should contain theSameElementsAs Seq("all", "two")
      ids(index, "wolf") should contain theSameElementsAs Seq("all", "one")
      ids(index, "red red RED wolf") shouldBe Seq("all")
    }

  "KeywordMatch.AllTerms, the default," should "require every word unless the query says or" in
    withIndex(PgKeywordSearchOptions.default, animals) { index =>
      ids(index, "brown bear") should contain theSameElementsAs Seq("all", "apart")
      ids(index, "red bear wolf door") shouldBe empty
      ids(index, "animal or door") should contain theSameElementsAs Seq("two", "one")
      ids(index, "brown -fox") shouldBe Seq("apart")
      index
        .searchWithHighlights("brown bear", 10)
        .fold(e => fail(e.formatted), _.flatMap(_.highlights))
        .forall(_.contains("<b>bear</b>")) shouldBe true
    }

  /** `common` in every document but "rare", `frequent` in every other one, "zephyr" in "rare" and no other. */
  private def corpus(size: Int): Seq[(String, String)] =
    ("rare" -> "zephyr wrote to us") +:
      (1 until size).map(i => f"c$i%05d" -> s"common common words${if (i % 2 == 0) " frequent" else ""} number$i")

  "A PostgreSQL keyword search" should "rank a rare word above repeated common ones, analysed or not" in
    withIndex(options, corpus(1500)) { index =>
      val question = "why is a common and frequent number of words sent by Zephyr?"
      ids(index, question, 5).head shouldBe "rare"
      execute(s"ANALYZE ${index.keywordTableName}")
      ids(index, question, 5).head shouldBe "rare"
    }

  it should "read document frequencies from the statistics once there are any, and from a sample before" in
    withIndex(options, corpus(1500)) { index =>
      def documents(): Map[String, Double] =
        Using.resource(
          DriverManager.getConnection(
            PgContractTables.requireUrl(),
            PgContractTables.user,
            PgContractTables.password.reveal
          )
        ) { conn =>
          val target = PgKeywordRanking.Target(
            index.keywordTableName,
            "content_tsv",
            (index.keywordTableName, Some("content_tsv")),
            "english"
          )
          val terms = PgKeywordRanking.Terms(Seq("frequent", "common", "\"common words\"", "unheard"), Seq.empty)
          PgKeywordRanking.weigh(conn, target, terms)._1.map(t => t.tsQuery -> t.documents).toMap
        }

      val sampled = documents()
      sampled("'common'") shouldBe PgKeywordRanking.SampleRows.toDouble +- 1
      sampled("'unheard'") shouldBe 0.0

      execute(s"ANALYZE ${index.keywordTableName}")
      val estimated = documents()
      estimated("'common'") shouldBe 1499.0 +- 1
      estimated("'frequent'") shouldBe 749.0 +- 1
      estimated("'common' <-> 'word'") shouldBe 1499.0 +- 1
      estimated("'unheard'") should be < 10.0
    }

  it should "fill up with documents holding only common words when few hold the rare one" in
    withIndex(options.withMaxCandidates(20), ("both" -> "zephyr has common words") +: corpus(200)) { index =>
      val found = index.search("zephyr common", 10).fold(e => fail(e.formatted), identity)
      found.map(_.id).take(2) should contain theSameElementsAs Seq("rare", "both")
      found.map(_.id).distinct should have size 10
      found.map(_.score) shouldBe found.map(_.score).sorted(Ordering[Double].reverse)
      all(found.map(_.score)) should be > 0.0
    }

  it should "answer a long question under a filter, whether or not the filter admits its rare word" in
    withIndex(options.withMaxCandidates(1), Seq.empty) { index =>
      val rare = KeywordDocument("rare", "Zephyr is a courier", Map("team" -> "a"))
      val common = (1 to 40).map { i =>
        KeywordDocument(s"c$i", "refund invoice refund invoice", Map("team" -> (if (i <= 20) "a" else "b")))
      }
      index.indexBatch(rare +: common) shouldBe Right(())
      val question           = "When Zephyr charged my invoice twice, how do I get a refund?"
      def team(name: String) = Some(MetadataFilter.Equals("team", name))
      ids(index, question, 5, team("a")).head shouldBe "rare"
      ids(index, question, 50, team("b")).toSet shouldBe (21 to 40).map(i => s"c$i").toSet
    }

  it should "rank no more than maxCandidates documents, but never fewer than topK" in
    withIndex(options.withMaxCandidates(3), Seq.tabulate(50)(i => f"d$i%02d" -> "word") :+ ("best" -> "word word")) {
      index =>
        ids(index, "word", 3) should have size 3
        (ids(index, "word", 3) should not).contain("best")
        ids(index, "word", 10) should have size 10
        ids(index, "word", 51).head shouldBe "best"
    }

  it should "lower the score of a long document as lengthNormalization says" in {
    val docs = Seq("long" -> s"fox fox ${(1 to 60).map(i => s"filler$i").mkString(" ")}", "short" -> "a fox")
    withIndex(options, docs)(ids(_, "fox").head shouldBe "short")
    withIndex(options.withLengthNormalization(0), docs)(ids(_, "fox").head shouldBe "long")
  }

  it should "highlight every term it matched on" in
    withIndex(options, animals) { index =>
      val found = index.searchWithHighlights("red wolf", 10).fold(e => fail(e.formatted), identity)
      found.map(_.id) should contain theSameElementsAs Seq("all", "two", "one")
      found.find(_.id == "one").map(_.highlights.mkString) shouldBe Some("<b>wolf</b> at the door")
      found.find(_.id == "all").map(_.highlights.mkString).get should (include("<b>red</b>").and(
        include("<b>wolf</b>")
      ))
    }

  it should "answer a query of thousands of words" in
    withIndex(options, animals) { index =>
      ids(index, ("wolf" +: (1 to 5000).map(i => s"unknown$i")).mkString(" ")) should not be empty
    }
}
