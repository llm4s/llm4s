package org.llm4s.rag

import org.llm4s.chunking.ChunkerFactory
import org.llm4s.extract.DocumentFormat
import org.llm4s.rag.benchmark.{
  BenchmarkReport,
  BenchmarkResults,
  BenchmarkSuite,
  ExperimentComparison,
  ExperimentResult,
  RAGExperimentConfig,
  TimingInfo
}
import org.llm4s.rag.evaluation.EvalSummary
import org.llm4s.rag.loader.internal.{ RobotsTxtParser, UrlNormalizer }
import org.llm4s.reranker.RerankerFactory
import org.llm4s.vectorstore.{ VectorStoreFactory, VectorStoreStats }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.Locale
import scala.concurrent.duration.*

/**
 * The name parsers of `llm4s-rag` must not depend on the JVM's default locale (#3586): under Turkish, `I` lower-cases to
 * the dotless `ı`, so `SIMPLE`, `SEMANTIC`, `SQLITE` and `APPLICATION/PDF` stopped matching. These tests set that
 * default locale to prove it, and restore the old one even when an assertion fails.
 */
class RagLocaleIndependenceSpec extends AnyFlatSpec with Matchers {

  private val turkish = Locale.forLanguageTag("tr")
  private val german  = Locale.forLanguageTag("de-DE")
  private val marathi = Locale.forLanguageTag("mr-IN")

  private def withLocale[T](locale: Locale)(thunk: => T): T = {
    val previous = Locale.getDefault
    try {
      Locale.setDefault(locale)
      thunk
    } finally Locale.setDefault(previous)
  }

  "the test setup" should "make I lower-case to a dotless i, as the parsers were exposed to" in withLocale(turkish) {
    "I".toLowerCase shouldBe "\u0131"
  }

  it should "restore the default locale afterwards, also when the body throws" in {
    val before = Locale.getDefault
    an[IllegalStateException] should be thrownBy withLocale(turkish)(throw new IllegalStateException("boom"))
    Locale.getDefault shouldBe before
  }

  "ChunkerFactory.Strategy.fromString" should "parse upper-case names under a Turkish default locale" in withLocale(
    turkish
  ) {
    ChunkerFactory.Strategy.fromString("SIMPLE") shouldBe Some(ChunkerFactory.Strategy.Simple)
    ChunkerFactory.Strategy.fromString("SEMANTIC") shouldBe Some(ChunkerFactory.Strategy.Semantic)
    ChunkerFactory.Strategy.fromString(" SENTENCE ") shouldBe Some(ChunkerFactory.Strategy.Sentence)
    ChunkerFactory.Strategy.fromString("MARKDOWN") shouldBe Some(ChunkerFactory.Strategy.Markdown)
  }

  "ChunkerFactory.create(strategy)" should "find the chunker for an upper-case name under a Turkish default locale" in
    withLocale(turkish) {
      ChunkerFactory.create("SIMPLE") should not be empty
      ChunkerFactory.create("SEMANTIC") should not be empty
    }

  "VectorStoreFactory.Backend.fromString" should "parse upper-case names under a Turkish default locale" in withLocale(
    turkish
  ) {
    VectorStoreFactory.Backend.fromString("SQLITE") shouldBe Some(VectorStoreFactory.Backend.SQLite)
    VectorStoreFactory.Backend.fromString("PGVECTOR") shouldBe Some(VectorStoreFactory.Backend.PgVector)
    VectorStoreFactory.Backend.fromString("QDRANT") shouldBe Some(VectorStoreFactory.Backend.Qdrant)
  }

  it should "trim its input, as the other name parsers do, in any locale" in {
    VectorStoreFactory.Backend.fromString(" sqlite ") shouldBe Some(VectorStoreFactory.Backend.SQLite)
    VectorStoreFactory.Backend.fromString("\tQdrant\n") shouldBe Some(VectorStoreFactory.Backend.Qdrant)
    VectorStoreFactory.Backend.fromString("  ") shouldBe None
  }

  "VectorStoreFactory.create(provider)" should "not refuse an upper-case provider under a Turkish default locale" in
    withLocale(turkish) {
      val created = VectorStoreFactory.create("SQLITE")
      try created.isRight shouldBe true
      finally created.foreach(_.close())
    }

  "RerankerFactory.Backend.fromString" should "parse padded upper-case names under a Turkish default locale" in
    withLocale(turkish) {
      RerankerFactory.Backend.fromString(" COHERE ") shouldBe Some(RerankerFactory.Backend.Cohere)
      RerankerFactory.Backend.fromString("LLM") shouldBe Some(RerankerFactory.Backend.LLM)
      RerankerFactory.Backend.fromString("NONE") shouldBe Some(RerankerFactory.Backend.None)
    }

  "DocumentFormat" should "read an upper-case MIME type under a Turkish default locale" in withLocale(turkish) {
    DocumentFormat.fromMimeType("APPLICATION/PDF") shouldBe DocumentFormat.PDF
    DocumentFormat.fromMimeType("TEXT/MARKDOWN") shouldBe DocumentFormat.Markdown
    DocumentFormat.fromMimeType("APPLICATION/VND.OPENXMLFORMATS-OFFICEDOCUMENT.WORDPROCESSINGML.DOCUMENT") shouldBe
      DocumentFormat.DOCX
  }

  it should "read an upper-case file extension under a Turkish default locale" in withLocale(turkish) {
    DocumentFormat.fromExtension("REPORT.PDF") shouldBe DocumentFormat.PDF
    DocumentFormat.fromExtension("NOTES.MD") shouldBe DocumentFormat.Markdown
    DocumentFormat.fromExtension("PAGE.HTML") shouldBe DocumentFormat.HTML
  }

  // The web loader (#3972): robots.txt directives, user agents and hosts were lower-cased in the default locale too.

  "RobotsTxtParser.parse" should "honour an upper-case DISALLOW line under a Turkish default locale" in withLocale(
    turkish
  ) {
    val robots = RobotsTxtParser.parse("USER-AGENT: *\nDISALLOW: /private\nALLOW: /private/open", "llm4s")
    robots.isAllowed("/private/page") shouldBe false
    robots.isAllowed("/private/open/page") shouldBe true
    robots.isAllowed("/public") shouldBe true
  }

  it should "pick the group naming a user agent with a capital I under a Turkish default locale" in withLocale(
    turkish
  ) {
    val robots = RobotsTxtParser.parse(
      "User-agent: indexbot\nDisallow: /\n\nUser-agent: *\nDisallow: /private",
      "IndexBot/1.0"
    )
    robots.isAllowed("/anything") shouldBe false
  }

  "UrlNormalizer.normalize" should "keep an upper-case host the same domain under a Turkish default locale" in
    withLocale(turkish) {
      UrlNormalizer.normalize("https://WIKI.EXAMPLE.ORG/Page") shouldBe "https://wiki.example.org/Page"
      UrlNormalizer.extractDomain("HTTPS://WIKI.EXAMPLE.ORG/") shouldBe Some("wiki.example.org")
      UrlNormalizer.isInDomains("https://DOCS.WIKI.EXAMPLE.ORG/a", Set("wiki.example.org")) shouldBe true
    }

  // Numbers (#4125): f"$x%.2f" follows the default locale: a German host wrote 0,85, a Marathi one its own digits.

  "the number test setup" should "use locales that write numbers another way" in {
    withLocale(german)("%.1f".format(0.5)) shouldBe "0,5"
    withLocale(marathi)("%d".format(12)) should not be "12"
  }

  "VectorStoreStats.formattedSize" should "use a point and ASCII digits, whatever the default locale is" in {
    for (locale <- Seq(german, marathi)) withClue(locale) {
      withLocale(locale) {
        VectorStoreStats(1, sizeBytes = Some(1536L)).formattedSize shouldBe "1.50 KB"
        VectorStoreStats(1, sizeBytes = Some(5L * 1024 * 1024 / 2)).formattedSize shouldBe "2.50 MB"
        VectorStoreStats(1, sizeBytes = Some(3L * 1024 * 1024 * 1024)).formattedSize shouldBe "3.00 GB"
      }
    }
  }

  private def experiment(name: String, score: Double): ExperimentResult =
    ExperimentResult(
      RAGExperimentConfig(name = name),
      Some(EvalSummary(results = Seq.empty, averages = Map("faithfulness" -> score), overallRagasScore = score, 1)),
      timings = Seq(TimingInfo("search", 1500.millis, 3))
    )

  "The benchmark's reports and summaries" should "read the same under any default locale" in {
    val baseline   = experiment("baseline", 0.5)
    val tuned      = experiment("tuned", 0.6)
    val comparison = ExperimentComparison(baseline, tuned)
    val results = BenchmarkResults(
      BenchmarkSuite.quickSuite("test.json"),
      Seq(baseline, tuned),
      Instant.ofEpochSecond(1000),
      Instant.ofEpochSecond(1005)
    )
    def written(): Seq[String] = Seq(
      comparison.summary,
      results.compare("tuned", "baseline").map(_._2).mkString,
      TimingInfo("search", 1500.millis, 3).formatted,
      BenchmarkReport.consoleDetailed(results),
      BenchmarkReport.markdown(results),
      BenchmarkReport.comparison(comparison)
    )

    val expected = withLocale(Locale.ROOT)(written())
    expected(0) shouldBe "tuned vs baseline: +0.100 RAGAS (improvement, +20.0%)"
    expected(1) shouldBe "tuned: 0.600 vs baseline: 0.500 (tuned is better by 0.100)"
    expected(2) shouldBe "1.50s (500.0ms/item)"
    expected(3) should include("RAGAS Score: 0.6000")
    for (locale <- Seq(german, marathi)) withClue(locale)(withLocale(locale)(written()) shouldBe expected)
  }
}
