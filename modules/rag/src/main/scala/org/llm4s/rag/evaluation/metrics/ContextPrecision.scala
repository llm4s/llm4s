package org.llm4s.rag.evaluation.metrics

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.rag.evaluation._
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson

import scala.util.Try

/**
 * Context Precision metric: measures if relevant contexts are ranked at the top.
 *
 * Algorithm:
 * 1. For each retrieved context, determine if it's relevant to the question/ground_truth
 * 2. Calculate precision@k for each position where a relevant doc appears
 * 3. Score = Average Precision (AP) = sum of (precision@k * relevance@k) / total_relevant
 *
 * The intuition: if your retrieval system ranks relevant documents at the top,
 * you get a higher score. Documents ranked lower contribute less to the score.
 *
 * @param llmClient The LLM client for relevance assessment
 *
 * @example
 * {{{{
 * val metric = ContextPrecision(llmClient)
 * val sample = EvalSample(
 *   question = "What is the capital of France?",
 *   answer = "Paris is the capital of France.",
 *   contexts = Seq(
 *     "Paris is the capital and largest city of France.",  // relevant
 *     "France has beautiful countryside.",                  // less relevant
 *     "Paris has the Eiffel Tower."                         // relevant
 *   ),
 *   groundTruth = Some("The capital of France is Paris.")
 * )
 * val result = metric.evaluate(sample)
 * // High score if relevant contexts are at positions 1 and 2 vs scattered
 * }}}}
 */
class ContextPrecision(llmClient: LLMClient) extends RAGASMetric {

  override val name: String        = "context_precision"
  override val description: String = "Measures if relevant contexts are ranked at the top"

  override val requiredInputs: Set[RequiredInput] =
    Set(RequiredInput.Question, RequiredInput.Contexts, RequiredInput.GroundTruth)

  override def evaluate(sample: EvalSample): Result[MetricResult] =
    sample.groundTruth match {
      case None =>
        Left(EvaluationError.missingInput("ground_truth"))

      case Some(gt) if gt.trim.isEmpty =>
        Right(
          MetricResult(
            metricName = name,
            score = 0.0,
            details = Map("reason" -> "Empty ground truth cannot be used for relevance assessment")
          )
        )

      case Some(gt) =>
        if (sample.contexts.isEmpty || sample.contexts.forall(_.trim.isEmpty)) {
          return Right(
            MetricResult(
              metricName = name,
              score = 0.0,
              details = Map("reason" -> "No contexts to evaluate")
            )
          )
        }

        for {
          relevanceScores <- assessRelevance(sample.question, sample.contexts, gt)
          score = calculateAveragePrecision(relevanceScores)
        } yield MetricResult(
          metricName = name,
          score = math.max(0.0, math.min(1.0, score)),
          details = Map(
            "relevancePerPosition" -> relevanceScores,
            "relevantCount"        -> relevanceScores.count(_ == 1.0),
            "totalContexts"        -> relevanceScores.size
          )
        )
    }

  /**
   * Assess relevance of each context to the question/ground truth.
   * Returns a sequence of relevance scores (0.0 or 1.0) in the same order as contexts.
   */
  private def assessRelevance(
    question: String,
    contexts: Seq[String],
    groundTruth: String
  ): Result[Seq[Double]] = {
    val systemPrompt =
      """You are an expert at assessing document relevance.
        |Given a question, its ground truth answer, and a list of contexts,
        |determine which contexts are relevant for answering the question.
        |
        |A context is RELEVANT if it:
        |- Contains information that helps answer the question correctly
        |- Provides facts or details that align with the ground truth
        |- Would be useful for generating the correct answer
        |
        |A context is NOT RELEVANT if it:
        |- Contains unrelated information
        |- Would not help in answering the question
        |- Contains contradictory information
        |
        |Respond with ONLY a JSON array of objects with "index" (0-based) and "relevant" (boolean).
        |Example: [{"index": 0, "relevant": true}, {"index": 1, "relevant": false}]""".stripMargin

    val contextsFormatted = contexts.zipWithIndex
      .map { case (ctx, i) => s"[Context $i]:\n${JudgeValues.fence("context", ctx)}" }
      .mkString("\n\n")

    val userPrompt = s"""Question: $question

Ground Truth Answer: $groundTruth

Contexts to evaluate:
$contextsFormatted

For each context (0 to ${contexts.size - 1}), determine if it is relevant for answering the question.
Respond with ONLY a JSON array:"""

    val conversation = Conversation(
      Seq(
        SystemMessage(systemPrompt + "\n" + JudgeValues.FencedDataRule),
        UserMessage(userPrompt)
      )
    )

    val options = CompletionOptions(temperature = Some(0.0), maxTokens = Some(1000))

    for {
      completion <- llmClient.complete(conversation, options)
      relevances <- parseRelevances(completion.content, contexts.size)
    } yield relevances
  }

  /**
   * Calculate Average Precision from relevance scores.
   *
   * AP = (1/R) * sum_{k=1}^{n} (Precision@k * rel_k)
   *
   * where R = total relevant docs, rel_k = 1 if doc at position k is relevant
   */
  private def calculateAveragePrecision(relevances: Seq[Double]): Double = {
    val totalRelevant = relevances.count(_ > 0.5)
    if (totalRelevant == 0) return 0.0

    var relevantSoFar = 0
    var apSum         = 0.0

    relevances.zipWithIndex.foreach { case (rel, idx) =>
      if (rel > 0.5) {
        relevantSoFar += 1
        val precisionAtK = relevantSoFar.toDouble / (idx + 1)
        apSum += precisionAtK
      }
    }

    apSum / totalRelevant
  }

  /**
   * Parse relevance assessments from LLM response.
   */
  private def parseRelevances(response: String, expectedCount: Int): Result[Seq[Double]] =
    readArray(response)
      .flatMap { arr =>
        // each field read leniently (#3018): `"index": "0"` and `"relevant": "true"` are what they say; an element
        // with no index takes its position
        val read = arr.zipWithIndex.map { case (v, pos) =>
          val obj = v.objOpt.getOrElse(collection.mutable.LinkedHashMap.empty[String, ujson.Value])
          obj.get("index").flatMap(JudgeValues.int).getOrElse(pos) -> obj.get("relevant").exists(JudgeValues.bool)
        }
        val indices = read.map(_._1)
        // shifted only on unambiguous one-based evidence: no 0, every index in 1..n, and n itself, which a zero-based
        // reply cannot hold. A zero-based reply that leaves out context 0 is read as it is, the missing one falling back
        // to not relevant. Anything else out of range is a parse failure, not a silently wrong ranking
        val shift =
          if (
            indices.nonEmpty && !indices.contains(0) && indices.contains(expectedCount) &&
            indices.forall(i => i >= 1 && i <= expectedCount)
          ) 1
          else 0
        val shifted = read.map((i, r) => (i - shift, r))
        shifted.find((i, _) => i < 0 || i >= expectedCount) match {
          case Some((i, _)) =>
            Left(EvaluationError.parseError(s"relevance index ${i + shift} is outside 0..${expectedCount - 1}"))
          case None =>
            val relevanceMap = shifted.map((i, r) => i -> (if (r) 1.0 else 0.0)).toMap
            // Return relevances in order, defaulting to 0.0 for missing indices
            Right((0 until expectedCount).map(i => relevanceMap.getOrElse(i, 0.0)))
        }
      }
      .left
      .map(e => EvaluationError.parseError(s"Failed to parse relevance assessments: ${e.message}"))

  /**
   * The JSON array in a reply. The text is the model's: a document nested more than 512 levels deep is
   * refused before it is parsed, since a value that deep overflows the stack of whatever renders it,
   * an `InvalidData` message included (#1562).
   */
  private def readArray(response: String): Result[Seq[ujson.Value]] =
    Try(extractJsonArray(response)).toResult
      .flatMap(jsonStr => BoundedJson.read(jsonStr))
      .flatMap(json => Try(json.arr.toSeq).toResult)

  /**
   * Extract JSON array from potentially markdown-wrapped response.
   */
  private def extractJsonArray(response: String): String = {
    val trimmed = response.trim

    val withoutCodeBlock = if (trimmed.startsWith("```")) {
      val lines = trimmed.split("\n")
      val start = 1
      val end   = lines.lastIndexWhere(_.trim == "```")
      if (end > start) {
        lines.slice(start, end).mkString("\n")
      } else {
        trimmed.stripPrefix("```json").stripPrefix("```").stripSuffix("```")
      }
    } else {
      trimmed
    }

    val startIdx = withoutCodeBlock.indexOf('[')
    val endIdx   = withoutCodeBlock.lastIndexOf(']')

    if (startIdx >= 0 && endIdx > startIdx) {
      withoutCodeBlock.substring(startIdx, endIdx + 1)
    } else {
      withoutCodeBlock
    }
  }
}

object ContextPrecision {

  /**
   * Create a new ContextPrecision metric.
   */
  def apply(llmClient: LLMClient): ContextPrecision = new ContextPrecision(llmClient)
}
