package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError, ValidationError }
import org.llm4s.eval.dataset.Example
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.types.Result

import java.text.{ BreakIterator, Normalizer }
import java.util.Locale
import scala.util.Try

/**
 * Self-consistency (#428; docs/design/llm4s-eval.md, "Choices made in slice (g)"): how alike a case's repeats are. A
 * model that gives different answers to the same question on different runs is unstable there, an early sign of a
 * hallucination. Run with `EvalOptions.repeats` of 2 or more; each scorer is a [[CaseScorer]], so a case gets one
 * score, written into each of its repeats' slots, with a pass flag when `passAt` is set ("consistent" at or above it).
 *
 * With fewer than two outputs (`repeats = 1`) the score is an error, never a 1.0: one answer is consistent with
 * nothing. A case one of whose repeats produced no output is not scored, and is missing for the metric, never compared
 * over fewer outputs. A `passAt` outside [0, 1] is an error on every case.
 */
@Experimental
object SelfConsistency {

  /**
   * The mean, over every pair of a case's outputs, of the Jaccard similarity of their word sets: the words both use over
   * the words either uses, each word counted once; two outputs with no word are alike (1), and one with words and one
   * without are not (0). Deterministic and free.
   *
   * Words are found after NFC and lowercasing by the JDK's word `java.text.BreakIterator` (its Thai instance, which
   * splits Thai by the JDK's dictionary), keeping the tokens that hold a letter or a decimal digit: a word keeps its
   * accents and vowel signs and an inner apostrophe, hyphen, point or comma (`it's`, `x-ray`, `3.5`, `3,000`), and
   * punctuation is no word, nor is a number character that is not a decimal digit (`〇`, `½`, `Ⅻ`). Chinese and
   * Japanese, written without spaces, come out of the iterator one clause to a token, so a run of Han, hiragana or
   * katakana is split into its characters. Other scripts written without spaces (Lao, Khmer, Burmese) are not split and
   * score by whole clauses.
   *
   * Jaccard rather than token overlap (the share of the shorter answer's words the longer one has): an answer that
   * repeats another and adds a claim overlaps it fully, so overlap would call it consistent, while Jaccard counts the
   * added words against it. That added claim is what this check is for.
   *
   * Named `consistency.jaccard`, with `details` `{"min", "pairs"}`: the least similar pair and the number of pairs.
   *
   * @param passAt with a value, a score at or above it passes and one below fails; `None` gives no pass flag. In [0, 1]
   */
  def jaccard[I, R](passAt: Option[Double] = None): CaseScorer[I, R, String] =
    new Jaccard[I, R]("consistency.jaccard", passAt)

  /**
   * The mean, over every pair of a case's outputs, of the cosine similarity of their embeddings, mapped from [-1, 1] to
   * [0, 1] as (cosine + 1) / 2, as `EmbeddingSimilarity` maps one cosine. A case's outputs are embedded in one call,
   * recorded in the case meter; to meter it in the run meter too, pass `Eval.meter(provider, meter)`.
   *
   * A failed call, a provider that throws, a reply with another number of vectors, vectors of different lengths, a
   * vector of zeros, or a component that is not finite is an error, not a score (#3017). Every finite vector is scored
   * by its direction: each is divided by its largest absolute component first, so a large or a tiny one neither
   * overflows nor underflows. A cosine a rounding error puts past 1 or -1 is read as 1 or -1. Named
   * `consistency.embedding.<model name>`, with `details` `{"cosine", "min", "pairs"}`: the mean cosine, the least, and
   * the number of pairs. Its version pins the model, its dimensions and `passAt`.
   *
   * @param provider the embedding provider (an `EmbeddingClient` is one)
   * @param model    the model and dimensions each request names
   * @param passAt   with a value, a score at or above it passes and one below fails; `None` gives no pass flag. In [0, 1]
   */
  def embedding[I, R](
    provider: EmbeddingProvider,
    model: EmbeddingModelConfig,
    passAt: Option[Double] = None
  ): CaseScorer[I, R, String] =
    new Embedding[I, R](s"consistency.embedding.${ScorerNames.part(model.name.asString)}", provider, model, passAt)

  private def version(parameters: ujson.Obj): String = "1-" + ScorerNames.shortHash(CanonicalJson.write(parameters))

  private def threshold(passAt: Option[Double]): ujson.Value = passAt.fold[ujson.Value](ujson.Null)(ujson.Num(_))

  /** The checks before any comparison: a usable threshold, and two outputs or more. */
  private def checked(passAt: Option[Double], outputs: Int): Result[Unit] =
    passAt.filterNot(p => p >= 0.0 && p <= 1.0) match {
      case Some(p) => Left(ValidationError("passAt", s"passAt is in [0, 1], but was $p"))
      case None if outputs < 2 =>
        Left(
          ValidationError(
            "repeats",
            s"self-consistency needs repeats >= 2 to compare outputs, but it was given $outputs; set EvalOptions.repeats, " +
              "and pass the scorer to Eval.run as it is or through `on`: a wrapper that is not a CaseScorer (such as " +
              "Trajectory.onAnswer) hands it one output at a time"
          )
        )
      case None => Right(())
    }

  /** Every pair (i, j) with i < j, in order. */
  private def pairs(n: Int): Vector[(Int, Int)] = (for {
    i <- 0 until n
    j <- i + 1 until n
  } yield (i, j)).toVector

  private def mean(values: Vector[Double]): Double = values.sum / values.size

  final private class Jaccard[I, R](val name: String, passAt: Option[Double]) extends CaseScorer[I, R, String] {
    val kind: ScorerKind = ScorerKind.Deterministic
    val fingerprint: ScorerFingerprint =
      ScorerFingerprint(name, version(ujson.Obj("metric" -> "jaccard", "passAt" -> threshold(passAt))))

    def named(n: String): CaseScorer[I, R, String] = new Jaccard[I, R](n, passAt)

    def scoreCase(example: Example[I, R], outputs: Vector[String], context: CaseContext): Result[Score] =
      checked(passAt, outputs.size).flatMap { _ =>
        val words = outputs.map(Jaccard.words)
        val similarities = pairs(outputs.size).map { case (i, j) =>
          val union = words(i).union(words(j))
          if (union.isEmpty) 1.0 else words(i).intersect(words(j)).size.toDouble / union.size
        }
        val value = mean(similarities)
        Score.of(
          value,
          passed = passAt.map(value >= _),
          details = ujson.Obj("min" -> similarities.min, "pairs" -> similarities.size)
        )
      }
  }

  private object Jaccard {

    /**
     * Scripts written without spaces whose runs the JDK's word iterator keeps whole, one token per clause: each of their
     * characters is a token, as is usual for Chinese and Japanese.
     */
    private val ByCharacter: Set[Character.UnicodeScript] =
      Set(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)

    private def byCharacter(cp: Int): Boolean = ByCharacter.contains(Character.UnicodeScript.of(cp))

    /**
     * The text's words: NFC and lowercased, split by the JDK's word `BreakIterator`, keeping the tokens with a letter or
     * a decimal digit (so `〇`, `½` and `Ⅻ` are no words). The iterator keeps a word's marks (an accent, a vowel sign)
     * and an inner apostrophe, hyphen, point or comma (`it's`, `x-ray`, `3.5`, `3,000`). Its Thai instance splits Thai by
     * the JDK's dictionary; it may split other scripts differently from the root locale's (`東京タワー`), which the
     * character split below makes no difference to. A run of Han, hiragana or katakana is split into its characters.
     */
    def words(text: String): Set[String] = {
      val normal = Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT)
      val it     = BreakIterator.getWordInstance(Locale.forLanguageTag("th"))
      it.setText(normal)
      val tokens = Vector.newBuilder[String]
      var start  = it.first()
      var end    = it.next()
      while (end != BreakIterator.DONE) {
        tokens += normal.substring(start, end)
        start = end
        end = it.next()
      }
      tokens
        .result()
        .filter(_.codePoints().anyMatch(cp => Character.isLetterOrDigit(cp)))
        .flatMap { token =>
          if (token.codePoints().anyMatch(cp => byCharacter(cp)))
            token
              .codePoints()
              .toArray
              .toVector
              .filter(cp => Character.isLetterOrDigit(cp))
              .map(cp => new String(Character.toChars(cp)))
          else Vector(token)
        }
        .toSet
    }
  }

  final private class Embedding[I, R](
    val name: String,
    provider: EmbeddingProvider,
    model: EmbeddingModelConfig,
    passAt: Option[Double]
  ) extends CaseScorer[I, R, String] {
    val kind: ScorerKind = ScorerKind.Embedding
    val fingerprint: ScorerFingerprint = ScorerFingerprint(
      name,
      version(
        ujson.Obj(
          "metric"     -> "embedding",
          "model"      -> model.name.asString,
          "dimensions" -> model.dimensions,
          "passAt"     -> threshold(passAt)
        )
      )
    )

    def named(n: String): CaseScorer[I, R, String] = new Embedding[I, R](n, provider, model, passAt)

    def scoreCase(example: Example[I, R], outputs: Vector[String], context: CaseContext): Result[Score] =
      for {
        _ <- checked(passAt, outputs.size)
        response <- {
          // a provider that throws made a call too: recorded as a failed one, returned as a Left; an interrupt is not
          // caught, and a failure that ends while the thread is interrupted is a cancellation
          val result = Try(provider.embed(EmbeddingRequest(outputs, model))).toEither.left
            .map(e =>
              ProcessingError("embedding", s"the embedding provider threw ${LLMError.describeCause(e)}", Some(e))
            )
            .flatten
          result.fold(_ => context.meter.recordFailedEmbedding(), context.meter.recordEmbedding)
          CancelledError.whenInterrupted(result, "self-consistency embedding")
        }
        vectors <- {
          val vs = response.embeddings.toVector
          if (vs.size != outputs.size)
            Left(ProcessingError("embedding", s"expected ${outputs.size} embeddings, got ${vs.size}"))
          else if (vs.map(_.size).distinct.size > 1)
            Left(ProcessingError("embedding", s"the embeddings differ in length: ${vs.map(_.size).mkString(", ")}"))
          else if (vs.exists(_.exists(x => x.isNaN || x.isInfinite)))
            Left(ProcessingError("embedding", "an embedding has a component that is not finite"))
          else Right(vs)
        }
        cosines <- pairs(vectors.size).foldLeft[Result[Vector[Double]]](Right(Vector.empty)) { case (acc, (i, j)) =>
          acc.flatMap(cs => cosineOf(vectors(i), vectors(j)).map(cs :+ _))
        }
        cosine = mean(cosines)
        value  = (cosine + 1.0) / 2.0
        score <- Score.of(
          value,
          passed = passAt.map(value >= _),
          details = ujson.Obj("cosine" -> cosine, "min" -> cosines.min, "pairs" -> cosines.size)
        )
      } yield score
  }

  /**
   * The cosine of two finite vectors of one length. Each is first divided by its largest absolute component, which
   * leaves its direction, so no finite vector overflows or underflows on the way: [1e155, 1e155] and [1, 1] have cosine
   * 1 even though the product of their norms is past a `Double`. A vector of zeros has no direction and is an error.
   */
  private def cosineOf(a: Seq[Double], b: Seq[Double]): Result[Double] = {
    def scaled(v: Seq[Double]): Option[Seq[Double]] = {
      val largest = v.map(math.abs).maxOption.getOrElse(0.0)
      if (largest == 0.0) None else Some(v.map(_ / largest))
    }
    (scaled(a), scaled(b)) match {
      case (Some(x), Some(y)) =>
        val dot   = x.lazyZip(y).map(_ * _).sum
        val norms = math.sqrt(x.map(c => c * c).sum) * math.sqrt(y.map(c => c * c).sum)
        val c     = dot / norms
        // defensive: scaled finite vectors always give a finite cosine
        if (c.isNaN || c.isInfinite) Left(ProcessingError("embedding", "the cosine is not a finite number"))
        else Right(math.max(-1.0, math.min(1.0, c)))
      case _ => Left(ProcessingError("embedding", "an embedding is all zeros, so has no direction"))
    }
  }
}
