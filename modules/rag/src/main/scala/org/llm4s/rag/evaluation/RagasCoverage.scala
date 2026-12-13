package org.llm4s.rag.evaluation

import org.llm4s.error.ValidationError
import org.llm4s.rag.evaluation.metrics.{
  AnswerRelevancy,
  ContextPrecision,
  ContextRecall,
  FactAttribution,
  Faithfulness
}
import org.llm4s.types.Result

/**
 * The rule of slice (f): a RAGAS result is a score only when every unit it covers was judged, exactly once
 * (docs/design/llm4s-eval.md, "Choices made in slice (f)"). Each check reads the details its metric reports.
 *
 * | Metric           | Unit                    | Judged when                                                          |
 * |------------------|-------------------------|----------------------------------------------------------------------|
 * | Faithfulness     | a claim of the answer   | one `claimVerifications` row names it (`claims` lists the units)     |
 * | ContextRecall    | a fact of the reference | one `factAttributions` row names it (`facts`), its source in range   |
 * | ContextPrecision | a retrieved context     | its index is in `judgedIndices` once                                 |
 * | AnswerRelevancy  | a generated question    | it is one of `requestedQuestions` distinct ones, with one finite     |
 * |                  |                         | similarity, its embedding as long as the question's, none empty      |
 *
 * A row names its unit by text where the reply gives it (compared stripped, whitespace collapsed, lowercased), else by
 * position (the metrics fill a nameless row with the unit at its position). Duplicates, extras, missing units, an
 * index out of range and a value that is not finite are each an error. A context metric on no context (the pipeline
 * retrieved nothing) keeps its 0: there is no unit to judge (#3017). Any other metric gets the generic checks only:
 * not `partial`, and no count of units of 0.
 */
private[evaluation] object RagasCoverage {

  def check(metric: RAGASMetric, sample: EvalSample, result: MetricResult): Result[MetricResult] = {
    val d = result.details
    def refuse(why: String): Result[MetricResult] =
      Left(ValidationError(metric.name, s"not scored: not every unit was judged once: $why"))
    val noContext = sample.contexts.isEmpty
    val problem: Option[String] = metric match {
      case _: Faithfulness | _: ContextRecall | _: ContextPrecision if noContext =>
        Option.when(result.score != 0.0)(s"no context was retrieved, but the score is ${result.score}")
      case _: Faithfulness     => faithfulness(d)
      case _: ContextRecall    => recall(d, sample.contexts.size)
      case _: ContextPrecision => precision(d, sample.contexts.size)
      case _: AnswerRelevancy  => relevancy(d)
      case _                   => generic(d)
    }
    problem.fold[Result[MetricResult]](Right(result))(refuse)
  }

  private def count(d: Map[String, Any], key: String): Option[Long] = d.get(key).collect {
    case i: Int  => i.toLong
    case l: Long => l
  }

  private def strings(d: Map[String, Any], key: String): Option[Seq[String]] = d.get(key).collect {
    case s: Seq[?] if s.forall(_.isInstanceOf[String]) => s.map(_.asInstanceOf[String])
  }

  private def generic(d: Map[String, Any]): Option[String] =
    if (d.get("partial").contains(true)) {
      val unjudged = count(d, "unverifiedClaims").fold("some")(_.toString)
      val total    = count(d, "totalClaims").fold("its")(_.toString)
      Some(s"the result is partial: $unjudged of $total units were not judged")
    } else
      Seq("totalClaims", "totalFacts", "numQuestions", "totalContexts")
        .find(k => count(d, k).contains(0L))
        .map(k => s"the judge gave no unit to score ($k is 0)")

  /** Whether `named` names each of `units` exactly once; `None` when it does. */
  private def once(kind: String, units: Seq[String], named: Seq[String]): Option[String] = {
    val u = units.map(RagEvalSupport.identity)
    val n = named.map(RagEvalSupport.identity)
    if (u.isEmpty) Some(s"no $kind to judge")
    else if (u.distinct.size != u.size) Some(s"a $kind was extracted twice")
    else {
      val missing = u.filterNot(n.contains)
      val extra   = n.filterNot(u.contains).distinct
      val twice   = n.diff(n.distinct).distinct
      Seq(
        Option.when(missing.nonEmpty)(s"${missing.size} of ${u.size} ${kind}s not judged"),
        Option.when(extra.nonEmpty)(s"${extra.size} judged ${kind}s that are not among them"),
        Option.when(twice.nonEmpty)(s"${twice.size} ${kind}s judged more than once")
      ).flatten.reduceOption((a, b) => s"$a; $b")
    }
  }

  private def faithfulness(d: Map[String, Any]): Option[String] =
    generic(d).orElse {
      (strings(d, "claims"), d.get("claimVerifications")) match {
        case (Some(claims), Some(rows: Seq[?])) =>
          once("claim", claims, rows.collect { case v: ClaimVerification => v.claim })
            .orElse(Option.when(rows.exists(!_.isInstanceOf[ClaimVerification]))("a row that is not a verification"))
        case _ => Some("the result does not list its claims and their verifications")
      }
    }

  private def recall(d: Map[String, Any], contexts: Int): Option[String] =
    generic(d).orElse {
      (strings(d, "facts"), d.get("factAttributions")) match {
        case (Some(facts), Some(rows: Seq[?])) =>
          val attributions = rows.collect { case a: FactAttribution => a }
          once("fact", facts, attributions.map(_.fact))
            .orElse(Option.when(attributions.size != rows.size)("a row that is not an attribution"))
            .orElse(
              attributions
                .flatMap(_.sourceContext)
                .find(s => s < 1 || s > contexts)
                .map(s => s"a fact attributed to context $s, outside 1..$contexts")
            )
        case _ => Some("the result does not list its facts and their attributions")
      }
    }

  private def precision(d: Map[String, Any], contexts: Int): Option[String] =
    d.get("judgedIndices") match {
      case Some(indices: Seq[?]) if indices.forall(_.isInstanceOf[Int]) =>
        val judged  = indices.map(_.asInstanceOf[Int])
        val outside = judged.filter(i => i < 0 || i >= contexts).distinct
        val missing = (0 until contexts).filterNot(judged.contains)
        val twice   = judged.diff(judged.distinct).distinct
        Seq(
          Option.when(outside.nonEmpty)(s"indices outside 0..${contexts - 1}: ${outside.mkString(", ")}"),
          Option.when(missing.nonEmpty)(s"${missing.size} of $contexts contexts not judged"),
          Option.when(twice.nonEmpty)(s"contexts judged more than once: ${twice.mkString(", ")}")
        ).flatten.reduceOption((a, b) => s"$a; $b")
      case _ => Some("the result does not list the context indices it judged")
    }

  private def relevancy(d: Map[String, Any]): Option[String] =
    (
      strings(d, "generatedQuestions"),
      count(d, "requestedQuestions"),
      d.get("similarities"),
      d.get("embeddingDimensions")
    ) match {
      case (Some(questions), Some(requested), Some(sims: Seq[?]), Some(dims: Seq[?])) =>
        val similarities = sims.collect { case x: Double => x }
        val lengths      = dims.collect { case x: Int => x }
        val unique       = questions.map(RagEvalSupport.identity).distinct.size
        Seq(
          Option.when(questions.size.toLong != requested)(
            s"${questions.size} questions generated, $requested asked for"
          ),
          Option.when(questions.exists(RagEvalSupport.blank))("a blank question generated"),
          Option.when(unique != questions.size)(s"${questions.size - unique} questions generated twice"),
          Option.when(similarities.size != sims.size || similarities.size != questions.size)(
            s"${sims.size} similarities for ${questions.size} questions"
          ),
          Option.when(similarities.exists(s => s.isNaN || s.isInfinite))(
            "a similarity that is not finite (an empty, zero or non-finite embedding)"
          ),
          Option.when(lengths.size != dims.size || lengths.size != questions.size + 1)(
            s"${dims.size} embeddings for the question and ${questions.size} questions"
          ),
          Option.when(lengths.distinct.size > 1 || lengths.contains(0))(
            s"embeddings of different or no length: ${lengths.mkString(", ")}"
          )
        ).flatten.reduceOption((a, b) => s"$a; $b")
      case _ => Some("the result does not list its questions, similarities and embeddings")
    }
}
