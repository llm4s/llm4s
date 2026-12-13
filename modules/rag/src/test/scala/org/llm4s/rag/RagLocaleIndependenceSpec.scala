package org.llm4s.rag

import org.llm4s.chunking.ChunkerFactory
import org.llm4s.extract.DocumentFormat
import org.llm4s.reranker.RerankerFactory
import org.llm4s.vectorstore.VectorStoreFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale

/**
 * The name parsers of `llm4s-rag` must not depend on the JVM's default locale (#3586): under Turkish, `I` lower-cases to
 * the dotless `ı`, so `SIMPLE`, `SEMANTIC`, `SQLITE` and `APPLICATION/PDF` stopped matching. These tests set that
 * default locale to prove it, and restore the old one even when an assertion fails.
 */
class RagLocaleIndependenceSpec extends AnyFlatSpec with Matchers {

  private val turkish = Locale.forLanguageTag("tr")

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
}
