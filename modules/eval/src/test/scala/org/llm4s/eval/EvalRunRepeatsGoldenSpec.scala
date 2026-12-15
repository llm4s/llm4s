package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import scala.concurrent.duration._

/**
 * A run with `repeats = 3` in run-record format 1 (docs/design/llm4s-eval.md, "The run record", "Choices made in slice
 * (g)"), pinned byte for byte. Format 1 is frozen (llm4s-eval shipped in 1.1.0): slice (g) writes repeats in the
 * per-repeat shape format 1 has had since slice (b), and the reader of 1.1.0 reads it.
 *
 * `run-format-1-repeats.json` was written from the format's description, before the code, by an independent script:
 * case `a` answers `a b`, `a b`, `a c` (exact match passes, passes, fails; mean pairwise Jaccard of the word sets
 * (1 + 1/3 + 1/3) / 3, written in each of the three slots, passing at 0.5); case `b` fails on repeat 1, so it keeps no
 * output, is missing for both metrics, and its error names the repeat.
 */
class EvalRunRepeatsGoldenSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def resource(name: String): String = {
    val in = getClass.getResourceAsStream(s"/org/llm4s/eval/$name")
    new String(in.readAllBytes(), StandardCharsets.UTF_8)
  }

  private val data = Dataset[String, String](
    id = DatasetId("ignored"),
    name = "repeats",
    description = "",
    examples = List(Example(ExampleId("b"), "q", Some("q")), Example(ExampleId("a"), "a b", Some("a b"))),
    createdAt = Instant.EPOCH
  )

  private val target = new Target[String, String] {
    val fingerprint: TargetFingerprint            = TargetFingerprint("by-repeat", "1")
    def cacheKey(input: String): String           = input
    def promptHash(input: String): Option[String] = None
    def run(input: String, context: CaseContext): Result[TargetOutput[String]] =
      (input, context.repeat) match {
        case ("a b", 2) => Right(TargetOutput("a c", Duration.Zero))
        case ("q", 1)   => Left(ValidationError("flaky", "the target failed"))
        case (in, _)    => Right(TargetOutput(in, Duration.Zero))
      }
  }

  private def normalised(run: EvalRun): EvalRun =
    run
      .withHeader(run.header.withLlm4sVersion("test"))
      .withCost(
        run.cost
          .withStartedAt(Instant.EPOCH)
          .withFinishedAt(Instant.EPOCH)
          .withCases(run.cost.cases.map(c => c.withLatencies(c.latencies.map(_ => Duration.Zero))))
      )

  private def written(run: EvalRun): String = {
    val path = Files.createTempDirectory("eval-golden-repeats").resolve("run.json")
    EvalRun.write(run, path).value
    new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
  }

  "A run with repeats = 3" should "write format 1 as pinned, byte for byte" in {
    val run = Eval
      .run(
        data,
        target,
        Seq(Scorers.exactMatch[String], SelfConsistency.jaccard[String, String](passAt = Some(0.5))),
        EvalOptions().withRepeats(3)
      )
      .value
    written(normalised(run)) shouldBe resource("run-format-1-repeats.json")
  }

  it should "be read back by format 1's reader to a run that writes the same bytes" in {
    val path = Files.createTempFile("eval-run-repeats", ".json")
    Files.write(path, resource("run-format-1-repeats.json").getBytes(StandardCharsets.UTF_8))
    val read = EvalRun.read(path).value
    read.header.repeats shouldBe 3
    read.cases.head.outputs.size shouldBe 3
    read.cases.head.scores.values.map(_.size).toSet shouldBe Set(3)
    written(read) shouldBe resource("run-format-1-repeats.json")
  }
}
