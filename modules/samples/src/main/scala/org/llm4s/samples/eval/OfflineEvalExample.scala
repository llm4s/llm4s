package org.llm4s.samples.eval

import org.llm4s.eval.{ ConsoleReport, Eval, EvalOptions, EvalRun, Meter, Scorers, Target }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, TokenUsage, UserMessage }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result

import java.nio.file.{ Path, Paths }
import java.time.Instant

/**
 * An evaluation of a prompt over a small golden set, with a scripted model: `Eval.run` runs the prompt on every case,
 * scores each answer with `Scorers.exactMatch`, and returns the run record, which `EvalRun.write` stores and
 * `ConsoleReport` prints. The model gets one capital wrong, so the pass rate is 2 of 3.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.eval.OfflineEvalExample"`
 */
object OfflineEvalExample {

  /** The golden set: a country and its capital. */
  val capitals: Dataset[String, String] = Dataset[String, String](
    id = DatasetId("capitals"),
    name = "capitals",
    description = "Capital cities",
    examples = List(
      Example(ExampleId("fr"), "France", Some("Paris")),
      Example(ExampleId("it"), "Italy", Some("Rome")),
      Example(ExampleId("jp"), "Japan", Some("Tokyo"))
    ),
    createdAt = Instant.EPOCH
  )

  /** A scripted model that answers Milan for Italy. */
  def scriptedModel(): ScriptedLLMClient = ScriptedLLMClient.respondingTo {
    case c if c.messages.last.content.contains("France") => Reply.text("Paris").withUsage(TokenUsage(20, 1, 21))
    case c if c.messages.last.content.contains("Italy")  => Reply.text("Milan").withUsage(TokenUsage(20, 1, 21))
    case c if c.messages.last.content.contains("Japan")  => Reply.text("Tokyo").withUsage(TokenUsage(20, 1, 21))
  }

  /** Runs the evaluation; every call goes through a metered client, so the limit counts them all. */
  def run(): Result[EvalRun] = {
    val meter  = new Meter
    val client = Eval.meter(scriptedModel(), meter)
    val target =
      Target.prompt[String]("capital-prompt", "1", client, ModelName("scripted-model"), CompletionOptions()) {
        country =>
          Conversation(
            Seq(SystemMessage("Answer with the capital city only."), UserMessage(s"What is the capital of $country?"))
          )
      }
    Eval.run(
      capitals,
      target,
      Seq(Scorers.exactMatch[String]),
      EvalOptions().withMeter(meter).withMaxCalls(100L).withLabels(Map("example" -> "offline"))
    )
  }

  def main(args: Array[String]): Unit = {
    val out: Path = Paths.get("target", "eval", "capitals.json")
    run().flatMap(r => EvalRun.write(r, out).map(_ => r)) match {
      case Right(r) =>
        println(ConsoleReport.render(r))
        println(s"Run record written to $out")
      case Left(error) =>
        println(s"Evaluation failed: ${error.formatted}")
        sys.exit(1)
    }
  }
}
