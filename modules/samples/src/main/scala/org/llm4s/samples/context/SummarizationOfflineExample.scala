package org.llm4s.samples.context

import org.llm4s.agent.{ Agent, AgentResult }
import org.llm4s.agent.harness.{ SummarizationMiddleware, SummaryCompressor, SummaryTrigger }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.AssistantMessage
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * Shows how `SummarizationMiddleware` shortens the request sent to the model while the thread keeps
 * the complete conversation across five turns.
 *
 * Run offline with no API key:
 * `sbt "samples/runMain org.llm4s.samples.context.SummarizationOfflineExample"`
 */
object SummarizationOfflineExample {
  final case class Turn(sent: Int, hasSummary: Boolean, stored: Int, summaryCalls: Int)

  private val Summary = "The user is planning a trip to Lisbon in May."
  private val Replies =
    Vector("Try Baixa.", "Take the metro.", "Explore Alfama.", "Try a pastel de nata.", "Visit Sintra.")

  private[context] def reply(turn: Int): Result[AssistantMessage] =
    Replies
      .lift(turn - 1)
      .map(text => AssistantMessage(text))
      .toRight(ValidationError("summarization", s"No scripted reply for turn $turn"))

  def run(): Result[Vector[Turn]] = {
    val firstQuestion = "I'm visiting Lisbon in May. Where should I stay?"
    val followUps = Vector(
      "How do I get there from the airport?",
      "Which neighbourhood should I explore first?",
      "What should I try for breakfast?",
      "Where can I take a day trip?"
    )
    val model      = new ScriptedClient((_, turn) => reply(turn))
    val summariser = new ScriptedClient((_, _) => Right(AssistantMessage(Summary)))
    val middleware = new SummarizationMiddleware(
      trigger = SummaryTrigger.Messages(6),
      keepRecent = 2,
      compressor = SummaryCompressor.model(summariser)
    )

    def observe(result: AgentResult): Result[Turn] =
      model.calls.lastOption
        .map { case (request, _) =>
          val messages = request.messages
          Turn(messages.size, messages.exists(_.content.contains(Summary)), result.messages.size, summariser.calls.size)
        }
        .toRight(ValidationError("summarization", "Expected a model request"))

    for {
      agent <- Agent.builder("travel", model).withMiddleware(middleware).build()
      first <- agent.run(firstQuestion)
      start <- observe(first)
      history <- followUps.foldLeft[Result[(AgentResult, Vector[Turn])]](Right((first, Vector(start)))) {
        (previous, query) =>
          for {
            prior <- previous
            (last, turns) = prior
            next <- agent.continueConversation(last, query)
            turn <- observe(next)
          } yield (next, turns :+ turn)
      }
    } yield history._2
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(turns) =>
        turns.zipWithIndex.foreach { case (turn, index) =>
          println(s"Turn ${index + 1}: sent=${turn.sent}, summary=${turn.hasSummary}, stored=${turn.stored}")
        }
      case Left(error) =>
        System.err.println(error.formatted)
        sys.exit(1)
    }
}
