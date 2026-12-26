package org.llm4s.vectorstore

import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.reranker.{ RerankRequest, Reranker }
import org.llm4s.types.Result
import org.llm4s.util.Redaction
import org.llm4s.security.Secret

import javax.sql.DataSource
import scala.util.Try

/**
 * Result from hybrid search combining vector and keyword results.
 *
 * @param id Document ID
 * @param content Document content
 * @param score Combined relevance score (higher is better)
 * @param vectorScore Original vector similarity score (0-1, if available)
 * @param keywordScore Original BM25 keyword score (if available)
 * @param metadata Document metadata
 * @param highlights Keyword match highlights (if available)
 */
final case class HybridSearchResult(
  id: String,
  content: String,
  score: Double,
  vectorScore: Option[Double] = None,
  keywordScore: Option[Double] = None,
  metadata: Map[String, String] = Map.empty,
  highlights: Seq[String] = Seq.empty
)

/**
 * Fusion strategy for combining vector and keyword search results.
 */
sealed trait FusionStrategy

object FusionStrategy {

  /**
   * Reciprocal Rank Fusion (RRF).
   *
   * Combines results based on their rank positions across result lists.
   * Score = sum(1 / (k + rank)) across all lists where the document appears.
   *
   * RRF is robust to score scale differences and performs well when
   * combining results from heterogeneous sources.
   *
   * `k` must be 0 or more: `k = 0` scores each hit `1 / rank`. A negative `k` is a programming error, like invalid
   * `WeightedScore` weights, and the constructor throws `IllegalArgumentException` for it: `k = -1` scores a list's
   * first hit `1 / 0` (`Inf`), so the top hits all tie, and a lower `k` scores the best hits below zero, so they sort
   * last. `RAGConfig.withRRF` and `HybridSearcher.Config.withRRF` build one, so they throw too.
   *
   * @param k Smoothing constant, 0 or more (default: 60, as per original RRF paper)
   */
  final case class RRF(k: Int = 60) extends FusionStrategy {
    require(k >= 0, s"RRF k must be non-negative, got: $k")
  }

  /**
   * Weighted score combination.
   *
   * Normalizes scores from each source to [0, 1] and combines with weights.
   * Score = vectorWeight * normalizedVectorScore + keywordWeight * normalizedKeywordScore
   *
   * Invalid weights are a programming error, like any `require`-guarded value here: the constructor throws
   * `IllegalArgumentException` for a NaN, infinite, negative or all-zero pair, or one whose sum overflows (an
   * infinite weight scores `Inf`, or `NaN` where a channel scored 0, and breaks the ranking). There is no `Result`
   * twin: `RAGConfig.withWeightedScore` is a chainable builder that returns a `RAGConfig`, and a `Left` cannot be
   * chained. Validate weights that come from user input before building the strategy (#1318, item 5).
   *
   * @param vectorWeight Weight for vector similarity (default: 0.5)
   * @param keywordWeight Weight for keyword matching (default: 0.5)
   */
  final case class WeightedScore(
    vectorWeight: Double = 0.5,
    keywordWeight: Double = 0.5
  ) extends FusionStrategy {
    require(
      vectorWeight.isFinite && keywordWeight.isFinite && vectorWeight >= 0 && keywordWeight >= 0,
      "Weights must be finite and non-negative"
    )
    require(vectorWeight + keywordWeight > 0, "At least one weight must be positive")
    require((vectorWeight + keywordWeight).isFinite, "The weights' sum must be finite")
  }

  /**
   * Vector-only search (no keyword fusion).
   */
  case object VectorOnly extends FusionStrategy

  /**
   * Keyword-only search (no vector fusion).
   */
  case object KeywordOnly extends FusionStrategy

  /** Default strategy: RRF with k=60 */
  val default: FusionStrategy = RRF()
}

/**
 * What a fused (RRF or weighted) search does when one of its two legs fails and the other succeeds (#2995).
 *
 * A refused filter is an error under both cases (#4284): only the caller can fix it, so the search returns it and does
 * not answer from the other leg, also when the other leg fails for another reason. A [[VectorStore]], [[KeywordIndex]]
 * or `SearchIndex` refuses a filter that it cannot run with a `ValidationError` whose `field` is `filter`, such as
 * `ValidationError("filter", "this store does not compare numbers")`. Any other error, a `ValidationError` on another
 * field included, follows the policy.
 */
enum LegFailurePolicy {

  /** Answer from the leg that succeeded, and log the failed leg's error as a WARN. The default. */
  case Degrade

  /** Fail the whole search with the failed leg's error. */
  case Fail
}

/** Combines the two legs of a fused search under a [[LegFailurePolicy]]. */
private[llm4s] object HybridLegs {
  private val logger = org.slf4j.LoggerFactory.getLogger("org.llm4s.vectorstore.HybridSearcher")

  /**
   * Both legs' results; under `Degrade`, an empty list for a failed leg when the other succeeded. When both fail, or
   * under `Fail`, the first failure: the vector leg's, then the keyword leg's. A refused filter comes before all of
   * this: it is returned whatever the policy and the other leg's result.
   */
  def combine[V, K](
    vector: Result[Seq[V]],
    keyword: Result[Seq[K]],
    policy: LegFailurePolicy
  ): Result[(Seq[V], Seq[K])] =
    (vector, keyword, policy) match {
      case (Left(e), _, _) if refusesFilter(e) => Left(e)
      case (_, Left(e), _) if refusesFilter(e) => Left(e)
      case (Right(v), Right(k), _)             => Right((v, k))
      case (Left(e), Right(k), LegFailurePolicy.Degrade) =>
        logger.warn(s"Hybrid search answered from keyword results only: the vector search failed: ${e.message}")
        Right((Seq.empty, k))
      case (Right(v), Left(e), LegFailurePolicy.Degrade) =>
        logger.warn(s"Hybrid search answered from vector results only: the keyword search failed: ${e.message}")
        Right((v, Seq.empty))
      case (Left(e), _, _) => Left(e)
      case (_, Left(e), _) => Left(e)
    }

  private def refusesFilter(error: LLMError): Boolean = error match {
    case e: ValidationError => e.field == "filter"
    case _                  => false
  }
}

/**
 * Hybrid searcher combining vector similarity and keyword matching.
 *
 * Provides unified search over both vector embeddings (semantic similarity)
 * and keyword indexes (BM25 term matching). Results are fused using
 * configurable strategies like RRF or weighted scoring.
 *
 * Usage:
 * {{{
 * for {
 *   vectorStore <- VectorStoreFactory.inMemory()
 *   keywordIndex <- KeywordIndex.inMemory()
 *   searcher = HybridSearcher(vectorStore, keywordIndex)
 *   // Add documents to both stores
 *   _ <- vectorStore.upsert(VectorRecord("doc-1", embedding, Some("content")))
 *   _ <- keywordIndex.index(KeywordDocument("doc-1", "content"))
 *   // Search with hybrid fusion
 *   results <- searcher.search(queryEmbedding, "search terms", topK = 10)
 * } yield results
 * }}}
 */
final class HybridSearcher private (
  val vectorStore: VectorStore,
  val keywordIndex: KeywordIndex,
  val defaultStrategy: FusionStrategy,
  val legFailurePolicy: LegFailurePolicy = LegFailurePolicy.Degrade
) {

  /**
   * This searcher with `policy` for a fused search one of whose legs fails: by default it answers from the other
   * leg, with a WARN; `LegFailurePolicy.Fail` fails the search instead.
   */
  def withLegFailurePolicy(policy: LegFailurePolicy): HybridSearcher =
    new HybridSearcher(vectorStore, keywordIndex, defaultStrategy, policy)

  /**
   * Perform hybrid search combining vector and keyword results.
   *
   * @param queryEmbedding Query embedding for vector search
   * @param queryText Query text for keyword search
   * @param topK Maximum results to return
   * @param strategy Fusion strategy (default: RRF)
   * @param filter Optional metadata filter applied to both searches
   * @return Fused search results ranked by combined score
   */
  def search(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int = 10,
    strategy: FusionStrategy = defaultStrategy,
    filter: Option[MetadataFilter] = None
  ): Result[Seq[HybridSearchResult]] =
    strategy match {
      case FusionStrategy.VectorOnly =>
        searchVectorOnly(queryEmbedding, topK, filter)

      case FusionStrategy.KeywordOnly =>
        searchKeywordOnly(queryText, topK, filter)

      case rrf: FusionStrategy.RRF =>
        searchWithRRF(queryEmbedding, queryText, topK, rrf.k, filter)

      case ws: FusionStrategy.WeightedScore =>
        searchWithWeightedScore(queryEmbedding, queryText, topK, ws.vectorWeight, ws.keywordWeight, filter)
    }

  /**
   * Perform hybrid search with optional cross-encoder reranking.
   *
   * This method first performs hybrid search to get candidate documents,
   * then optionally applies a reranker for improved precision. Reranking
   * uses cross-encoder models that see both query and document together.
   *
   * @param queryEmbedding Query embedding for vector search
   * @param queryText Query text for keyword search and reranking
   * @param topK Maximum final results to return
   * @param rerankTopK Number of candidates to retrieve for reranking (default: 50); `topK` when that is larger, and
   *                   unused without a reranker
   * @param strategy Fusion strategy (default: RRF)
   * @param filter Optional metadata filter
   * @param reranker Optional reranker (None = skip reranking)
   * @return Reranked search results
   *
   * @example
   * {{{
   * val reranker = RerankerFactory.cohere(apiKey)
   * val results = searcher.searchWithReranking(
   *   embedding, "search query",
   *   topK = 5,
   *   rerankTopK = 30,
   *   reranker = Some(reranker)
   * )
   * }}}
   */
  def searchWithReranking(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int = 10,
    rerankTopK: Int = 50,
    strategy: FusionStrategy = defaultStrategy,
    filter: Option[MetadataFilter] = None,
    reranker: Option[Reranker] = None
  ): Result[Seq[HybridSearchResult]] =
    for {
      // More candidates for a reranker to choose from, and never fewer than topK (#3919)
      candidates <- search(
        queryEmbedding,
        queryText,
        HybridSearcher.candidateCount(topK, rerankTopK, reranker),
        strategy,
        filter
      )

      // Apply reranking if provided
      reranked <- reranker match {
        case Some(r) =>
          val request = RerankRequest(
            query = queryText,
            documents = candidates.map(_.content),
            topK = Some(topK)
          )
          r.rerank(request).flatMap(response => RerankMapping.applyRerank(candidates, response.results))
        case None =>
          Right(candidates.take(topK))
      }
    } yield reranked

  /**
   * Search with vector similarity only.
   */
  def searchVectorOnly(
    queryEmbedding: Array[Float],
    topK: Int = 10,
    filter: Option[MetadataFilter] = None
  ): Result[Seq[HybridSearchResult]] =
    vectorStore.search(queryEmbedding, topK, filter).map(_.map(HybridFusion.fromVector))

  /**
   * Search with keyword matching only.
   */
  def searchKeywordOnly(
    queryText: String,
    topK: Int = 10,
    filter: Option[MetadataFilter] = None
  ): Result[Seq[HybridSearchResult]] =
    keywordIndex.searchWithHighlights(queryText, topK, filter = filter).map(_.map(HybridFusion.fromKeyword))

  /**
   * Search with Reciprocal Rank Fusion.
   */
  private def searchWithRRF(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int,
    k: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[HybridSearchResult]] =
    // Fetch more results than needed for better fusion
    HybridLegs
      .combine(
        vectorStore.search(queryEmbedding, HybridFusion.candidates(topK), filter),
        keywordIndex.searchWithHighlights(queryText, HybridFusion.candidates(topK), filter = filter),
        legFailurePolicy
      )
      .map { case (vectorResults, keywordResults) => HybridFusion.rrf(vectorResults, keywordResults, topK, k) }

  /**
   * Search with weighted score combination.
   */
  private def searchWithWeightedScore(
    queryEmbedding: Array[Float],
    queryText: String,
    topK: Int,
    vectorWeight: Double,
    keywordWeight: Double,
    filter: Option[MetadataFilter]
  ): Result[Seq[HybridSearchResult]] =
    HybridLegs
      .combine(
        vectorStore.search(queryEmbedding, HybridFusion.candidates(topK), filter),
        keywordIndex.searchWithHighlights(queryText, HybridFusion.candidates(topK), filter = filter),
        legFailurePolicy
      )
      .map { case (vectorResults, keywordResults) =>
        HybridFusion.weighted(vectorResults, keywordResults, topK, vectorWeight, keywordWeight)
      }

  /**
   * Close both the vector store and keyword index.
   */
  def close(): Unit = {
    vectorStore.close()
    keywordIndex.close()
  }
}

object HybridSearcher {

  /** How many candidates `searchWithReranking` fetches: a reranker's pool, but never fewer than `topK` (#3919). */
  private[vectorstore] def candidateCount(topK: Int, rerankTopK: Int, reranker: Option[Reranker]): Int =
    if (reranker.isDefined) math.max(rerankTopK, topK) else topK

  /**
   * Create a hybrid searcher from existing stores.
   *
   * @param vectorStore Vector store for semantic search
   * @param keywordIndex Keyword index for BM25 search
   * @param defaultStrategy Default fusion strategy (default: RRF)
   * @return Hybrid searcher
   */
  def apply(
    vectorStore: VectorStore,
    keywordIndex: KeywordIndex,
    defaultStrategy: FusionStrategy = FusionStrategy.default
  ): HybridSearcher =
    new HybridSearcher(vectorStore, keywordIndex, defaultStrategy)

  /** The searcher over `vectorStore` and `keywordIndex`, or `vectorStore` closed when the index failed. */
  private def withKeywordIndex(
    vectorStore: VectorStore,
    keywordIndex: => Result[KeywordIndex],
    strategy: FusionStrategy
  ): Result[HybridSearcher] =
    keywordIndex match {
      case Right(index) => Right(new HybridSearcher(vectorStore, index, strategy))
      case Left(error) =>
        scala.util.Try(vectorStore.close())
        Left(error)
    }

  /**
   * Create a hybrid searcher with in-memory stores.
   *
   * @return Hybrid searcher or error
   */
  def inMemory(): Result[HybridSearcher] =
    // a keyword index that fails to open closes the vector store it would have joined (#3003)
    VectorStoreFactory
      .inMemory()
      .flatMap(vectorStore => withKeywordIndex(vectorStore, KeywordIndex.inMemory(), FusionStrategy.default))

  /**
   * Create a hybrid searcher with SQLite file-based stores.
   *
   * @param vectorDbPath Path to vector store database
   * @param keywordDbPath Path to keyword index database
   * @return Hybrid searcher or error
   */
  def sqlite(vectorDbPath: String, keywordDbPath: String): Result[HybridSearcher] =
    // a keyword index that fails to open closes the vector store it would have joined (#3003)
    VectorStoreFactory
      .sqlite(vectorDbPath)
      .flatMap(vectorStore => withKeywordIndex(vectorStore, SQLiteKeywordIndex(keywordDbPath), FusionStrategy.default))

  /**
   * Create a hybrid searcher with PostgreSQL backends for both vector and keyword search.
   *
   * This enables fully PostgreSQL-based hybrid RAG using:
   * - pgvector extension for vector similarity search
   * - PostgreSQL native full-text search (tsvector/tsquery) for keyword search
   *
   * Both stores share a connection pool for efficiency. The searcher creates the pool and closes it on
   * [[HybridSearcher.close]]; to share the application's own pool instead, pass a `javax.sql.DataSource`.
   *
   * Requires PostgreSQL 16+ with pgvector extension installed.
   * Recommended: PostgreSQL 18+ for best performance.
   *
   * @param connectionString JDBC connection string (e.g., "jdbc:postgresql://localhost:5432/mydb")
   * @param user Database user
   * @param password Database password
   * @param vectorTableName Table name for vectors (default: "vectors")
   * @param keywordTableName Base table name for keywords (creates {tableName}_keyword table, default: "documents")
   * @param defaultStrategy Default fusion strategy (default: RRF with k=60)
   * @param language The keyword index's text search configuration (default: "english"), built-in or custom; it must
   *                 be the one the keyword table was created with (#3026)
   * @return Hybrid searcher or error
   */
  def pgvectorShared(
    connectionString: String,
    user: String = "postgres",
    password: Secret = Secret(""),
    vectorTableName: String = "vectors",
    keywordTableName: String = "documents",
    defaultStrategy: FusionStrategy = FusionStrategy.default,
    language: String = "english"
  ): Result[HybridSearcher] =
    JdbcUrlCredentials.register(connectionString)
    Try {
      // Create shared HikariDataSource
      val hikariConfig = new HikariConfig()
      hikariConfig.setJdbcUrl(connectionString)
      hikariConfig.setUsername(user)
      hikariConfig.setPassword(password.reveal)
      hikariConfig.setMaximumPoolSize(20) // Larger pool for shared usage
      hikariConfig.setMinimumIdle(2)
      hikariConfig.setConnectionTimeout(HikariDefaults.ConnectionTimeout.toMillis)
      hikariConfig.setIdleTimeout(HikariDefaults.IdleTimeout.toMillis)
      hikariConfig.setMaxLifetime(HikariDefaults.MaxLifetime.toMillis)
      hikariConfig.addDataSourceProperty(PgErrors.DetailProperty, "false")

      new HikariDataSource(hikariConfig)
    }.toEither.left
      .map(e =>
        ProcessingError("hybrid-searcher", s"Failed to create connection pool: ${Redaction.scrubKnown(e.getMessage)}")
      )
      .flatMap { dataSource =>
        // The vector store owns the pool, so closing the searcher closes it; the keyword index borrows it.
        PgVectorStore.create(dataSource, vectorTableName, ownsDataSource = true) match {
          case Left(error) =>
            dataSource.close()
            Left(error)
          case Right(vectorStore) =>
            PgKeywordIndex(dataSource, keywordTableName, language) match {
              case Left(error) =>
                vectorStore.close()
                Left(error)
              case Right(keywordIndex) => Right(new HybridSearcher(vectorStore, keywordIndex, defaultStrategy))
            }
        }
      }

  /**
   * Create a hybrid searcher with PostgreSQL backends over a connection pool the caller owns - a doobie
   * `HikariTransactor`'s `kernel`, a Play or Slick pool, or pgjdbc's `PGSimpleDataSource`.
   *
   * [[HybridSearcher.close]] leaves `dataSource` open; its owner closes it. Searches are blocking JDBC; run them on a
   * blocking pool from effectful code.
   *
   * @param dataSource a `javax.sql.DataSource` the caller owns and closes
   * @param vectorTableName Table name for vectors
   * @param keywordTableName Base table name for keywords (creates {tableName}_keyword table)
   * @param defaultStrategy Default fusion strategy
   * @param language The keyword index's text search configuration, built-in or custom; it must be the one the
   *                 keyword table was created with (#3026)
   * @return Hybrid searcher or error
   */
  def pgvectorShared(
    dataSource: DataSource,
    vectorTableName: String,
    keywordTableName: String,
    defaultStrategy: FusionStrategy,
    language: String
  ): Result[HybridSearcher] =
    for {
      vectorStore <- PgVectorStore(dataSource, vectorTableName)
      keywordIndex <- PgKeywordIndex(dataSource, keywordTableName, language).left.map { e =>
        vectorStore.close()
        e
      }
    } yield new HybridSearcher(vectorStore, keywordIndex, defaultStrategy)

  /** The five-argument `pgvectorShared` over a caller-owned `DataSource`, with the `english` configuration. */
  def pgvectorShared(
    dataSource: DataSource,
    vectorTableName: String,
    keywordTableName: String,
    defaultStrategy: FusionStrategy
  ): Result[HybridSearcher] =
    pgvectorShared(dataSource, vectorTableName, keywordTableName, defaultStrategy, "english")

  /**
   * The four-argument `pgvectorShared` over a caller-owned `DataSource`,
   * with the default fusion strategy (RRF with k=60).
   */
  def pgvectorShared(
    dataSource: DataSource,
    vectorTableName: String,
    keywordTableName: String
  ): Result[HybridSearcher] =
    pgvectorShared(dataSource, vectorTableName, keywordTableName, FusionStrategy.default)

  /**
   * Create a hybrid searcher with PostgreSQL backends using separate connection pools.
   *
   * Use this when you need independent pool management for vector and keyword stores.
   * For most use cases, prefer `pgvectorShared` which shares a single pool.
   *
   * @param vectorConfig Configuration for PgVectorStore
   * @param keywordConfig Configuration for PgKeywordIndex
   * @param defaultStrategy Default fusion strategy
   * @return Hybrid searcher or error
   */
  def pgvector(
    vectorConfig: PgVectorStore.Config,
    keywordConfig: PgKeywordIndex.Config,
    defaultStrategy: FusionStrategy = FusionStrategy.default
  ): Result[HybridSearcher] =
    // a keyword index that fails to open closes the vector store it would have joined (#3003)
    PgVectorStore(vectorConfig).flatMap(vectorStore =>
      withKeywordIndex(vectorStore, PgKeywordIndex(keywordConfig), defaultStrategy)
    )

  /**
   * Configuration for hybrid searcher.
   *
   * @param vectorStoreConfig Vector store configuration
   * @param keywordIndexConfig Keyword index configuration
   * @param defaultStrategy Default fusion strategy
   */
  final case class Config(
    vectorStoreConfig: VectorStoreFactory.Config = VectorStoreFactory.Config.default,
    keywordIndexConfig: SQLiteKeywordIndex.Config = SQLiteKeywordIndex.Config.default,
    defaultStrategy: FusionStrategy = FusionStrategy.default
  ) {
    def withVectorStore(config: VectorStoreFactory.Config): Config =
      copy(vectorStoreConfig = config)

    def withKeywordIndex(config: SQLiteKeywordIndex.Config): Config =
      copy(keywordIndexConfig = config)

    def withStrategy(strategy: FusionStrategy): Config =
      copy(defaultStrategy = strategy)

    def withRRF(k: Int = 60): Config =
      copy(defaultStrategy = FusionStrategy.RRF(k))

    def withWeightedScore(vectorWeight: Double = 0.5, keywordWeight: Double = 0.5): Config =
      copy(defaultStrategy = FusionStrategy.WeightedScore(vectorWeight, keywordWeight))
  }

  object Config {
    val default: Config  = Config()
    val inMemory: Config = Config(VectorStoreFactory.Config.inMemory, SQLiteKeywordIndex.Config.inMemory)
  }

  /**
   * Create a hybrid searcher from configuration.
   *
   * @param config Hybrid searcher configuration
   * @return Hybrid searcher or error
   */
  def apply(config: Config): Result[HybridSearcher] =
    // a keyword index that fails to open closes the vector store it would have joined (#3003)
    VectorStoreFactory
      .create(config.vectorStoreConfig)
      .flatMap(vectorStore =>
        withKeywordIndex(vectorStore, SQLiteKeywordIndex(config.keywordIndexConfig), config.defaultStrategy)
      )
}

/**
 * The fusion arithmetic of [[HybridSearcher]], over result lists already fetched. `RAG.queryWithPermissions` shares
 * it: there the two channels come from a `SearchIndex`, not from the pipeline's own stores.
 */
private[llm4s] object HybridFusion {

  /**
   * How many candidates each leg of a fused search fetches for `topK` results: twice `topK`, so fusion has more to
   * choose from, but at most `Int.MaxValue`. `topK * 2` wrapped to a negative count past half of `Int.MaxValue`, so
   * a search for every match (`topK = Int.MaxValue`) fetched nothing from either leg and returned nothing (#4108).
   */
  def candidates(topK: Int): Int = if (topK > Int.MaxValue / 2) Int.MaxValue else topK * 2

  def fromVector(scored: ScoredRecord): HybridSearchResult =
    HybridSearchResult(
      id = scored.record.id,
      content = scored.record.content.getOrElse(""),
      score = scored.score,
      vectorScore = Some(scored.score),
      keywordScore = None,
      metadata = scored.record.metadata
    )

  def fromKeyword(ksr: KeywordSearchResult): HybridSearchResult =
    HybridSearchResult(
      id = ksr.id,
      content = ksr.content,
      score = ksr.score,
      vectorScore = None,
      keywordScore = Some(ksr.score),
      metadata = ksr.metadata,
      highlights = ksr.highlights
    )

  /** Fuse with `strategy`; the single-channel strategies keep their one list. */
  def fuse(
    strategy: FusionStrategy,
    vectorResults: Seq[ScoredRecord],
    keywordResults: Seq[KeywordSearchResult],
    topK: Int
  ): Seq[HybridSearchResult] =
    strategy match {
      case FusionStrategy.VectorOnly  => vectorResults.take(topK).map(fromVector)
      case FusionStrategy.KeywordOnly => keywordResults.take(topK).map(fromKeyword)
      case FusionStrategy.RRF(k)      => rrf(vectorResults, keywordResults, topK, k)
      case ws: FusionStrategy.WeightedScore =>
        weighted(vectorResults, keywordResults, topK, ws.vectorWeight, ws.keywordWeight)
    }

  /** Reciprocal Rank Fusion: each id scores the sum of `1 / (k + rank)` over the lists it appears in. */
  def rrf(
    vectorResults: Seq[ScoredRecord],
    keywordResults: Seq[KeywordSearchResult],
    topK: Int,
    k: Int
  ): Seq[HybridSearchResult] = {
    // Build maps for quick lookup
    val vectorMap: Map[String, (Int, ScoredRecord)] =
      vectorResults.zipWithIndex.map { case (sr, idx) => sr.record.id -> (idx + 1, sr) }.toMap

    val keywordMap: Map[String, (Int, KeywordSearchResult)] =
      keywordResults.zipWithIndex.map { case (ksr, idx) => ksr.id -> (idx + 1, ksr) }.toMap

    // Collect all unique IDs
    val allIds = (vectorMap.keySet ++ keywordMap.keySet).toSeq

    // Calculate RRF scores; `k + rank` in Double, as an Int sum overflows to a negative score for a large k
    val fused = allIds.map { id =>
      val vectorContribution  = vectorMap.get(id).map { case (rank, _) => 1.0 / (k.toDouble + rank) }.getOrElse(0.0)
      val keywordContribution = keywordMap.get(id).map { case (rank, _) => 1.0 / (k.toDouble + rank) }.getOrElse(0.0)
      val rrfScore            = vectorContribution + keywordContribution

      val vectorData  = vectorMap.get(id).map(_._2)
      val keywordData = keywordMap.get(id).map(_._2)

      HybridSearchResult(
        id = id,
        content = vectorData.flatMap(_.record.content).orElse(keywordData.map(_.content)).getOrElse(""),
        score = rrfScore,
        vectorScore = vectorData.map(_.score),
        keywordScore = keywordData.map(_.score),
        metadata = vectorData.map(_.record.metadata).orElse(keywordData.map(_.metadata)).getOrElse(Map.empty),
        highlights = keywordData.map(_.highlights).getOrElse(Seq.empty)
      )
    }

    // Sort by RRF score descending and take top K; ties by best rank, then id, never by Set order (#3006)
    HybridFusion.ranked(fused, vectorMap.view.mapValues(_._1).toMap, keywordMap.view.mapValues(_._1).toMap, topK)
  }

  /** Weighted fusion: each channel's scores normalised to (0, 1], then combined with the weights. */
  def weighted(
    vectorResults: Seq[ScoredRecord],
    keywordResults: Seq[KeywordSearchResult],
    topK: Int,
    vectorWeight: Double,
    keywordWeight: Double
  ): Seq[HybridSearchResult] = {
    // Each channel's scores to [0, 1] (ScoreNormalisation); a chunk a channel did not find scores 0 there.
    val normalizeVector  = ScoreNormalisation.vector
    val normalizeKeyword = ScoreNormalisation.keyword(keywordResults.map(_.score))

    // Build maps
    val vectorMap: Map[String, ScoredRecord] =
      vectorResults.map(sr => sr.record.id -> sr).toMap

    val keywordMap: Map[String, KeywordSearchResult] =
      keywordResults.map(ksr => ksr.id -> ksr).toMap

    val allIds      = (vectorMap.keySet ++ keywordMap.keySet).toSeq
    val totalWeight = vectorWeight + keywordWeight

    val fused = allIds.map { id =>
      val normalizedVectorScore  = vectorMap.get(id).map(sr => normalizeVector(sr.score))
      val normalizedKeywordScore = keywordMap.get(id).map(ksr => normalizeKeyword(ksr.score))

      val combinedScore =
        (normalizedVectorScore.getOrElse(0.0) * vectorWeight +
          normalizedKeywordScore.getOrElse(0.0) * keywordWeight) / totalWeight

      val vectorData  = vectorMap.get(id)
      val keywordData = keywordMap.get(id)

      HybridSearchResult(
        id = id,
        content = vectorData.flatMap(_.record.content).orElse(keywordData.map(_.content)).getOrElse(""),
        score = combinedScore,
        vectorScore = vectorData.map(_.score),
        keywordScore = keywordData.map(_.score),
        metadata = vectorData.map(_.record.metadata).orElse(keywordData.map(_.metadata)).getOrElse(Map.empty),
        highlights = keywordData.map(_.highlights).getOrElse(Seq.empty)
      )
    }

    val vectorRanks  = vectorResults.zipWithIndex.map((r, i) => r.record.id -> (i + 1)).reverse.toMap
    val keywordRanks = keywordResults.zipWithIndex.map((r, i) => r.id -> (i + 1)).reverse.toMap
    HybridFusion.ranked(fused, vectorRanks, keywordRanks, topK)
  }

  /**
   * `fused` best first, cut to `topK`: by score, then by the best rank an id had in either channel, then by id, so
   * which of two equal scores survives the cut does not depend on a `Set`'s iteration order (#3006).
   */
  private def ranked(
    fused: Seq[HybridSearchResult],
    vectorRanks: Map[String, Int],
    keywordRanks: Map[String, Int],
    topK: Int
  ): Seq[HybridSearchResult] =
    fused
      .sortBy { r =>
        val best = math.min(vectorRanks.getOrElse(r.id, Int.MaxValue), keywordRanks.getOrElse(r.id, Int.MaxValue))
        (-r.score, best, r.id)
      }
      .take(topK)
}

private[llm4s] object RerankMapping {

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  /**
   * Map a reranker's results back onto the candidates it was given.
   *
   *  - A result naming no candidate is dropped and logged at WARN: one bad index from the reranker must not
   *    cost the caller every other result, or an exception. (`AsyncHybridSearcher` always behaved this way; the
   *    synchronous searcher used to throw `IndexOutOfBoundsException`, #1318.)
   *  - A candidate named more than once is returned once, with the score of its first occurrence.
   *  - A response that is not empty but names no candidate at all is a failure, not "no results": the reranker
   *    did not do its job, and an empty success would hide that from the caller. An empty response stays an
   *    empty success.
   */
  def applyRerank(
    candidates: Seq[HybridSearchResult],
    results: Seq[org.llm4s.reranker.RerankResult]
  ): Result[Seq[HybridSearchResult]] = {
    val (valid, invalid) = results.partition(rr => candidates.indices.contains(rr.index))
    if (invalid.nonEmpty)
      logger.warn(
        s"Reranker returned ${invalid.size} result(s) with an index outside 0 until ${candidates.size}: " +
          invalid.map(_.index).mkString(", ")
      )
    if (valid.isEmpty && invalid.nonEmpty)
      Left(
        org.llm4s.error.ProcessingError(
          "rerank",
          s"The reranker returned ${invalid.size} result(s) but no usable result: every index is outside " +
            s"0 until ${candidates.size}"
        )
      )
    else Right(valid.distinctBy(_.index).map(rr => candidates(rr.index).copy(score = rr.score)))
  }
}
