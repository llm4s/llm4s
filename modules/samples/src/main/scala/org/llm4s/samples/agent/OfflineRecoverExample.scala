package org.llm4s.samples.agent

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ GraphError, ThreadId }
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolOutcome, ToolSet }
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.llmconnect.model.{ ToolCall, ToolCallId }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import upickle.default.ReadWriter

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }

/**
 * Shows `agent.recover`: a tool returns `ToolOutcome.Fatal`, the run fails with `GraphError.ToolFailed`, and once the
 * cause is fixed, `recover` continues the same thread. The tool that already succeeded in that turn is not run again,
 * and the model is not asked again for the turn's tool calls.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.agent.OfflineRecoverExample"`
 */
object OfflineRecoverExample {
  final case class NoArgs() derives ReadWriter

  /**
   * What the sample did, for `main` to print and for the spec to check.
   *
   * @param failure      the error the first run ended with
   * @param answer       the answer of the recovered run
   * @param readRuns     how many times `read_config` ran
   * @param deployRuns   how many times `deploy` ran
   * @param modelCalls   how many times the model was called
   */
  final case class RecoverResult(
    failure: LLMError,
    answer: String,
    readRuns: Int,
    deployRuns: Int,
    modelCalls: Int
  )

  private val DeployThread = ThreadId("deploy-1")
  val Answer               = "Deployed with the current config."

  private def noArgsSpec(name: String, description: String): AgentToolSpec[NoArgs] =
    AgentToolSpec[NoArgs](name, description, Schema.`object`[NoArgs]("No arguments"))

  private def readConfig(runs: AtomicInteger): AgentTool[NoArgs] =
    AgentTool(noArgsSpec("read_config", "Reads the deployment config")) { (_, _) =>
      runs.incrementAndGet()
      ToolOutcome.success(ToolContent.Json(ujson.Obj("replicas" -> 2)))
    }

  private def deploy(runs: AtomicInteger, unreachable: AtomicBoolean): AgentTool[NoArgs] =
    AgentTool(noArgsSpec("deploy", "Deploys the service")) { (_, _) =>
      runs.incrementAndGet()
      if (unreachable.get) ToolOutcome.Fatal(ValidationError("deploy", "target unreachable"))
      else ToolOutcome.success(ToolContent.Json(ujson.Obj("deployed" -> true)))
    }

  /** The failed node's cause, which is where a tool's failure is. */
  private def causeOf(error: LLMError): LLMError = error match {
    case GraphError.NodeFailed(_, _, cause) => cause
    case other                              => other
  }

  def run(): Result[RecoverResult] = {
    val readRuns    = new AtomicInteger()
    val deployRuns  = new AtomicInteger()
    val unreachable = new AtomicBoolean(true)
    val client = ScriptedLLMClient.sequence(
      Reply.toolCalls(
        ToolCall(ToolCallId("read-1"), "read_config", ujson.Obj()),
        ToolCall(ToolCallId("deploy-call"), "deploy", ujson.Obj())
      ),
      Reply.text(Answer)
    )

    for {
      tools <- ToolSet.of(readConfig(readRuns), deploy(deployRuns, unreachable))
      agent <- Agent.builder("deployer", client).withToolSet(tools).build()
      failure <- agent.run(DeployThread, "Deploy it") match {
        case Left(error) => Right(causeOf(error))
        case Right(result) =>
          Left(ValidationError("recover example", s"expected the first run to fail, got ${result.status}"))
      }
      _ = unreachable.set(false)
      recovered <- agent.recover(DeployThread)
      answer <- recovered.answer.toRight(
        ValidationError("recover example", s"expected an answer, got ${recovered.status}")
      )
    } yield RecoverResult(failure, answer, readRuns.get, deployRuns.get, client.callCount)
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        println(s"first run failed: ${result.failure.message}")
        println(s"recovered answer: ${result.answer}")
        println(s"read_config ran ${result.readRuns} time(s), deploy ran ${result.deployRuns} time(s)")
        println(s"model calls: ${result.modelCalls}")
      case Left(error) =>
        println(s"Recover example failed: ${error.formatted}")
        sys.exit(1)
    }
}
