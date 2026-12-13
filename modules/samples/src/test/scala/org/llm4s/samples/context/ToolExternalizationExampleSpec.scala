package org.llm4s.samples.context

import org.llm4s.context.{ ArtifactStore, ConversationTokenCounter }
import org.llm4s.error.ProcessingError
import org.llm4s.types.{ ArtifactKey, Result }
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The sample, run for real on its tool messages: every message is reported, and a failed one fails the run. */
class ToolExternalizationExampleSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private lazy val tokenCounter = ConversationTokenCounter.cl100k().value
  private lazy val byThreshold =
    ToolExternalizationExample
      .runExternalizationTests(tokenCounter)
      .value
      .thresholdResults
      .map(r => r.threshold -> r)
      .toMap

  private val messages =
    Seq("Large JSON API Response", "System Logs", "Error Stack Trace", "Binary Image Data", "Database Query Result")

  "ToolExternalizationExample" should "report all five tool messages at both thresholds" in {
    byThreshold.keySet shouldBe Set(2048L, 8192L)
    byThreshold(2048L).messageResults.map(_.description) shouldBe messages
    byThreshold(8192L).messageResults.map(_.description) shouldBe messages
  }

  it should "externalize the large JSON output at 2 KB" in {
    byThreshold(2048L).messageResults
      .find(_.description == "Large JSON API Response")
      .value
      .wasExternalized shouldBe true
  }

  it should "externalize fewer messages at 8 KB than at 2 KB" in {
    byThreshold(8192L).artifactCount should be < byThreshold(2048L).artifactCount
  }

  it should "count as artifacts exactly the messages it reports as externalized" in {
    byThreshold.values.foreach(r => r.artifactCount shouldBe r.messageResults.count(_.wasExternalized))
  }

  it should "fail the run, instead of dropping the message, when the artifact store fails" in {
    val failure = ProcessingError("store", "disk full")
    val failingStore = () =>
      new ArtifactStore {
        def store(key: ArtifactKey, content: String): Result[Unit] = Left(failure)
        def retrieve(key: ArtifactKey): Result[Option[String]]     = Right(None)
        def exists(key: ArtifactKey): Boolean                      = false
      }

    ToolExternalizationExample.runExternalizationTests(tokenCounter, failingStore).left.value.message should include(
      "disk full"
    )
  }
}
