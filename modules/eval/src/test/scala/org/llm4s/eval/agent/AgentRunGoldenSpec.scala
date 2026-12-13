package org.llm4s.eval.agent

import org.llm4s.agent.Agent
import org.llm4s.agent.guardrails.builtin.LengthCheck
import org.llm4s.eval.{ Eval, EvalRun, Scorers }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.model.{ Conversation, MessageRole, TokenUsage }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import scala.concurrent.duration.Duration

/**
 * An agent run in run-record format 1, pinned byte for byte: the encoding of `AgentOutcome` and `OutcomeStatus` in a
 * case's outputs, which the design leaves for slice (e) to pin ("Choices made in slice (b)").
 *
 * `run-format-1-agent.json` was written before the code by an independent script from the format's description (the
 * same canonical encoding, layout, Wilson interval and bootstrap as `EvalRunGoldenSpec`'s files) and from what the run
 * below must do: `add` completes with one tool call, `big` is blocked by `LengthCheck` before any model call, `loop`
 * spends its two steps calling the tool.
 */
class AgentRunGoldenSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def resource(name: String): String =
    new String(getClass.getResourceAsStream(s"/org/llm4s/eval/$name").readAllBytes(), StandardCharsets.UTF_8)

  private val sums = Dataset[String, String](
    id = DatasetId("ignored"),
    name = "sums",
    description = "",
    examples = List(
      Example(ExampleId("loop"), "Keep adding", Some("5")),
      Example(ExampleId("add"), "What is 2 plus 3?", Some("5")),
      Example(ExampleId("big"), "Please add two and three, then add the result to itself", Some("5"))
    ),
    createdAt = Instant.EPOCH
  )

  private val add = ToolBuilder[ujson.Value](
    "add",
    "Adds two whole numbers",
    Schema
      .`object`[Map[String, Any]]("two numbers")
      .withRequiredField("a", Schema.integer("first"))
      .withRequiredField("b", Schema.integer("second"))
  ).withHandler(p => p.getInt("a").flatMap(a => p.getInt("b").map(b => ujson.Obj("sum" -> (a + b))))).build().value

  private def asked(c: Conversation, text: String): Boolean =
    c.messages.exists(m => m.role == MessageRole.User && m.content.contains(text))

  private val client = ScriptedLLMClient.respondingTo {
    case c if asked(c, "Keep adding") => Reply.toolCall("add", """{"a":1,"b":1}""").withUsage(TokenUsage(10, 2, 12))
    case c if c.messages.exists(_.role == MessageRole.Tool) => Reply.text("5").withUsage(TokenUsage(12, 1, 13))
    case _ => Reply.toolCall("add", """{"a":2,"b":3}""").withUsage(TokenUsage(10, 2, 12))
  }

  private val agent = Agent
    .builder("calc", client)
    .withTools(ToolRegistry.of(Seq(add)).value)
    .withInputGuardrails(LengthCheck(1, 40))
    .withMaxSteps(2)
    .build()
    .value

  private val scorers = Seq(
    Trajectory.calledTools[String, String](Seq("add"), ToolOrder.InOrder),
    Trajectory.status[String, String](OutcomeStatus.Completed),
    Trajectory.onAnswer(Scorers.exactMatch[String])
  )

  /** The run with what changes between runs set to fixed values: the llm4s version, the times and the latencies. */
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
    val path = Files.createTempDirectory("eval-agent-golden").resolve("run.json")
    EvalRun.write(run, path).value
    new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
  }

  "An agent run" should "be written as format 1 pins it, outcomes and statuses included, byte for byte" in {
    val run = Eval.run(sums, AgentTarget("calc", "1", agent), scorers).value
    written(normalised(run)) shouldBe resource("run-format-1-agent.json")
  }

  it should "read back to a run that writes the same bytes, and its outputs back to the outcomes" in {
    val path = Files.createTempFile("eval-agent", ".json")
    Files.write(path, resource("run-format-1-agent.json").getBytes(StandardCharsets.UTF_8))
    val run = EvalRun.read(path).value
    written(run) shouldBe resource("run-format-1-agent.json")
    run.cases.map(c => upickle.default.read[AgentOutcome](c.outputs.head).status) shouldBe
      Vector(OutcomeStatus.Completed, OutcomeStatus.Blocked("LengthCheck"), OutcomeStatus.StepLimitReached)
  }
}
