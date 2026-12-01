package org.llm4s.knowledgegraph.extraction

import org.llm4s.knowledgegraph.PromptFence
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, FinishReason, SystemMessage, UserMessage }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/**
 * Resolves coreferences within a document before knowledge graph extraction.
 *
 * Uses an LLM to replace pronouns and indirect references (e.g., "he", "the company",
 * "its founder") with explicit entity names. This pre-processing step reduces duplicate
 * nodes that would otherwise be created when the extractor encounters unresolved references.
 *
 * @example
 * {{{
 * val resolver = new CoreferenceResolver(llmClient)
 * val resolved = resolver.resolve("Alice works at Acme. She is the CEO.")
 * // resolved: Right("Alice works at Acme. Alice is the CEO.")
 * }}}
 *
 * @param llmClient The LLM client to use for coreference resolution
 */
class CoreferenceResolver(llmClient: LLMClient) {
  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Resolves coreferences in the given text by replacing pronouns and indirect
   * references with their explicit referents.
   *
   * The rewrite must echo the whole text, so it is checked (#2978): when the reply was cut at the output limit, is
   * empty, or its length is far from the text's (under 70% of it, or over twice it plus 200 characters, as a refusal or
   * a summary would be), the original text is returned, with a WARN line, and extraction runs on that. A provider error
   * is returned unchanged, so a caller can tell a rate limit from a failure.
   *
   * @param text The text to resolve coreferences in
   * @return The resolved text with pronouns replaced, the original text when the rewrite cannot be trusted, or the
   *         provider's error
   */
  def resolve(text: String): Result[String] =
    if (text.trim.isEmpty) Right(text)
    else {
      val conversation = Conversation(
        messages = List(
          SystemMessage(SYSTEM_PROMPT),
          UserMessage(buildUserPrompt(text))
        )
      )
      llmClient.complete(conversation, CompletionOptions(temperature = Some(0.0))).map { completion =>
        val rewrite = PromptFence.unescape(completion.content.trim, text)
        CoreferenceResolver.distrust(text, rewrite, completion.finishReason) match {
          case Some(why) =>
            logger.warn(s"Coreference rewrite not used ($why); extracting from the original text")
            text
          case None => rewrite
        }
      }
    }

  private def buildUserPrompt(text: String): String =
    // The document is fenced after the instructions, so its text cannot pose as one (#2982)
    PromptFence.render(
      """Rewrite the text in the block below, replacing all pronouns and indirect references with the explicit entity names they refer to.

Keep the meaning and structure identical. Only replace references — do not add, remove, or rephrase other content.

If the text contains no pronouns or indirect references, return it unchanged. Return only the rewritten text, without the block's tags.""",
      Seq("Text:" -> text)
    )

  private val SYSTEM_PROMPT: String =
    """You are a coreference resolution assistant. Your task is to replace pronouns and indirect references in text with the explicit entity names they refer to. Return only the rewritten text with no additional commentary."""
}

private[extraction] object CoreferenceResolver {

  /** Why a rewrite of `original` is not used, if it is not. */
  def distrust(original: String, rewrite: String, finishReason: FinishReason): Option[String] = {
    val expected = original.trim.length
    if (finishReason == FinishReason.Length) Some("the reply was cut at the output limit")
    else if (rewrite.isEmpty) Some("the reply was empty")
    else if (rewrite.length < expected * 0.7)
      Some(s"the reply is ${rewrite.length} characters for a $expected-character text")
    else if (rewrite.length > expected * 2 + 200)
      Some(s"the reply is ${rewrite.length} characters for a $expected-character text")
    else None
  }
}
