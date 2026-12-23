package org.llm4s.rag.evaluation

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.eval.{ CaseContext, Target, TargetFingerprint, TargetOutput }
import org.llm4s.rag.{ RAG, RAGQueryOptions }
import org.llm4s.types.Result

import scala.concurrent.duration.{ FiniteDuration, NANOSECONDS }

/**
 * A RAG pipeline as an `llm4s-eval` target (docs/design/llm4s-eval.md, "Targets"): each case's input is the question,
 * and the output a [[RagOutput]], the answer and the contexts it was generated from, which [[RagasScorer]] reads.
 *
 * '''A case is an error, never an empty output''', when the pipeline returns a `Left`, throws, or returns no answer
 * (an empty, blank or `null` one), `null` contexts or a blank or `null` context: the runner records the case's error
 * and it counts as missing for every metric, so no scorer ever scores an answer the pipeline did not give. Blank counts
 * Unicode spaces (U+00A0, U+2007, U+202F), which `trim` keeps. A blank question is refused before the pipeline is
 * called. A pipeline that retrieved nothing and still answered is a result: its contexts are empty.
 *
 * '''Interrupts.''' A case past `EvalOptions.caseTimeout` is interrupted. An `InterruptedException` from the pipeline,
 * or a `Left` it returns while the thread is interrupted, is a `CancelledError`, with the thread's interrupt flag set
 * again; the target never swallows an interrupt.
 *
 * '''Metering.''' The pipeline's calls are not visible to the target: `RAGAnswerResult` carries neither the model nor
 * every call (a query rewrite or an LLM reranker is not in its totals). So nothing is recorded in the case meter. Build
 * the RAG over metered clients, `.withLLM(Eval.meter(client, meter))` and an `EmbeddingClient` over
 * `Eval.meter(provider, meter)`, and pass the meter as `EvalOptions.meter`: the run's limits and totals then count
 * every call the pipeline makes. Without a run meter, `maxCalls` and `maxCost` do not see them.
 *
 * '''Caching.''' llm4s cannot see the pipeline's prompt, so `promptHash` is `None` and outputs are cached only with
 * `EvalOptions.cacheOpaqueTargets`, keyed on name, version, the options and the question. Bump `version` whenever the
 * pipeline, its documents, prompt or models change. The fingerprint names no model, and `TargetOutput.models` is empty.
 */
@Experimental
object RagTarget {

  /**
   * An llm4s [[org.llm4s.rag.RAG RAG]] as a target: `rag.queryWithAnswer(question, queryOptions)` per case, its
   * contexts' content in rank order. The fingerprint's options record `queryOptions`' `topK`, `minScore`, filter and
   * no-context answer.
   *
   * @param name         the target's name in the record
   * @param version      the pipeline's version; bump it when the documents, prompt, models or config change
   * @param rag          the pipeline, built over metered clients for the run meter to see its calls
   * @param queryOptions the retrieval options of every query
   */
  def apply(name: String, version: String, rag: RAG, queryOptions: RAGQueryOptions = RAGQueryOptions()): Target[
    String,
    RagOutput
  ] = {
    val options = ujson.Obj(
      "topK"            -> queryOptions.topK.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
      "minScore"        -> queryOptions.minScore.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
      "filter"          -> queryOptions.filter.fold[ujson.Value](ujson.Null)(f => ujson.Str(f.toString)),
      "noContextAnswer" -> queryOptions.noContextAnswer
    )
    new Pipeline(name, version, options, q => rag.queryWithAnswer(q, queryOptions).map(RagOutput.from))
  }

  /**
   * Any RAG pipeline as a target: a function from the question to its answer and contexts, for a pipeline that is not
   * an llm4s `RAG` (another framework, a service), or an llm4s one called in a way `apply` does not cover.
   *
   * @param name     the target's name in the record
   * @param version  the pipeline's version; bump it when what it runs changes
   * @param pipeline the pipeline; a `Left` is the case's error
   */
  def of(name: String, version: String)(pipeline: String => Result[RagOutput]): Target[String, RagOutput] =
    new Pipeline(name, version, ujson.Obj(), pipeline)

  final private class Pipeline(
    name: String,
    version: String,
    options: ujson.Obj,
    pipeline: String => Result[RagOutput]
  ) extends Target[String, RagOutput] {

    val fingerprint: TargetFingerprint = TargetFingerprint(name, version, None, options)

    def cacheKey(input: String): String =
      RagEvalSupport.sha256Hex(
        RagEvalSupport.canonical(
          ujson.Obj("kind" -> "rag", "name" -> name, "version" -> version, "options" -> options, "input" -> input)
        )
      )

    def promptHash(input: String): Option[String] = None

    def run(input: String, context: CaseContext): Result[TargetOutput[RagOutput]] =
      if (RagEvalSupport.blank(input))
        Left(ValidationError("question", "the case's question is empty"))
      else {
        val startedAt = System.nanoTime()
        for {
          output <- RagEvalSupport.guarded("rag-target", "the pipeline")(pipeline(input))
          valid  <- checked(output)
        } yield TargetOutput(valid, FiniteDuration(math.max(0L, System.nanoTime() - startedAt), NANOSECONDS))
      }
  }

  private def noAnswer(why: String): LLMError = ProcessingError("rag-target", s"the pipeline returned $why")

  private def checked(output: RagOutput): Result[RagOutput] =
    if (output == null) Left(noAnswer("no output"))
    else if (RagEvalSupport.blank(output.answer)) Left(noAnswer("no answer"))
    else if (output.contexts == null) Left(noAnswer("no contexts (null); return an empty list for none"))
    else if (output.contexts.contains(null)) Left(noAnswer("a null context"))
    else if (output.contexts.exists(RagEvalSupport.blank)) Left(noAnswer("a blank context"))
    else Right(output)
}
