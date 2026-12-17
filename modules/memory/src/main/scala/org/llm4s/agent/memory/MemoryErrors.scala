package org.llm4s.agent.memory

import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.util.Redaction

/** Turns an exception a memory store caught into the `ProcessingError` it returns (#4082). */
private[memory] object MemoryErrors {

  /**
   * `<what>: <the exception's message>`, or its class name when it has none (never `null`), with the exception kept as
   * the error's `cause` so its stack trace is not lost.
   */
  def failed(operation: String, what: String)(e: Throwable): ProcessingError =
    ProcessingError(operation, s"$what: ${LLMError.describeCause(e)}", Some(e))

  /** Like [[failed]], for an exception from an embedding service: its message can echo a key, so it is scrubbed. */
  def failedScrubbed(operation: String, what: String)(e: Throwable): ProcessingError =
    ProcessingError(operation, s"$what: ${Redaction.scrubKnown(LLMError.describeCause(e))}", Some(e))
}
