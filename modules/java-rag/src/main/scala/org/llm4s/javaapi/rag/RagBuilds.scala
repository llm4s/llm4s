package org.llm4s.javaapi.rag

import org.llm4s.chunking.ChunkerFactory
import org.llm4s.error.Safety
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.config.{ Llm4sConfig, RerankerConfigLoader }
import org.llm4s.javaapi.{ FacadeInternals, JCompletionOptions, JEmbeddingClient, JLlmClient, JMessage, LlmResult }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.rag.{ QuestionCondenser, RAG, RAGConfig, RerankingStrategy }
import org.llm4s.rag.loader.SQLiteDocumentRegistry
import org.llm4s.rag.transform.{ LLMQueryRewriter, QueryTransformer }
import org.llm4s.reranker.RerankProviderConfig
import org.llm4s.types.Result
import org.llm4s.vectorstore.FusionStrategy

import java.util.function.{ BiFunction, Function }
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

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
        where  <- storeOf(store)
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
        // a SQLite store remembers what sync indexed beside its files, so a sync after a restart sees it (#3021)
        documents <- where.fold[Result[Option[SQLiteDocumentRegistry]]](Right(None))(file =>
          SQLiteDocumentRegistry(registryPathFor(file)).map(Some(_))
        )
        config = settings(
          chunks,
          k,
          Option(llm),
          Option(systemPrompt),
          Option(completionOptions),
          Option(questionCondenser),
          where,
          strategy,
          rerank.map(r => rerankingOf(r, cohere)),
          rerank.flatMap(r => Option(r.candidates)).map(_.intValue),
          documents,
          transformers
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
            documents.foreach(d => Safety.safely(d.close()))
            error
          }
      } yield new JRag(RagFacadeToken.INSTANCE, rag, documents)
    }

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

  /** The SQLite file, if the store is one; a SQLite store needs a file. */
  private def storeOf(store: JRagStore): Result[Option[String]] =
    if (store == null) Left(ValidationError.required("store"))
    else if (store.isInMemory) Right(None)
    else
      store.file.toScala
        .map(_.toString)
        .filter(_.trim.nonEmpty)
        .map(Some(_))
        .toRight(ValidationError.required("store file"))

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
    sqlite: Option[String],
    fusion: Option[FusionStrategy],
    reranking: Option[RerankingStrategy],
    rerankCandidates: Option[Int],
    documents: Option[SQLiteDocumentRegistry],
    transformers: Seq[QueryTransformer]
  ): RAGConfig = {
    val steps: Seq[RAGConfig => RAGConfig] = Seq(
      c => chunks.fold(c)((how, s, o) => c.withChunking(how, s, o)),
      c => fusion.fold(c)(c.withFusion),
      c => reranking.fold(c)(c.withReranking),
      c => rerankCandidates.fold(c)(c.withRerankTopK),
      c => documents.fold(c)(c.withDocumentRegistry),
      c => topK.fold(c)(c.withTopK),
      c => llm.fold(c)(l => c.withLLM(l.underlying)),
      c => systemPrompt.fold(c)(c.withSystemPrompt),
      c => completionOptions.fold(c)(o => c.withCompletionOptions(o.underlying)),
      c => questionCondenser.fold(c)(c.withQuestionCondenser),
      c => if (transformers.isEmpty) c else c.withQueryTransformers(transformers),
      c => sqlite.fold(c)(c.withSQLite)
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
