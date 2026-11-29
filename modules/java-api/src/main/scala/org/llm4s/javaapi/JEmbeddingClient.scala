package org.llm4s.javaapi

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.error.Safety
import org.llm4s.error.{ CancelledError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, InputPurpose }
import org.llm4s.types.Result

import java.util.{ Objects, OptionalInt }
import java.util.concurrent.{ CompletableFuture, Executor }
import scala.jdk.CollectionConverters.*

/**
 * Java-friendly wrapper around core's [[org.llm4s.llmconnect.EmbeddingClient EmbeddingClient]]: turns texts into vectors, for semantic search and
 * similarity, with no Scala type in sight.
 *
 * {{{
 * JEmbeddingClient embedder = Llm4s.createDefaultEmbeddingClient().get();
 * JEmbeddings embeddings = embedder.embed(List.of("The cat sat on the mat.", "A kitten lay on the rug.")).get();
 * List<float[]> vectors = embeddings.vectors();
 * System.out.println(JEmbeddings.cosineSimilarity(vectors.get(0), vectors.get(1)));
 * }}}
 *
 * Obtain one with [[Llm4s.createDefaultEmbeddingClient]], which reads the model from `llm4s.embeddings.model`
 * (`EMBEDDING_MODEL`), with [[Llm4s.createEmbeddingClient]] for a model you name, or wrap a Scala `EmbeddingClient`
 * you built yourself with [[Llm4s.wrapEmbeddingClient]].
 *
 * Every `embed` sends all its texts to the provider in one request, blocks the calling thread and never throws: a
 * failure - of the provider, the network or an argument - comes back inside the [[LlmResult]], and its
 * `getKind()` says which. An embedding provider's error response reads by its HTTP status, as a chat provider's does:
 * `401` and `403` as `AUTHENTICATION`, `429` as `RATE_LIMIT`, `400` as `VALIDATION`, any other as `SERVICE`; a
 * provider that cannot be reached reads as `NETWORK`, and one that does not answer in time as `TIMEOUT`.
 * Interrupting the blocked thread returns a failed result whose kind is `CANCELLED`, with the thread's interrupt flag
 * still set; `InterruptedException` is never thrown. `embedAsync` makes the same request on another thread and returns
 * a `CompletableFuture` at once.
 */
final class JEmbeddingClient private[javaapi] (
  token: FacadeToken,
  client: EmbeddingClient,
  configured: String,
  declared: OptionalInt,
  asyncExecutor: Executor = FacadeAsync.virtualThreadPerCall
) {

  FacadeToken.check(token, "JEmbeddingClient")

  /** The model as a request names it; a model whose dimensions are not declared asks for none, as no provider sends them. */
  private val modelConfig = EmbeddingModelConfig(ModelName(configured), declared.orElse(0))

  /** The embedding model this client asks for, as configured. */
  def model: String = configured

  /**
   * The length of the vectors the model makes, as its provider module declares it; empty for a model the module does not
   * list, such as an Ollama model you pulled yourself. Such a model's vectors are as long as the provider makes them:
   * [[JEmbeddings.dimensions]] says how long.
   */
  def dimensions: OptionalInt = declared

  /**
   * Embeds `texts` as documents to be indexed - core's default - returning one vector per text, in order. The same as
   * `embed(texts, JEmbeddingPurpose.DOCUMENT)`.
   */
  def embed(texts: java.util.List[String]): LlmResult[JEmbeddings] = embed(texts, JEmbeddingPurpose.DOCUMENT)

  /**
   * Embeds `texts` for `purpose` - documents to index, or queries to run against them - returning one vector per
   * text, in order, from a single request. An empty list returns no vectors and calls no provider.
   *
   * A `null` list, `null` text or `null` purpose yields a failed result of kind `VALIDATION`, never an exception.
   * Blocks the calling thread; an interrupt yields a failed result of kind `CANCELLED`, with the interrupt flag left
   * set.
   */
  def embed(texts: java.util.List[String], purpose: JEmbeddingPurpose): LlmResult[JEmbeddings] =
    if (texts == null) LlmResult.failure(ValidationError.required("texts"))
    else if (purpose == null) LlmResult.failure(ValidationError.required("purpose"))
    else {
      // copied first, so a list changed by another thread cannot make the check and the request disagree
      val input = texts.asScala.toVector
      input.indexOf(null) match {
        case -1 if input.isEmpty => LlmResult.success(new JEmbeddings(model, declared.orElse(0), Array.empty))
        case -1                  => request(input, purpose)
        case i                   => LlmResult.failure(ValidationError.invalid(s"texts[$i]", "must not be null"))
      }
    }

  /**
   * `embed(texts)` on another thread - a new virtual thread per call, or the executor [[withAsyncExecutor]] names:
   * returns at once with a future of the vectors. The future completes exceptionally with the [[LlmException]] the
   * blocking call's failed result would hold, of the same [[LlmErrorKind]]; `cancel(true)`, or completing the future
   * yourself (`orTimeout`), interrupts the request.
   */
  def embedAsync(texts: java.util.List[String]): CompletableFuture[JEmbeddings] =
    FacadeAsync.run(asyncExecutor, "JEmbeddingClient.embedAsync")(embed(texts))

  /** `embed(texts, purpose)` on another thread, as `embedAsync(texts)`. */
  def embedAsync(texts: java.util.List[String], purpose: JEmbeddingPurpose): CompletableFuture[JEmbeddings] =
    FacadeAsync.run(asyncExecutor, "JEmbeddingClient.embedAsync")(embed(texts, purpose))

  /**
   * This client with its `embedAsync` calls run on `executor` rather than a new virtual thread each; it never shuts
   * `executor` down. An executor that refuses a call fails its future at once with kind `OTHER`.
   *
   * @throws NullPointerException when `executor` is `null`
   */
  def withAsyncExecutor(executor: Executor): JEmbeddingClient =
    new JEmbeddingClient(
      FacadeToken.INSTANCE,
      client,
      configured,
      declared,
      Objects.requireNonNull(executor, "executor must not be null")
    )

  private def request(input: Vector[String], purpose: JEmbeddingPurpose): LlmResult[JEmbeddings] = {
    val sent = EmbeddingRequest(input = input, model = modelConfig, purpose = JEmbeddingClient.toCore(purpose))
    FacadeInternals.result(
      CancelledError.attempt("JEmbeddingClient.embed")(
        Safety.safely(client.embed(sent)).flatMap(identity).flatMap(reply => read(reply, input.size))
      )
    )
  }

  /**
   * The reply as Java reads it, refused when it cannot be read as one vector per text: a provider that returns another
   * count, or vectors of several lengths, would otherwise pair a text with another text's vector.
   */
  private def read(reply: EmbeddingResponse, texts: Int): Result[JEmbeddings] = {
    val vectors = reply.embeddings.iterator.map(_.iterator.map(_.toFloat).toArray).toArray
    val lengths = vectors.map(_.length).distinct
    if (vectors.length != texts)
      Left(ProcessingError("embed", s"the provider returned ${vectors.length} vectors for $texts texts"))
    else if (lengths.length != 1)
      Left(ProcessingError("embed", s"the provider returned vectors of several lengths: ${lengths.mkString(", ")}"))
    else
      Right(
        new JEmbeddings(
          reply.metadata.get("model").filter(_.nonEmpty).getOrElse(model),
          lengths(0),
          vectors,
          reply.usage.map(u => new JTokenUsage(u.promptTokens, 0, u.totalTokens, 0, 0, 0)).orNull
        )
      )
  }

  override def toString: String =
    if (declared.isPresent) s"JEmbeddingClient($model, ${declared.getAsInt} dimensions)"
    else s"JEmbeddingClient($model, dimensions undeclared)"
}

object JEmbeddingClient {

  private def toCore(purpose: JEmbeddingPurpose): InputPurpose = purpose match {
    case JEmbeddingPurpose.DOCUMENT => InputPurpose.Document
    case JEmbeddingPurpose.QUERY    => InputPurpose.Query
  }
}
