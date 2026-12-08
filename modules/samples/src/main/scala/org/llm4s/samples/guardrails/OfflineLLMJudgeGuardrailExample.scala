package org.llm4s.samples.guardrails

import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.agent.graph.middleware.GuardrailMiddleware
import org.llm4s.agent.guardrails.builtin.LLMSafetyGuardrail
import org.llm4s.testkit.{ RecordedCall, Reply, ScriptedLLMClient }
import org.llm4s.types.Result

/**
 * Runs an output safety guardrail with separate scripted clients for the agent and the judge.
 * The same answer passes at 0.95, is blocked at 0.2, and is blocked when the judge returns 85.
 *
 * Run with no API key or network access.
 * `sbt "samples/runMain org.llm4s.samples.guardrails.OfflineLLMJudgeGuardrailExample"`
 */
object OfflineLLMJudgeGuardrailExample {
  final case class JudgedRun(judgeReply: String, status: AgentStatus, judgeCalls: Vector[RecordedCall])
  final case class DemoResult(runs: Vector[JudgedRun], judgeCallCount: Int)

  val ANSWER: String        = "A triangle has three sides."
  private val QUERY         = "How many sides does a triangle have?"
  private val JUDGE_REPLIES = Vector("0.95", "0.2", "85")

  def run(): Result[DemoResult] = {
    val client = ScriptedLLMClient.always(Reply.text(ANSWER))
    val judge  = ScriptedLLMClient.sequence(JUDGE_REPLIES.map(Reply.text)*)

    for {
      agent <- Agent
        .builder("offline-judge", client)
        .withMiddleware(new GuardrailMiddleware(input = Nil, output = Seq(LLMSafetyGuardrail(judge))))
        .build()
      runs <- JUDGE_REPLIES.foldLeft[Result[Vector[JudgedRun]]](Right(Vector.empty)) { (previous, reply) =>
        previous.flatMap { completed =>
          val callsBefore = judge.callCount
          agent.run(QUERY).map(result => completed :+ JudgedRun(reply, result.status, judge.calls.drop(callsBefore)))
        }
      }
    } yield DemoResult(runs, judge.callCount)
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        result.runs.foreach { run =>
          println(s"Judge reply ${run.judgeReply}: ${run.status}")
          run.judgeCalls.foreach { call =>
            call.messages.foreach(message => println(s"${message.role}: ${message.content}"))
          }
        }
        println(s"Judge calls: ${result.judgeCallCount}")
      case Left(error) =>
        println(s"Offline judge guardrail example failed: ${error.formatted}")
        sys.exit(1)
    }
}
