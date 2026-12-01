package org.llm4s.knowledgegraph.extraction

import org.llm4s.error.ProcessingError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  Completion,
  CompletionOptions,
  Conversation,
  FinishReason,
  ResponseFormat,
  UserMessage
}
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/**
 * The model call behind graph extraction (#2978): asks for JSON (`ResponseFormat.Json`, dropped by a provider that
 * cannot honour it), refuses a reply cut at the output limit, reads the reply with the tolerant [[GraphJsonParser]],
 * and asks once more when the reply is malformed. A provider error is returned unchanged.
 */
private[extraction] object ExtractionCall {
  private val logger = LoggerFactory.getLogger(getClass)

  /** Deterministic, and JSON where the provider supports a JSON mode. */
  val Options: CompletionOptions = CompletionOptions(temperature = Some(0.0)).withResponseFormat(ResponseFormat.Json)

  /** Why a reply cut at the output limit is refused, rather than parsed. */
  private[extraction] def truncated(errorCode: String): ProcessingError =
    ProcessingError(
      errorCode,
      "The model's reply was cut at its output limit, so the graph it held is incomplete; extract from shorter text " +
        "(ExtractionConfig.maxChunkChars) or allow the model more output tokens"
    )

  def graph(client: LLMClient, conversation: Conversation, errorCode: String): Result[ParsedGraph] =
    attempt(client, conversation, errorCode).flatMap {
      case Right(parsed) => Right(parsed)
      case Left((reply, error)) =>
        logger.warn(s"Extraction reply was malformed (${error.message}); asking the model once more")
        val retry =
          if (reply.trim.isEmpty) conversation
          else
            conversation.addMessages(
              Seq(
                AssistantMessage(reply),
                UserMessage(
                  s"Your reply could not be read as a knowledge graph: ${error.message}. Reply again with only the " +
                    """JSON object, {"nodes": [...], "edges": [...]}, and no other text."""
                )
              )
            )
        attempt(client, retry, errorCode).flatMap {
          case Right(parsed)       => Right(parsed)
          case Left((_, secondly)) => Left(secondly)
        }
    }

  /**
   * One call: a provider error or a truncated reply is the outer `Left`; a malformed reply is `Right(Left(reply,
   * error))`, which may be retried.
   */
  private def attempt(
    client: LLMClient,
    conversation: Conversation,
    errorCode: String
  ): Result[Either[(String, ProcessingError), ParsedGraph]] =
    client.complete(conversation, Options).flatMap { (completion: Completion) =>
      if (completion.finishReason == FinishReason.Length) Left(truncated(errorCode))
      else
        Right(GraphJsonParser.parseTolerant(completion.content, errorCode).left.map {
          case p: ProcessingError => (completion.content, p)
          case other              => (completion.content, ProcessingError(errorCode, other.message))
        })
    }
}
