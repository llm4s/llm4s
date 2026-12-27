package org.llm4s.rag.benchmark

import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.chunking.{ ChunkerFactory, DocumentChunk, DocumentChunker }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.*
import org.llm4s.error.EmbeddingError
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.embed.EmbeddingBatching
import org.llm4s.trace.Tracing
import org.llm4s.types.Result
import org.llm4s.util.Margin.margin
import org.llm4s.vectorstore.*

/**
 * A configurable RAG pipeline for benchmark experiments.
 *
 * Wraps all RAG components (chunker, embeddings, vector store, keyword index)
 * and provides a unified interface for indexing documents and answering queries.
 *
 * @param config Experiment configuration
 * @param llmClient LLM client for answer generation
 * @param embeddingClient Embedding client for vectorization
 * @param embeddingModelConfig Model config for embedding requests
 * @param hybridSearcher Hybrid search with vector + keyword fusion
 * @param chunker Document chunker based on config strategy
 * @param tracer Optional tracer for cost tracking
 */
final class RAGPipeline private (
  val config: RAGExperimentConfig,
  val llmClient: LLMClient,
  val embeddingClient: EmbeddingClient,
  val embeddingModelConfig: EmbeddingModelConfig,
  val hybridSearcher: HybridSearcher,
  val chunker: DocumentChunker,
  private val tracer: Option[Tracing],
  private val reranker: Option[org.llm4s.reranker.Reranker]
) {

  // Embedding client with tracing enabled if tracer is provided
  private val tracedEmbeddingClient: EmbeddingClient = tracer match {
    case Some(t) => embeddingClient.withTracing(t)
    case None    => embeddingClient
  }

  private var documentCount: Int = 0
  private var chunkCount: Int    = 0

  /**
   * Index a single document.
   *
   * @param id Document identifier
   * @param content Document text content
   * @param metadata Optional metadata
   * @return Number of chunks created or error
   */
  def indexDocument(
    id: String,
    content: String,
    metadata: Map[String, String] = Map.empty
  ): Result[Int] = {
    val chunks = chunker.chunk(content, config.chunkingConfig)
    indexChunks(id, chunks, metadata)
  }

  /**
   * Index multiple documents.
   *
   * @param documents Sequence of (id, content, metadata) tuples
   * @return Total chunks created or error
   */
  def indexDocuments(
    documents: Seq[(String, String, Map[String, String])]
  ): Result[Int] = {
    val result = documents.foldLeft[Result[Int]](Right(0)) { case (acc, (id, content, metadata)) =>
      acc.flatMap(totalSoFar => indexDocument(id, content, metadata).map(count => totalSoFar + count))
    }
    // indexChunks counts each document it indexed: counting them here too doubled the count (#3019)
    result
  }

  /**
   * Index pre-chunked content.
   */
  private def indexChunks(
    docId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String]
  ): Result[Int] =
    if (chunks.isEmpty) {
      Right(0)
    } else {
      val startTime                    = System.nanoTime()
      var embeddingTokens: Option[Int] = None

      var requestTokens = Vector.empty[Option[Int]]

      val result = for {
        // in requests within the default bounds, as `RAG` and `FileEmbedder` send them (#3001)
        embeddings <- EmbeddingBatching.default.embedAll(chunks.map(_.content)) { batch =>
          tracedEmbeddingClient
            .withOperation("indexing")
            .embed(EmbeddingRequest(input = batch, model = embeddingModelConfig))
            .flatMap { response =>
              requestTokens :+= response.usage.map(_.totalTokens)
              // fewer vectors than chunks would drop the rest of the document from the index without a word (#3019)
              Either.cond(
                response.embeddings.size == batch.size,
                response.embeddings,
                EmbeddingError(
                  None,
                  s"the provider returned ${response.embeddings.size} embeddings for ${batch.size} of $docId's " +
                    s"${chunks.size} chunks",
                  ProviderId(embeddingModelConfig.name.asString)
                )
              )
            }
        }((error, _, _) => error)
        // a total that left out a request would be too low, so there is none unless every request reports its tokens
        _ = { embeddingTokens = Option.when(requestTokens.forall(_.isDefined))(requestTokens.flatten.sum) }
        _ <- {
          // Create vector records
          val vectorRecords = chunks.zip(embeddings).map { case (chunk, embedding) =>
            VectorRecord(
              id = s"$docId-chunk-${chunk.index}",
              embedding = embedding.map(_.toFloat).toArray,
              content = Some(chunk.content),
              metadata = metadata + ("docId" -> docId) + ("chunkIndex" -> chunk.index.toString)
            )
          }
          hybridSearcher.vectorStore.upsertBatch(vectorRecords)
        }
        _ <- {
          // Create keyword documents
          val keywordDocs = chunks.map { chunk =>
            KeywordDocument(
              id = s"$docId-chunk-${chunk.index}",
              content = chunk.content,
              metadata = metadata + ("docId" -> docId) + ("chunkIndex" -> chunk.index.toString)
            )
          }
          hybridSearcher.keywordIndex.indexBatch(keywordDocs)
        }
      } yield {
        chunkCount += chunks.size
        documentCount += 1
        chunks.size
      }

      // Emit RAG operation completed event
      result.foreach { _ =>
        val duration = scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - startTime)
        tracer.foreach(
          _.traceRAGOperation(
            operation = "index",
            duration = duration,
            embeddingTokens = embeddingTokens
          )
        )
      }

      result
    }

  /**
   * Search for relevant chunks.
   *
   * @param query Search query
   * @param topK Number of results (default from config)
   * @return Search results
   */
  def search(query: String, topK: Option[Int] = None): Result[Seq[HybridSearchResult]] = {
    val startTime                    = System.nanoTime()
    var embeddingTokens: Option[Int] = None
    val k                            = topK.getOrElse(config.topK)

    // Get query embedding
    val request = EmbeddingRequest(input = Seq(query), model = embeddingModelConfig, purpose = InputPurpose.Query)

    val result = for {
      response <- tracedEmbeddingClient.withOperation("query").embed(request)
      _ = { embeddingTokens = response.usage.map(_.totalTokens) }
      queryEmbedding <- response.embeddings.headOption
        .toRight(
          EmbeddingError(
            None,
            "Embedding provider returned empty embeddings list",
            ProviderId(embeddingModelConfig.name.asString)
          )
        )
        .map(_.map(_.toFloat).toArray)
      results <-
        if (config.useReranker) {
          // with no reranker, searchWithReranking returns the first topK candidates: an experiment asking for one
          // without it measured the plain search under a "reranked" label (#3019)
          reranker match {
            case Some(r) =>
              hybridSearcher.searchWithReranking(
                queryEmbedding,
                query,
                k,
                config.rerankTopK,
                config.fusionStrategy,
                reranker = Some(r)
              )
            case None =>
              Left(
                org.llm4s.error.ValidationError(
                  "useReranker",
                  s"experiment ${config.name} asks for reranking, but its pipeline was built without a reranker"
                )
              )
          }
        } else {
          hybridSearcher.search(
            queryEmbedding,
            query,
            k,
            config.fusionStrategy
          )
        }
    } yield results

    // Emit RAG operation completed event
    result.foreach { _ =>
      val duration = scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - startTime)
      tracer.foreach(
        _.traceRAGOperation(
          operation = "search",
          duration = duration,
          embeddingTokens = embeddingTokens
        )
      )
    }

    result
  }

  /**
   * Generate an answer to a question using retrieved context.
   *
   * @param question The question to answer
   * @param topK Number of chunks to retrieve (default from config)
   * @return The generated answer and retrieved contexts
   */
  def answer(question: String, topK: Option[Int] = None): Result[RAGAnswer] =
    answerTimed(question, topK).map(_.answer)

  /**
   * As [[answer]], with retrieval and generation timed apart (#3019): the benchmark's search timing wrapped both.
   */
  def answerTimed(question: String, topK: Option[Int] = None): Result[TimedAnswer] = {
    val startTime                        = System.nanoTime()
    var llmPromptTokens: Option[Int]     = None
    var llmCompletionTokens: Option[Int] = None
    var searchNanos                      = 0L

    val result = for {
      searchResults <- search(question, topK)
      _        = { searchNanos = System.nanoTime() - startTime }
      contexts = searchResults.map(_.content)
      answerWithUsage <- generateAnswerWithUsage(question, contexts)
    } yield {
      val (answerText, usage) = answerWithUsage
      usage.foreach { u =>
        llmPromptTokens = Some(u.promptTokens)
        llmCompletionTokens = Some(u.totalOutputTokens) // output spent, thinking included
      }
      TimedAnswer(
        RAGAnswer(
          question = question,
          answer = answerText,
          contexts = contexts,
          searchResults = searchResults
        ),
        scala.concurrent.duration.Duration.fromNanos(searchNanos),
        scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - startTime - searchNanos)
      )
    }

    // Emit RAG operation completed event for answer generation
    result.foreach { _ =>
      val duration = scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - startTime)
      tracer.foreach(
        _.traceRAGOperation(
          operation = "answer",
          duration = duration,
          llmPromptTokens = llmPromptTokens,
          llmCompletionTokens = llmCompletionTokens
        )
      )
    }

    result
  }

  /**
   * Generate answer from question and contexts using LLM.
   * Returns answer and optional token usage.
   */
  private def generateAnswerWithUsage(
    question: String,
    contexts: Seq[String]
  ): Result[(String, Option[TokenUsage])] = {
    val contextText = contexts.zipWithIndex
      .map { case (ctx, i) => s"[${i + 1}] $ctx" }
      .mkString("\n\n")

    val systemPrompt =
      """You are a helpful assistant that answers questions based on the provided context.
        |Use only the information from the context to answer the question.
        |If the context doesn't contain enough information, say so.
        |Be concise and accurate.""".stripMargin

    val userPrompt =
      margin"""Context:
         |$contextText
         |
         |Question: $question
         |
         |Answer:"""

    val conversation = Conversation(
      Seq(
        SystemMessage(systemPrompt),
        UserMessage(userPrompt)
      )
    )

    val options = CompletionOptions(temperature = Some(0.0), maxTokens = Some(500))

    llmClient.complete(conversation, options).map(c => (c.content, c.usage))
  }

  /** Get the number of documents indexed */
  def getDocumentCount: Int = documentCount

  /** Get the number of chunks indexed */
  def getChunkCount: Int = chunkCount

  /** Clear all indexed data */
  def clear(): Result[Unit] =
    for {
      _ <- hybridSearcher.vectorStore.clear()
      _ <- hybridSearcher.keywordIndex.clear()
    } yield {
      documentCount = 0
      chunkCount = 0
    }

  /**
   * Closes the stores the pipeline built. The reranker is borrowed, never closed here: whoever passed it in owns it,
   * and one reranker serves every experiment of a benchmark (#3008).
   */
  def close(): Unit = hybridSearcher.close()
}

/**
 * An answer with how long its retrieval and its generation took (#3019).
 *
 * @param answer the answer and its contexts
 * @param retrieval embedding the question and searching
 * @param generation the model call that wrote the answer
 */
final case class TimedAnswer(
  answer: RAGAnswer,
  retrieval: scala.concurrent.duration.FiniteDuration,
  generation: scala.concurrent.duration.FiniteDuration
)

/**
 * Result from RAG pipeline answer generation.
 *
 * @param question The original question
 * @param answer The generated answer
 * @param contexts Retrieved context chunks
 * @param searchResults Full search results with scores
 */
final case class RAGAnswer(
  question: String,
  answer: String,
  contexts: Seq[String],
  searchResults: Seq[HybridSearchResult]
)

object RAGPipeline {

  /**
   * Create a RAG pipeline from experiment configuration.
   *
   * @param config Experiment configuration
   * @param llmClient LLM client for answer generation
   * @param embeddingClient Embedding client for vectorization
   * @param tracer Optional tracer for cost tracking
   * @return Configured pipeline or error
   */
  def fromConfig(
    config: RAGExperimentConfig,
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    tracer: Option[Tracing] = None
  ): Result[RAGPipeline] =
    fromConfigWith(config, llmClient, embeddingClient, modelConfigOf(config), None, tracer)

  /**
   * As [[fromConfig]], with the embedding model to send (the experiment's own may name another vendor's model than
   * the client serves, #3019) and the reranker a `useReranker` experiment uses. The reranker is borrowed: the
   * pipeline's `close()` leaves it open, for its owner to close.
   */
  def fromConfigWith(
    config: RAGExperimentConfig,
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    embeddingModelConfig: EmbeddingModelConfig,
    reranker: Option[org.llm4s.reranker.Reranker],
    tracer: Option[Tracing] = None
  ): Result[RAGPipeline] = {

    // Create chunker based on strategy (semantic requires embedding client)
    val chunker: DocumentChunker = config.chunkingStrategy match {
      case ChunkerFactory.Strategy.Semantic =>
        ChunkerFactory.semantic(embeddingClient, embeddingModelConfig)
      case other =>
        ChunkerFactory.create(other)
    }

    // Create in-memory hybrid searcher
    HybridSearcher.inMemory().map { searcher =>
      new RAGPipeline(
        config = config,
        llmClient = llmClient,
        embeddingClient = embeddingClient,
        embeddingModelConfig = embeddingModelConfig,
        hybridSearcher = searcher,
        chunker = chunker,
        tracer = tracer,
        reranker = reranker
      )
    }
  }

  /** The embedding model an experiment's config names. */
  private[benchmark] def modelConfigOf(config: RAGExperimentConfig): EmbeddingModelConfig =
    EmbeddingModelConfig(ModelName(config.embeddingConfig.model), config.embeddingConfig.dimensions)

  /**
   * Create a RAG pipeline with custom stores.
   *
   * @param config Experiment configuration
   * @param llmClient LLM client
   * @param embeddingClient Embedding client
   * @param vectorStore Custom vector store
   * @param keywordIndex Custom keyword index
   * @param tracer Optional tracer for cost tracking
   * @return Configured pipeline
   */
  def withStores(
    config: RAGExperimentConfig,
    llmClient: LLMClient,
    embeddingClient: EmbeddingClient,
    vectorStore: VectorStore,
    keywordIndex: KeywordIndex,
    tracer: Option[Tracing] = None
  ): RAGPipeline = {
    val embeddingModelConfig = EmbeddingModelConfig(
      ModelName(config.embeddingConfig.model),
      config.embeddingConfig.dimensions
    )

    val chunker: DocumentChunker = config.chunkingStrategy match {
      case ChunkerFactory.Strategy.Semantic =>
        ChunkerFactory.semantic(embeddingClient, embeddingModelConfig)
      case other =>
        ChunkerFactory.create(other)
    }

    val searcher = HybridSearcher(vectorStore, keywordIndex, config.fusionStrategy)

    new RAGPipeline(
      config = config,
      llmClient = llmClient,
      embeddingClient = embeddingClient,
      embeddingModelConfig = embeddingModelConfig,
      hybridSearcher = searcher,
      chunker = chunker,
      tracer = tracer,
      reranker = None
    )
  }

  /**
   * Create an embedding client for a specific embedding config.
   *
   * Reads API keys from configuration (environment or application.conf):
   * - OpenAI: OPENAI_API_KEY
   * - Voyage: VOYAGE_API_KEY
   * - Ollama: No API key required
   *
   * @param config Embedding configuration
   * @return Embedding client or error
   */
  def createEmbeddingClient(
    config: EmbeddingConfig,
    resolveEmbeddingProvider: String => Result[EmbeddingProviderConfig]
  )(using ModelRegistryService): Result[EmbeddingClient] =
    resolveEmbeddingProvider(config.provider).flatMap { baseConfig =>
      val providerConfig = config match {
        case EmbeddingConfig.OpenAI(model, _) =>
          baseConfig.withModel(ModelName(model))
        case EmbeddingConfig.Voyage(model, _) =>
          baseConfig.withModel(ModelName(model))
        case EmbeddingConfig.Ollama(model, _, baseUrl) =>
          baseConfig.withModel(ModelName(model)).withBaseUrl(BaseUrl(baseUrl))
      }

      // The experiment names the provider; the resolver only supplies its settings.
      EmbeddingClient.from(providerConfig.withProviderId(ProviderId(config.provider)))
    }
}
