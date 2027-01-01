package org.llm4s.javaapi.rag

import org.llm4s.chunking.ChunkerFactory
import org.llm4s.error.Safety
import org.llm4s.error.{ CancelledError, ConfigurationError, ProcessingError, ValidationError }
import org.llm4s.config.{ Llm4sConfig, RerankerConfigLoader }
import org.llm4s.javaapi.{ FacadeInternals, JCompletionOptions, JEmbeddingClient, JLlmClient, JMessage, LlmResult }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.rag.{ QuestionCondenser, RAG, RAGConfig, RerankingStrategy }
import org.llm4s.rag.loader.{ PgDocumentRegistry, SQLiteDocumentRegistry }
import org.llm4s.rag.transform.{ LLMQueryRewriter, QueryTransformer }
import org.llm4s.reranker.RerankProviderConfig
import org.llm4s.types.Result
import org.llm4s.util.SqlIdentifier
import org.llm4s.vectorstore.{ FusionStrategy, PgDataSources, PgErrors, PgIdentifiers, PgKeywordIndex, PgVectorStore }

import java.util.function.{ BiFunction, Function }
import javax.sql.DataSource
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

/**
 * Not part of the API: what [[JRagBuilder.build]] does with what it was told, and the guard every [[JRag]] call runs
 * in. The pipeline is `llm4s-rag`'s [[org.llm4s.rag.RAG RAG]], built from its default [[org.llm4s.rag.RAGConfig
 * RAGConfig]] with the builder's settings applied, embedding through the caller's `JEmbeddingClient` itself
 * ([[JEmbeddingProvider]]), so a question is embedded exactly as `JEmbeddingClient.embed` would embed it.
 *
 * Every check of the caller's values is a [[org.llm4s.error.ValidationError ValidationError]] naming the builder's
 * field, so a Java caller reads one kind, `VALIDATION`, for anything it set wrong or left out.
 */
private[rag] object RagBuilds {

  def build(
    embeddings: JEmbeddingClient,
    llm: JLlmClient,
    store: JRagStore,
    chunkingStrategy: JRagChunking,
    chunkSize: java.lang.Integer,
    chunkOverlap: java.lang.Integer,
    topK: java.lang.Integer,
    systemPrompt: String,
    completionOptions: JCompletionOptions,
    questionCondenser: QuestionCondenser,
    fusion: JRagFusion,
    reranker: JRagReranker,
    queryTransformers: java.util.List[Result[QueryTransformer]]
  ): LlmResult[JRag] =
    guarded("JRag.build") {
      for {
        client <- Option(embeddings).toRight(ValidationError.required("embeddings"))
        place  <- placeOf(store)
        chunks <- chunking(
          Option(chunkingStrategy),
          Option(chunkSize).map(_.intValue),
          Option(chunkOverlap).map(_.intValue)
        )
        k        <- Option(topK).map(_.intValue).fold(Right(None))(k => positive("topK", k).map(Some(_)))
        strategy <- Option(fusion).fold[Result[Option[FusionStrategy]]](Right(None))(f => fusionOf(f).map(Some(_)))
        rerank   <- Option(reranker).fold[Result[Option[JRagReranker]]](Right(None))(r => rerankerOf(r).map(Some(_)))
        transformers <- Result.sequence(queryTransformers.asScala.toSeq)
        cohere       <- cohereConfig(rerank)
        registry     <- Llm4sConfig.modelRegistryService()
        opened       <- open(place)
        config = settings(
          chunks,
          k,
          Option(llm),
          Option(systemPrompt),
          Option(completionOptions),
          Option(questionCondenser),
          strategy,
          rerank.map(r => rerankingOf(r, cohere)),
          rerank.flatMap(r => Option(r.candidates)).map(_.intValue),
          transformers,
          opened
        )
        provider = new JEmbeddingProvider(client)
        rag <- RAG
          .buildWithEmbeddings(
            config,
            EmbeddingClient(provider)(using registry),
            provider.model,
            () => Right(cohere)
          )
          .left
          .map { error =>
            Safety.safely(opened.close()): Unit
            error
          }
      } yield new JRag(RagFacadeToken.INSTANCE, rag, Some(opened))
    }

  /** A store that is open: the settings that put the pipeline on it, and what `JRag.close()` releases after them. */
  final private case class OpenedStore(use: RAGConfig => RAGConfig, release: () => Unit) extends AutoCloseable {
    override def close(): Unit = release()
  }

  /**
   * Opens the store at `place`. One that outlives the pipeline also keeps what `sync` indexed, so a sync after a
   * restart sees it (#3021): SQLite in a file beside its two, PostgreSQL in a table beside its two.
   */
  private def open(place: JRagStore.Place): Result[OpenedStore] =
    place match {
      case sqlite: JRagStore.Sqlite =>
        val file = sqlite.file.toString
        SQLiteDocumentRegistry(registryPathFor(file)).map(documents =>
          OpenedStore(_.withSQLite(file).withDocumentRegistry(documents), () => documents.close())
        )
      case url: JRagStore.PostgresUrl =>
        PgDataSources.openShared(url.jdbcUrl, url.user, url.password, "JRag.build").flatMap { pool =>
          postgres(pool, url.table, () => pool.close()).left.map { error =>
            Safety.safely(pool.close()): Unit
            error
          }
        }
      case shared: JRagStore.PostgresPool =>
        requireAutoCommit(shared.dataSource).flatMap(_ => postgres(shared.dataSource, shared.table, () => ()))
      case _ => Right(OpenedStore(identity, () => ()))
    }

  /**
   * Refuses an application's pool whose connections have auto-commit off. Some statements of the stores are committed
   * by nothing else, so such a pool rolls them back, and the call that ran them still reports success.
   */
  private def requireAutoCommit(dataSource: DataSource): Result[Unit] =
    Try(Using.resource(dataSource.getConnection)(_.getAutoCommit)).toEither.left
      .map(e => ProcessingError("JRag.build", s"Failed to connect to PostgreSQL: ${PgErrors.message(e)}"))
      .flatMap(on => Either.cond(on, (), AutoCommitOff))

  private val AutoCommitOff: ConfigurationError =
    ConfigurationError(
      "JRag.postgres needs a DataSource with auto-commit on, and this one has it off: turn it on (in Spring Boot, " +
        "spring.datasource.hikari.auto-commit=true), or use JRag.postgres(jdbcUrl, user, password, table), which " +
        "opens a pool of its own"
    )

  /**
   * The pipeline's three tables over one pool: the vectors in `table`, the keyword index in `<table>_keyword` and what
   * `sync` indexed in `<table>_registry`. None of the three closes the pool; `release` does, if the pipeline owns it.
   */
  private def postgres(dataSource: DataSource, table: String, release: () => Unit): Result[OpenedStore] =
    for {
      vectors   <- PgVectorStore(dataSource, table)
      keywords  <- PgKeywordIndex(dataSource, table)
      documents <- PgDocumentRegistry.fromDataSource(dataSource, PgIdentifiers.derived("", table, "_registry"))
    } yield OpenedStore(
      _.withVectorStore(vectors).withKeywordIndex(keywords).withDocumentRegistry(documents),
      release
    )

  /**
   * The registry file beside a SQLite store's vector file: its name's extension replaced by `-registry` plus that
   * extension (`docs.db` -> `docs-registry.db`), as `RAG.keywordPathFor` names the keyword index.
   */
  private[rag] def registryPathFor(vectorPath: String): String = {
    val file = new java.io.File(vectorPath)
    val name = file.getName
    val dot  = name.lastIndexOf('.')
    val registryName =
      if (dot > 0) s"${name.substring(0, dot)}-registry${name.substring(dot)}" else s"$name-registry.db"
    Option(file.getParentFile).fold(registryName)(parent => new java.io.File(parent, registryName).getPath)
  }

  /** The Cohere reranker's settings, read from config only when Cohere was chosen. */
  private def cohereConfig(reranker: Option[JRagReranker]): Result[Option[RerankProviderConfig]] =
    reranker match {
      case Some(r) if r.kind == JRagReranker.Kind.COHERE => RerankerConfigLoader.cohereFromDefaultConfig().map(Some(_))
      case _                                             => Right(None)
    }

  private def fusionOf(fusion: JRagFusion): Result[FusionStrategy] =
    fusion.kind match {
      case JRagFusion.Kind.RRF =>
        notNegative("fusion rrf k", fusion.k).map(FusionStrategy.RRF(_))
      case JRagFusion.Kind.WEIGHTED =>
        val (v, kw) = (fusion.vectorWeight, fusion.keywordWeight)
        if (!v.isFinite || !kw.isFinite || v < 0 || kw < 0)
          Left(ValidationError.invalid("fusion weights", s"must be finite and not negative, got $v and $kw"))
        else if (v + kw <= 0 || !(v + kw).isFinite)
          Left(ValidationError.invalid("fusion weights", s"must not both be 0, and their sum must be finite"))
        else Right(FusionStrategy.WeightedScore(v, kw))
      case JRagFusion.Kind.VECTOR_ONLY  => Right(FusionStrategy.VectorOnly)
      case JRagFusion.Kind.KEYWORD_ONLY => Right(FusionStrategy.KeywordOnly)
    }

  private def rerankerOf(reranker: JRagReranker): Result[JRagReranker] =
    Option(reranker.candidates).map(_.intValue) match {
      case Some(n) => positive("reranker candidates", n).map(_ => reranker)
      case None    => Right(reranker)
    }

  /** `llm4s-rag`'s built-in condenser over `client`; `null` for none. */
  def llmCondenser(client: JLlmClient): QuestionCondenser =
    Option(client).map(c => QuestionCondenser.llm(c.underlying)).orNull

  /**
   * `condense` as a condenser, given the history as Java messages; `null` for none. A `null` or blank return is the
   * question asked, and an exception a failure.
   */
  def condenser(condense: BiFunction[String, java.util.List[JMessage], String]): QuestionCondenser =
    Option(condense).map { f =>
      QuestionCondenser { (question, history) =>
        Safety
          .safely(f.apply(question, java.util.List.copyOf(history.map(FacadeInternals.message).asJava)))
          .map(standalone => Option(standalone).filter(_.trim.nonEmpty).getOrElse(question))
      }
    }.orNull

  /** A Java function as a query transformer, or the validation error for a missing argument. */
  def transformer(transformerName: String, f: Function[String, String]): Result[QueryTransformer] =
    if (transformerName == null) Left(ValidationError.required("queryTransformer.name"))
    else if (f == null) Left(ValidationError.required("queryTransformer.transform"))
    else
      Right(new QueryTransformer {
        override val name: String = transformerName
        override def transform(query: String): Result[String] =
          Safety
            .safely(f.apply(query))
            .map(rewritten => Option(rewritten).filter(_.trim.nonEmpty).getOrElse(query))
      })

  /** The built-in query rewriter, or the validation error for a missing client. */
  def llmQueryRewriter(client: JLlmClient): Result[QueryTransformer] =
    Option(client).map(c => LLMQueryRewriter(c.underlying)).toRight(ValidationError.required("llmQueryRewriter.client"))

  /** `call`, whose exceptions and interrupts become failed results, as Java callers read them. */
  def guarded[A](operation: String)(call: => Result[A]): LlmResult[A] =
    FacadeInternals.result(CancelledError.attempt(operation)(Safety.safely(call).flatMap(identity)))

  /** Where the store is, once its values are checked; nothing is opened yet. */
  private def placeOf(store: JRagStore): Result[JRagStore.Place] =
    Option(store).map(_.place).toRight(ValidationError.required("store")).flatMap {
      case sqlite: JRagStore.Sqlite =>
        Option(sqlite.file)
          .filter(_.toString.trim.nonEmpty)
          .toRight(ValidationError.required("store file"))
          .map(_ => sqlite)
      case url: JRagStore.PostgresUrl =>
        for {
          _ <- Option(url.jdbcUrl).filter(_.trim.nonEmpty).toRight(ValidationError.required("store jdbcUrl"))
          _ <- Option(url.user).toRight(ValidationError.required("store user"))
          _ <- Option(url.password).toRight(ValidationError.required("store password"))
          _ <- tableOf(url.table)
        } yield url
      case shared: JRagStore.PostgresPool =>
        for {
          _ <- Option(shared.dataSource).toRight(ValidationError.required("store dataSource"))
          _ <- tableOf(shared.table)
        } yield shared
      case memory => Right(memory)
    }

  /** A table name PostgreSQL takes unquoted, since it goes into the statements as it is. */
  private def tableOf(table: String): Result[String] =
    Option(table)
      .toRight(ValidationError.required("store table"))
      .flatMap(name =>
        SqlIdentifier.validate(name, "JRag.build").left.map(e => ValidationError.invalid("store table", e.message))
      )

  private def chunking(
    strategy: Option[JRagChunking],
    size: Option[Int],
    overlap: Option[Int]
  ): Result[Option[(ChunkerFactory.Strategy, Int, Int)]] =
    (size, overlap) match {
      case (Some(s), Some(o)) =>
        for {
          how <- strategy.map(strategyOf).toRight(ValidationError.required("chunking strategy"))
          s   <- positive("chunk size", s)
          o <-
            if (o < 0 || o >= s) Left(ValidationError.invalid("chunk overlap", s"must be at least 0 and less than $s"))
            else Right(o)
        } yield Some((how, s, o))
      case _ => Right(None)
    }

  private def strategyOf(chunking: JRagChunking): ChunkerFactory.Strategy =
    chunking match {
      case JRagChunking.SIMPLE   => ChunkerFactory.Strategy.Simple
      case JRagChunking.SENTENCE => ChunkerFactory.Strategy.Sentence
      case JRagChunking.MARKDOWN => ChunkerFactory.Strategy.Markdown
      case JRagChunking.SEMANTIC => ChunkerFactory.Strategy.Semantic
    }

  private def positive(field: String, value: Int): Result[Int] =
    if (value >= 1) Right(value) else Left(ValidationError.invalid(field, s"must be at least 1, got $value"))

  private def notNegative(field: String, value: Int): Result[Int] =
    if (value >= 0) Right(value) else Left(ValidationError.invalid(field, s"must be at least 0, got $value"))

  private def settings(
    chunks: Option[(ChunkerFactory.Strategy, Int, Int)],
    topK: Option[Int],
    llm: Option[JLlmClient],
    systemPrompt: Option[String],
    completionOptions: Option[JCompletionOptions],
    questionCondenser: Option[QuestionCondenser],
    fusion: Option[FusionStrategy],
    reranking: Option[RerankingStrategy],
    rerankCandidates: Option[Int],
    transformers: Seq[QueryTransformer],
    store: OpenedStore
  ): RAGConfig = {
    val steps: Seq[RAGConfig => RAGConfig] = Seq(
      c => chunks.fold(c)((how, s, o) => c.withChunking(how, s, o)),
      c => fusion.fold(c)(c.withFusion),
      c => reranking.fold(c)(c.withReranking),
      c => rerankCandidates.fold(c)(c.withRerankTopK),
      c => topK.fold(c)(c.withTopK),
      c => llm.fold(c)(l => c.withLLM(l.underlying)),
      c => systemPrompt.fold(c)(c.withSystemPrompt),
      c => completionOptions.fold(c)(o => c.withCompletionOptions(o.underlying)),
      c => questionCondenser.fold(c)(c.withQuestionCondenser),
      c => if (transformers.isEmpty) c else c.withQueryTransformers(transformers),
      store.use
    )
    steps.foldLeft(RAGConfig.default)((config, step) => step(config))
  }

  /** Cohere's model is the one the reranker names, else the one its config names (`llm4s.rerank.cohere.model`). */
  private def rerankingOf(reranker: JRagReranker, cohere: Option[RerankProviderConfig]): RerankingStrategy =
    reranker.kind match {
      case JRagReranker.Kind.NONE   => RerankingStrategy.None
      case JRagReranker.Kind.LLM    => RerankingStrategy.LLM
      case JRagReranker.Kind.COHERE =>
        // a Cohere reranker always has its config here (cohereConfig loaded it, or the build failed), and the config
        // always names a model, its own or Cohere's default
        RerankingStrategy.Cohere(Option(reranker.model).orElse(cohere.map(_.model)).mkString)
    }
}
