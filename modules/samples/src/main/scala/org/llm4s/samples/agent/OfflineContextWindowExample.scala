package org.llm4s.samples.agent

import org.llm4s.agent.graph.middleware.ContextWindowMiddleware
import org.llm4s.agent.{ Agent, ContextWindowConfig, PruningStrategy }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.UserMessage
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.Result

/**
 * Shows what `ContextWindowMiddleware` does: the thread keeps the whole conversation, while a model call is sent
 * only a window of it once the conversation no longer fits. The same eight-turn conversation is run once per pruning
 * strategy against a scripted model, and the sample compares what the thread stores with what the last model call
 * received.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.agent.OfflineContextWindowExample"`
 */
object OfflineContextWindowExample {

  /**
   * One strategy's run, for `main` to print and for the spec to check.
   *
   * @param strategy      the pruning strategy's name
   * @param stored        how many messages the thread stores after the conversation
   * @param sent          how many messages the last model call received
   * @param userMessages  the user messages the last model call received, oldest first
   */
  final case class WindowFigures(strategy: String, stored: Int, sent: Int, userMessages: Vector[String])

  val First: String = "What's the weather in Paris?"

  val FollowUps: Vector[String] = Vector(
    "And in London?",
    "How about Tokyo?",
    "What about New York?",
    "And Sydney?",
    "Which of these cities is the warmest?",
    "Which is the coldest?",
    "Should I pack an umbrella for Paris?"
  )

  /** The most messages each model call is sent, apart from the current turn. */
  val MaxMessages = 6

  /** The three strategies, each with the window it runs under. */
  val Strategies: Vector[(String, ContextWindowConfig)] = Vector(
    "OldestFirst" -> ContextWindowConfig(
      maxMessages = Some(MaxMessages),
      pruningStrategy = PruningStrategy.OldestFirst
    ),
    "MiddleOut" -> ContextWindowConfig(maxMessages = Some(MaxMessages), pruningStrategy = PruningStrategy.MiddleOut),
    "RecentTurnsOnly(2)" -> ContextWindowConfig(
      maxMessages = Some(MaxMessages),
      minRecentTurns = 2,
      pruningStrategy = PruningStrategy.RecentTurnsOnly(2)
    )
  )

  private def runWith(name: String, config: ContextWindowConfig): Result[WindowFigures] = {
    val client = ScriptedLLMClient.always(Reply.text("ok"))
    for {
      agent  <- Agent.builder("weather", client).withMiddleware(new ContextWindowMiddleware(config)).build()
      result <- agent.runMultiTurn(First, FollowUps)
      last   <- client.lastCall.toRight(ValidationError("context window example", "the model was never called"))
    } yield WindowFigures(
      strategy = name,
      stored = result.messages.size,
      sent = last.messages.size,
      userMessages = last.messages.collect { case m: UserMessage => m.content }.toVector
    )
  }

  def run(): Result[Vector[WindowFigures]] =
    Strategies.foldLeft[Result[Vector[WindowFigures]]](Right(Vector.empty)) { case (acc, (name, config)) =>
      acc.flatMap(done => runWith(name, config).map(done :+ _))
    }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(figures) =>
        figures.foreach { f =>
          println(s"${f.strategy}:")
          println(s"  messages stored in the thread:   ${f.stored}")
          println(s"  messages sent on the last call:  ${f.sent}")
          println(s"  first user message the model saw: ${f.userMessages.headOption.getOrElse("(none)")}")
        }
      case Left(error) =>
        println(s"Context window example failed: ${error.formatted}")
        sys.exit(1)
    }
}
