package org.llm4s.samples.context

import org.llm4s.context.{ ArtifactStore, ConversationTokenCounter }
import org.llm4s.error.ProcessingError
import org.llm4s.types.{ ArtifactKey, Result }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The sample, run for real on its fixtures: every scenario is reported, and a failed one fails the run. */
class DeterministicCompressionExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  private lazy val tokenCounter = ConversationTokenCounter.cl100k().value
  private lazy val results      = DeterministicCompressionExample.runCompressionTests(tokenCounter).value.results

  "DeterministicCompressionExample" should "report all ten scenarios: five fixtures, subjective edits off and on" in {
    val expected = for {
      fixture    <- Seq("largeRealistic", "toolHeavy", "repetitive", "mixed", "smallVerbose")
      subjective <- Seq(false, true)
    } yield s"$fixture (subjective=$subjective)"

    results.map(_.testName) shouldBe expected
  }

  it should "externalize toolHeavy's tool output and reach its cap" in {
    val toolHeavy = results.filter(_.testName.startsWith("toolHeavy"))

    toolHeavy should have size 2
    all(toolHeavy.map(_.artifactCount)) should be >= 1
    all(toolHeavy.map(_.capAchieved)) shouldBe true
  }

  it should "fail the run, instead of dropping the scenario, when the artifact store fails" in {
    val failure = ProcessingError("store", "disk full")
    val failingStore = () =>
      new ArtifactStore {
        def store(key: ArtifactKey, content: String): Result[Unit] = Left(failure)
        def retrieve(key: ArtifactKey): Result[Option[String]]     = Right(None)
        def exists(key: ArtifactKey): Boolean                      = false
      }

    DeterministicCompressionExample.runCompressionTests(tokenCounter, failingStore).left.value.message should include(
      "disk full"
    )
  }
}
