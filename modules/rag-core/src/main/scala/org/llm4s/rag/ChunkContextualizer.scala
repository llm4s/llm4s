package org.llm4s.rag

import org.llm4s.annotation.Experimental
import org.llm4s.chunking.DocumentChunk
import org.llm4s.error.{ ConfigurationError, ProcessingError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, UserMessage }
import org.llm4s.types.Result

/**
 * Contextual retrieval (#4674): before a chunk is embedded and indexed, a short context places it in its document, so
 * a chunk that says "revenue grew 3%" is found by a question that names the company and the quarter, which only the
 * document around it says.
 *
 * The context is embedded and keyword-indexed with the chunk, and kept in its metadata under [[ChunkContextualizer.ContextKey]].
 * A search result's `content` is still the chunk as the document has it.
 */
@Experimental
trait ChunkContextualizer {

  /**
   * One context for each of `chunks`, in order: what places that chunk in `document`, the text they were cut from. An
   * empty context leaves its chunk as it is. A `Left` fails the ingest of the document, and nothing of it is stored.
   */
  def contextualize(document: String, chunks: Seq[DocumentChunk]): Result[Seq[String]]
}

@Experimental
object ChunkContextualizer {

  /** The metadata key a chunk's context is kept under. */
  val ContextKey: String = "chunkContext"

  /** The most of the document [[llm]] sends by default: about 25,000 tokens of English. */
  val DefaultMaxDocumentChars: Int = 100000

  /** The fewest characters [[llm]] accepts as `maxDocumentChars`. */
  val MinDocumentChars: Int = 1000

  /** What [[llm]] asks the model, the document following it. */
  val DefaultInstructions: String =
    "You are given a document, and then one chunk of it. Write one or two short sentences that place the chunk within " +
      "the document: what it is about, and the names, dates and terms it refers to but does not repeat. The " +
      "sentences are used to find the chunk in a search. Answer with the sentences only."

  /**
   * A context written by `client` for each chunk: one call per chunk. The document comes first, in the system message,
   * and is the same for every chunk of it, so a provider's prompt cache (`options.withPromptCache`) can serve it after
   * the first call.
   *
   * A document longer than `maxDocumentChars` is cut to that many characters around the chunk, by its offsets, or
   * from its start when the chunk has none. A `ValidationError` when `maxDocumentChars` is below
   * [[MinDocumentChars]].
   */
  def llm(
    client: LLMClient,
    options: CompletionOptions = CompletionOptions(),
    maxDocumentChars: Int = DefaultMaxDocumentChars,
    instructions: String = DefaultInstructions
  ): Result[ChunkContextualizer] =
    if (maxDocumentChars < MinDocumentChars)
      Left(
        ValidationError(
          "maxDocumentChars",
          s"must be at least $MinDocumentChars, got $maxDocumentChars"
        )
      )
    else Right(new Llm(client, options, maxDocumentChars, instructions))

  final private class Llm(
    client: LLMClient,
    options: CompletionOptions,
    maxDocumentChars: Int,
    instructions: String
  ) extends ChunkContextualizer {

    def contextualize(document: String, chunks: Seq[DocumentChunk]): Result[Seq[String]] =
      Result.traverse(chunks.toList) { chunk =>
        val conversation = Conversation(
          Seq(
            SystemMessage(s"$instructions\n\n<document>\n${window(document, chunk, maxDocumentChars)}\n</document>"),
            UserMessage(s"<chunk>\n${chunk.content}\n</chunk>")
          )
        )
        client.complete(conversation, options).map(_.content.trim)
      }
  }

  /**
   * At most `max` characters of `document`: all of it when it fits, else a window centred on the chunk's span, or the
   * start when the chunk has no offsets.
   */
  private[rag] def window(document: String, chunk: DocumentChunk, max: Int): String =
    if (document.length <= max) document
    else {
      val centre = (chunk.metadata.startOffset, chunk.metadata.endOffset) match {
        case (Some(start), Some(end)) => (start + end) / 2
        case _                        => max / 2
      }
      val from = math.min(math.max(0, centre - max / 2), document.length - max)
      document.substring(from, from + max)
    }

  /** A `ConfigurationError` for a contextualizer on a pipeline with a search index, whose ingest does not run it. */
  private[rag] def checked(config: RAGConfig): Result[Unit] =
    if (config.chunkContextualizer.isDefined && config.searchIndex.isDefined)
      Left(
        ConfigurationError(
          "A chunk contextualizer is not available on a RAG built with .withSearchIndex: ingestWithPermissions does " +
            "not run it yet (#4674)."
        )
      )
    else Right(())

  /**
   * A context for each of `chunks`: none without a contextualizer, else what it returns, trimmed. A `ProcessingError`
   * when it returns another number of contexts than there are chunks.
   */
  private[rag] def contexts(
    contextualizer: Option[ChunkContextualizer],
    document: String,
    chunks: Seq[DocumentChunk]
  ): Result[Seq[String]] =
    contextualizer match {
      case None                      => Right(chunks.map(_ => ""))
      case Some(_) if chunks.isEmpty => Right(Seq.empty)
      case Some(c) =>
        c.contextualize(document, chunks).flatMap { found =>
          if (found.size == chunks.size) Right(found.map(_.trim))
          else
            Left(
              ProcessingError(
                "chunkContext",
                s"the contextualizer returned ${found.size} contexts for ${chunks.size} chunks"
              )
            )
        }
    }

  /** `content` as it is embedded and keyword-indexed: its context first, when it has one. */
  private[rag] def contextualized(context: String, content: String): String =
    if (context.isEmpty) content else s"$context\n\n$content"

  /** `content` as stored for the keyword index, without the context `metadata` holds. */
  private[rag] def withoutContext(content: String, metadata: Map[String, String]): String =
    metadata.get(ContextKey).filter(_.nonEmpty) match {
      case Some(context) if content.startsWith(s"$context\n\n") => content.drop(context.length + 2)
      case _                                                    => content
    }
}
