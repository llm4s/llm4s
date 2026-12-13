package org.llm4s.samples.rag

import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, SystemMessage, UserMessage }
import org.llm4s.rag.evaluation.{ EvalSample, MetricResult }
import org.llm4s.rag.evaluation.metrics.{ ContextPrecision, Faithfulness }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * Score two RAG answers with RAGAS Faithfulness and Context Precision, without a model or an API key.
 *
 * The judge is a [[ScriptedClient]] that returns the replies a model would give, so the scores are the same on every
 * run. For real scores, pass an `LLMClient` for your provider to the same two metrics.
 *
 * The second sample scores lower on both:
 *  - Faithfulness is the share of the answer's claims that the contexts support. One of its two claims (the
 *    population of Paris) is in none of them, so it scores 0.5.
 *  - Context Precision is the average precision of the ranking: at each position holding a relevant context, the
 *    share of relevant contexts up to there. Its only relevant context is ranked third, so it scores 1/3, where the
 *    first sample, with the relevant context first, scores 1.0.
 *
 * {{{
 * sbt "samples/runMain org.llm4s.samples.rag.OfflineRAGASExample"
 * }}}
 */
object OfflineRAGASExample {

  private val Question    = "What is the capital of France?"
  private val GroundTruth = "The capital of France is Paris."

  private val Capital = "Paris is the capital and largest city of France."
  private val Cuisine = "French cuisine is known for its bread, cheese and wine."
  private val Alps    = "The Alps run along the south-east border of France."

  private val CapitalClaim    = "Paris is the capital of France"
  private val PopulationClaim = "Paris has a population of 10 million"

  private[rag] val faithful: EvalSample = EvalSample(
    question = Question,
    answer = "Paris is the capital of France.",
    contexts = Seq(Capital, Cuisine, Alps),
    groundTruth = Some(GroundTruth)
  )

  private[rag] val unsupported: EvalSample = EvalSample(
    question = Question,
    answer = "Paris is the capital of France and has a population of 10 million.",
    contexts = Seq(Cuisine, Alps, Capital),
    groundTruth = Some(GroundTruth)
  )

  private def verification(claim: String, supported: Boolean): ujson.Obj =
    ujson.Obj("claim" -> claim, "supported" -> supported, "evidence" -> (if supported then Capital else ujson.Null))

  private def relevance(flags: Boolean*): ujson.Arr =
    ujson.Arr.from(flags.zipWithIndex.map((relevant, index) => ujson.Obj("index" -> index, "relevant" -> relevant)))

  /**
   * The scripted judge. Each metric describes its task in the system message and puts the sample in the user message,
   * so the reply is chosen from those two.
   */
  private[rag] def judge(): ScriptedClient = new ScriptedClient((conversation, _) => Right(reply(conversation)))

  private def reply(conversation: Conversation): AssistantMessage = {
    val task = conversation.messages.collect { case m: SystemMessage => m.content }.mkString
    val data = conversation.messages.collect { case m: UserMessage => m.content }.mkString

    // Only the second answer, and so only its claim list, mentions a population.
    val hasPopulation = data.contains("population")

    val json =
      if task.contains("factual claims from the given text") then
        ujson.Arr.from(CapitalClaim +: Option.when(hasPopulation)(PopulationClaim).toSeq)
      else if task.contains("verifying factual claims") then
        ujson.Arr.from(
          verification(CapitalClaim, supported = true) +:
            Option.when(hasPopulation)(verification(PopulationClaim, supported = false)).toSeq
        )
      // Context Precision: the relevance list follows the order the contexts were retrieved in.
      else if data.indexOf(Capital) < data.indexOf(Cuisine) then relevance(true, false, false)
      else relevance(false, false, true)

    AssistantMessage(json.render())
  }

  /** Faithfulness and Context Precision of each sample, in that order, as judged by `client`. */
  private[rag] def evaluate(client: ScriptedClient): Seq[(String, Result[MetricResult])] = {
    val metrics = Seq(Faithfulness(client), ContextPrecision(client))
    for {
      (label, sample) <- Seq("Faithful answer" -> faithful, "Unsupported claim" -> unsupported)
      metric          <- metrics
    } yield label -> metric.evaluate(sample)
  }

  def main(args: Array[String]): Unit =
    evaluate(judge()).foreach {
      case (label, Right(result)) =>
        println(f"$label: ${result.metricName} = ${result.score}%.2f")
        result.details.toSeq.sortBy(_._1).foreach((key, value) => println(s"  $key: $value"))
      case (label, Left(error)) => println(s"$label: ${error.formatted}")
    }
}
