package org.llm4s.rag

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.StreamedChunk
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.testutil.{ MockEmbeddingProviders, MockLLMClients }
import org.llm4s.vectorstore.MetadataFilter
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files

/**
 * `RAGQueryOptions` (#3022): the metadata filter reaches the stores, the minimum score is a vector similarity on the
 * `(1 + cos) / 2` scale, a query that retrieves nothing answers without the model, and the counts come from the store.
 * Over the in-memory stores and term-overlap embeddings, so which document matches is real.
 */
class RAGQueryOptionsSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  private val corpus = Seq(
    ("scala-en", "Scala is a functional programming language on the JVM.", "en"),
    ("scala-de", "Scala ist eine funktionale programming language.", "de"),
    ("rust-en", "Rust is a systems programming language without a garbage collector.", "en")
  )

  private def pipeline(config: RAGConfig): RAG =
    RAG
      .buildWithClient(config, EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock()))
      .fold(e => fail(e.message), identity)

  private def ingested(config: RAGConfig = RAGConfig.default): RAG = {
    val rag = pipeline(config)
    corpus.foreach { case (id, text, lang) =>
      rag.ingestText(text, id, Map("lang" -> lang)).fold(e => fail(e.message), identity)
    }
    rag
  }

  private def docIds(results: Seq[RAGSearchResult]): Seq[String] = results.map(_.metadata("docId"))

  "RAGQueryOptions" should "default to the config's topK, no filter, no minimum score" in {
    val options = RAGQueryOptions.default
    (options.topK, options.filter, options.minScore) shouldBe ((None, None, None))
    options.noContextAnswer shouldBe RAGQueryOptions.DefaultNoContextAnswer
    options.withTopK(3).withTopK(None).topK shouldBe None
    options.withMinScore(0.7).minScore shouldBe Some(0.7)
    options.withFilter(MetadataFilter.HasKey("x")).withFilter(None).filter shouldBe None
  }

  "RAG.query with RAGQueryOptions" should "return only the chunks the metadata filter matches, in every fusion" in {
    for (config <- Seq(RAGConfig.default, RAGConfig.default.vectorOnly, RAGConfig.default.keywordOnly)) {
      val rag = ingested(config)
      try {
        val english = rag
          .query("programming language", RAGQueryOptions().withFilter(MetadataFilter.Equals("lang", "en")))
          .fold(e => fail(e.message), identity)
        docIds(english).toSet shouldBe Set("scala-en", "rust-en")
      } finally rag.close()
    }
  }

  it should "answer as the topK form does when given only a topK" in {
    val rag = ingested()
    try rag.query("Scala JVM", RAGQueryOptions().withTopK(1)) shouldBe rag.query("Scala JVM", Some(1))
    finally rag.close()
  }

  it should "drop the results whose vector similarity is below the minimum score" in {
    val rag = ingested(RAGConfig.default.vectorOnly)
    try {
      val all = rag.query("Scala functional JVM", RAGQueryOptions().withTopK(3)).fold(e => fail(e.message), identity)
      all.size shouldBe 3
      // every vector score is on the (1 + cos) / 2 scale
      all.flatMap(_.vectorScore).foreach(s => s should ((be >= 0.0).and(be <= 1.0)))
      val best    = all.head.vectorScore.value
      val minimum = (best + all(1).vectorScore.value) / 2
      val kept = rag
        .query("Scala functional JVM", RAGQueryOptions().withTopK(3).withMinScore(minimum))
        .fold(e => fail(e.message), identity)
      kept.map(_.id) shouldBe Seq(all.head.id)
    } finally rag.close()
  }

  it should "drop a hybrid hit the vector search did not score, and keep the threshold off the fused score" in {
    val rag = ingested()
    try {
      // RRF scores are about 1/61: a minimum of 0.5 compared with them would drop everything
      val kept = rag
        .query("Scala functional JVM", RAGQueryOptions().withTopK(3).withMinScore(0.5))
        .fold(e => fail(e.message), identity)
      kept should not be empty
      kept.foreach(r => r.vectorScore.value should be >= 0.5)
    } finally rag.close()
  }

  it should "refuse a minimum score outside 0 to 1, or on a keyword-only pipeline" in {
    val rag = ingested()
    try
      for (bad <- Seq(-0.1, 1.5, Double.NaN))
        rag.query("Scala", RAGQueryOptions().withMinScore(bad)).left.value shouldBe a[ValidationError]
    finally rag.close()
    val keyword = ingested(RAGConfig.default.keywordOnly)
    try keyword.query("Scala", RAGQueryOptions().withMinScore(0.5)).left.value shouldBe a[ValidationError]
    finally keyword.close()
  }

  "RAG.queryWithAnswer with RAGQueryOptions" should
    "answer from the filtered chunks, and not call the model when nothing is retrieved" in {
      val llm = new MockLLMClients.SimpleMock("Scala runs on the JVM.")
      val rag = ingested(RAGConfig.default.withLLM(llm))
      try {
        val answer = rag
          .queryWithAnswer("Scala", RAGQueryOptions().withFilter(MetadataFilter.Equals("lang", "de")))
          .fold(e => fail(e.message), identity)
        docIds(answer.contexts) shouldBe Seq("scala-de")
        llm.lastConversation should not be None

        llm.lastConversation = None
        val none = rag
          .queryWithAnswer(
            "Scala",
            RAGQueryOptions().withFilter(MetadataFilter.Equals("lang", "fr")).withNoContextAnswer("Nothing found.")
          )
          .fold(e => fail(e.message), identity)
        (none.answer, none.contexts, none.usage) shouldBe (("Nothing found.", Seq.empty, None))
        none.metrics.value.chunksUsed shouldBe 0
        llm.lastConversation shouldBe None
      } finally rag.close()
    }

  "RAG.queryWithAnswerStreaming with RAGQueryOptions" should
    "stream the no-context answer as one chunk, after no contexts, without calling the model" in {
      val llm = new MockLLMClients.SimpleMock("unused")
      val rag = ingested(RAGConfig.default.withLLM(llm))
      try {
        val events = scala.collection.mutable.ListBuffer.empty[String]
        val result =
          rag.queryWithAnswerStreaming("Scala", RAGQueryOptions().withFilter(MetadataFilter.HasKey("absent")))(
            contexts => events += s"contexts:${contexts.size}",
            (chunk: StreamedChunk) => events += s"chunk:${chunk.contentDelta.getOrElse("")}"
          )
        result.map(_.answer) shouldBe Right(RAGQueryOptions.DefaultNoContextAnswer)
        events.toList shouldBe List("contexts:0", s"chunk:${RAGQueryOptions.DefaultNoContextAnswer}")
        llm.lastConversation shouldBe None
      } finally rag.close()
    }

  "RAG.documentCount and chunkCount" should "read the store, so a SQLite pipeline opened again counts what it holds" in {
    val dir  = Files.createTempDirectory("ragq-counts")
    val file = dir.resolve("rag.db").toString
    try {
      val first = ingested(RAGConfig.default.withSQLite(file))
      try {
        first.ingestText("One. Two. Three.", "multi", Map.empty).fold(e => fail(e.message), identity)
        (first.documentCount, first.chunkCount) shouldBe ((4, 4))
      } finally first.close()

      val reopened = pipeline(RAGConfig.default.withSQLite(file))
      try {
        (reopened.documentCount, reopened.chunkCount) shouldBe ((4, 4))
        reopened.stats.map(s => (s.documentCount, s.chunkCount, s.vectorCount)) shouldBe Right((4, 4, 4L))
        reopened.deleteDocument("rust-en").fold(e => fail(e.message), identity)
        (reopened.documentCount, reopened.chunkCount) shouldBe ((3, 3))
        reopened.clear().fold(e => fail(e.message), identity)
        (reopened.documentCount, reopened.chunkCount) shouldBe ((0, 0))
      } finally reopened.close()
    } finally {
      dir.toFile.listFiles().foreach(_.delete())
      Files.deleteIfExists(dir)
    }
  }

  they should "count a document once however many chunks it has" in {
    val rag = pipeline(RAGConfig.default.withChunking(org.llm4s.chunking.ChunkerFactory.Strategy.Simple, 20, 0))
    try {
      val chunks = rag
        .ingestText("Scala is a functional programming language on the JVM, with a strong type system.", "long")
        .fold(e => fail(e.message), identity)
      chunks should be > 1
      (rag.documentCount, rag.chunkCount) shouldBe ((1, chunks))
    } finally rag.close()
  }
}
