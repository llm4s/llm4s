package org.llm4s.rag

import org.llm4s.error.{ ConfigurationError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.rag.permissions._
import org.llm4s.testutil.MockEmbeddingProviders
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ HybridSearchResult, MetadataFilter, ScoredRecord }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable

/** Picking the results for variety as well as relevance, by maximal marginal relevance (#4643). */
class DiversificationSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  private def result(id: String, score: Double): HybridSearchResult = HybridSearchResult(id, s"text of $id", score)

  // a and a2 say the same thing; b and c each something else
  private val vectors = Map(
    "a"  -> Array(1f, 0f, 0f),
    "a2" -> Array(1f, 0f, 0f),
    "b"  -> Array(0f, 1f, 0f),
    "c"  -> Array(0f, 0f, 1f)
  )
  private val ranked = Seq(result("a", 1.0), result("a2", 0.9), result("b", 0.8), result("c", 0.1))

  /** The embeddings `vectors` holds, recording each read. */
  private class Reads(held: Map[String, Array[Float]] = vectors) {
    val asked: mutable.Buffer[Seq[String]] = mutable.Buffer.empty
    def read(ids: Seq[String]): Result[Map[String, Array[Float]]] = {
      asked += ids
      Right(held.filter { case (id, _) => ids.contains(id) })
    }
  }

  private def pick(
    in: Seq[HybridSearchResult],
    topK: Int,
    d: Diversification,
    reads: Reads = new Reads
  ): Seq[String] =
    Diversify.select(in, topK, d)(reads.read).value.map(_.id)

  "Maximal marginal relevance" should "pass over a repeat of a result already picked for one that says something else" in {
    pick(ranked, 2, Diversification.mmr(0.5)) shouldBe Seq("a", "b")
    // without it, the repeat takes the second place
    pick(ranked, 2, Diversification.Off) shouldBe Seq("a", "a2")
  }

  it should "trade relevance for variety as lambda says: 1 is relevance order, 0 the most varied" in {
    pick(ranked, 3, Diversification.mmr(1.0)) shouldBe Seq("a", "a2", "b")
    pick(ranked, 3, Diversification.mmr(0.0)) shouldBe Seq("a", "b", "c")
    // mostly relevance: the repeat falls behind b, but stays ahead of c, which is far less relevant
    pick(ranked, 3, Diversification.mmr(0.7)) shouldBe Seq("a", "b", "a2")
  }

  it should "keep the scores the search gave, in the order the results were picked" in {
    val picked = Diversify.select(ranked, 2, Diversification.mmr(0.5))(new Reads().read).value
    picked.map(_.score) shouldBe Seq(1.0, 0.8)
  }

  it should "read the candidates' embeddings once, and only when there is a choice to make" in {
    val reads = new Reads
    pick(ranked, 2, Diversification.mmr(0.5), reads)
    reads.asked shouldBe Seq(Seq("a", "a2", "b", "c"))
    val idle = new Reads
    pick(ranked, 4, Diversification.mmr(0.5), idle) shouldBe ranked.map(_.id) // no more candidates than places
    pick(ranked, 2, Diversification.mmr(1.0), idle) shouldBe Seq("a", "a2")   // relevance alone
    pick(ranked, 2, Diversification.Off, idle) shouldBe Seq("a", "a2")
    pick(ranked, 0, Diversification.mmr(0.5), idle) shouldBe empty
    idle.asked shouldBe empty
  }

  it should "count a candidate whose embedding the store does not return as similar to none" in {
    // a2's embedding is missing: it is not seen as a's repeat, and its relevance puts it second
    pick(ranked, 2, Diversification.mmr(0.5), new Reads(vectors - "a2")) shouldBe Seq("a", "a2")
    // embeddings of different lengths compare as unlike
    pick(ranked, 2, Diversification.mmr(0.5), new Reads(vectors + ("a2" -> Array(1f, 0f)))) shouldBe Seq("a", "a2")
  }

  it should "treat equal scores as equally relevant, keeping rank order between equals" in {
    val tied = Seq(result("a", 0.5), result("a2", 0.5), result("b", 0.5))
    pick(tied, 2, Diversification.mmr(0.5)) shouldBe Seq("a", "b")
    pick(tied, 3, Diversification.mmr(1.0)) shouldBe Seq("a", "a2", "b")
  }

  it should "fail with the store's error" in {
    Diversify
      .select(ranked, 2, Diversification.mmr(0.5))(_ => Left(ProcessingError("getBatch", "down")))
      .left
      .value
      .message should include("down")
  }

  "The pool" should "be topK without diversification, else the candidates, never fewer than topK" in {
    Diversify.pool(Diversification.Off, 5) shouldBe 5
    Diversify.pool(Diversification.mmr(candidates = 20), 5) shouldBe 20
    Diversify.pool(Diversification.mmr(candidates = 3), 5) shouldBe 5
  }

  private object NoIndex extends SearchIndex {
    def principals: PrincipalStore   = throw new UnsupportedOperationException("not used")
    def collections: CollectionStore = throw new UnsupportedOperationException("not used")
    def query(
      auth: UserAuthorization,
      collectionPattern: CollectionPattern,
      queryVector: Array[Float],
      topK: Int,
      additionalFilter: Option[MetadataFilter]
    ): Result[Seq[ScoredRecord]] = Right(Seq.empty)
    def ingest(
      collectionPath: CollectionPath,
      documentId: String,
      chunks: Seq[ChunkWithEmbedding],
      metadata: Map[String, String],
      readableBy: Set[PrincipalId]
    ): Result[Seq[String]] = Right(Seq.empty)
    def deleteDocument(collectionPath: CollectionPath, documentId: String): Result[Long] = Right(0L)
    def clearCollection(collectionPath: CollectionPath): Result[Long]                    = Right(0L)
    def initializeSchema(): Result[Unit]                                                 = Right(())
    def dropSchema(): Result[Unit]                                                       = Right(())
    def close(): Unit                                                                    = ()
  }

  private def build(config: RAGConfig) =
    RAG.buildWithClient(config, EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock()))

  "Building a RAG" should "refuse a lambda or candidate count out of range, and diversification with a SearchIndex" in {
    def mmr(lambda: Double, candidates: Int) =
      RAGConfig.default.vectorOnly.withDiversification(Diversification.Mmr(lambda, candidates))
    build(mmr(-0.1, 10)).left.value shouldBe a[ValidationError]
    build(mmr(1.1, 10)).left.value shouldBe a[ValidationError]
    build(mmr(Double.NaN, 10)).left.value shouldBe a[ValidationError]
    build(mmr(0.5, 0)).left.value shouldBe a[ValidationError]
    build(mmr(0.5, Diversification.MaxCandidates + 1)).left.value shouldBe a[ValidationError]
    val permissioned = build(mmr(0.5, 10).withSearchIndex(NoIndex)).left.value
    permissioned shouldBe a[ConfigurationError]
    permissioned.message should include("withSearchIndex")
    build(mmr(0.0, Diversification.MaxCandidates)).map(_.close()) shouldBe Right(())
  }

  "A RAG with diversification" should "return a second source where the plain search returns one passage twice" in {
    val refunds = "Refunds are paid within five days of the return arriving."
    val docs = Seq(
      "policy-v1" -> refunds,
      "policy-v2" -> refunds,
      "policy-v3" -> refunds,
      "card"      -> "A card is credited with what it was charged."
    )
    def found(config: RAGConfig): Seq[String] = {
      val r = build(config).value
      try {
        docs.foreach { case (id, text) => r.ingestText(text, id).value }
        r.query("when are refunds paid", Some(2)).value.map(_.metadata("docId"))
      } finally r.close()
    }
    found(RAGConfig.default.vectorOnly).toSet should not contain "card"
    val varied = found(RAGConfig.default.vectorOnly.withDiversification(Diversification.mmr(0.3)))
    varied should contain("card")
    varied.size shouldBe 2
  }
}
