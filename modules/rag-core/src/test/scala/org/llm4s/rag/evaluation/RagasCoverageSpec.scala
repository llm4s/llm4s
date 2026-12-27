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

  it should "score a question generated twice: three units, by place (round 3)" in {
    val metric = AnswerRelevancy(
      RagEvalFixtures.inTurn(Right("""["Q one?", "Q one?", "Q two?"]""")),
      embedder(Seq(1.0, 0.0, 0.0), Seq(Seq(1.0, 0.0, 0.0), Seq(1.0, 0.0, 0.0), Seq(0.0, 1.0, 0.0))),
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

  // ---- round 3 (gate review 2, 2026-12-13): units are positional, a verdict must be readable ----

  private def metricAlone(metric: RAGASMetric, contexts: Seq[String], reference: Option[String]) =
    metric.evaluate(EvalSample(question, answer, contexts, reference)).map(_.score)

  private def faithfulJudge(claims: Seq[String], reply: String) = new RagEvalFixtures.ScriptedJudge((_, prompt) =>
    if (prompt.contains("Extract all factual claims from this text"))
      Right(ujson.write(ujson.Arr.from(claims.map(ujson.Str(_)))))
    else Right(reply)
  )

  private def tower   = "The Eiffel Tower's height is 330 meters"
  private def capital = "Paris is the capital of France."

  // the reviewer's paraphrase table: the metric reads row i as claim i, so a row's echoed text does not matter
  "RagasScorer on Faithfulness" should "score what the metric scores when rows echo the claims loosely" in {
    val variants = Seq(
      "verbatim"             -> Seq(capital, tower),
      "periods dropped"      -> Seq("Paris is the capital of France", tower + "."),
      "numbers echoed"       -> Seq(s"1. $capital", s"2. $tower"),
      "light rewording"      -> Seq("France's capital is Paris.", "The Eiffel Tower is 330 m tall"),
      "curly apostrophe"     -> Seq(capital, "The Eiffel Tower’s height is 330 meters"),
      "no-break space"       -> Seq("Paris is the capital of France.", tower),
      "the claims reordered" -> Seq(tower, capital)
    )
    for ((label, texts) <- variants) {
      val reply = ujson.write(ujson.Arr.from(texts.map(t => ujson.Obj("claim" -> t, "supported" -> true))))
      val alone = metricAlone(Faithfulness(faithfulJudge(Seq(capital, tower), reply)), Seq("ctx"), None).value
      val score = scoring(Faithfulness(faithfulJudge(Seq(capital, tower), reply)), Seq("ctx")).value.value
      withClue(label) {
        alone shouldBe 1.0
        score shouldBe alone
      }
    }
  }

  it should "score an answer that repeats a claim: two units, by place (review W3)" in {
    val reply =
      """[{"claim": "Paris is the capital", "supported": true}, {"claim": "Paris is the capital", "supported": true}]"""
    scoring(
      Faithfulness(faithfulJudge(Seq("Paris is the capital", "Paris is the capital"), reply)),
      Seq("ctx")
    ).value.value shouldBe
      1.0
  }

  it should "refuse rows with no verdict or an unreadable one, which the metric alone scores 0.0" in {
    for (
      reply <- Seq(
        s"""[{"claim": "$capital"}, {"claim": "$tower"}]""",
        s"""[{"claim": "$capital", "supported": "partially"}, {"claim": "$tower", "supported": true}]""",
        s"""[{"claim": "$capital", "supported": "unclear"}, {"claim": "$tower", "supported": false}]"""
      )
    ) withClue(reply) {
      metricAlone(Faithfulness(faithfulJudge(Seq(capital, tower), reply)), Seq("ctx"), None).value should be < 1.0
      scoring(Faithfulness(faithfulJudge(Seq(capital, tower), reply)), Seq("ctx")).isLeft shouldBe true
    }
  }

  it should "score batches each answered in full, and refuse one whose reply holds an extra row" in {
    def judge(second: String) = new RagEvalFixtures.ScriptedJudge((n, prompt) =>
      if (prompt.contains("Extract all factual claims from this text")) Right(s"""["$capital", "$tower"]""")
      else if (n == 1) Right("""[{"supported": true}]""")
      else Right(second)
    )
    scoring(new Faithfulness(judge("""[{"supported": false}]"""), batchSize = 1), Seq("ctx")).value.value shouldBe 0.5
    scoring(
      new Faithfulness(judge("""[{"supported": false}, {"supported": true}]"""), batchSize = 1),
      Seq("ctx")
    ).isLeft shouldBe
      true
  }

  private def recallJudge(facts: Seq[String], reply: String) = new RagEvalFixtures.ScriptedJudge((_, prompt) =>
    if (prompt.contains("Extract all key facts from this ground truth answer"))
      Right(ujson.write(ujson.Arr.from(facts.map(ujson.Str(_)))))
    else Right(reply)
  )

  "RagasScorer on ContextRecall" should "refuse a row with no covered verdict, which the metric alone scores 0.0" in {
    val reply = """[{"fact": "Paris is the capital", "source": 1}]"""
    metricAlone(
      ContextRecall(recallJudge(Seq("Paris is the capital"), reply)),
      Seq("ctx"),
      Some("Paris.")
    ).value shouldBe 0.0
    scoring(
      ContextRecall(recallJudge(Seq("Paris is the capital"), reply)),
      Seq("ctx"),
      Some("Paris.")
    ).isLeft shouldBe true
  }

  it should "ignore an uncovered fact's source, and refuse a covered fact's source 0 (the prompt numbers from 1)" in {
    val uncovered = """[{"fact": "Paris is the capital", "covered": false, "source": 0}]"""
    scoring(
      ContextRecall(recallJudge(Seq("Paris is the capital"), uncovered)),
      Seq("ctx"),
      Some("Paris.")
    ).value.value shouldBe
      0.0
    val covered = """[{"fact": "Paris is the capital", "covered": true, "source": 0}]"""
    scoring(
      ContextRecall(recallJudge(Seq("Paris is the capital"), covered)),
      Seq("ctx"),
      Some("Paris.")
    ).isLeft shouldBe true
    val named = """[{"fact": "the capital is Paris", "covered": true, "source": 1}]"""
    scoring(
      ContextRecall(recallJudge(Seq("Paris is the capital"), named)),
      Seq("ctx"),
      Some("Paris.")
    ).value.value shouldBe 1.0
  }

  "RagasScorer on ContextPrecision" should "refuse rows that are not objects, or have no relevant verdict, which the metric alone scores 0.0" in {
    for (reply <- Seq("[true, true, true]", """[{"index": 0}, {"index": 1}, {"index": 2}]""")) withClue(reply) {
      val contexts = Seq("a", "b", "c")
      metricAlone(ContextPrecision(RagEvalFixtures.inTurn(Right(reply))), contexts, Some("Paris")).value shouldBe 0.0
      scoring(ContextPrecision(RagEvalFixtures.inTurn(Right(reply))), contexts, Some("Paris")).isLeft shouldBe true
    }
  }

  // a known limit (review W1): the metric reads a row whose index sits under another key as its position
  it should "score a reply whose index is under another key as the metric does, by position (a known limit)" in {
    val reply =
      """[{"context_index": 2, "relevant": true}, {"context_index": 0, "relevant": true}, {"context_index": 1, "relevant": true}]"""
    scoring(
      ContextPrecision(RagEvalFixtures.inTurn(Right(reply))),
      Seq("a", "b", "c"),
      Some("Paris")
    ).value.value shouldBe 1.0
  }

  // ---- the properties: the oracle says, from the rule alone, whether the metric read one verdict on every unit ----

  /** A verdict as the judge may write it, and the verdict it reads as: `None` when it reads neither way. */
  private def verdictGen: Gen[(Option[ujson.Value], Option[Boolean])] = Gen.frequency(
    4 -> Gen
      .oneOf[ujson.Value](ujson.True, ujson.Str("true"), ujson.Str("Yes"), ujson.Str("1"), ujson.Num(1))
      .map(v => (Some(v), Some(true))),
    4 -> Gen
      .oneOf[ujson.Value](ujson.False, ujson.Str("no"), ujson.Str("FALSE"), ujson.Str("0"), ujson.Num(0))
      .map(v => (Some(v), Some(false))),
    1 -> Gen.const((None, None)),
    1 -> Gen
      .oneOf[ujson.Value](
        ujson.Str("partially"),
        ujson.Str("unclear"),
        ujson.Null,
        ujson.Num(2),
        ujson.Obj("value" -> true),
        ujson.Str("")
      )
      .map(v => (Some(v), None))
  )

  /** The text a row echoes for the unit at `pos`: verbatim, loosely, another unit's, or none. */
  private def echoGen(units: Seq[String], pos: Int): Gen[Option[String]] = {
    val own = units.lift(pos).getOrElse("an extra claim")
    Gen.oneOf(
      Some(own),
      Some(own.stripSuffix(".") + "."),
      Some(s"${pos + 1}. $own"),
      Some(s"It is stated that ${own.toLowerCase}"),
      Some(own.replace(' ', ' ').replace('\'', '’')),
      Some(units.reverse.headOption.getOrElse(own)),
      None
    )
  }

  /** A reply row: an object with the echo and the verdict under `verdictKey`, or (rarely) a value that is no object. */
  private def rowGen(
    units: Seq[String],
    pos: Int,
    textKey: String,
    verdictKey: String
  ): Gen[(ujson.Value, Option[Boolean])] =
    Gen.frequency(
      12 -> (for {
        echo    <- echoGen(units, pos)
        verdict <- verdictGen
      } yield (
        ujson.Obj.from(echo.map(e => textKey -> ujson.Str(e)).toSeq ++ verdict._1.map(v => verdictKey -> v).toSeq),
        verdict._2
      )),
      1 -> Gen.oneOf[ujson.Value](ujson.True, ujson.Str("yes"), ujson.Arr()).map(v => (v, None))
    )

  private def replyGen(
    units: Seq[String],
    textKey: String,
    verdictKey: String
  ): Gen[Seq[(ujson.Value, Option[Boolean])]] =
    Gen
      .frequency(5 -> Gen.const(units.size), 2 -> Gen.choose(0, units.size + 2))
      .flatMap(n =>
        Gen.sequence[Seq[(ujson.Value, Option[Boolean])], (ujson.Value, Option[Boolean])](
          (0 until n).map(rowGen(units, _, textKey, verdictKey))
        )
      )

  private def unitsGen3: Gen[Seq[String]] = Gen.frequency(
    5 -> Gen.choose(1, 3).map(n => claimPool.take(n)),
    1 -> Gen.const(Seq(claimPool.head, claimPool.head)), // a unit that repeats: two units, by place
    1 -> Gen.const(Seq.empty)
  )

  "Faithfulness through RagasScorer" should "score exactly when every claim has one row with a readable verdict" in {
    forAll(unitsGen3) { claims =>
      forAll(replyGen(claims, "claim", "supported")) { rows =>
        val reply    = ujson.write(ujson.Arr.from(rows.map(_._1)))
        val expected = claims.nonEmpty && rows.size == claims.size && rows.forall(_._2.isDefined)
        val result   = scoring(new Faithfulness(faithfulJudge(claims, reply), batchSize = 10), Seq("ctx"))
        withClue(s"claims $claims, reply $reply, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }

  "ContextRecall through RagasScorer" should "score exactly when every fact has one row with a readable verdict, a covered one's source in range" in {
    val contexts = Seq("Paris is the capital.", "France is in Europe.")
    val sourceGen: Gen[Option[ujson.Value]] =
      Gen.frequency(
        4 -> Gen.choose(1, 2).map(i => Some(ujson.Num(i))),
        2 -> Gen.oneOf(None, Some(ujson.Null)),
        1 -> Gen.oneOf(0, 3, -1).map(i => Some(ujson.Num(i)))
      )
    forAll(unitsGen3) { facts =>
      forAll(replyGen(facts, "fact", "covered"), Gen.listOfN(6, sourceGen)) { (rows, sources) =>
        val withSources = rows.zipWithIndex.map { case ((row, readable), i) =>
          val s = sources(i % sources.size)
          val r = row.objOpt.fold(row)(o => ujson.Obj.from(o.toSeq ++ s.map("source" -> _).toSeq))
          (r, readable, s)
        }
        val sourcesOk = withSources.forall { case (_, verdict, s) =>
          !verdict.contains(true) || s.forall(v => v.isNull || v.numOpt.exists(n => n >= 1 && n <= contexts.size))
        }
        val reply    = ujson.write(ujson.Arr.from(withSources.map(_._1)))
        val expected = facts.nonEmpty && rows.size == facts.size && rows.forall(_._2.isDefined) && sourcesOk
        val result   = scoring(ContextRecall(recallJudge(facts, reply)), contexts, Some("Paris, in Europe."))
        withClue(s"facts $facts, reply $reply, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }

  "ContextPrecision through RagasScorer" should "score exactly when the indices read cover every context once, each with a readable verdict" in {
    forAll(Gen.choose(1, 4)) { k =>
      val rowGen3: Gen[(ujson.Value, Option[Int], Boolean)] = Gen.frequency(
        10 -> (for {
          index   <- Gen.frequency(6 -> Gen.choose(0, k).map(Some(_)), 1 -> Gen.const(Some(-1)), 2 -> Gen.const(None))
          key     <- Gen.frequency(8 -> Gen.const("index"), 1 -> Gen.const("context_index"))
          verdict <- verdictGen
        } yield (
          ujson.Obj.from(index.map(i => key -> ujson.Num(i)).toSeq ++ verdict._1.map("relevant" -> _).toSeq),
          index.filter(_ => key == "index"),
          verdict._2.isDefined
        )),
        1 -> Gen.oneOf[ujson.Value](ujson.True, ujson.Str("relevant")).map(v => (v, None, false))
      )
      val replies = Gen.frequency(
        3 -> Gen.choose(0, k + 2).flatMap(n => Gen.listOfN(n, rowGen3)),
        2 -> Gen.listOfN(k, rowGen3),
        1 -> Gen.const((0 until k).map(i => (ujson.Obj("index" -> i, "relevant" -> true): ujson.Value, Some(i), true))),
        1 -> Gen.const((1 to k).map(i => (ujson.Obj("index" -> i, "relevant" -> "no"): ujson.Value, Some(i), true)))
      )
      forAll(replies) { rows =>
        val reply = ujson.write(ujson.Arr.from(rows.map(_._1)))
        // the metric's documented reading: a row with no index (under that key) takes its position; one-based only on
        // unambiguous evidence (no 0, every index in 1..k, and k itself)
        val read = rows.zipWithIndex.map { case ((_, i, _), pos) => i.getOrElse(pos) }
        val shift =
          if (read.nonEmpty && !read.contains(0) && read.contains(k) && read.forall(i => i >= 1 && i <= k)) 1 else 0
        val expected = read.map(_ - shift).sorted == (0 until k) && rows.forall(_._3)
        val result =
          scoring(
            ContextPrecision(RagEvalFixtures.inTurn(Right(reply))),
            (0 until k).map(i => s"context $i"),
            Some("Paris")
          )
        withClue(s"k $k, reply $reply, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }

  "AnswerRelevancy through RagasScorer" should "score exactly when each requested question has one sound embedding" in {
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
      1 -> Gen.const(Seq("Q one?", "Q one?", "Q two?")) // a question generated twice: three units, by place
    )
    forAll(questionsGen, vectorGen, Gen.choose(-1, 1)) { (questions, original, extra) =>
      val count = math.max(0, questions.size + extra)
      forAll(Gen.listOfN(count, vectorGen)) { batch =>
        val metric = AnswerRelevancy(
          RagEvalFixtures.inTurn(Right(ujson.write(ujson.Arr.from(questions.map(ujson.Str(_)))))),
          embedder(original._2, batch.map(_._2)),
          model
        )
        // sound: finite, not all zero, and as long as every other embedding of the result
        val all = original +: batch
        val expected = questions.size == 3 && batch.size == questions.size &&
          all.forall(v => v._1 == "good" || v._1 == "short") && all.map(_._2.size).distinct.size == 1
        val result = scoring(metric, Seq("c"))
        withClue(s"questions $questions, original ${original._1}, batch ${batch.map(_._1)}, result $result") {
          result.isRight shouldBe expected
        }
      }
    }
  }
}
