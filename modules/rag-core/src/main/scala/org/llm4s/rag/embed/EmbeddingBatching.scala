package org.llm4s.rag.embed

import org.llm4s.annotation.Experimental
import org.llm4s.error.LLMError
import org.llm4s.types.Result

/**
 * How many texts, and how many characters, one embedding request may carry (#3001). Providers cap a request's
 * inputs (Cohere 96, Voyage 128, OpenAI 2,048) and its tokens (OpenAI 300,000), and reject a larger one outright, so
 * a document of a few thousand chunks failed to ingest as a whole. The pipeline splits the texts into requests
 * within both bounds; the defaults are below every provider llm4s ships.
 *
 * @param maxInputs the most texts in one request; at least 1
 * @param maxChars  the most characters in one request, summed over its texts: a token budget, at roughly four
 *                  characters a token. A single text longer than this goes alone in its request
 */
@Experimental
final case class EmbeddingBatching(maxInputs: Int = 64, maxChars: Int = 200000) {
  require(maxInputs >= 1, s"maxInputs must be at least 1, got $maxInputs")
  require(maxChars >= 1, s"maxChars must be at least 1, got $maxChars")

  /** `texts` in consecutive groups within both bounds, each with the index of its first text. */
  def batches(texts: Seq[String]): Seq[(Int, Seq[String])] = {
    val out     = Vector.newBuilder[(Int, Seq[String])]
    var start   = 0
    var current = Vector.empty[String]
    var chars   = 0L
    texts.zipWithIndex.foreach { (text, i) =>
      val size = text.length.toLong
      if (current.nonEmpty && (current.size >= maxInputs || chars + size > maxChars)) {
        out += ((start, current))
        start = i
        current = Vector.empty
        chars = 0L
      }
      current :+= text
      chars += size
    }
    if (current.nonEmpty) out += ((start, current))
    out.result()
  }

  /**
   * Embeds `texts` batch by batch with `embed`, in order, stopping at the first failure. A failed request of one
   * text names that text's index, so a chunk the model refuses is identified.
   */
  def embedAll[A](texts: Seq[String])(embed: Seq[String] => Result[Seq[A]])(
    describe: (LLMError, Int, Int) => LLMError
  ): Result[Seq[A]] =
    batches(texts).foldLeft[Result[Vector[A]]](Right(Vector.empty)) { case (acc, (from, batch)) =>
      acc.flatMap(done => embed(batch).map(done ++ _).left.map(e => describe(e, from, batch.size)))
    }
}

object EmbeddingBatching {

  /** The defaults: 64 texts and 200,000 characters a request. */
  val default: EmbeddingBatching = EmbeddingBatching()
}
