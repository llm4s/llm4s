package org.llm4s.agent

import org.llm4s.agent.graph.GraphError
import org.llm4s.agent.graph.StateUpdate
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolOutcome, ToolSuccess }
import org.llm4s.llmconnect.model.ToolMessage
import org.llm4s.toolapi.{ Schema, ToolBuilder }
import org.scalatest.LoneElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

/**
 * A tool that throws a `LinkageError` or a `StackOverflowError` fails its call, and the model is told, as
 * `MCPServer` tells its client; the run does not crash. Another error of the JVM still crashes it (#4691).
 */
class AgentToolThrowablesSpec extends AnyFlatSpec with Matchers with LoneElement {

  import AgentFixture._
  import SpecTools._

  private def deep(n: Int): Int = if (n == 0) 0 else 1 + deep(n - 1)

  private def succeeded(value: ujson.Value): ToolOutcome =
    ToolOutcome.Success(ToolSuccess(ToolContent.Json(value), StateUpdate.empty))

  private val recurse = tool("recurse")((_, _) => succeeded(ujson.Num(deep(Int.MaxValue))))
  private val missing = tool("missing")((_, _) => throw new NoClassDefFoundError("com/example/Missing"))
  private val ok      = tool("ok")((_, _) => succeeded(ujson.Str("fine")))

  /** `tool`, with a timeout, so that it runs on a fork of its own. */
  private def timed(tool: AgentTool[Text]): AgentTool[Text] =
    AgentTool(spec(tool.spec.name).withTimeout(30.seconds))((args, context) => tool.execute(args, context))

  /** Runs `calls` in one model turn, then answers; returns the run's answer and what the model was then sent. */
  private def afterCalls(
    tools: AgentTool[?]*
  )(calls: org.llm4s.llmconnect.model.ToolCall*): (Option[String], Seq[String]) = {
    val client = ScriptedLLMClient.of(calling(calls*), CompletionFixture.simple("done"))
    val agent  = built(Agent.builder("assistant", client).withToolSet(set(tools*)))
    val result = agent.run("go").value
    result.answer -> client.sent(1).collect { case message: ToolMessage => message.content }
  }

  "A tool that overflows its stack" should "fail its call, and the run carry on" in {
    val (answer, results) = afterCalls(recurse, ok)(call("c1", "recurse"))
    answer shouldBe Some("done")
    results.loneElement should include("StackOverflowError")
  }

  it should "do so with a timeout too, and beside another call" in {
    val (answer, results) = afterCalls(timed(recurse), ok)(call("c1", "recurse"), call("c2", "ok"))
    answer shouldBe Some("done")
    results should have size 2
    results.head should include("StackOverflowError")
    results(1) should include("fine")
  }

  "A tool whose class is missing" should "fail its call, and the run carry on, with or without a timeout" in {
    for (tool <- Seq(missing, timed(missing))) {
      val (answer, results) = afterCalls(tool, ok)(call("c1", "missing"))
      answer shouldBe Some("done")
      results.loneElement should include("com/example/Missing")
    }
  }

  "A core ToolFunction that overflows its stack" should "fail its call too" in {
    val function = ToolBuilder[String]("legacy", "A core tool", Schema.`object`[Map[String, Any]]("No parameters"))
      .withHandler(_ => Right(deep(Int.MaxValue).toString))
      .build()
      .fold(e => fail(e.message), identity)
    val (answer, results) = afterCalls(AgentTool.fromToolFunction(function))(
      org.llm4s.llmconnect.model.ToolCall(org.llm4s.llmconnect.model.ToolCallId("c1"), "legacy", ujson.Obj())
    )
    answer shouldBe Some("done")
    results.loneElement should include("StackOverflowError")
  }

  "A tool that meets an error of the JVM" should "still crash the run" in {
    val oom    = tool("oom")((_, _) => throw new OutOfMemoryError("simulated"))
    val client = ScriptedLLMClient.of(calling(call("c1", "oom")), CompletionFixture.simple("done"))
    val agent  = built(Agent.builder("assistant", client).withToolSet(set(oom)))
    agent.run("go").error match {
      case GraphError.RunCrashed(_, cause) => cause shouldBe an[OutOfMemoryError]
      case other                           => fail(s"expected the run to crash, got $other")
    }
    client.callCount shouldBe 1
  }
}
