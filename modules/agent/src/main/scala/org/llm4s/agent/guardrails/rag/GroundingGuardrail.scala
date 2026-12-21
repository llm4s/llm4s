package org.llm4s.agent.guardrails.rag

import org.llm4s.annotation.Experimental
import org.llm4s.agent.graph.middleware.ModelContext
import org.llm4s.agent.guardrails.{ GuardrailAction, JudgeFence }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.util.Locale

import org.llm4s.util.Margin.margin
import org.llm4s.util.Redaction

/**
 * Result of a grounding evaluation.
 *
 * @param score Overall grounding score (0.0 to 1.0)
 * @param isGrounded Whether the response passes the threshold
 * @param ungroundedClaims Claims that weren't supported by context (if any)
 * @param explanation Brief explanation of the evaluation
 */
final private[guardrails] case class GroundingResult(
  score: Double,
  isGrounded: Boolean,
  ungroundedClaims: Seq[String],
  explanation: String
)

/**
 * LLM-based grounding guardrail for RAG validation.
 *
 * GroundingGuardrail uses an LLM to evaluate whether a response is factually
 * grounded in the retrieved context. This is critical for RAG applications
 * to prevent hallucination and ensure answer quality.
 *
 * **Evaluation process:**
 * 1. Each claim in the response is checked against the retrieved chunks
 * 2. Claims are classified as: supported, not supported, or contradicted
 * 3. An overall grounding score is computed
 * 4. Response passes if score >= threshold; in strict mode it must also have no ungrounded claim
 *
 * **Scoring:**
 * - 1.0: All claims are fully supported by the context
 * - 0.5-0.9: Most claims supported, some unverifiable
 * - 0.0-0.4: Many claims not supported or contradicted
 *
 * Example usage:
 * {{{
 * val guardrail = GroundingGuardrail(llmClient, threshold = 0.8)
 *
 * // Use in RAG pipeline
 * val context = RAGContext(
 *   query = "What causes climate change?",
 *   retrievedChunks = Seq(
 *     "Greenhouse gases trap heat in the atmosphere...",
 *     "Human activities release CO2 and methane..."
 *   )
 * )
 *
 * guardrail.validateWithContext(response, context)
 * }}}
 *
 * @param llmClient The LLM client for evaluation
 * @param threshold Minimum grounding score to pass (default: 0.7)
 * @param onFail Action to take when grounding fails (default: Block)
 * @param strictMode If true, the score must reach the threshold and ANY ungrounded claim fails, and a judge's
 *   reply that names neither a claim nor NONE is unreadable. If false, uses the score threshold alone.
 */
@Experimental
class GroundingGuardrail(
  val llmClient: LLMClient,
  val threshold: Double = 0.7,
  val onFail: GuardrailAction = GuardrailAction.Block,
  val strictMode: Boolean = false
) extends RAGGuardrail {

  private val logger = LoggerFactory.getLogger(getClass)

  val name: String = "GroundingGuardrail"

  override val description: Option[String] = Some(
    s"LLM-based grounding validation (threshold: $threshold, strict: $strictMode)"
  )

  /**
   * Validate output against RAG context for factual grounding.
   */
  override def validateWithContext(output: String, context: RAGContext): Result[String] =
    checked(output, context, llmClient)

  /** As `validateWithContext(output, context)`, the judge called through `hook.accounted(llmClient)`, so its call is counted. */
  override def validateWithContext(output: String, context: RAGContext, hook: ModelContext): Result[String] =
    checked(output, context, hook.accounted(llmClient))

  private def checked(output: String, context: RAGContext, client: LLMClient): Result[String] =
    if (context.retrievedChunks.isEmpty) {
      // No context to ground against - pass through with warning
      onFail match {
        case GuardrailAction.Warn =>
          logger.warn(s"$name: no retrieved chunks to ground against - passing through in warn mode")
          Right(output)
        // Fix cannot ground an answer, so it blocks, as it does on a low score (#3234)
        case GuardrailAction.Block | GuardrailAction.Fix =>
          Left(
            ValidationError.invalid(
              "grounding",
              "Cannot validate grounding: no retrieved chunks provided"
            )
          )
      }
    } else {
      evaluateGrounding(output, context, client).flatMap { result =>
        if (result.isGrounded) {
          Right(output)
        } else {
          handleFailure(output, result)
        }
      }
    }

  /**
   * Standard validate without context - falls back to pass-through.
   *
   * For full grounding validation, use `validateWithContext`.
   */
  override def validate(value: String): Result[String] =
    Right(value) // Cannot ground without context

  /**
   * Handle grounding failure based on configured action.
   */
  private def handleFailure(output: String, result: GroundingResult): Result[String] =
    onFail match {
      case GuardrailAction.Block =>
        val claims = if (result.ungroundedClaims.nonEmpty) {
          s" Ungrounded claims: ${result.ungroundedClaims.mkString("; ")}"
        } else ""
        Left(
          ValidationError.invalid(
            "grounding",
            s"Response not sufficiently grounded in context. " +
              s"Score: ${"%.2f".formatLocal(Locale.ROOT, result.score)} (threshold: ${"%.2f"
                  .formatLocal(Locale.ROOT, threshold)}).${claims}"
          )
        )

      case GuardrailAction.Warn =>
        // The score, the threshold and how many claims - not the claims, which quote the response
        logger.warn(
          s"$name: response not sufficiently grounded (score ${"%.2f".formatLocal(Locale.ROOT, result.score)}, " +
            s"threshold ${"%.2f".formatLocal(Locale.ROOT, threshold)}, strict mode: $strictMode, " +
            s"${result.ungroundedClaims.size} ungrounded claim(s)) - passing through in warn mode"
        )
        Right(output)

      case GuardrailAction.Fix =>
        // For grounding, we can't automatically fix - fall back to block
        Left(
          ValidationError.invalid(
            "grounding",
            s"Response not sufficiently grounded. Cannot auto-fix grounding issues. " +
              s"Score: ${"%.2f".formatLocal(Locale.ROOT, result.score)}"
          )
        )
    }

  /**
   * Evaluate the grounding of a response against context.
   */
  private def evaluateGrounding(output: String, context: RAGContext, client: LLMClient): Result[GroundingResult] = {
    val fence        = JudgeFence.around(output +: context.query +: context.retrievedChunks)
    val systemPrompt = buildSystemPrompt() + "\n\n" + fence.notice
    val userPrompt   = buildUserPrompt(output, context, fence)

    val conversation = Conversation(
      Seq(
        SystemMessage(systemPrompt),
        UserMessage(userPrompt)
      )
    )

    val options = CompletionOptions(
      temperature = Some(0.0), // Deterministic evaluation
      maxTokens = Some(500)    // Room for explanation and ungrounded claims
    )

    for {
      completion <- client.complete(conversation, options)
      result     <- parseGroundingResult(completion.message.content)
    } yield result
  }

  private def buildSystemPrompt(): String =
    """You are a grounding evaluation assistant. Your task is to determine whether
      |a response is factually grounded in the provided context.
      |
      |You MUST respond in this exact format:
      |SCORE: [number between 0.0 and 1.0]
      |GROUNDED: [YES or NO]
      |UNGROUNDED_CLAIMS: [comma-separated list of claims not supported by context, or NONE]
      |EXPLANATION: [brief explanation]
      |
      |Scoring guidelines:
      |- 1.0: Every factual claim is directly supported by the context
      |- 0.7-0.9: Most claims supported, minor details unverifiable
      |- 0.4-0.6: Some claims supported, others not in context
      |- 0.0-0.3: Many claims contradict or are not in context
      |
      |Only evaluate factual claims. Ignore:
      |- General transitional phrases
      |- Stylistic differences
      |- Paraphrasing that preserves meaning""".stripMargin

  private def buildUserPrompt(output: String, context: RAGContext, fence: JudgeFence): String = {
    val chunksFormatted = context.retrievedChunks.zipWithIndex
      .map { case (chunk, i) =>
        s"[Chunk ${i + 1}]\n${fence.wrap(chunk)}"
      }
      .mkString("\n\n")

    margin"""Original Query:
       |${fence.wrap(context.query)}
       |
       |Retrieved Context:
       |$chunksFormatted
       |
       |Response to evaluate:
       |${fence.wrap(output)}
       |
       |Evaluate if this response is grounded in the provided context."""
  }

  /**
   * Parse the structured grounding result from LLM response.
   */
  private def parseGroundingResult(response: String): Result[GroundingResult] = {
    val lines = response.split("\n").map(_.trim).filter(_.nonEmpty).toSeq

    val groundedOpt = lines.find(_.startsWith("GROUNDED:")).map { line =>
      line.stripPrefix("GROUNDED:").trim.toUpperCase(Locale.ROOT).startsWith("YES")
    }

    // The claims on the UNGROUNDED_CLAIMS line, and those written as a list on the lines after it. `claimsRead` is
    // whether the reply said either way: NONE, or at least one claim.
    val claimsAt = lines.indexWhere(_.startsWith("UNGROUNDED_CLAIMS:"))
    val inline   = if (claimsAt < 0) "" else lines(claimsAt).stripPrefix("UNGROUNDED_CLAIMS:").trim
    val saysNone = inline.toUpperCase(Locale.ROOT) == "NONE"
    val listed =
      if (claimsAt < 0) Seq.empty
      else lines.drop(claimsAt + 1).map(GroundingGuardrail.listItem).takeWhile(_.isDefined).flatten.filter(_.nonEmpty)
    val ungroundedClaims =
      (if (saysNone) Seq.empty else inline.split(",").map(_.trim).filter(_.nonEmpty).toSeq) ++ listed
    val claimsRead = saysNone || ungroundedClaims.nonEmpty

    val explanation = lines
      .find(_.startsWith("EXPLANATION:"))
      .map(line => line.stripPrefix("EXPLANATION:").trim)
      .getOrElse("No explanation provided")

    // The score is read as LLMGuardrail reads one (#3234): a number from 0 to 1, never clamped, and a reply without a
    // readable SCORE and GROUNDED line is a Left, never a pass.
    JudgeScores.required(lines, "SCORE:", "grounding_parse", response).flatMap { score =>
      groundedOpt match {
        // Strict mode passes nothing on a reply cut off before its claims, or written without them
        case Some(_) if strictMode && !claimsRead =>
          Left(
            ValidationError.invalid(
              "grounding_parse",
              "Could not parse grounding evaluation from LLM response (strict mode needs an UNGROUNDED_CLAIMS " +
                s"line that says NONE or lists the claims): ${Redaction.safeBody(response, 200)}"
            )
          )
        case Some(grounded) =>
          // The score must reach the threshold in either mode; strict mode also fails on ANY ungrounded claim
          val finalGrounded =
            JudgeScores.reaches(score, threshold) && (!strictMode || (grounded && ungroundedClaims.isEmpty))
          Right(
            GroundingResult(
              score = score,
              isGrounded = finalGrounded,
              ungroundedClaims = ungroundedClaims,
              explanation = explanation
            )
          )
        case None =>
          Left(
            ValidationError.invalid(
              "grounding_parse",
              s"Could not parse grounding evaluation from LLM response (no GROUNDED line): ${Redaction.safeBody(response, 200)}"
            )
          )
      }
    }
  }

}

@Experimental
object GroundingGuardrail {

  private val ListItem = """^(?:[-*\u2022]|\d+[.)])\s*(.*)$""".r

  /** The text of a list's line (`- claim`, `* claim`, a bullet, `1. claim` or `1) claim`), or `None` for any other. */
  private def listItem(line: String): Option[String] = ListItem.findFirstMatchIn(line).map(_.group(1).trim)

  /**
   * Create a grounding guardrail with default settings.
   */
  def apply(llmClient: LLMClient): GroundingGuardrail =
    new GroundingGuardrail(llmClient)

  /**
   * Create a grounding guardrail with custom threshold.
   *
   * @param llmClient The LLM client for evaluation
   * @param threshold Minimum score to pass (0.0 to 1.0)
   */
  def apply(llmClient: LLMClient, threshold: Double): GroundingGuardrail =
    new GroundingGuardrail(llmClient, threshold = threshold)

  /**
   * Create a grounding guardrail with custom settings.
   */
  def apply(
    llmClient: LLMClient,
    threshold: Double,
    onFail: GuardrailAction
  ): GroundingGuardrail =
    new GroundingGuardrail(llmClient, threshold = threshold, onFail = onFail)

  /**
   * Preset: Strict mode - any ungrounded claim fails, and so does a score below 0.9.
   *
   * Use for high-stakes applications where accuracy is critical.
   */
  def strict(llmClient: LLMClient): GroundingGuardrail =
    new GroundingGuardrail(
      llmClient,
      threshold = 0.9,
      strictMode = true,
      onFail = GuardrailAction.Block
    )

  /**
   * Preset: Balanced mode - good default for most applications.
   *
   * Allows some unverifiable claims if overall grounding is strong.
   */
  def balanced(llmClient: LLMClient): GroundingGuardrail =
    new GroundingGuardrail(
      llmClient,
      threshold = 0.7,
      strictMode = false,
      onFail = GuardrailAction.Block
    )

  /**
   * Preset: Lenient mode - only fails on clearly ungrounded responses.
   *
   * Use when some creative interpretation is acceptable.
   */
  def lenient(llmClient: LLMClient): GroundingGuardrail =
    new GroundingGuardrail(
      llmClient,
      threshold = 0.5,
      strictMode = false,
      onFail = GuardrailAction.Block
    )

  /**
   * Preset: Monitoring mode - warns but doesn't block.
   *
   * Use for measuring grounding quality without affecting user experience.
   */
  def monitoring(llmClient: LLMClient): GroundingGuardrail =
    new GroundingGuardrail(
      llmClient,
      threshold = 0.7,
      strictMode = false,
      onFail = GuardrailAction.Warn
    )
}
