package org.llm4s.samples.pekko

import org.apache.pekko.actor.ActorSystem
import org.llm4s.agent.AgentResult
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.ThreadId
import org.llm4s.llmconnect.LLMClient
import org.llm4s.pekko.{ AgentStreamItem, LLMClientPekko, LLMException }
import org.llm4s.samples.util.AgentResults
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration.*
import scala.util.control.Exception.ultimately

/**
 * An agent turn as an Apache Pekko Streams `Source` with no API key or network: `LLMClientPekko` over
 * `llm4s-testkit`'s scripted client, which streams its reply eight characters at a time. Each text delta prints on its
 * own line as it arrives, then the turn's answer.
 *
 * To run: sbt "samples/runMain org.llm4s.samples.pekko.OfflineAgentStreamPekkoExample"
 */
object OfflineAgentStreamPekkoExample:

  val Question = "Explain monads in two sentences."
  val Answer =
    "A monad wraps a value in a context, such as a possible failure. " +
      "Its flatMap chains steps that each return such a value, so the context is carried for you."

  /** The model: one scripted reply, streamed eight characters at a time. */
  def scripted: ScriptedLLMClient = ScriptedLLMClient.sequence(Reply.text(Answer)).withChunkSize(8)

  /**
   * Streams one turn over `client`, handing each text delta to `onDelta` as it arrives: the deltas, in order, and the
   * turn's answer. An agent that cannot be built fails the `Future` with an [[LLMException]].
   */
  def streamTurn(client: LLMClient, onDelta: String => Unit = _ => ())(using
    system: ActorSystem
  ): Future[(Vector[String], String)] =
    import system.dispatcher
    LLMClientPekko(client).agent("offline-agent-stream-pekko")(_.withStreaming()) match
      case Left(error) => Future.failed(new LLMException(error))
      case Right(agent) =>
        agent
          .stream(ThreadId("offline-agent-stream-pekko"), Question)
          .runFold((Vector.empty[String], Option.empty[AgentResult])) {
            case ((deltas, done), AgentStreamItem.Event(AgentEvents.TextDelta(d))) =>
              onDelta(d.text)
              (deltas :+ d.text, done)
            case ((deltas, _), AgentStreamItem.Done(result)) => (deltas, Some(result))
            case (acc, _)                                    => acc
          }
          .map { case (deltas, done) =>
            (deltas, done.fold("(the stream ended without a result)")(AgentResults.answerOrStatus))
          }

  def main(args: Array[String]): Unit =
    given system: ActorSystem = ActorSystem("offline-agent-stream-pekko-example")

    // the actor system is terminated however the turn ends - a timeout included
    ultimately(Await.result(system.terminate(), 30.seconds): Unit) {
      val (_, answer) = Await.result(streamTurn(scripted, delta => println(s"delta: $delta")), 1.minute)
      println(s"answer: $answer")
    }
