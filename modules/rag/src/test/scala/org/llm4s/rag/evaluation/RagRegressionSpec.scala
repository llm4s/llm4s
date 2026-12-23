package org.llm4s.rag.evaluation

import org.llm4s.error.NetworkError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.eval.{ Eval, EvalRun, EvalSuite, Regression, Scorer, Threshold }
import org.llm4s.rag.evaluation.metrics.Faithfulness
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.events.{ Event, TestFailed, TestSucceeded }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.{ Args, ConfigMap, EitherValues, Reporter }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import java.time.Instant
import scala.collection.mutable.ListBuffer

/**
 * Review B1 (2026-12-13): a RAGAS judge that fails on some cases must not become a baseline, whichever `RagasScorer`
 * overload made the scorer. `Regression` reads "judge" from the fingerprint, so both forms carry a `JudgeRecord`.
 */
class RagRegressionSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val claims  = """["Paris is the capital of France"]"""
  private val verdict = """[{"claim": "Paris is the capital of France", "supported": true}]"""

  /** A Faithfulness judge that fails every call whose prompt holds BETA, and answers the others. */
  private def betaFails = new RagEvalFixtures.ScriptedJudge((_, prompt) =>
    if (prompt.contains("BETA")) Left(NetworkError("the judge is down for BETA", None, "test"))
    else if (prompt.contains("Extract all factual claims from this text")) Right(claims)
    else Right(verdict)
  )

  private val cases = Dataset[String, String](
    id = DatasetId("rag"),
    name = "rag",
    description = "",
    examples = List(
      Example[String, String](ExampleId("a"), "What is the capital of France?", None),
      Example[String, String](ExampleId("b"), "BETA: what is the capital of France?", None),
      Example[String, String](ExampleId("c"), "Which city is France's capital?", None)
    ),
    createdAt = Instant.EPOCH
  )

  /** The answer quotes the question, so case b's answer, and so its judge prompts, contain BETA. */
  private val target =
    RagTarget.of("rag", "1")(q => Right(RagOutput(s"$q Paris is the capital of France.", Seq("Paris."))))

  private def runWith(scorer: Scorer[String, String, RagOutput]): EvalRun =
    Eval.run(cases, target, Seq(scorer)).value

  for (
    (form, scorer) <- Seq(
      "RagasScorer(metric)"             -> (() => RagasScorer(Faithfulness(betaFails))),
      "RagasScorer(metric, judgeModel)" -> (() => RagasScorer(Faithfulness(betaFails), ModelName("judge-model")))
    )
  )
    "A RAGAS judge that erred on one case" should s"not be a baseline, nor pass a check against itself, with $form" in {
      val run = runWith(scorer())
      run.metric("ragas.faithfulness").get.errors shouldBe 1
      val problems = Regression.baselineProblems(run)
      problems.exists(p => p.contains("the judge ragas.faithfulness erred on b")) shouldBe true
      Regression.check(run, run, Nil).passed shouldBe false
    }

  it should "be refused by EvalSuite's baseline update" in {
    val out      = Files.createTempDirectory("rag-eval-suite")
    val baseline = out.resolve("baseline.json")
    final class Probe extends AnyFunSuite with EvalSuite {
      override protected def evalOutputDir: Path = out
      evaluate("rag faithfulness")(
        dataset = Right(cases),
        target = target,
        scorers = Seq(RagasScorer(Faithfulness(betaFails))),
        baseline = baseline,
        thresholds = Seq(Threshold.MaxDrop("ragas.faithfulness", 0.05))
      )
    }
    val events = ListBuffer.empty[Event]
    val reporter = new Reporter {
      def apply(event: Event): Unit = synchronized(events += event)
    }
    new Probe().run(None, Args(reporter, configMap = ConfigMap("llm4s.eval.update" -> "true")))
    events.count(_.isInstanceOf[TestSucceeded]) shouldBe 0
    events.collect { case f: TestFailed => f.message }.mkString should include("ragas.faithfulness")
    Files.exists(baseline) shouldBe false
  }

  // Review W2: a known limit, pinned so a change to it is seen. llm4s-eval records an error's message, not its kind, and
  // excuses only a scorer with no judge; a case refused for want of a reference is therefore a judge error.
  "A context metric on a dataset mixing cases with and without ground truth" should
    "not make a baseline (the documented limit: split the dataset)" in {
      val mixed = cases.copy(examples =
        List(
          Example[String, String](ExampleId("a"), "What is the capital of France?", Some("Paris.")),
          Example[String, String](ExampleId("c"), "Which city is France's capital?", None)
        )
      )
      def recall = RagEvalFixtures.inTurn(
        Right("""["Paris is the capital"]"""),
        Right("""[{"fact": "Paris is the capital", "covered": true, "source": 1}]""")
      )
      val run = Eval
        .run(mixed, target, Seq(RagasScorer(org.llm4s.rag.evaluation.metrics.ContextRecall(recall))))
        .value
      run.metric("ragas.context_recall").get.n shouldBe 1
      run.metric("ragas.context_recall").get.errors shouldBe 1
      Regression.baselineProblems(run).exists(_.contains("ragas.context_recall")) shouldBe true
      val split = mixed.copy(examples = mixed.examples.filter(_.referenceOutput.isDefined))
      val ok = Eval.run(split, target, Seq(RagasScorer(org.llm4s.rag.evaluation.metrics.ContextRecall(recall)))).value
      Regression.baselineProblems(ok) shouldBe Vector.empty
    }
}
