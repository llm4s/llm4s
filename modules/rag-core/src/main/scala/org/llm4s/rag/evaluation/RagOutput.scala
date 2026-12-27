package org.llm4s.rag.evaluation

import org.llm4s.annotation.Experimental
import org.llm4s.rag.RAGAnswerResult
import upickle.default.{ ReadWriter, readwriter }

/**
 * What a RAG pipeline returns for one question, as `llm4s-eval` scores it (docs/design/llm4s-eval.md, "Targets"):
 * the answer and the contexts it was generated from, in rank order. [[RagTarget]] produces it, [[RagasScorer]] reads
 * it.
 *
 * In a run record it is written `{"answer": "...", "contexts": ["...", ...]}`; the reader refuses a missing or
 * mistyped field, so a damaged cache entry is a miss, not a wrong output.
 *
 * @param answer   the generated answer
 * @param contexts the retrieved texts the answer was generated from; empty when the pipeline retrieved nothing
 */
@Experimental
final case class RagOutput private (answer: String, contexts: Seq[String]) {
  def withAnswer(answer: String): RagOutput          = copy(answer = answer)
  def withContexts(contexts: Seq[String]): RagOutput = copy(contexts = contexts)
}

object RagOutput {

  def apply(answer: String, contexts: Seq[String]): RagOutput = new RagOutput(answer, contexts)

  /** A RAG answer's text and its contexts' content, in the order `RAG` ranked them. */
  def from(result: RAGAnswerResult): RagOutput = RagOutput(result.answer, result.contexts.map(_.content))

  private def refuse(why: String): Nothing = throw new upickle.core.Abort(s"not a RAG output: $why")

  private def read(json: ujson.Value): RagOutput = {
    val obj    = json.objOpt.getOrElse(refuse("not an object"))
    val answer = obj.get("answer").flatMap(_.strOpt).getOrElse(refuse("no string `answer`"))
    val contexts = obj
      .get("contexts")
      .flatMap(_.arrOpt)
      .getOrElse(refuse("no array `contexts`"))
      .map(_.strOpt.getOrElse(refuse("a context that is not a string")))
      .toVector
    RagOutput(answer, contexts)
  }

  given ReadWriter[RagOutput] = readwriter[ujson.Value].bimap[RagOutput](
    o => ujson.Obj("answer" -> o.answer, "contexts" -> ujson.Arr.from(o.contexts.map(ujson.Str(_)))),
    read
  )
}
