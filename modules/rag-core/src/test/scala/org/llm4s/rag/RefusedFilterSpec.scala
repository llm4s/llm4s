package org.llm4s.rag

import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.permissions.*
import org.llm4s.types.Result
import org.llm4s.vectorstore.*
import org.scalatest.Assertion
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*

/**
 * A store refuses a filter that it cannot run with a `ValidationError` on `filter`. A fused search returns that error
 * under both [[LegFailurePolicy]] cases, and does not answer from the other leg (#4284). Checked for every caller of
 * `HybridLegs.combine`: `HybridSearcher`, `AsyncHybridSearcher`, `RAG.query` and `RAG.queryWithPermissions`.
 */
class RefusedFilterSpec extends AnyWordSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val filter                   = MetadataFilter.Gte("year", 2020)
  private val vectorRefusal: LLMError  = ValidationError("filter", "the vector store does not compare numbers")
  private val keywordRefusal: LLMError = ValidationError("filter", "the keyword index does not compare numbers")
  private val outage: LLMError         = ProcessingError("search", "connection refused")
  private val badTopK: LLMError        = ValidationError("topK", "must be at most 10000")

  /** What each leg returns: an error, or else its one hit, `v` or `k`. */
  final private case class Legs(vector: Option[LLMError] = None, keyword: Option[LLMError] = None) {
    val vectorResult: Result[Seq[ScoredRecord]] =
      vector.toLeft(Seq(ScoredRecord(VectorRecord("v", Array(1f, 0f), Some("vector hit")), 0.9)))
    val keywordResult: Result[Seq[KeywordSearchResult]] =
      keyword.toLeft(Seq(KeywordSearchResult("k", "keyword hit", 1.0)))
  }

  private type Search = (Legs, LegFailurePolicy, FusionStrategy) => Result[Set[String]]

  private val routes: Seq[(String, Search)] = Seq(
    "HybridSearcher" -> { (legs, policy, strategy) =>
      searcher(legs, policy).search(Array(1f, 0f), "hit", 5, strategy, Some(filter)).map(_.map(_.id).toSet)
    },
    "AsyncHybridSearcher" -> { (legs, policy, strategy) =>
      val async = AsyncHybridSearcher(searcher(legs, policy))
      Await.result(async.search(Array(1f, 0f), "hit", 5, strategy, Some(filter)), 10.seconds).map(_.map(_.id).toSet)
    },
    "RAG.query" -> { (legs, policy, strategy) =>
      val stores = RAGConfig.default.withVectorStore(new Vectors(legs)).withKeywordIndex(new Keywords(legs))
      withRag(stores, policy, strategy)(_.query("hit", RAGQueryOptions(filter = Some(filter))))
    },
    "RAG.queryWithPermissions" -> { (legs, policy, strategy) =>
      val options = RAGQueryOptions(filter = Some(filter))
      withRag(RAGConfig.default.withSearchIndex(new Index(legs)), policy, strategy)(
        _.queryWithPermissions(UserAuthorization.Admin, CollectionPattern.All, "hit", options)
      )
    }
  )

  private def onEveryRoute(policies: Seq[LegFailurePolicy])(
    check: (Legs => Result[Set[String]]) => Assertion
  ): Unit =
    for {
      (name, search) <- routes
      policy         <- policies
      strategy       <- Seq(FusionStrategy.RRF(), FusionStrategy.WeightedScore())
    } withClue(s"$name, $policy, $strategy: ")(check(search(_, policy, strategy)))

  private val both = LegFailurePolicy.values.toSeq

  "A fused search" should {
    "return the vector leg's refused filter, under both policies" in
      onEveryRoute(both)(_(Legs(vector = Some(vectorRefusal))) shouldBe Left(vectorRefusal))

    "return the keyword leg's refused filter, under both policies" in
      onEveryRoute(both)(_(Legs(keyword = Some(keywordRefusal))) shouldBe Left(keywordRefusal))

    "return the refused filter when the other leg fails for another reason" in
      onEveryRoute(both) { search =>
        Seq(outage, badTopK).foreach { other =>
          search(Legs(Some(vectorRefusal), Some(other))) shouldBe Left(vectorRefusal)
          search(Legs(Some(other), Some(keywordRefusal))) shouldBe Left(keywordRefusal)
        }
        succeed
      }

    "return the vector leg's error when both legs refuse the filter" in
      onEveryRoute(both)(_(Legs(Some(vectorRefusal), Some(keywordRefusal))) shouldBe Left(vectorRefusal))

    "still answer from the other leg after any other failure under Degrade, another ValidationError included" in
      onEveryRoute(Seq(LegFailurePolicy.Degrade)) { search =>
        Seq(outage, badTopK).foreach { failure =>
          search(Legs(vector = Some(failure))) shouldBe Right(Set("k"))
          search(Legs(keyword = Some(failure))) shouldBe Right(Set("v"))
        }
        succeed
      }

    "still return any other failure under Fail, and the vector leg's when both legs fail" in {
      onEveryRoute(Seq(LegFailurePolicy.Fail)) { search =>
        Seq(outage, badTopK).foreach { failure =>
          search(Legs(vector = Some(failure))) shouldBe Left(failure)
          search(Legs(keyword = Some(failure))) shouldBe Left(failure)
        }
        succeed
      }
      onEveryRoute(both)(_(Legs(Some(outage), Some(badTopK))) shouldBe Left(outage))
    }
  }

  private def searcher(legs: Legs, policy: LegFailurePolicy): HybridSearcher =
    HybridSearcher(new Vectors(legs), new Keywords(legs)).withLegFailurePolicy(policy)

  private def withRag(config: RAGConfig, policy: LegFailurePolicy, strategy: FusionStrategy)(
    query: RAG => Result[Seq[RAGSearchResult]]
  ): Result[Set[String]] = {
    val embeddings = new EmbeddingProvider {
      override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
        Right(EmbeddingResponse(embeddings = request.input.map(_ => Seq(1.0, 0.0))))
    }
    val rag = RAG
      .buildWithClient(config.withLegFailurePolicy(policy).copy(fusionStrategy = strategy), EmbeddingClient(embeddings))
      .fold(e => fail(e.formatted), identity)
    try query(rag).map(_.map(_.id).toSet)
    finally rag.close()
  }

  private def unused = throw new UnsupportedOperationException("a search does not call this")

  private class Vectors(legs: Legs) extends VectorStore {
    def search(queryVector: Array[Float], topK: Int, filter: Option[MetadataFilter]): Result[Seq[ScoredRecord]] =
      legs.vectorResult
    def upsert(record: VectorRecord): Result[Unit]                                               = unused
    def upsertBatch(records: Seq[VectorRecord]): Result[Unit]                                    = unused
    def get(id: String): Result[Option[VectorRecord]]                                            = unused
    def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]]                                    = unused
    def delete(id: String): Result[Unit]                                                         = unused
    def deleteBatch(ids: Seq[String]): Result[Unit]                                              = unused
    def deleteByPrefix(prefix: String): Result[Long]                                             = unused
    def deleteByFilter(filter: MetadataFilter): Result[Long]                                     = unused
    def count(filter: Option[MetadataFilter]): Result[Long]                                      = unused
    def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] = unused
    def clear(): Result[Unit]                                                                    = unused
    def stats(): Result[VectorStoreStats]                                                        = unused
    def close(): Unit                                                                            = ()
  }

  private class Keywords(legs: Legs) extends KeywordIndex {
    def search(query: String, topK: Int, filter: Option[MetadataFilter]): Result[Seq[KeywordSearchResult]] =
      legs.keywordResult
    def searchWithHighlights(
      query: String,
      topK: Int,
      snippetLength: Int,
      filter: Option[MetadataFilter]
    ): Result[Seq[KeywordSearchResult]] = legs.keywordResult
    def index(doc: KeywordDocument): Result[Unit]            = unused
    def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] = unused
    def get(id: String): Result[Option[KeywordDocument]]     = unused
    def delete(id: String): Result[Unit]                     = unused
    def deleteBatch(ids: Seq[String]): Result[Unit]          = unused
    def deleteByPrefix(prefix: String): Result[Long]         = unused
    def count(): Result[Long]                                = unused
    def clear(): Result[Unit]                                = unused
    def stats(): Result[KeywordIndexStats]                   = unused
    def close(): Unit                                        = ()
  }

  private class Index(legs: Legs) extends SearchIndex {
    def query(
      auth: UserAuthorization,
      collectionPattern: CollectionPattern,
      queryVector: Array[Float],
      topK: Int,
      additionalFilter: Option[MetadataFilter]
    ): Result[Seq[ScoredRecord]] = legs.vectorResult
    override def keywordQuery(
      auth: UserAuthorization,
      collectionPattern: CollectionPattern,
      queryText: String,
      topK: Int,
      additionalFilter: Option[MetadataFilter]
    ): Result[Seq[KeywordSearchResult]] = legs.keywordResult
    def principals: PrincipalStore   = unused
    def collections: CollectionStore = unused
    def ingest(
      collectionPath: CollectionPath,
      documentId: String,
      chunks: Seq[ChunkWithEmbedding],
      metadata: Map[String, String],
      readableBy: Set[PrincipalId]
    ): Result[Seq[String]] = unused
    def deleteDocument(collectionPath: CollectionPath, documentId: String): Result[Long] = unused
    def clearCollection(collectionPath: CollectionPath): Result[Long]                    = unused
    def initializeSchema(): Result[Unit]                                                 = Right(())
    def dropSchema(): Result[Unit]                                                       = unused
    def close(): Unit                                                                    = ()
  }
}
