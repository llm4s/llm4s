package org.llm4s.rag.evaluation

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.Example
import org.llm4s.eval.{ CaseContext, JudgeRecord, Score, Scorer, ScorerFingerprint, ScorerKind }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

/**
 * A RAGAS metric (`Faithfulness`, `AnswerRelevancy`, `ContextPrecision`, `ContextRecall`, or one of your own) as an
 * `llm4s-eval` scorer of a [[RagOutput]] (docs/design/llm4s-eval.md, "RAG metrics"). The case's input is the
 * question, its reference output the ground truth, and the output the answer and its contexts; the metric's
 * `MetricResult` becomes the [[org.llm4s.eval.Score Score]]'s value, with no pass flag, and its details (plus
 * `"metric"`, the metric's own name) the score's details.
 *
 * '''A metric that fails is a scoring error, never a zero and never a pass''' (#3017). An error is counted under the
 * metric's `errors` and left out of its mean. Each of these is one:
 *  - the metric's `Left`: a judge or embedding call that failed, a reply it could not read, a metric that does not
 *    apply (`NOT_APPLICABLE`, such as Faithfulness on an answer that makes no claim), a timeout;
 *  - an exception the metric throws, a score outside [0, 1] or `NaN` included (`MetricResult` refuses one);
 *  - a case the metric cannot read, refused before any call: an empty or blank question or answer (where
 *    Faithfulness would score a blank answer 1.0; blank counts Unicode spaces), `null` or blank contexts, and, for a
 *    metric that needs ground truth (`ContextPrecision`, `ContextRecall`), a case with no reference or a blank one
 *    (where `ContextPrecision` would score 0.0);
 *  - a result in which the metric did not read one verdict on every unit it covers. A RAGAS result is a score only
 *    then. Units are read by place, as the metrics read them; a row's echoed text is not compared:
 *
 * | Metric           | Unit                          | Scored when                                              |
 * |------------------|-------------------------------|----------------------------------------------------------|
 * | Faithfulness     | a claim (`claims`)            | not `partial`; one row per claim (no batch short or long)|
 * |                  |                               | `supported` a readable verdict                           |
 * | ContextRecall    | a fact (`facts`)              | one row per fact; every `covered` readable; a covered    |
 * |                  |                               | fact's whole-number `source` in 1..contexts              |
 * | ContextPrecision | a context, by the index read  | indices cover every context once; every row an object    |
 * |                  |                               | with a readable `relevant`                               |
 * | AnswerRelevancy  | a generated question          | `requestedQuestions` of them; one finite similarity      |
 * |                  |                               | each; all embeddings of one non-zero length              |
 *
 * A readable verdict is a JSON boolean, `"true"`/`"yes"`/`"y"`/`"1"`, `"false"`/`"no"`/`"n"`/`"0"`, or 1 or 0; the
 * metrics score anything else, a missing one included, as false. A metric of your own gets only the generic checks
 * (`partial`, a unit count of 0). Faithfulness, ContextPrecision and ContextRecall on no retrieved context keep their 0
 * with no call (#3017). Not caught, as it is the metrics' own reading: a row about the wrong unit at the right place,
 * and a ContextPrecision row whose index is under another key (read as its position).
 *
 * An interrupt (the case's timeout) is a `CancelledError`, with the thread's interrupt flag set again, also when the
 * metric had returned a partial result.
 *
 * '''A judge, always.''' The fingerprint names a judge in both forms (model [[UnspecifiedJudge]] without one), so
 * `Regression` refuses a baseline holding one of its errors. That includes a case refused before any call, such as a
 * case with no reference under `ContextPrecision` or `ContextRecall`, since a record keeps an error's message, not
 * its kind: a dataset mixing cases with and without ground truth never makes a baseline under those two metrics.
 * Score such a dataset in two runs, the cases with ground truth under the context metrics and the rest without them.
 *
 * '''Metering.''' The metric's judge and embedding calls go through the clients it was built with. Build it over
 * `Eval.meter(client, meter)` (and, for `AnswerRelevancy`, an `EmbeddingClient` over `Eval.meter(provider, meter)`)
 * and pass the meter as `EvalOptions.meter`: the run's limits then count every RAGAS call. The case meter does not see
 * them.
 *
 * '''Names.''' `ragas.` and the metric's name, lowercased, every character outside `[a-z0-9_.-]` replaced by `_`
 * (`ragas.faithfulness`). The fingerprint's version is `1-` and the first 8 hex digits of the sha-256 of the metric's
 * class, name and required inputs, so another metric under a colliding name is a new fingerprint. A metric of your own
 * defined as an anonymous class has a generated class name, which can change between compilations and make a
 * baseline incomparable: define it as a named class. Scores are not kept in the output cache.
 */
@Experimental
object RagasScorer {

  /** The judge model a scorer made without one names: the fingerprint still carries a judge (see `apply`). */
  val UnspecifiedJudge: ModelName = ModelName("unspecified")

  /**
   * The metric as a scorer. Its fingerprint names a judge, model [[UnspecifiedJudge]], as every RAGAS metric calls an
   * LLM: a regression check then treats its errors as judge errors, which a baseline may not hold. Prefer the overload
   * with the judge's model, so a changed judge also makes the metric incomparable with its baseline.
   */
  def apply(metric: RAGASMetric): Scorer[String, String, RagOutput] = apply(metric, UnspecifiedJudge)

  /**
   * The metric as a scorer whose fingerprint names its judge: `judgeModel`, the model the metric's client was built
   * for (an `LLMClient` does not expose it), and as the rubric hash the sha-256 of the metric's class, name and
   * required inputs. A changed judge model then makes the metric incomparable with a baseline, and an error on a
   * baseline case is a judge error, which a baseline may not hold (an outage must not become the reference).
   */
  def apply(metric: RAGASMetric, judgeModel: ModelName): Scorer[String, String, RagOutput] =
    new Ragas(
      s"ragas.${RagEvalSupport.namePart(metric.name)}",
      metric,
      JudgeRecord(judgeModel, RagEvalSupport.sha256Hex(descriptor(metric)))
    )

  private def descriptor(metric: RAGASMetric): String =
    RagEvalSupport.canonical(
      ujson.Obj(
        "class"    -> metric.getClass.getName,
        "metric"   -> metric.name,
        "requires" -> ujson.Arr.from(metric.requiredInputs.toSeq.map(_.toString).sorted.map(ujson.Str(_)))
      )
    )

  final private class Ragas(val name: String, metric: RAGASMetric, judge: JudgeRecord)
      extends Scorer[String, String, RagOutput] {

    val kind: ScorerKind = ScorerKind.Judge

    val fingerprint: ScorerFingerprint =
      ScorerFingerprint(name, "1-" + RagEvalSupport.sha256Hex(descriptor(metric)).take(8), Some(judge))

    def named(n: String): Scorer[String, String, RagOutput] = new Ragas(n, metric, judge)

    def score(example: Example[String, String], output: RagOutput, context: CaseContext): Result[Score] =
      for {
        sample <- sampleOf(example, output)
        // inside `guarded`, so a partial result returned while the thread is interrupted is a cancellation
        result <- RagEvalSupport.guarded("ragas", s"the metric ${metric.name}")(
          metric.evaluate(sample).flatMap(RagasCoverage.check(metric, sample, _))
        )
        score <- Score.of(
          result.score,
          passed = None,
          reason = result.details.get("reason").collect { case s: String => s },
          details = ujson.Obj.from(
            result.details.toSeq.sortBy(_._1).map { case (k, v) =>
              k -> RagasScorer.json(v)
            } :+
              ("metric" -> ujson.Str(result.metricName))
          )
        )
      } yield score

    private def refused(why: String) = Left(ValidationError(s"${metric.name}", s"cannot score: $why"))

    private def sampleOf(example: Example[String, String], output: RagOutput): Result[EvalSample] =
      if (output == null) refused("no output")
      else if (RagEvalSupport.blank(example.input)) refused("the question is empty")
      else if (RagEvalSupport.blank(output.answer)) refused("the answer is empty")
      else if (output.contexts == null || output.contexts.contains(null)) refused("the contexts are missing")
      else if (output.contexts.exists(RagEvalSupport.blank)) refused("a context is blank")
      else {
        val needsTruth = metric.requiredInputs.contains(RequiredInput.GroundTruth)
        val truth      = example.referenceOutput.filterNot(RagEvalSupport.blank)
        if (needsTruth && truth.isEmpty)
          refused(s"${metric.name} needs ground truth, and the case has no reference output")
        else
          EvalSample.of(example.input, output.answer, output.contexts, truth).flatMap { sample =>
            if (metric.canEvaluate(sample)) Right(sample)
            else refused(s"${metric.name} needs inputs the case lacks: ${metric.requiredInputs.mkString(", ")}")
          }
      }
  }

  /** A detail as JSON: scalars as themselves, collections and case classes walked, anything else as its text. */
  private def json(value: Any): ujson.Value = value match {
    case null                                 => ujson.Null
    case s: String                            => ujson.Str(s)
    case b: Boolean                           => ujson.Bool(b)
    case i: Int                               => ujson.Num(i.toDouble)
    case l: Long                              => ujson.Num(l.toDouble)
    case d: Double if d.isNaN || d.isInfinite => ujson.Str(d.toString)
    case d: Double                            => ujson.Num(d)
    case f: Float                             => json(f.toDouble)
    case o: Option[?]                         => o.fold[ujson.Value](ujson.Null)(json)
    case m: Map[?, ?] =>
      ujson.Obj.from(m.toSeq.map { case (k, v) => String.valueOf(k) -> json(v) }.sortBy(_._1))
    case it: Iterable[?] => ujson.Arr.from(it.map(json))
    case p: Product if p.productArity > 0 =>
      ujson.Obj.from(p.productElementNames.zip(p.productIterator.map(json)).toSeq)
    case other => ujson.Str(String.valueOf(other))
  }
}
