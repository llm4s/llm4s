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
 * The rule of slice (f): a RAGAS result is a score only when the metric read one verdict on every unit it covers
 * (docs/design/llm4s-eval.md, "Choices made in slice (f)"). Units are positional, as the metrics read them: row `i` of
 * a reply is unit `i`, and the text a row echoes is display only. Each check reads the details its metric reports.
 *
 * | Metric           | Unit                         | Scored when                                                     |
 * |------------------|------------------------------|-----------------------------------------------------------------|
 * | Faithfulness     | a claim (`claims`), by place | not `partial`; each batch's reply has one row per claim of the  |
 * |                  |                              | batch (`rowsPerBatch` = `batchSizes`); every row's `supported`  |
 * |                  |                              | is a readable verdict (`readableVerdicts`)                      |
 * | ContextRecall    | a fact (`facts`), by place   | one `factAttributions` row per fact; every `covered` readable;  |
 * |                  |                              | a covered fact's `source`, when given, in 1..contexts           |
 * | ContextPrecision | a context, by its index      | the indices read (`judgedIndices`) cover 0..contexts-1 once;   |
 * |                  |                              | every row an object with a readable `relevant`                  |
 * | AnswerRelevancy  | a generated question         | `requestedQuestions` of them; one finite similarity each; every |
 * |                  |                              | embedding (`embeddingDimensions`) of one non-zero length        |
 *
 * A readable verdict is a JSON boolean, `"true"`/`"yes"`/`"y"`/`"1"` or `"false"`/`"no"`/`"n"`/`"0"`, or 1 or 0
 * (`JudgeValues.verdict`); the metrics read anything else, a missing one included, as false. A context metric on no
 * context (the pipeline retrieved nothing) keeps its 0: there is no unit to judge (#3017). Any other metric gets the
 * generic checks only: not `partial`, and no count of units of 0.
 *
 * Not caught, because it is how the metrics read a reply: a row about the wrong unit at the right place, and a
 * ContextPrecision row whose index is under another key (read as its position).
 */
private[evaluation] object RagasCoverage {

  def check(metric: RAGASMetric, sample: EvalSample, result: MetricResult): Result[MetricResult] = {
    val d = result.details
    def refuse(why: String): Result[MetricResult] =
      Left(ValidationError(metric.name, s"not scored: not every unit has one verdict: $why"))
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

  private def seqOf[A](d: Map[String, Any], key: String)(pick: PartialFunction[Any, A]): Option[Seq[A]] =
    d.get(key).collect { case s: Seq[?] if s.forall(pick.isDefinedAt) => s.map(pick) }

  private def ints(d: Map[String, Any], key: String)         = seqOf(d, key) { case i: Int => i }
  private def flags(d: Map[String, Any], key: String)        = seqOf(d, key) { case b: Boolean => b }
  private def strings(d: Map[String, Any], key: String)      = seqOf(d, key) { case s: String => s }
  private def attributions(d: Map[String, Any], key: String) = seqOf(d, key) { case a: FactAttribution => a }

  private def first(problems: Option[String]*): Option[String] = problems.flatten.headOption

  private def generic(d: Map[String, Any]): Option[String] =
    if (d.get("partial").contains(true)) {
      val unjudged = count(d, "unverifiedClaims").fold("some")(_.toString)
      val total    = count(d, "totalClaims").fold("its")(_.toString)
      Some(s"the result is partial: $unjudged of $total units were not judged")
    } else
      Seq("totalClaims", "totalFacts", "numQuestions", "totalContexts")
        .find(k => count(d, k).contains(0L))
        .map(k => s"the judge gave no unit to score ($k is 0)")

  private def unreadable(kind: String, units: Int, readable: Seq[Boolean]): Option[String] = {
    val n = readable.count(!_)
    Option.when(n > 0)(s"$n of $units ${kind}s have no readable verdict (missing, or neither true nor false)")
  }

  private def faithfulness(d: Map[String, Any]): Option[String] =
    generic(d).orElse {
      (strings(d, "claims"), ints(d, "batchSizes"), ints(d, "rowsPerBatch"), flags(d, "readableVerdicts")) match {
        case (Some(claims), Some(sizes), Some(rows), Some(readable)) =>
          first(
            Option.when(rows != sizes)(
              s"the replies held ${rows.mkString(", ")} rows for batches of ${sizes.mkString(", ")} claims"
            ),
            Option.when(readable.size != claims.size)(s"${readable.size} verdicts read for ${claims.size} claims"),
            unreadable("claim", claims.size, readable)
          )
        case _ => Some("the result does not report its claims, batches and verdicts")
      }
    }

  private def recall(d: Map[String, Any], contexts: Int): Option[String] =
    generic(d).orElse {
      (strings(d, "facts"), attributions(d, "factAttributions"), flags(d, "readableVerdicts")) match {
        case (Some(facts), Some(rows), Some(readable)) =>
          first(
            Option.when(rows.size != facts.size)(s"${rows.size} attributions for ${facts.size} facts"),
            Option.when(readable.size != rows.size)(s"${readable.size} verdicts read for ${rows.size} attributions"),
            unreadable("fact", facts.size, readable),
            // the prompt numbers the contexts from 1 and asks for "context number or null": a covered fact's source
            // outside 1..n names no context; an uncovered fact's source is not read
            rows
              .filter(_.covered)
              .flatMap(_.sourceContext)
              .find(s => s < 1 || s > contexts)
              .map(s => s"a covered fact attributed to context $s, outside 1..$contexts")
          )
        case _ => Some("the result does not report its facts, attributions and verdicts")
      }
    }

  private def precision(d: Map[String, Any], contexts: Int): Option[String] =
    (ints(d, "judgedIndices"), flags(d, "readableVerdicts")) match {
      case (Some(judged), Some(readable)) =>
        val outside = judged.filter(i => i < 0 || i >= contexts).distinct
        val missing = (0 until contexts).filterNot(judged.contains)
        val twice   = judged.diff(judged.distinct).distinct
        first(
          Option.when(outside.nonEmpty)(s"indices outside 0..${contexts - 1}: ${outside.mkString(", ")}"),
          Option.when(missing.nonEmpty)(s"${missing.size} of $contexts contexts not judged"),
          Option.when(twice.nonEmpty)(s"contexts judged more than once: ${twice.mkString(", ")}"),
          Option.when(readable.size != judged.size)(s"${readable.size} verdicts read for ${judged.size} rows"),
          unreadable("context", contexts, readable)
        )
      case _ => Some("the result does not report the context indices and verdicts it read")
    }

  private def relevancy(d: Map[String, Any]): Option[String] =
    (
      strings(d, "generatedQuestions"),
      count(d, "requestedQuestions"),
      d.get("similarities"),
      ints(d, "embeddingDimensions")
    ) match {
      case (Some(questions), Some(requested), Some(sims: Seq[?]), Some(lengths)) =>
        val similarities = sims.collect { case x: Double => x }
        first(
          Option
            .when(questions.size.toLong != requested)(s"${questions.size} questions generated, $requested asked for"),
          Option.when(similarities.size != sims.size || similarities.size != questions.size)(
            s"${sims.size} similarities for ${questions.size} questions"
          ),
          Option.when(similarities.exists(s => s.isNaN || s.isInfinite))(
            "a similarity that is not finite (an empty, zero or non-finite embedding)"
          ),
          Option.when(lengths.size != questions.size + 1)(
            s"${lengths.size} embeddings for the question and ${questions.size} questions"
          ),
          Option.when(lengths.distinct.size > 1 || lengths.contains(0))(
            s"embeddings of different or no length: ${lengths.mkString(", ")}"
          )
        )
      case _ => Some("the result does not report its questions, similarities and embeddings")
    }
}
