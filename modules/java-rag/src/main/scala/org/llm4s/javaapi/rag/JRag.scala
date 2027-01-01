package org.llm4s.javaapi.rag

import org.llm4s.error.{ ConfigurationError, Safety, ValidationError }
import org.llm4s.javaapi.{ FacadeInternals, JMessage, LlmResult }
import org.llm4s.llmconnect.model.Message
import org.llm4s.rag.{ RAG, RAGAnswerResult, RAGQueryOptions, RAGSearchResult }
import org.llm4s.rag.loader.{ DirectoryLoader, DocumentLoader, FileLoader, SyncStats }
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter

import java.nio.file.{ Files, Path }
import javax.sql.DataSource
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
 * at once is not supported. `close()` releases the store - the SQLite connections, the PostgreSQL pool the pipeline
 * opened, or the memory of an in-memory store - and not the clients or the `DataSource` it was built with, which stay
 * the caller's to close.
 */
final class JRag private[rag] (token: RagFacadeToken, rag: RAG, resources: Option[AutoCloseable] = None)
    extends AutoCloseable {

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
   * the chunks found, and the model asked to answer from them alone. The answer lists those chunks as its sources.
   * When no chunk is found - nothing is indexed - the model is not asked (#3022): the answer says nothing relevant was
   * found, with no sources and no usage.
   *
   * A pipeline built without a chat client (`llm`) returns a failed result of kind `CONFIGURATION`; a `null` or blank
   * question one of kind `VALIDATION`. A failure of the embedding provider or the model has the kind of that failure.
   */
  def ask(question: String): LlmResult[JRagAnswer] =
    asking(question, Right(RAGQueryOptions.default), java.util.List.of())

  /** Answers `question` as `ask(question)` does, from at most `topK` chunks, at least 1, instead of the builder's. */
  def ask(question: String, topK: Int): LlmResult[JRagAnswer] =
    asking(question, JRag.topKOptions(topK), java.util.List.of())

  /**
   * Answers `question` as `ask(question)` does, from the chunks `options` lets through (#3022): those its filter
   * matches and its minimum score admits, at most its `topK`. When none is left the model is not asked: the answer is
   * `options`' no-context answer, with no sources. A `null` options is a failed result of kind `VALIDATION`.
   */
  def ask(question: String, options: JRagQueryOptions): LlmResult[JRagAnswer] =
    asking(question, JRag.queryOptionsOf(options), java.util.List.of())

  /** Answers `question`, a turn of a chat, as `ask(question, history)` does, with `options` as `ask(question, options)`. */
  def ask(question: String, options: JRagQueryOptions, history: java.util.List[JMessage]): LlmResult[JRagAnswer] =
    asking(question, JRag.queryOptionsOf(options), history)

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
    asking(question, Right(RAGQueryOptions.default), history)

  /** Answers `question` with `history` as `ask(question, history)` does, from at most `topK` chunks, at least 1. */
  def ask(question: String, topK: Int, history: java.util.List[JMessage]): LlmResult[JRagAnswer] =
    asking(question, JRag.topKOptions(topK), history)

  private def asking(
    question: String,
    options: => Result[RAGQueryOptions],
    history: java.util.List[JMessage]
  ): LlmResult[JRagAnswer] =
    RagBuilds.guarded("JRag.ask") {
      for {
        q      <- JRag.nonBlank("question", question)
        o      <- options
        h      <- JRag.historyOf(history)
        _      <- Either.cond(rag.config.llmClient.isDefined, (), JRag.NoChatClient)
        answer <- rag.queryWithAnswer(q, o, rag.config.completionOptions, h)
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
    askingStream(question, Right(RAGQueryOptions.default), java.util.List.of(), listener)

  /** Streams the answer to `question` as `askStream(question, listener)` does, from at most `topK` chunks, at least 1. */
  def askStream(question: String, topK: Int, listener: JRagStreamListener): LlmResult[JRagAnswerStream] =
    askingStream(question, JRag.topKOptions(topK), java.util.List.of(), listener)

  /**
   * Streams the answer to `question` as `askStream(question, listener)` does, from the chunks `options` lets through
   * (#3022). When none is left the model is not asked: the listener hears no sources, then the no-context answer as
   * one chunk.
   */
  def askStream(
    question: String,
    options: JRagQueryOptions,
    listener: JRagStreamListener
  ): LlmResult[JRagAnswerStream] =
    askingStream(question, JRag.queryOptionsOf(options), java.util.List.of(), listener)

  /** Streams the answer to `question` with `history`, as `askStream(question, history, listener)`, with `options`. */
  def askStream(
    question: String,
    options: JRagQueryOptions,
    history: java.util.List[JMessage],
    listener: JRagStreamListener
  ): LlmResult[JRagAnswerStream] =
    askingStream(question, JRag.queryOptionsOf(options), history, listener)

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
    askingStream(question, Right(RAGQueryOptions.default), history, listener)

  /** Streams the answer to `question` with `history`, as `askStream(question, history, listener)`, from `topK` chunks. */
  def askStream(
    question: String,
    topK: Int,
    history: java.util.List[JMessage],
    listener: JRagStreamListener
  ): LlmResult[JRagAnswerStream] =
    askingStream(question, JRag.topKOptions(topK), history, listener)

  private def askingStream(
    question: String,
    options: => Result[RAGQueryOptions],
    history: java.util.List[JMessage],
    listener: JRagStreamListener
  ): LlmResult[JRagAnswerStream] =
    RagBuilds.guarded("JRag.askStream") {
      for {
        q <- JRag.nonBlank("question", question)
        o <- options
        h <- JRag.historyOf(history)
        l <- Option(listener).toRight(ValidationError.required("listener"))
        _ <- Either.cond(rag.config.llmClient.isDefined, (), JRag.NoChatClient)
      } yield new JRagAnswerStream(
        RagFacadeToken.INSTANCE,
        (onSources, onChunk) => rag.queryWithAnswerStreaming(q, o, rag.config.completionOptions, h)(onSources, onChunk),
        l,
        JRagAnswerStream.CancelWaitMillis
      )
    }

  /**
   * The chunks that match `query` best, at most the builder's `topK`, best first, without asking a model: what `ask`
   * would answer from. Works with or without a chat client. A `null` or blank query is a failed result of kind
   * `VALIDATION`. An unmodifiable list.
   */
  def search(query: String): LlmResult[java.util.List[JRagSource]] = searching(query, Right(RAGQueryOptions.default))

  /** The chunks that match `query` best, as `search(query)` returns them, at most `topK`, at least 1. */
  def search(query: String, topK: Int): LlmResult[java.util.List[JRagSource]] =
    searching(query, JRag.topKOptions(topK))

  /**
   * The chunks that match `query` best, as `search(query)` returns them, that `options` lets through (#3022): those
   * its filter matches and its minimum score admits, at most its `topK`; possibly none. A `null` options, or one out
   * of range, is a failed result of kind `VALIDATION`.
   */
  def search(query: String, options: JRagQueryOptions): LlmResult[java.util.List[JRagSource]] =
    searching(query, JRag.queryOptionsOf(options))

  private def searching(query: String, options: => Result[RAGQueryOptions]): LlmResult[java.util.List[JRagSource]] =
    RagBuilds.guarded("JRag.search") {
      for {
        q       <- JRag.nonBlank("query", query)
        o       <- options
        results <- rag.query(q, o)
      } yield JRag.sources(results)
    }

  /**
   * Brings the store up to date with a file, or every file of a directory and its subdirectories (#3021): a file
   * not yet indexed is ingested, one whose content changed since it was last synced is ingested again, one unchanged
   * is left as it is - not embedded again - and a document an earlier sync of the same path indexed that is no longer
   * there is deleted. Ids are absolute paths, as for `ingest(path)`. Returns what it did; a file that could not be
   * read is listed in its failures and keeps what was indexed before.
   *
   * A SQLite store remembers what each sync indexed in a third file beside its two (`docs-registry.db` for
   * `docs.db`), and a PostgreSQL store in a third table, so a sync after a restart changes only what changed. An
   * in-memory store starts empty, so its first sync ingests everything. The same as `sync(path, "default")`: syncing
   * two directories into one store needs a `sourceId` each, or each deletes what the other indexed. A `null` path or
   * one that does not exist is a failed result of kind `VALIDATION`.
   */
  def sync(path: Path): LlmResult[JRagSyncStats] = syncing(path, None)

  /**
   * Syncs `path` as `sync(path)` does, as the source `sourceId` among several: it deletes only the documents an
   * earlier sync of `sourceId` indexed, so syncing two directories into one store, each under its own `sourceId`,
   * never deletes the other's. Use the same `sourceId` for the same source on every run. A `null` or blank
   * `sourceId` is a failed result of kind `VALIDATION`.
   */
  def sync(path: Path, sourceId: String): LlmResult[JRagSyncStats] =
    syncing(path, Some(sourceId))

  private def syncing(path: Path, sourceId: Option[String]): LlmResult[JRagSyncStats] =
    RagBuilds.guarded("JRag.sync") {
      for {
        file <- Option(path).toRight(ValidationError.required("path"))
        _ <-
          if (Files.exists(file)) Right(())
          else Left(ValidationError.invalid("path", s"$file does not exist"))
        source <- sourceId.fold[Result[Option[String]]](Right(None))(id => JRag.nonBlank("sourceId", id).map(Some(_)))
        loader = JRag.loaderFor(file)
        stats <- source.fold(rag.sync(loader))(id => rag.sync(loader, id))
      } yield JRag.syncStats(stats)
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
   * How many documents the store holds, read from the store (#3022): a store reopened from a file counts what an
   * earlier pipeline indexed, and a document ingested twice counts once. A store that cannot be read counts 0;
   * [[storedChunkCount]] returns a failed result instead.
   */
  def documentCount: Int = rag.documentCount

  /**
   * How many chunks the store holds, read from the store (#3022): a document ingested again replaces its chunks. A
   * store that cannot be read counts 0.
   */
  def chunkCount: Int = rag.chunkCount

  /**
   * Releases the store. The embedding and chat clients the pipeline was built with are not closed. Never throws, as
   * every other call here does not (#3021): a store that fails to close is left as it is.
   */
  override def close(): Unit = {
    Safety.safely(rag.close()): Unit
    resources.foreach(r => Safety.safely(r.close()): Unit)
  }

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

  /**
   * A store in a PostgreSQL database with the pgvector extension, which several processes can share (#4501). `table`
   * names its three tables: the vectors in `table`, the keyword index in `<table>_keyword`, and what `sync` has indexed
   * in `<table>_registry`. Tables that do not exist are created. The pipeline opens a connection pool of up to 20
   * connections and closes it with `close()`; to use the pool the application already has, pass its `DataSource`.
   *
   * `table` is letters, digits and underscores, and does not start with a digit. A `null` argument or a `table` that is
   * not such a name makes `build()` a failed result of kind `VALIDATION`; so does an empty `jdbcUrl`. A database that
   * cannot be reached makes it a failed result too.
   *
   * @param jdbcUrl such as `jdbc:postgresql://localhost:5432/mydb`
   * @param password the user's password; empty if the server asks for none
   */
  def postgres(jdbcUrl: String, user: String, password: String, table: String): JRagStore =
    JRagStore.postgres(jdbcUrl, user, password, table)

  /**
   * A store in a PostgreSQL database, as the other `postgres` is, over a connection pool the application owns, such
   * as Spring Boot's `DataSource` bean (#4501). `close()` leaves the pool open. Its connections need auto-commit on,
   * as they have by default: with it off, `build()` is a failed result of kind `CONFIGURATION`.
   */
  def postgres(dataSource: DataSource, table: String): JRagStore = JRagStore.postgres(dataSource, table)

  private val NoChatClient: ConfigurationError =
    ConfigurationError(
      "JRag.ask needs a chat client to answer with: build the pipeline with JRag.builder().llm(client). " +
        "search(query) works without one."
    )

  private def nonBlank(field: String, value: String): Result[String] =
    if (value == null) Left(ValidationError.required(field))
    else if (value.trim.isEmpty) Left(ValidationError.invalid(field, "must not be blank"))
    else Right(value)

  private def topKOf(topK: Int): Result[Int] =
    if (topK < 1) Left(ValidationError.invalid("topK", s"must be at least 1, got $topK")) else Right(topK)

  private def topKOptions(topK: Int): Result[RAGQueryOptions] =
    topKOf(topK).map(k => RAGQueryOptions.default.withTopK(k))

  /** `options` as `llm4s-rag`'s, its values checked here, so each failure names the Java option. */
  private[rag] def queryOptionsOf(options: JRagQueryOptions): Result[RAGQueryOptions] =
    for {
      o      <- Option(options).toRight(ValidationError.required("options"))
      k      <- Option(o.topK).fold[Result[Option[Int]]](Right(None))(k => topKOf(k.intValue).map(Some(_)))
      filter <- Option(o.filter).fold[Result[Option[MetadataFilter]]](Right(None))(f => filterOf(f).map(Some(_)))
    } yield {
      val base = RAGQueryOptions.default
        .withTopK(k)
        .withFilter(filter)
        .withMinScore(Option(o.minScore).map(_.doubleValue))
      Option(o.noContextAnswer).fold(base)(base.withNoContextAnswer)
    }

  private def filterOf(filter: JRagFilter): Result[MetadataFilter] = {
    def key: Result[String] = Option(filter.key).toRight(ValidationError.invalid("filter", s"has a null key: $filter"))
    def value: Result[String] =
      Option(filter.value).toRight(ValidationError.invalid("filter", s"has a null value: $filter"))
    def side(f: JRagFilter): Result[MetadataFilter] =
      Option(f).toRight(ValidationError.invalid("filter", "combines a null filter")).flatMap(filterOf)
    filter.kind match {
      case JRagFilter.Kind.EQUALS   => key.flatMap(k => value.map(MetadataFilter.Equals(k, _)))
      case JRagFilter.Kind.CONTAINS => key.flatMap(k => value.map(MetadataFilter.Contains(k, _)))
      case JRagFilter.Kind.HAS_KEY  => key.map(MetadataFilter.HasKey(_))
      case JRagFilter.Kind.IN =>
        for {
          k <- key
          values <- Option(filter.values)
            .filterNot(_.contains(null))
            .toRight(ValidationError.invalid("filter", s"has null values: $filter"))
        } yield MetadataFilter.In(k, values.asScala.toSet)
      case JRagFilter.Kind.AND => side(filter.left).flatMap(l => side(filter.right).map(MetadataFilter.And(l, _)))
      case JRagFilter.Kind.OR  => side(filter.left).flatMap(l => side(filter.right).map(MetadataFilter.Or(l, _)))
      case JRagFilter.Kind.NOT => side(filter.left).map(MetadataFilter.Not(_))
    }
  }

  /** A file is read with `FileLoader`, a directory recursively with `DirectoryLoader`, as `RAG.ingestPath` reads them. */
  private def loaderFor(file: Path): DocumentLoader =
    if (Files.isDirectory(file)) DirectoryLoader(file.toFile) else FileLoader(file.toFile.getPath, Map.empty)

  private def syncStats(stats: SyncStats): JRagSyncStats =
    new JRagSyncStats(
      stats.added,
      stats.updated,
      stats.deleted,
      stats.unchanged,
      java.util.List.copyOf(
        stats.failures
          .map(f => new JRagSyncFailure(f.documentId.orNull, new org.llm4s.javaapi.LlmException(f.error)))
          .asJava
      )
    )

  /**
   * `history` as llm4s messages ([[FacadeInternals.history]]). A `SYSTEM` message is refused here, as `RAG` refuses
   * one, so the failure names the Java argument.
   */
  private[rag] def historyOf(history: java.util.List[JMessage]): Result[Seq[Message]] =
    FacadeInternals.history(
      history,
      "must not be a SYSTEM message: the pipeline sends its own system prompt (the builder's systemPrompt)"
    )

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
