package org.llm4s.rag

import org.llm4s.chunking.{ ChunkerFactory, ChunkingConfig }
import org.llm4s.knowledgegraph.extraction.ExtractionConfig
import org.llm4s.knowledgegraph.graphrag.GraphRAGConfig
import org.llm4s.knowledgegraph.storage.GraphStore
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.CompletionOptions
import org.llm4s.rag.loader.{ DirectoryLoader, DocumentLoader, DocumentRegistry, LoadingConfig }
import org.llm4s.rag.permissions.SearchIndex
import org.llm4s.trace.Tracing
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.vectorstore.{ FusionStrategy, KeywordIndex, LegFailurePolicy, VectorStore }
import org.llm4s.rag.transform.QueryTransformer
import org.llm4s.security.Secret

/**
 * Configuration for RAG pipeline.
 *
 * Uses immutable copy pattern for fluent configuration.
 * All settings have sensible defaults for quick start.
 *
 * @example
 * {{{
 * // Minimal configuration
 * val config = RAGConfig()
 *   .withEmbeddings("openai")
 *
 * // Full customization with SQLite
 * val config = RAGConfig()
 *   .withEmbeddings("openai", "text-embedding-3-large")
 *   .withChunking(ChunkerFactory.Strategy.Sentence, 800, 150)
 *   .withRRF(60)
 *   .withSQLite("./rag.db")
 *   .withLLM(llmClient)
 *
 * // Using PostgreSQL with pgvector
 * val config = RAGConfig()
 *   .withEmbeddings("openai")
 *   .withPgVector("jdbc:postgresql://localhost:5432/mydb", "user", Secret("pass"), "embeddings")
 * }}}
 *
 * @param embeddingProvider id of the embedding provider, resolved through the
 *                          [[org.llm4s.llmconnect.spi.ProviderRegistry]] when the pipeline is
 *                          built - the same id as in `EMBEDDING_MODEL=<id>/<model>`. Any
 *                          provider on the classpath can be named, and one that is not
 *                          fails the build with the registry's "not registered" error.
 * @param embeddingModel    the model to embed with. When `None`, the model of the resolved
 *                          provider config is used, then the provider's own default.
 * @param completionOptions the options the answer is generated with (`queryWithAnswer` and
 *                          `queryWithPermissionsAndAnswer`, each of which can override them per
 *                          call): temperature, max tokens, reasoning and the rest. The default is
 *                          [[RAGConfig.DefaultCompletionOptions]], temperature 0.0.
 * @param vectorStore       a vector store the caller built and owns, used instead of one built from the storage
 *                          settings; see [[withVectorStore]]
 * @param keywordIndex      a keyword index the caller built and owns; see [[withKeywordIndex]]
 * @param diversification   whether the results are picked for variety as well as relevance; see
 *                          [[withDiversification]]
 */
final case class RAGConfig(
  // Embedding settings
  embeddingProvider: ProviderId = RAGConfig.DefaultEmbeddingProvider,
  embeddingModel: Option[String] = Some("text-embedding-3-small"),
  embeddingDimensions: Option[Int] = None,
  // Chunking settings
  chunkingStrategy: ChunkerFactory.Strategy = ChunkerFactory.Strategy.Sentence,
  chunkingConfig: ChunkingConfig = ChunkingConfig.default,
  // Search settings
  fusionStrategy: FusionStrategy = FusionStrategy.RRF(),
  topK: Int = 5,
  // Reranking settings
  rerankingStrategy: RerankingStrategy = RerankingStrategy.None,
  rerankTopK: Int = 30,
  // Storage settings
  vectorStorePath: Option[String] = None,
  keywordIndexPath: Option[String] = None,
  // PgVector settings
  pgVectorConnectionString: Option[String] = None,
  pgVectorUser: Option[String] = None,
  pgVectorPassword: Option[Secret] = None,
  pgVectorTableName: Option[String] = None,
  // Pg Keyword Index settings (for full PostgreSQL hybrid search)
  pgKeywordTableName: Option[String] = None,
  // Answer generation
  llmClient: Option[LLMClient] = None,
  systemPrompt: Option[String] = None,
  // Observability
  tracer: Option[Tracing] = None,
  // Document loading
  documentLoaders: Seq[DocumentLoader] = Seq.empty,
  loadingConfig: LoadingConfig = LoadingConfig.default,
  // Permission-based search index (for enterprise RAG)
  searchIndex: Option[SearchIndex] = None,
  // Pre-retrieval query transforms
  queryTransformers: Seq[QueryTransformer] = Seq.empty,
  // GraphRAG integration
  graphStore: Option[GraphStore] = None,
  graphRAGConfig: GraphRAGConfig = GraphRAGConfig(),
  // Answer generation options
  completionOptions: CompletionOptions = RAGConfig.DefaultCompletionOptions,
  // Where sync records what it indexed; None = in memory
  documentRegistry: Option[DocumentRegistry] = None,
  // Builds the standalone question a chat follow-up is searched with
  questionCondenser: Option[QuestionCondenser] = None,
  // What a fused search does when its vector or keyword leg fails
  legFailurePolicy: LegFailurePolicy = LegFailurePolicy.Degrade,
  embeddingBatching: org.llm4s.rag.embed.EmbeddingBatching = org.llm4s.rag.embed.EmbeddingBatching.default,
  // How the retrieved chunks become the answer's prompt: deduplication, token budget, formatting (#3024)
  answerContext: RAGAnswerContext = RAGAnswerContext.default,
  // Stores the caller built and owns: Qdrant, Elasticsearch, OpenSearch, Redis or any other (#3023)
  vectorStore: Option[VectorStore] = None,
  keywordIndex: Option[KeywordIndex] = None,
  // Extract each ingested document's entities and relations into the graph store; None = off (#2980)
  graphExtraction: Option[ExtractionConfig] = None,
  // Pick the results for variety as well as relevance: maximal marginal relevance (#4643)
  diversification: Diversification = Diversification.Off,
  // A context written for each chunk at ingest, embedded and indexed with it; None = off (#4674)
  chunkContextualizer: Option[ChunkContextualizer] = None
) {

  /**
   * Pick the `topK` results for variety as well as relevance (#4643): with [[Diversification.mmr]], from a larger
   * pool of candidates, by maximal marginal relevance, so that near-duplicate chunks do not fill every slot.
   * [[Diversification.Off]], the default, keeps the `topK` most relevant.
   */
  def withDiversification(diversification: Diversification): RAGConfig =
    copy(diversification = diversification)

  /**
   * Contextual retrieval (#4674): at ingest, each chunk gets a short context that places it in its document, written by
   * `contextualizer` (`ChunkContextualizer.llm(client)` asks a model, one call per chunk). The context is embedded and
   * keyword-indexed with the chunk and kept in its metadata under `ChunkContextualizer.ContextKey`; a search result's
   * `content` stays the chunk. Off by default: it costs a model call for every chunk ingested. A failed call fails that
   * document's ingest, and nothing of it is stored. The build refuses it on a pipeline with a search index, whose ingest
   * does not run it.
   */
  def withChunkContextualizer(contextualizer: ChunkContextualizer): RAGConfig =
    copy(chunkContextualizer = Some(contextualizer))

  /**
   * How the retrieved chunks become the answer's prompt (#3024): which near-duplicates are dropped, the prompt's token
   * budget (by default the model's context window less the reply) and how each chunk is written. See
   * [[RAGAnswerContext]].
   */
  def withAnswerContext(answerContext: RAGAnswerContext): RAGConfig =
    copy(answerContext = answerContext)

  /**
   * What a fused (RRF or weighted) search does when one leg fails: by default it answers from the other, with a
   * WARN; `LegFailurePolicy.Fail` fails the query (#2995). A refused filter fails it either way (#4284).
   */
  def withLegFailurePolicy(policy: LegFailurePolicy): RAGConfig =
    copy(legFailurePolicy = policy)

  // ========== Embedding Configuration ==========

  /**
   * The most texts and characters one embedding request carries; ingest splits a document's chunks into requests
   * within both (#3001). The default is 64 texts and 200,000 characters.
   */
  def withEmbeddingBatching(batching: org.llm4s.rag.embed.EmbeddingBatching): RAGConfig =
    copy(embeddingBatching = batching)

  /**
   * Configure the embedding provider, taking its model from the provider config
   * the pipeline is built with, or failing that the provider's own default.
   *
   * Any model set earlier is cleared: it belonged to the previous provider.
   *
   * @param provider an embedding provider id or alias, as in `EMBEDDING_MODEL=<id>/<model>`,
   *                 e.g. `"openai"`, `"voyage"`, or `"ollama"` with `llm4s-ollama` on the classpath.
   */
  def withEmbeddings(provider: String): RAGConfig =
    copy(embeddingProvider = ProviderId(provider), embeddingModel = None)

  /** Configure embedding provider and model */
  def withEmbeddings(provider: String, model: String): RAGConfig =
    copy(embeddingProvider = ProviderId(provider), embeddingModel = Some(model))

  /** Configure embedding provider, model, and dimensions */
  def withEmbeddings(provider: String, model: String, dimensions: Int): RAGConfig =
    copy(embeddingProvider = ProviderId(provider), embeddingModel = Some(model), embeddingDimensions = Some(dimensions))

  /** Override embedding dimensions (auto-detected by default) */
  def withEmbeddingDimensions(dims: Int): RAGConfig =
    copy(embeddingDimensions = Some(dims))

  // ========== Chunking Configuration ==========

  /** Configure chunking strategy */
  def withChunking(strategy: ChunkerFactory.Strategy): RAGConfig =
    copy(chunkingStrategy = strategy)

  /** Configure chunking strategy with custom config */
  def withChunking(strategy: ChunkerFactory.Strategy, config: ChunkingConfig): RAGConfig =
    copy(chunkingStrategy = strategy, chunkingConfig = config)

  /** Configure chunking with size and overlap */
  def withChunking(strategy: ChunkerFactory.Strategy, size: Int, overlap: Int): RAGConfig =
    copy(
      chunkingStrategy = strategy,
      chunkingConfig = ChunkingConfig(targetSize = size, maxSize = (size * 1.5).toInt, overlap = overlap)
    )

  // ========== Search Configuration ==========

  /** Configure fusion strategy */
  def withFusion(strategy: FusionStrategy): RAGConfig =
    copy(fusionStrategy = strategy)

  /** Use RRF fusion with custom k parameter */
  def withRRF(k: Int = 60): RAGConfig =
    copy(fusionStrategy = FusionStrategy.RRF(k))

  /** Use weighted score fusion */
  def withWeightedScore(vectorWeight: Double = 0.5, keywordWeight: Double = 0.5): RAGConfig =
    copy(fusionStrategy = FusionStrategy.WeightedScore(vectorWeight, keywordWeight))

  /** Use vector search only (no keyword) */
  def vectorOnly: RAGConfig =
    copy(fusionStrategy = FusionStrategy.VectorOnly)

  /** Use keyword search only (no vector) */
  def keywordOnly: RAGConfig =
    copy(fusionStrategy = FusionStrategy.KeywordOnly)

  /** Configure number of results to return */
  def withTopK(k: Int): RAGConfig =
    copy(topK = k)

  // ========== Reranking Configuration ==========

  /** Configure reranking strategy */
  def withReranking(strategy: RerankingStrategy): RAGConfig =
    copy(rerankingStrategy = strategy)

  /** Use Cohere cross-encoder reranking */
  def withCohereReranking(model: String = "rerank-english-v3.0"): RAGConfig =
    copy(rerankingStrategy = RerankingStrategy.Cohere(model))

  /** Use LLM-based reranking */
  def withLLMReranking: RAGConfig =
    copy(rerankingStrategy = RerankingStrategy.LLM)

  /** Configure number of candidates to rerank */
  def withRerankTopK(k: Int): RAGConfig =
    copy(rerankTopK = k)

  // ========== Storage Configuration ==========

  /**
   * Use a vector store the caller built - `QdrantVectorStore`, `ElasticsearchVectorStore`, `OpenSearchVectorStore`,
   * `RedisVectorStore` or any other [[org.llm4s.vectorstore.VectorStore VectorStore]] - for the pipeline's ingestion,
   * sync, search, reranking and answers (#3023). It replaces the SQLite or pgvector vector store this config named
   * (`withSQLite`, `withPgVector`, `withPgHybrid`); a later one of those replaces it in turn.
   *
   * The keyword index is [[withKeywordIndex]]'s, else a SQLite index at `keywordIndexPath`, else one in memory. One in
   * memory starts empty in every process, so beside a store that outlives the process the pipeline logs a warning
   * (#4419): give it a keyword index of its own.
   *
   * '''Ownership.''' The caller owns the store: `RAG.close()` does not close it, so close it yourself after the
   * pipeline, and the same store can back several pipelines. A store the pipeline built from its settings is the
   * pipeline's, and `RAG.close()` closes it. `RAG.clear()` and the deletes a sync makes do act on a supplied store.
   */
  def withVectorStore(store: VectorStore): RAGConfig =
    copy(
      vectorStore = Some(store),
      vectorStorePath = None,
      pgVectorConnectionString = None,
      // the Postgres keyword index is built only beside a pgvector store over the same pool
      pgKeywordTableName = None
    )

  /**
   * Use a keyword index the caller built, such as a `PgKeywordIndex`, or `ElasticsearchKeywordIndex` and
   * `OpenSearchKeywordIndex` from `llm4s-vectorstore-elasticsearch` (#4421), for the pipeline's keyword leg (#3023).
   * It replaces the SQLite or Postgres keyword
   * index this config named; the vector store is [[withVectorStore]]'s or the one the storage settings name.
   *
   * As with [[withVectorStore]], the caller owns the index: `RAG.close()` does not close it.
   */
  def withKeywordIndex(index: KeywordIndex): RAGConfig =
    copy(keywordIndex = Some(index), keywordIndexPath = None, pgKeywordTableName = None)

  /**
   * Use SQLite for persistent storage.
   *
   * The keyword index goes in its own file beside `dbPath` (`rag.db` -> `rag-fts.db`, `rag.sqlite` ->
   * `rag-fts.sqlite`), named as `RAG.keywordPathFor` names it, so the two stores never share a file.
   */
  def withSQLite(dbPath: String): RAGConfig =
    copy(
      vectorStorePath = Some(dbPath),
      keywordIndexPath = Some(RAG.keywordPathFor(dbPath)),
      pgVectorConnectionString = None,
      vectorStore = None,
      keywordIndex = None
    )

  /**
   * Use PostgreSQL with pgvector extension for vector storage.
   *
   * Connects to localhost:5432/postgres with user "postgres" by default.
   * Uses "vectors" as the default table name.
   *
   * The keyword index stays in memory unless `keywordIndexPath` names a SQLite file or [[withPgHybrid]] keeps it in
   * PostgreSQL: one in memory starts empty in every process, so hybrid search finds no keywords for documents indexed
   * before a restart. The pipeline logs a warning then (#4419).
   */
  def withPgVector(): RAGConfig =
    withPgVector("jdbc:postgresql://localhost:5432/postgres", "postgres", Secret(""), "vectors")

  /**
   * Use PostgreSQL with pgvector extension for vector storage.
   *
   * Connects to localhost:5432/postgres with user "postgres" by default.
   *
   * @param tableName Table name for vectors
   */
  def withPgVector(tableName: String): RAGConfig =
    withPgVector("jdbc:postgresql://localhost:5432/postgres", "postgres", Secret(""), tableName)

  /**
   * Use PostgreSQL with pgvector extension for vector storage.
   *
   * The keyword index stays in memory unless `keywordIndexPath` names a SQLite file or [[withPgHybrid]] keeps it in
   * PostgreSQL: one in memory starts empty in every process, so hybrid search finds no keywords for documents indexed
   * before a restart. The pipeline logs a warning then (#4419).
   *
   * @param connectionString JDBC connection string (e.g., "jdbc:postgresql://host:port/database")
   * @param user Database user
   * @param password Database password
   * @param tableName Table name for vectors
   */
  def withPgVector(
    connectionString: String,
    user: String,
    password: Secret,
    tableName: String
  ): RAGConfig =
    copy(
      vectorStorePath = None,
      pgVectorConnectionString = Some(connectionString),
      pgVectorUser = Some(user),
      pgVectorPassword = Some(password),
      pgVectorTableName = Some(tableName),
      vectorStore = None
    )

  /** Use in-memory storage (default) */
  def inMemory: RAGConfig =
    copy(
      vectorStorePath = None,
      keywordIndexPath = None,
      pgVectorConnectionString = None,
      pgKeywordTableName = None,
      vectorStore = None,
      keywordIndex = None
    )

  /**
   * Use PostgreSQL for both vector AND keyword search (full hybrid).
   *
   * This enables fully PostgreSQL-based hybrid RAG using:
   * - pgvector extension for vector similarity search
   * - PostgreSQL native full-text search (tsvector/tsquery) for keyword search
   *
   * Requires PostgreSQL 16+ with pgvector extension.
   * Recommended: PostgreSQL 18+ for best performance.
   *
   * @param connectionString JDBC connection string (e.g., "jdbc:postgresql://host:port/database")
   * @param user Database user
   * @param password Database password
   * @param vectorTableName Table name for vectors (default: "vectors")
   * @param keywordTableName Base table name for keywords (creates {tableName}_keyword table, default: "documents")
   */
  def withPgHybrid(
    connectionString: String,
    user: String,
    password: Secret,
    vectorTableName: String = "vectors",
    keywordTableName: String = "documents"
  ): RAGConfig =
    copy(
      vectorStorePath = None,
      keywordIndexPath = None,
      pgVectorConnectionString = Some(connectionString),
      pgVectorUser = Some(user),
      pgVectorPassword = Some(password),
      pgVectorTableName = Some(vectorTableName),
      pgKeywordTableName = Some(keywordTableName),
      vectorStore = None,
      keywordIndex = None
    )

  /**
   * Use PostgreSQL for both vector AND keyword search with default local settings.
   *
   * Connects to localhost:5432/postgres with user postgres.
   */
  def withPgHybridLocal(
    vectorTableName: String = "vectors",
    keywordTableName: String = "documents"
  ): RAGConfig =
    withPgHybrid("jdbc:postgresql://localhost:5432/postgres", "postgres", Secret(""), vectorTableName, keywordTableName)

  // ========== Answer Generation Configuration ==========

  /** Configure LLM client for answer generation */
  def withLLM(client: LLMClient): RAGConfig =
    copy(llmClient = Some(client))

  /**
   * The system prompt answers are generated with, in place of the default, which asks the model to answer only from
   * the context and to cite the passages it uses as `[n]`. The pipeline appends a line saying that text inside
   * `<context>` tags is data, not instructions, to this prompt too, because it always fences the contexts (#3024).
   */
  def withSystemPrompt(prompt: String): RAGConfig =
    copy(systemPrompt = Some(prompt))

  /**
   * The options the answer is generated with, in place of [[RAGConfig.DefaultCompletionOptions]] (temperature 0.0):
   * for example `CompletionOptions(temperature = Some(0.7), maxTokens = Some(512))`. `queryWithAnswer` and
   * `queryWithPermissionsAndAnswer` can still override them per call.
   */
  def withCompletionOptions(options: CompletionOptions): RAGConfig =
    copy(completionOptions = options)

  /**
   * How a chat follow-up is searched for: given the question and the conversation history passed to
   * `queryWithAnswer` (or its permission and streaming variants), return a standalone question to retrieve with, so
   * that "what about the second one?" searches for what it refers to. Called only when the history is non-empty; a
   * `Left` fails the query. The model still answers the original question, with the history before it.
   * [[QuestionCondenser.llm]] asks a model to do it; with a tracer its calls are tagged `rag.condense`.
   *
   * {{{
   * RAGConfig.default.withQuestionCondenser(QuestionCondenser.llm(client))
   * // or any function
   * RAGConfig.default.withQuestionCondenser((question, history) => Right(s"$question ${history.last.content}"))
   * }}}
   */
  def withQuestionCondenser(condense: QuestionCondenser): RAGConfig =
    copy(questionCondenser = Some(condense))

  // ========== Observability Configuration ==========

  /** Enable tracing for cost tracking and observability */
  def withTracing(tracer: Tracing): RAGConfig =
    copy(tracer = Some(tracer))

  // ========== Pre-Retrieval Query Transform Configuration ==========

  /**
   * Add a query transformer for pre-retrieval processing.
   *
   * Transforms are applied sequentially before embedding.
   * Multiple transforms can be chained.
   *
   * @param transformer The query transformer to add
   */
  def withQueryTransformer(transformer: QueryTransformer): RAGConfig =
    copy(queryTransformers = queryTransformers :+ transformer)

  /**
   * Set all query transformers, replacing any existing ones.
   *
   * @param transformers The complete list of transformers
   */
  def withQueryTransformers(transformers: Seq[QueryTransformer]): RAGConfig =
    copy(queryTransformers = transformers)

  // ========== Document Loading Configuration ==========

  /**
   * Add a document loader for build-time ingestion.
   *
   * Documents will be ingested when RAG.build() is called.
   */
  def withDocuments(loader: DocumentLoader): RAGConfig =
    copy(documentLoaders = documentLoaders :+ loader)

  /**
   * Add documents from a directory path.
   */
  def withDocuments(path: String): RAGConfig =
    withDocuments(DirectoryLoader(path))

  /**
   * Add multiple document loaders.
   */
  def withDocuments(loaders: Seq[DocumentLoader]): RAGConfig =
    copy(documentLoaders = documentLoaders ++ loaders)

  /**
   * Configure document loading behavior.
   */
  def withLoadingConfig(config: LoadingConfig): RAGConfig =
    copy(loadingConfig = config)

  /**
   * Set whether to stop on first loading error.
   */
  def failOnLoadError(fail: Boolean): RAGConfig =
    copy(loadingConfig = loadingConfig.copy(failFast = fail))

  /**
   * Set parallelism for document processing.
   */
  def withParallelism(n: Int): RAGConfig =
    copy(loadingConfig = loadingConfig.copy(parallelism = n))

  /**
   * Set batch size for embedding operations.
   */
  def withBatchSize(n: Int): RAGConfig =
    copy(loadingConfig = loadingConfig.copy(batchSize = n))

  /**
   * Record what `sync` has indexed in `registry` rather than in memory.
   *
   * With the default in-memory registry, a new `RAG` remembers nothing: its first sync re-embeds every document, and
   * a document deleted from the source while the process was down is never removed from the index. A registry that
   * outlives the process - `PgDocumentRegistry`, `SQLiteDocumentRegistry` - needs stores that do too, both of them:
   * `withPgHybrid` or `withSQLite`, not `withPgVector` alone, whose keyword index is in memory. A sync skips a
   * document the registry knows as unchanged, so a store that starts empty is never refilled for it. The pipeline
   * does not close the registry: its owner does.
   *
   * @param registry the registry, shared by every sync of the pipeline
   */
  def withDocumentRegistry(registry: DocumentRegistry): RAGConfig =
    copy(documentRegistry = Some(registry))

  // ========== Permission-Based Search Configuration ==========

  /**
   * Configure a SearchIndex for permission-based RAG.
   *
   * When a SearchIndex is configured, you can use permission-aware
   * query and ingest methods on the RAG instance.
   *
   * IMPORTANT: When a PgSearchIndex is provided, this method automatically
   * configures the underlying pgVector storage settings so that both
   * regular ingest methods and permission-aware methods use the same
   * PostgreSQL database.
   *
   * @param index The SearchIndex instance (e.g., PgSearchIndex)
   */
  def withSearchIndex(index: SearchIndex): RAGConfig = {
    // If the SearchIndex is PostgreSQL-backed, automatically configure
    // the pgVector settings to ensure regular ingest/query methods also
    // use the same PostgreSQL database for vector storage.
    val baseConfig = copy(searchIndex = Some(index))

    index.pgConfig match {
      case Some(pgCfg) =>
        baseConfig.copy(
          pgVectorConnectionString = Some(pgCfg.jdbcUrl),
          pgVectorUser = Some(pgCfg.user),
          pgVectorPassword = Some(pgCfg.password),
          pgVectorTableName = Some(pgCfg.vectorTableName),
          pgKeywordTableName = Some(pgCfg.keywordTableName)
        )
      case None =>
        baseConfig
    }
  }

  /**
   * Configure PostgreSQL connection for pgvector storage.
   *
   * Note: This does NOT create a SearchIndex with permissions.
   * For permission-based RAG, you need to:
   * 1. Create a PgSearchIndex manually
   * 2. Call .withSearchIndex(index) on the config
   *
   * Example:
   * {{{
   * import org.llm4s.config.Llm4sConfig
   * import org.llm4s.model.ModelRegistryService
   * import org.llm4s.rag.RAG
   * import org.llm4s.rag.RAG.RAGConfigOps
   *
   * // ProviderRegistry.default is a given already.
   * given ModelRegistryService = Llm4sConfig.modelRegistryService().toOption.get
   *
   * for {
   *   searchIndex <- PgSearchIndex.fromJdbcUrl(jdbcUrl, user, password)
   *   _           <- searchIndex.initializeSchema()
   *   rag <- RAG.builder()
   *     .withEmbeddings("openai")
   *     .withSearchIndex(searchIndex)
   *     .build
   * } yield rag
   * }}}
   *
   * @param connectionString JDBC connection string
   * @param user Database user
   * @param password Database password
   * @param vectorTableName Name of the vectors table
   */
  def withPgVectorPermissions(
    connectionString: String,
    user: String,
    password: Secret,
    vectorTableName: String = "vectors"
  ): RAGConfig =
    copy(
      pgVectorConnectionString = Some(connectionString),
      pgVectorUser = Some(user),
      pgVectorPassword = Some(password),
      pgVectorTableName = Some(vectorTableName)
    )

  /** Check if permission-based search is enabled */
  def hasPermissions: Boolean = searchIndex.isDefined

  // ========== GraphRAG Configuration ==========

  /**
   * Enable GraphRAG by attaching a GraphStore.
   *
   * GraphRAG queries require an LLM client for summary generation and synthesis.
   *
   * '''This alone does not build the graph''': ingest writes nothing to the store unless [[withGraphExtraction]] is
   * also set; otherwise populate the store yourself, for example with `MultiDocumentGraphBuilder`, using the RAG
   * document ids as the `DocumentSource` ids. Either way the document lifecycle keeps the graph in step (#2980):
   * `deleteDocument` and sync's deletions remove a document's graph elements by the provenance they record, and
   * `clear` deletes every element that records provenance.
   */
  def withGraphStore(store: GraphStore): RAGConfig =
    copy(graphStore = Some(store))

  /**
   * Build the graph at ingest (#2980): each document ingested by `ingestText`, `ingestBytes`, `ingest`, `sync` or
   * `refresh` then has its entities and relations extracted by the LLM client into the graph store, each element
   * recording the document in its provenance, in place of what an earlier version of the document contributed.
   * `ingestChunks` extracts nothing, having no whole text. Off by default: it costs model calls for every document,
   * and with entity linking on (the default) it reads the whole stored graph once per document to link against.
   *
   * Needs [[withGraphStore]] and an LLM client; the build fails without a graph store, and on a pipeline with a
   * search index, because GraphRAG does not filter the graph by collection or principal yet. A failed extraction
   * fails that document's ingest, so sync retries it. One `RAG` changes the graph one document at a time, the
   * extraction's model calls included: `ingestAsync` and `syncAsync` extract documents one after another, and a delete
   * or `clear` waits for the extraction in progress.
   *
   * @param extraction how the documents are extracted: schema, coreference, entity linking and chunk size
   */
  def withGraphExtraction(extraction: ExtractionConfig = ExtractionConfig()): RAGConfig =
    copy(graphExtraction = Some(extraction))

  /** Override GraphRAG tuning parameters. */
  def withGraphRAG(config: GraphRAGConfig): RAGConfig =
    copy(graphRAGConfig = config)

  /** Check if GraphRAG is enabled. */
  def hasGraphRAG: Boolean = graphStore.isDefined
}

object RAGConfig {

  /** The embedding provider a default config names. It ships in `llm4s-openai`, not `llm4s-rag`. */
  val DefaultEmbeddingProvider: ProviderId = ProviderId("openai")

  /** The options an answer is generated with by default: temperature 0.0, so the answer sticks to the contexts. */
  val DefaultCompletionOptions: CompletionOptions = CompletionOptions(temperature = Some(0.0))

  /** Default configuration - OpenAI `text-embedding-3-small` embeddings, sentence chunking, RRF fusion, in-memory */
  val default: RAGConfig = RAGConfig()

  /** Configuration for production use with persistent storage */
  def production(dbPath: String): RAGConfig =
    RAGConfig()
      .withSQLite(dbPath)
      .withChunking(ChunkerFactory.Strategy.Sentence, 800, 150)

  /** Configuration for development/testing with smaller top-k */
  val development: RAGConfig =
    RAGConfig().inMemory
      .withTopK(3)
}
