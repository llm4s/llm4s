package org.llm4s.context

import org.llm4s.annotation.Experimental
import org.llm4s.error.ContextError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/**
 * Applies LLM-powered compression to `[HISTORY_SUMMARY]` digest messages.
 *
 * This is Step 3 in the 4-stage context management pipeline. It targets only the
 * structured digest messages produced by [[HistoryCompressor]] — it never touches
 * user messages, assistant messages, or tool outputs directly.
 *
 * ==When to Use==
 *
 * Use `LLMCompressor` (via [[ContextManager]] with `enableLLMCompression = true`) when:
 *  - The conversation is long-running and history digests have grown too large to fit
 *    within the remaining token budget after [[HistoryCompressor]] has run.
 *  - Preserving semantic fidelity in the digest is important — you cannot afford to
 *    simply truncate or drop structured information (IDs, decisions, error codes).
 *  - An extra LLM API call per compression event is acceptable (latency and cost).
 *
 * ==When NOT to Use==
 *
 * Prefer [[DeterministicCompressor]] or [[HistoryCompressor]] alone when:
 *  - Latency is critical (e.g., interactive chatbots where each round-trip matters).
 *  - Cost per token must be minimised — an extra inference call adds to compression cost.
 *  - The conversation fits within budget after deterministic steps; `ContextManager`
 *    skips this step automatically in that case.
 *
 * ==Cost==
 *
 * When the combined size of all `[HISTORY_SUMMARY]` messages exceeds the cap,
 * [[squeezeDigest]] makes one LLM API call per `[HISTORY_SUMMARY]` message (the cap
 * is a combined budget, not a per-message threshold). Budget for this accordingly.
 * The calls are made one digest after another and stop at the first that fails:
 * the squeeze then returns that error, and no call is made for the digests after it.
 *
 * ==Pipeline Position==
 *
 * {{{
 * Step 1: DeterministicCompressor — free, fast, tool-output focused
 * Step 2: HistoryCompressor       — free, fast, deterministic digest
 * Step 3: LLMCompressor           — 1 LLM call per digest, slower, high quality  ← this object
 * Step 4: TokenWindow.trimToBudget — free, last resort
 * }}}
 *
 * @see [[HistoryCompressor]] for digest generation that this compressor further shrinks
 * @see [[DeterministicCompressor]] for the cheaper alternative with no API calls
 * @see [[ContextManager]] for the orchestrator that chooses when to invoke each step
 */
@Experimental
object LLMCompressor {
  private val logger = LoggerFactory.getLogger(getClass)

  private val DigestCompressionPrompt = """Compress this history digest while preserving key structured information:
- Keep all IDs, URLs, status codes, error messages
- Preserve decision points and outcomes  
- Maintain tool usage patterns
- Compress descriptive text only
- Target 50% size reduction"""

  /**
   * Compresses `[HISTORY_SUMMARY]` digest messages using an LLM, leaving all other
   * message types (user, assistant, tool) completely untouched.
   *
   * If no digest messages are found, or if their combined token count already fits
   * within `capTokens`, the original messages are returned unchanged with no API call.
   *
   * @param messages     Full conversation message sequence (digests interleaved with others)
   * @param tokenCounter Token counter calibrated to the target model's tokenizer
   * @param llmClient    LLM client used to perform the compression inference call
   * @param capTokens    Maximum allowed tokens for all digest messages combined
   * @return             Compressed messages on success (a digest the model answers with a blank reply, or with one
   *                     that is not shorter in tokens, is kept as it is), or a [[org.llm4s.error.ContextError]] if
   *                     an LLM call fails, in which case no call is made for the digests after it
   */
  def squeezeDigest(
    messages: Seq[Message],
    tokenCounter: ConversationTokenCounter,
    llmClient: LLMClient,
    capTokens: Int
  ): Result[Seq[Message]] = {
    logger.info(s"Starting LLM digest squeeze with cap: $capTokens tokens")

    // Find [HISTORY_SUMMARY] messages first
    val digestMessages = messages.filter(HistorySummaryMarker.isDigest)

    if (digestMessages.isEmpty) {
      logger.debug("No [HISTORY_SUMMARY] messages found for digest compression")
      return Right(messages)
    }

    // Compare digest tokens to the digest cap
    val digestTokens = digestMessages.map(tokenCounter.countMessage).sum
    if (digestTokens <= capTokens) {
      logger.debug(s"Digest already within cap: $digestTokens <= $capTokens tokens")
      return Right(messages)
    }

    logger.info(s"Found ${digestMessages.length} [HISTORY_SUMMARY] messages to squeeze")

    for {
      compressedDigests <- compressDigestMessages(digestMessages, tokenCounter, llmClient)
      finalMessages     = reinsertDigests(messages, compressedDigests)
      finalDigestTokens = compressedDigests.map(tokenCounter.countMessage).sum
      _                 = logger.info(s"Digest squeeze complete: $digestTokens → $finalDigestTokens tokens")
    } yield finalMessages
  }

  // `compressedDigests` has one entry per digest in `messages`, in the same order (compressDigestMessages
  // maps each digest to exactly one replacement). Walking `messages` and substituting each digest in turn
  // keeps every other message at its original position, instead of moving every digest to the end.
  private def reinsertDigests(messages: Seq[Message], compressedDigests: Seq[Message]): Seq[Message] = {
    val replacements = compressedDigests.iterator
    messages.map(m => if (HistorySummaryMarker.isDigest(m)) replacements.next() else m)
  }

  // One call per digest, in order. Once a call fails the squeeze fails with it, so `flatMap` makes no call for the
  // digests after it: those calls would only be paid for and their results thrown away.
  private def compressDigestMessages(
    digestMessages: Seq[Message],
    tokenCounter: ConversationTokenCounter,
    llmClient: LLMClient
  ): Result[Seq[Message]] =
    digestMessages.foldLeft[Result[Seq[Message]]](Right(Seq.empty)) { (compressed, digest) =>
      compressed.flatMap(acc => compressSingleDigest(digest, tokenCounter, llmClient).map(acc :+ _))
    }

  private def compressSingleDigest(
    digestMessage: Message,
    tokenCounter: ConversationTokenCounter,
    llmClient: LLMClient
  ): Result[Message] = {
    val digestContent = HistorySummaryMarker.unwrap(digestMessage.content)

    val compressionConversation = Conversation(
      Seq(
        SystemMessage(DigestCompressionPrompt),
        UserMessage(digestContent)
      )
    )

    logger.debug("Sending digest to LLM for compression")

    llmClient
      .complete(compressionConversation)
      .left
      .map { error =>
        logger.error(s"Digest compression failed: ${error.message}")
        ContextError.llmCompressionFailed("digest", s"LLM call failed: ${error.message}")
      }
      .map { completion =>
        val compressed = completion.message.content
        // a blank reply (a length cut-off, a content filter, a reasoning model with no final text) compresses
        // nothing: the digest is kept, so the history it records is not replaced by an empty block
        if (compressed.trim.isEmpty) {
          logger.warn("Digest compression returned a blank reply; keeping the digest as it is")
          digestMessage
        } else {
          // a digest is always a SystemMessage (HistorySummaryMarker.isDigest), so its replacement is one too
          val replacement = SystemMessage(HistorySummaryMarker.wrap(compressed))
          // a reply that restates or expands the digest compresses nothing: the digest is kept, so the step that
          // exists to shrink the history never grows it
          val digestTokens = tokenCounter.countMessage(digestMessage)
          val replyTokens  = tokenCounter.countMessage(replacement)
          if (replyTokens >= digestTokens) {
            logger.warn(
              s"Digest compression returned a reply of $replyTokens tokens for a digest of $digestTokens; keeping the digest as it is"
            )
            digestMessage
          } else replacement
        }
      }
  }

}
