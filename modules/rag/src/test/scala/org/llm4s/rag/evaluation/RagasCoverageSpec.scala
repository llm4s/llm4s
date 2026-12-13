package org.llm4s.rag.evaluation

import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.llm4s.eval.{ CaseContext, Score }
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.evaluation.metrics.{ AnswerRelevancy, ContextPrecision, ContextRecall, Faithfulness }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalacheck.Gen
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.util.concurrent.atomic.AtomicInteger

/**
 * The rule of slice (f), after two review rounds (2026-12-13, "coverage, round 2"): a RAGAS result is a score only
 * when every unit it covers was judged, exactly once. A unit is a claim (Faithfulness), a ground-truth fact
 * (ContextRecall), a context (ContextPrecision) or a generated question (AnswerRelevancy).
 *
 * The properties generate malformed judge and embedding replies and say, from the rule alone, whether the reply
 * judges every unit exactly once; the scorer must return a score exactly then. The rows' identity is the claim or
 * fact text a row names, else its position (how the metrics read a row with none); a context's is its index, read
 * as the metric documents (zero-based, or one-based on unambiguous evidence: no 0, and every index in 1..n with n).
 */
class RagasCoverageSpec extends AnyFlatSpec with Matchers with EitherValues with ScalaCheckPropertyChecks {

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 300)

  // the generators stay inside their domain: a shrunk value (an empty claim, say) would test another property
  private given noShrink[T]: org.scalacheck.Shrink[T] = org.scalacheck.Shrink.shrinkAny

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val question = "What is the capital of France?"
  private val answer   = "Paris is the capital of France and has 2 million people."

  private val claimPool = Seq("Paris is the capital of France", "Paris has 2 million people", "France is in Europe")
  private val extraText = "Rome is the capital of Italy"

  private val unitsGen: Gen[Seq[String]] = Gen.frequency(
    5 -> Gen.choose(1, 3).map(n => claimPool.take(n)),
    1 -> Gen.const(Seq(claimPool.head, claimPool.head)), // a unit extracted twice
    1 -> Gen.const(Seq.empty)
  )
  private def threeQuestions = RagEvalFixtures.inTurn(
    Right(
      """["What is France's capital?", "Which city is the capital of France?", "Where is the French government?"]"""
    )
  )
  private val model = EmbeddingModelConfig(ModelName("e"), 3)

  private def scoring(
    metric: RAGASMetric,
    contexts: Seq[String],
    reference: Option[String] = None
  ): Result[Score] =
    RagasScorer(metric).score(
      Example[String, String](ExampleId("q"), question, reference),
      RagOutput(answer, contexts),
      CaseContext(ExampleId("q"))
    )

  // ---- the reproduced holes, one test each ----

  /** An embedder: `question` (the first call) gets `original`, the generated questions get `batch`. */
  private def embedder(original: Seq[Double], batch: Seq[Seq[Double]]): EmbeddingClient = {
    val calls = new AtomicInteger
    EmbeddingClient(new EmbeddingProvider {
      def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
        Right(EmbeddingResponse(embeddings = if (calls.getAndIncrement() == 0) Seq(original) else batch))
    })
  }

  "RagasScorer on AnswerRelevancy" should "refuse three questions with no embedding (review B1), not score 0.0" in {
    scoring(AnswerRelevancy(threeQuestions, embedder(Seq(1.0, 0.0, 0.0), Seq.empty), model), Seq("c")).isLeft shouldBe
      true
  }

  it should "refuse three questions with one embedding (review B1), not score 1.0" in {
    val metric = AnswerRelevancy(
      RagEvalFixtures.inTurn(Right("""["Q one?", "Q two?", "Q three?"]""")),
      embedder(Seq(1.0, 0.0, 0.0), Seq(Seq(1.0, 0.0, 0.0))),
      model
    )
    scoring(metric, Seq("c")).isLeft shouldBe true
  }

  it should "refuse a zero-vector embedding, whose similarity is NaN (review W3), not count it as 0" in {
    val metric = AnswerRelevancy(
      RagEvalFixtures.inTurn(Right("""["Q one?", "Q two?", "Q three?"]""")),
      embedder(Seq(1.0, 0.0, 0.0), Seq(Seq(1.0, 0.0, 0.0), Seq(0.0, 0.0, 0.0), Seq(0.5, 0.5, 0.0))),
      model
    )
    scoring(metric, Seq("c")).isLeft shouldBe true
  }

  it should "score three distinct questions, each with an embedding of the question's size" in {
    val metric = AnswerRelevancy(
      RagEvalFixtures.inTurn(Right("""["Q one?", "Q two?", "Q three?"]""")),
      embedder(Seq(1.0, 0.0, 0.0), Seq(Seq(1.0, 0.0, 0.0), Seq(0.0, 1.0, 0.0), Seq(1.0, 1.0, 0.0))),
      model
    )
    scoring(metric, Seq("c")).isRight shouldBe true
  }

  "RagasScorer on Faithfulness" should "refuse a reply whose rows are not the claims (review B2), not score 1.0" in {
    val judge = new RagEvalFixtures.ScriptedJudge((_, prompt) =>
      if (prompt.contains("Extract all factual claims from this text"))
        Right("""["Paris is the capital of France", "Paris has 40 million people"]""")
      else
        Right("""[{"claim": "Paris is the capital of France", "supported": true},
                |{"claim": "Paris is in France", "supported": true},
                |{"claim": "France has a capital", "supported": true}]""".stripMargin)
    )
    scoring(Faithfulness(judge), Seq("Paris is the capital of France.")).isLeft shouldBe true
  }

  it should "keep the documented 0 for empty contexts, with no judge call (review W1: retrieval found nothing)" in {
    val judge  = RagEvalFixtures.inTurn(Right("[]"))
    val result = scoring(Faithfulness(judge), Seq.empty).value
    result.value shouldBe 0.0
    judge.calls.get shouldBe 0
  }

  "RagasScorer on ContextPrecision" should "refuse a reply that judged one of three contexts (review B3), not 1.0" in {
    val judge = RagEvalFixtures.inTurn(Right("""[{"index": 0, "relevant": true}]"""))
    scoring(ContextPrecision(judge), Seq("a", "b", "c"), Some("Paris")).isLeft shouldBe true
  }

  "Blank text (review W2, N1)" should "be a target error and a scoring error, Unicode spaces included" in {
    val blanks = Seq("", "  ", " ", " ", " ", "  \t \n  ")
    for (b <- blanks) {
      val target = RagTarget.of("rag", "1")(_ => Right(RagOutput(answer, Seq("Paris.", b))))
      withClue(s"context ${b.map(_.toInt)}") {
        target.run("q", CaseContext(ExampleId("q"))).isLeft shouldBe true
      }
      val judge = RagEvalFixtures.inTurn(Right("[]"))
      withClue(s"context ${b.map(_.toInt)}") {
        scoring(Faithfulness(judge), Seq("Paris.", b)).isLeft shouldBe true
      }
      judge.calls.get shouldBe 0
      if (b.nonEmpty) {
        withClue(s"answer ${b.map(_.toInt)}") {
          RagTarget
            .of("rag", "1")(_ => Right(RagOutput(b, Seq.empty)))
            .run("q", CaseContext(ExampleId("q")))
            .isLeft shouldBe
            true
          RagasScorer(Faithfulness(judge))
            .score(
              Example[String, String](ExampleId("q"), question, None),
              RagOutput(b, Seq("c")),
              CaseContext(ExampleId("q"))
            )
            .isLeft shouldBe true
        }
        withClue(s"question ${b.map(_.toInt)}") {
          RagTarget
            .of("rag", "1")(_ => Right(RagOutput(answer, Seq.empty)))
            .run(b, CaseContext(ExampleId("q")))
            .isLeft shouldBe
            true
          RagasScorer(Faithfulness(judge))
            .score(
              Example[String, String](ExampleId("q"), b, None),
              RagOutput(answer, Seq("c")),
              CaseContext(ExampleId("q"))
            )
            .isLeft shouldBe true
        }
        withClue(s"reference ${b.map(_.toInt)}") {
          scoring(ContextRecall(judge), Seq("c"), Some(b)).isLeft shouldBe true
        }
        withClue(s"dataset question ${b.map(_.toInt)}") {
          RagDataset.fromTestDataset(TestDataset("d", Seq(EvalSample(b, "a.", Seq.empty)))).isLeft shouldBe true
        }
      }
      judge.calls.get shouldBe 0
    }
  }

  // ---- the properties ----

  /** A reply row: the unit it names (None: no name, so its position) and its verdict. */
  private def rowsGen(units: Seq[String]): Gen[Seq[(Option[String], Boolean)]] = {
    val row = for {
      named <- Gen.frequency(6 -> Gen.oneOf(units).map(Some(_)), 1 -> Gen.const(Some(extraText)), 2 -> Gen.const(None))
      verdict <- Gen.oneOf(true, false)
    } yield (named, verdict)
    Gen.frequency(
      3 -> Gen.listOfN(units.size, row),               // the right count, maybe the wrong units
      2 -> Gen.const(units.map(u => (Some(u), true))), // exactly right
      2 -> Gen.const(units.map(_ => (None, false))),   // right count, positional
      1 -> Gen.choose(0, units.size + 2).flatMap(n => Gen.listOfN(n, row))
    )
  }

  /** Whether `rows` name each unit exactly once, a nameless row standing for the unit at its position. */
  private def coversOnce(units: Seq[String], rows: Seq[(Option[String], Boolean)]): Boolean = {
    val named = rows.zipWithIndex.map { case ((n, _), i) => n.orElse(units.lift(i)) }
    units.nonEmpty && units.distinct.size == units.size &&
    named.forall(_.isDefined) && named.flatten.sorted == units.sorted
  }

  "Faithfulness through RagasScorer" should "score exactly when the reply judges every claim once" in {
    forAll(unitsGen) { claims =>
      forAll(rowsGen(if (claims.isEmpty) claimPool.take(1) else claims)) { rows =>
        val reply = ujson.write(ujson.Arr.from(rows.map { case (n, v) =>
          ujson.Obj.from(n.map(c => "claim" -> ujson.Str(c)).toSeq :+ ("supported" -> ujson.Bool(v)))
        }))
        val judge = new RagEvalFixtures.ScriptedJudge((_, prompt) =>
          if (prompt.contains("Extract all factual claims from this text"))
            Right(ujson.write(ujson.Arr.from(claims.map(ujson.Str(_)))))
          else Right(reply)
        )
        // one batch, so the one reply is the whole verification (more batches: RagasScorerSpec's partial tests)
        val expected = coversOnce(claims, rows)
        val result   = scoring(new Faithfulness(judge, batchSize = 10), Seq("Paris is the capital of France."))
        withClue(s"claims $claims, rows $rows, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }

  "ContextRecall through RagasScorer" should "score exactly when the reply judges every fact once, sources in range" in {
    val contexts = Seq("Paris is the capital.", "France is in Europe.")
    val sourceGen: Gen[Option[Int]] =
      Gen.frequency(4 -> Gen.choose(1, 2).map(Some(_)), 2 -> Gen.const(None), 1 -> Gen.oneOf(0, 3, -1).map(Some(_)))
    forAll(unitsGen) { facts =>
      val unitsForRows = if (facts.isEmpty) claimPool.take(1) else facts
      forAll(rowsGen(unitsForRows), Gen.listOfN(5, sourceGen)) { (rows, sources) =>
        val withSources = rows.zipWithIndex.map { case ((n, v), i) => (n, v, sources(i % sources.size)) }
        val reply = ujson.write(ujson.Arr.from(withSources.map { case (n, v, s) =>
          ujson.Obj.from(
            n.map(f => "fact" -> ujson.Str(f)).toSeq ++ Seq(
              "covered" -> ujson.Bool(v),
              "source"  -> s.fold[ujson.Value](ujson.Null)(ujson.Num(_))
            )
          )
        }))
        val judge = new RagEvalFixtures.ScriptedJudge((_, prompt) =>
          if (prompt.contains("Extract all key facts from this ground truth answer"))
            Right(ujson.write(ujson.Arr.from(facts.map(ujson.Str(_)))))
          else Right(reply)
        )
        val inRange  = withSources.forall(_._3.forall(s => s >= 1 && s <= contexts.size))
        val expected = coversOnce(facts, rows) && inRange
        val result   = scoring(ContextRecall(judge), contexts, Some("Paris is the capital of France, in Europe."))
        withClue(s"facts $facts, rows $withSources, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }

  "ContextPrecision through RagasScorer" should "score exactly when the reply judges every context once" in {
    val rowGen: Gen[(Option[Int], Boolean)] = for {
      index    <- Gen.frequency(6 -> Gen.choose(0, 4).map(Some(_)), 1 -> Gen.const(Some(-1)), 2 -> Gen.const(None))
      relevant <- Gen.oneOf(true, false)
    } yield (index, relevant)
    forAll(Gen.choose(1, 4)) { k =>
      val replies = Gen.frequency(
        3 -> Gen.choose(0, k + 2).flatMap(n => Gen.listOfN(n, rowGen)),
        1 -> Gen.const((0 until k).map(i => (Some(i), true))),
        1 -> Gen.const((1 to k).map(i => (Some(i), false))),
        1 -> Gen.const((0 until k).map(_ => (None, true)))
      )
      forAll(replies) { rows =>
        val reply = ujson.write(ujson.Arr.from(rows.map { case (i, r) =>
          ujson.Obj.from(i.map(x => "index" -> ujson.Num(x)).toSeq :+ ("relevant" -> ujson.Bool(r)))
        }))
        // the metric's documented reading: a row with no index takes its position; one-based only on unambiguous
        // evidence (no 0, every index in 1..k, and k itself)
        val read = rows.zipWithIndex.map { case ((i, _), pos) => i.getOrElse(pos) }
        val shift =
          if (read.nonEmpty && !read.contains(0) && read.contains(k) && read.forall(i => i >= 1 && i <= k)) 1 else 0
        val expected = read.map(_ - shift).sorted == (0 until k)
        val result =
          scoring(
            ContextPrecision(RagEvalFixtures.inTurn(Right(reply))),
            (0 until k).map(i => s"context $i"),
            Some("Paris")
          )
        withClue(s"k $k, rows $rows, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }

  "AnswerRelevancy through RagasScorer" should "score exactly when each requested question is judged by one sound embedding" in {
    val good: Gen[Seq[Double]] = Gen.listOfN(3, Gen.choose(0.1, 1.0))
    val vectorGen: Gen[(String, Seq[Double])] = Gen.frequency(
      6 -> good.map("good" -> _),
      1 -> Gen.const("zero" -> Seq(0.0, 0.0, 0.0)),
      1 -> Gen.const("nan" -> Seq(Double.NaN, 1.0, 0.0)),
      1 -> Gen.const("inf" -> Seq(Double.PositiveInfinity, 1.0, 0.0)),
      1 -> Gen.const("short" -> Seq(1.0, 0.5))
    )
    val pool = Seq("Q one?", "Q two?", "Q three?", "Q four?")
    val questionsGen: Gen[Seq[String]] = Gen.frequency(
      4 -> Gen.const(pool.take(3)),
      1 -> Gen.choose(0, 4).map(pool.take),
      1 -> Gen.const(Seq("Q one?", "Q one?", "Q two?"))
    )
    forAll(questionsGen, vectorGen, Gen.choose(-1, 1)) { (questions, original, extra) =>
      val count = math.max(0, questions.size + extra)
      forAll(Gen.listOfN(count, vectorGen)) { batch =>
        val metric = AnswerRelevancy(
          RagEvalFixtures.inTurn(Right(ujson.write(ujson.Arr.from(questions.map(ujson.Str(_)))))),
          embedder(original._2, batch.map(_._2)),
          model
        )
        // sound: finite, not all zero, and as long as every other embedding of the result (a short one alone is fine)
        val all = original +: batch
        val expected = questions.size == 3 && questions.distinct.size == 3 && batch.size == questions.size &&
          all.forall(v => v._1 == "good" || v._1 == "short") && all.map(_._2.size).distinct.size == 1
        val result = scoring(metric, Seq("c"))
        withClue(s"questions $questions, original ${original._1}, batch ${batch.map(_._1)}, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }
}
