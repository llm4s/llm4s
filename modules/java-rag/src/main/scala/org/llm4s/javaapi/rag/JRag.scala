package org.llm4s.javaapi.rag

import org.llm4s.error.{ ConfigurationError, Safety, ValidationError }
import org.llm4s.javaapi.{ FacadeInternals, JMessage, JMessageRole, LlmResult }
import org.llm4s.llmconnect.model.{ AssistantMessage, Message, ToolCall, ToolCallId, ToolMessage, UserMessage }
import org.llm4s.rag.{ RAG, RAGAnswerResult, RAGSearchResult }
import org.llm4s.types.Result

import java.nio.file.{ Files, Path }
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/**
 * Retrieval-augmented generation from Java: ingest documents, then ask questions that a model answers from the chunks
 * of them that match, with those chunks returned as the answer's sources. It is `llm4s-rag`'s pipeline - chunking,
 * embedding, a vector and keyword (hybrid) search and the answer prompt - with no Scala type in sight.
 *
 * {{{
 * try (JRag rag = JRag.builder()
 *         .embeddings(Llm4s.createDefaultEmbeddingClient().get())
 *         .llm(Llm4s.createDefaultClient().get())
 *         .build()
 *         .get()) {
 *     rag.ingest(Path.of("docs")).get();
 *     JRagAnswer answer = rag.ask("How do I configure a provider?").get();
 *     System.out.println(answer.answer());
 *     answer.sources().forEach(s -> System.out.println("  " + s.documentId() + " (" + s.score() + ")"));
 * }
 * }}}
 *
 * Obtain one from [[JRag.builder]]. Every call blocks the calling thread and never throws: a failure - of the
 * embedding provider, the model, a file or an argument - comes back inside the [[org.llm4s.javaapi.LlmResult LlmResult]],
 * whose `getError().getKind()` says which, as for `JLlmClient` and `JEmbeddingClient`. Interrupting the blocked thread
 * returns a failed result of kind `CANCELLED`, with the interrupt flag still set.
 *
 * Different documents may be ingested from several threads at once; ingesting the same document id from two threads
 * at once is not supported. `close()` releases the store - the SQLite connections, or the memory of an in-memory store
 * - and not the clients it was built with, which stay the caller's to close.
 */
final class JRag private[rag] (token: RagFacadeToken, rag: RAG) extends AutoCloseable {

  RagFacadeToken.check(token, "JRag")

  /**
   * Ingests a file, or every file in a directory and its subdirectories that `DirectoryLoader` reads, returning how
   * many chunks were indexed. A file's id is its absolute path: ingesting the same file again replaces what was
   * indexed under it, and two files of the same name in different directories are two documents. The same as
   * `ingest(path, Map.of())`.
   */
  def ingest(path: Path): LlmResult[Integer] = ingest(path, java.util.Map.of())

  /**
   * Ingests a file or a directory as `ingest(path)` does, attaching `metadata` to every chunk; each chunk also gets
   * the file's name as `source` and its absolute path as `path`. A `null` argument, a `null` key or value, or a path
   * that does not exist is a failed result of kind `VALIDATION`.
   */
  def ingest(path: Path, metadata: java.util.Map[String, String]): LlmResult[Integer] =
    RagBuilds.guarded("JRag.ingest") {
      for {
        file <- Option(path).toRight(ValidationError.required("path"))
        _ <-
          if (Files.exists(file)) Right(())
          else Left(ValidationError.invalid("path", s"$file does not exist"))
        tags   <- JRag.metadataOf(metadata)
        chunks <- rag.ingestPath(file, tags)
      } yield Integer.valueOf(chunks)
    }

  /**
   * Ingests `text` as the document `documentId`, returning how many chunks were indexed. Ingesting an id again
   * replaces what was indexed under it. The same as `ingestText(text, documentId, Map.of())`.
   */
  def ingestText(text: String, documentId: String): LlmResult[Integer] =
    ingestText(text, documentId, java.util.Map.of())

  /**
   * Ingests `text` as the document `documentId`, attaching `metadata` to every chunk. A `null` argument, a blank id,
   * or a `null` key or value is a failed result of kind `VALIDATION`.
   */
  def ingestText(text: String, documentId: String, metadata: java.util.Map[String, String]): LlmResult[Integer] =
    RagBuilds.guarded("JRag.ingestText") {
      for {
        content <- Option(text).toRight(ValidationError.required("text"))
        id      <- JRag.nonBlank("documentId", documentId)
        tags    <- JRag.metadataOf(metadata)
        chunks  <- rag.ingestText(content, id, tags)
      } yield Integer.valueOf(chunks)
    }

  /**
   * Answers `question` from the chunks that match it best, at most the builder's `topK`: the question is embedded,
   * the chunks found, and the model asked to answer from them alone. The answer lists those chunks as its sources;
   * with nothing indexed it has none, and the model is still asked, so its answer says it cannot tell.
   *
   * A pipeline built without a chat client (`llm`) returns a failed result of kind `CONFIGURATION`; a `null` or blank
   * question one of kind `VALIDATION`. A failure of the embedding provider or the model has the kind of that failure.
   */
  def ask(question: String): LlmResult[JRagAnswer] = asking(question, None, java.util.List.of())

  /** Answers `question` as `ask(question)` does, from at most `topK` chunks, at least 1, instead of the builder's. */
  def ask(question: String, topK: Int): LlmResult[JRagAnswer] = asking(question, Some(topK), java.util.List.of())

  /**
   * Answers `question`, a turn of a chat, as `ask(question)` does, with `history` - the conversation so far, oldest
   * first - sent to the model before the chunks and the question (#2766), so it can answer "and the second one?".
   * Build the messages with `JMessage.user` and `JMessage.assistant`, or pass back a `JAgentResult`'s. With a
   * question condenser on the builder (`questionCondenser`) and a non-empty history, the search uses the standalone
   * question it builds; the model still answers `question`.
   *
   * {{{
   * List<JMessage> history = List.of(
   *     JMessage.user("Which plans do you sell?"),
   *     JMessage.assistant("Basic and Pro."));
   * JRagAnswer answer = rag.ask("How much is the second one?", history).get();
   * }}}
   *
   * A `null` history, a `null` message in it or a `SYSTEM` message (the pipeline sends its own system prompt) is a
   * failed result of kind `VALIDATION`, before any search or model call.
   */
  def ask(question: String, history: java.util.List[JMessage]): LlmResult[JRagAnswer] =
    asking(question, None, history)

  /** Answers `question` with `history` as `ask(question, history)` does, from at most `topK` chunks, at least 1. */
  def ask(question: String, topK: Int, history: java.util.List[JMessage]): LlmResult[JRagAnswer] =
    asking(question, Some(topK), history)

  private def asking(
    question: String,
    topK: Option[Int],
    history: java.util.List[JMessage]
  ): LlmResult[JRagAnswer] =
    RagBuilds.guarded("JRag.ask") {
      for {
        q      <- JRag.nonBlank("question", question)
        k      <- JRag.topKOf(topK)
        h      <- JRag.historyOf(history)
        _      <- Either.cond(rag.config.llmClient.isDefined, (), JRag.NoChatClient)
        answer <- rag.queryWithAnswer(q, k, history = h)
      } yield JRag.answer(answer)
    }

  /**
   * Answers `question` as `ask(question)` does, streaming the answer to `listener` as it is generated (#2727): the
   * sources first, once, before the model is asked, so a chat UI can show its citations while the answer arrives; then
   * each piece of the answer's text; then the whole answer or the error (see [[JRagStreamListener]]). Returns at once
   * with the running [[JRagAnswerStream]], which cancels the call (`close()` or `cancel()`) and awaits the answer
   * (`await()`).
   *
   * {{{
   * JRagAnswerStream stream = rag.askStream("How long do refunds take?", new JRagStreamListener() {
   *     public void onSources(List<JRagSource> sources) { ui.showSources(sources); }
   *     public void onChunk(String text) { ui.append(text); }
   * }).get();
   * JRagAnswer answer = stream.await().get();
   * }}}
   *
   * What `ask` returns as a failed result at once - a `null` or blank question, a `null` listener, a pipeline built
   * without a chat client - is a failed result here too, and the listener hears nothing. A failure once the call has
   * started, of the embedding provider, the search or the model, reaches [[JRagStreamListener.onError]].
   */
  def askStream(question: String, listener: JRagStreamListener): LlmResult[JRagAnswerStream] =
    askingStream(question, None, java.util.List.of(), listener)

  /** Streams the answer to `question` as `askStream(question, listener)` does, from at most `topK` chunks, at least 1. */
  def askStream(question: String, topK: Int, listener: JRagStreamListener): LlmResult[JRagAnswerStream] =
    askingStream(question, Some(topK), java.util.List.of(), listener)

  /**
   * Streams the answer to `question`, a turn of a chat, as `askStream(question, listener)` does, with `history` sent
   * to the model as `ask(question, history)` sends it. A `null` history, a `null` message or a `SYSTEM` message in it
   * is a failed result of kind `VALIDATION`, and the listener hears nothing.
   */
  def askStream(
    question: String,
    history: java.util.List[JMessage],
    listener: JRagStreamListener
  ): LlmResult[JRagAnswerStream] =
    askingStream(question, None, history, listener)

  /** Streams the answer to `question` with `history`, as `askStream(question, history, listener)`, from `topK` chunks. */
  def askStream(
    question: String,
    topK: Int,
    history: java.util.List[JMessage],
    listener: JRagStreamListener
  ): LlmResult[JRagAnswerStream] =
    askingStream(question, Some(topK), history, listener)

  private def askingStream(
    question: String,
    topK: Option[Int],
    history: java.util.List[JMessage],
    listener: JRagStreamListener
  ): LlmResult[JRagAnswerStream] =
    RagBuilds.guarded("JRag.askStream") {
      for {
        q <- JRag.nonBlank("question", question)
        k <- JRag.topKOf(topK)
        h <- JRag.historyOf(history)
        l <- Option(listener).toRight(ValidationError.required("listener"))
        _ <- Either.cond(rag.config.llmClient.isDefined, (), JRag.NoChatClient)
      } yield new JRagAnswerStream(
        RagFacadeToken.INSTANCE,
        (onSources, onChunk) => rag.queryWithAnswerStreaming(q, k, history = h)(onSources, onChunk),
        l,
        JRagAnswerStream.CancelWaitMillis
      )
    }

  /**
   * The chunks that match `query` best, at most the builder's `topK`, best first, without asking a model: what `ask`
   * would answer from. Works with or without a chat client. A `null` or blank query is a failed result of kind
   * `VALIDATION`. An unmodifiable list.
   */
  def search(query: String): LlmResult[java.util.List[JRagSource]] = searching(query, None)

  /** The chunks that match `query` best, as `search(query)` returns them, at most `topK`, at least 1. */
  def search(query: String, topK: Int): LlmResult[java.util.List[JRagSource]] = searching(query, Some(topK))

  private def searching(query: String, topK: Option[Int]): LlmResult[java.util.List[JRagSource]] =
    RagBuilds.guarded("JRag.search") {
      for {
        q       <- JRag.nonBlank("query", query)
        k       <- JRag.topKOf(topK)
        results <- rag.query(q, k)
      } yield JRag.sources(results)
    }

  /**
   * Deletes the document `documentId` - every chunk indexed under it - from the store (#3021): the way to remove a
   * stale document from a persistent store. Deleting an id that is not indexed succeeds. A `null` or blank id is a
   * failed result of kind `VALIDATION`.
   */
  def delete(documentId: String): LlmResult[Void] =
    RagBuilds.guarded("JRag.delete") {
      JRag.nonBlank("documentId", documentId).flatMap(id => rag.deleteDocument(id)).map(_ => null: Void)
    }

  /** Deletes every document from the store (#3021). */
  def clear(): LlmResult[Void] =
    RagBuilds.guarded("JRag.clear")(rag.clear().map(_ => null: Void))

  /**
   * How many chunks the store holds, read from the store (#3021): unlike [[chunkCount]], it counts what an earlier
   * run of a persistent store indexed too.
   */
  def storedChunkCount(): LlmResult[java.lang.Long] =
    RagBuilds.guarded("JRag.storedChunkCount")(rag.stats.map(s => java.lang.Long.valueOf(s.vectorCount)))

  /**
   * How many documents this pipeline has indexed since it was built: a document ingested twice counts once. A store
   * reopened from a file starts at 0; [[storedChunkCount]] reads the store.
   */
  def documentCount: Int = rag.documentCount

  /**
   * How many chunks this pipeline has indexed since it was built: a document ingested again replaces its chunks. A
   * store reopened from a file starts at 0; [[storedChunkCount]] reads the store.
   */
  def chunkCount: Int = rag.chunkCount

  /**
   * Releases the store. The embedding and chat clients the pipeline was built with are not closed. Never throws, as
   * every other call here does not (#3021): a store that fails to close is left as it is.
   */
  override def close(): Unit = Safety.safely(rag.close()): Unit

  override def toString: String = s"JRag($documentCount documents, $chunkCount chunks)"
}

object JRag {

  /** A builder for a pipeline: give it an embedding client, and a chat client to `ask`, then `build()` it. */
  def builder(): JRagBuilder = JRagBuilder.EMPTY

  /** A store in memory, the default: fast, and lost when the pipeline is closed. */
  def inMemory(): JRagStore = JRagStore.inMemory()

  /**
   * A store in SQLite files that outlive the pipeline: the vectors in `file`, and the keyword index beside it, in
   * the same name with `.db` replaced by `-fts.db` (`docs.db` and `docs-fts.db`). A file that does not exist is
   * created. A `null` file makes `build()` a failed result of kind `VALIDATION`.
   */
  def sqlite(file: Path): JRagStore = JRagStore.sqlite(file)

  private val NoChatClient: ConfigurationError =
    ConfigurationError(
      "JRag.ask needs a chat client to answer with: build the pipeline with JRag.builder().llm(client). " +
        "search(query) works without one."
    )

  private def nonBlank(field: String, value: String): Result[String] =
    if (value == null) Left(ValidationError.required(field))
    else if (value.trim.isEmpty) Left(ValidationError.invalid(field, "must not be blank"))
    else Right(value)

  private def topKOf(topK: Option[Int]): Result[Option[Int]] =
    topK match {
      case Some(k) if k < 1 => Left(ValidationError.invalid("topK", s"must be at least 1, got $k"))
      case other            => Right(other)
    }

  /**
   * `history` as llm4s messages, copied first so a list another thread changes cannot make the check and the call
   * disagree. A `SYSTEM` message is refused here, as `RAG` refuses one, so the failure names the Java argument.
   */
  private[rag] def historyOf(history: java.util.List[JMessage]): Result[Seq[Message]] =
    if (history == null) Left(ValidationError.required("history"))
    else
      history.asScala.toVector.zipWithIndex.foldLeft[Result[Vector[Message]]](Right(Vector.empty)) {
        case (acc, (m, i)) => acc.flatMap(ms => messageOf(m, i).map(ms :+ _))
      }

  private def messageOf(message: JMessage, index: Int): Result[Message] =
    if (message == null) Left(ValidationError.invalid(s"history[$index]", "must not be null"))
    else
      message.role match {
        case JMessageRole.USER => Right(UserMessage(message.content))
        case JMessageRole.ASSISTANT =>
          message.toolCalls.asScala.toVector
            .foldLeft[Result[Vector[ToolCall]]](Right(Vector.empty)) { (acc, call) =>
              acc.flatMap(calls =>
                scala.util
                  .Try(ujson.read(call.argumentsJson))
                  .toOption
                  .toRight(ValidationError.invalid(s"history[$index]", s"tool call ${call.id} has invalid JSON"))
                  .map(args => calls :+ ToolCall(ToolCallId(call.id), call.name, args))
              )
            }
            .map(calls => AssistantMessage(text = Option(message.content).filter(_.nonEmpty), toolCalls = calls))
        case JMessageRole.TOOL => Right(ToolMessage(message.content, ToolCallId(message.toolCallId.orElse(""))))
        case JMessageRole.SYSTEM =>
          Left(
            ValidationError.invalid(
              s"history[$index]",
              "must not be a SYSTEM message: the pipeline sends its own system prompt (the builder's systemPrompt)"
            )
          )
      }

  /** `metadata` copied, so a map another thread changes cannot make the check and the chunks disagree. */
  private def metadataOf(metadata: java.util.Map[String, String]): Result[Map[String, String]] =
    if (metadata == null) Left(ValidationError.required("metadata"))
    else {
      val entries = metadata.entrySet.asScala.toVector.map(e => (e.getKey, e.getValue))
      entries
        .collectFirst {
          case (null, _) => ValidationError.invalid("metadata", "must not have a null key")
          case (k, null) => ValidationError.invalid(s"metadata[$k]", "must not be null")
        }
        .toLeft(entries.toMap)
    }

  private[rag] def sources(results: Seq[RAGSearchResult]): java.util.List[JRagSource] =
    java.util.List.copyOf(results.map(source).asJava)

  private def source(result: RAGSearchResult): JRagSource =
    new JRagSource(
      result.id,
      result.metadata.getOrElse("docId", ""),
      result.content,
      result.score,
      java.util.Map.copyOf(result.metadata.asJava)
    )

  private[rag] def answer(result: RAGAnswerResult): JRagAnswer =
    new JRagAnswer(
      Option(result.answer).getOrElse(""),
      result.question,
      sources(result.contexts),
      result.usage.map(FacadeInternals.tokenUsage).toJava
    )
}
