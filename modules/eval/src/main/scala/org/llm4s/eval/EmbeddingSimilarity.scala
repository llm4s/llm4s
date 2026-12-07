package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ProcessingError, ValidationError }
import org.llm4s.eval.dataset.Example
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.types.Result

import scala.util.Try

/**
 * The cosine similarity of an output and the case's reference, mapped from [-1, 1] to [0, 1] as (cosine + 1) / 2
 * (docs/design/llm4s-eval.md, "Scorers", "Embedding"). Both are embedded in one call, recorded in the case meter; to
 * meter it in the run meter too, build the client over `Eval.meter(provider, meter)`.
 *
 * A case with no reference, a failed call, a vector of zeros or two vectors of different lengths is an error, not a
 * zero. A cosine a rounding error puts past 1 or -1 is read as 1 or -1. Scores are kept in the output cache, like a
 * judge's. Named `embedding.<model name>`; the fingerprint's version pins the model, its dimensions and `passAt`.
 */
@Experimental
object EmbeddingSimilarity {

  /**
   * @param client the embedding client
   * @param model  the model and dimensions each request names
   * @param passAt with a value, a score at or above it passes and one below fails; `None` gives no pass flag. In [0, 1]
   */
  def apply[I](
    client: EmbeddingClient,
    model: EmbeddingModelConfig,
    passAt: Option[Double] = None
  ): Scorer[I, String, String] =
    new Similarity[I](s"embedding.${ScorerNames.part(model.name.asString)}", client, model, passAt)

  final private class Similarity[I](
    val name: String,
    client: EmbeddingClient,
    model: EmbeddingModelConfig,
    passAt: Option[Double]
  ) extends Scorer[I, String, String] {
    val kind: ScorerKind = ScorerKind.Embedding
    val fingerprint: ScorerFingerprint = ScorerFingerprint(
      name,
      "1-" + ScorerNames.shortHash(
        CanonicalJson.write(
          ujson.Obj(
            "model"      -> model.name.asString,
            "dimensions" -> model.dimensions,
            "passAt"     -> passAt.fold[ujson.Value](ujson.Null)(ujson.Num(_))
          )
        )
      )
    )

    def named(n: String): Scorer[I, String, String] = new Similarity[I](n, client, model, passAt)

    override private[eval] def cacheable: Boolean = true

    def score(example: Example[I, String], output: String, context: CaseContext): Result[Score] =
      for {
        _ <- passAt.filterNot(p => p >= 0.0 && p <= 1.0) match {
          case Some(p) => Left(ValidationError("passAt", s"passAt is in [0, 1], but was $p"))
          case None    => Right(())
        }
        reference <- example.referenceOutput.toRight(
          ValidationError("referenceOutput", "the case has no reference output")
        )
        response <- {
          // a provider that throws made a call too: recorded as a failed one, returned as a Left
          val result = Try(client.embed(EmbeddingRequest(Seq(output, reference), model))).toEither.left
            .map(e => ProcessingError("embedding", s"the embedding client threw ${LLMError.describeCause(e)}", Some(e)))
            .flatten
          result.fold(_ => context.meter.recordFailedEmbedding(), context.meter.recordEmbedding)
          result
        }
        vectors <- response.embeddings match {
          case Seq(a, b) if a.size == b.size => Right((a, b))
          case Seq(a, b) =>
            Left(ProcessingError("embedding", s"the two embeddings differ in length: ${a.size} and ${b.size}"))
          case other => Left(ProcessingError("embedding", s"expected 2 embeddings, got ${other.size}"))
        }
        cosine <- cosineOf(vectors._1, vectors._2)
        value = (cosine + 1.0) / 2.0
        score <- Score.of(
          value,
          passed = passAt.map(value >= _),
          details = ujson.Obj("cosine" -> cosine)
        )
      } yield score
  }

  private def cosineOf(a: Seq[Double], b: Seq[Double]): Result[Double] = {
    val dot   = a.lazyZip(b).map(_ * _).sum
    val norms = math.sqrt(a.map(x => x * x).sum) * math.sqrt(b.map(x => x * x).sum)
    if (norms == 0.0 || norms.isNaN)
      Left(ProcessingError("embedding", "an embedding is all zeros, so has no direction"))
    else {
      val c = dot / norms
      if (c.isNaN) Left(ProcessingError("embedding", "the cosine is not a number"))
      else Right(math.max(-1.0, math.min(1.0, c)))
    }
  }
}
