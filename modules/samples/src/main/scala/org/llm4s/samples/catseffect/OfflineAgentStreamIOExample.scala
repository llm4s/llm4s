package org.llm4s.samples.catseffect

import cats.effect.{ IO, IOApp }
import org.llm4s.agent.AgentResult
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.ThreadId
import org.llm4s.effect.cats.{ AgentStreamItem, LLMClientIO }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.samples.util.AgentResults
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }

/**
 * An agent turn as an fs2 stream with no API key or network: `LLMClientIO` over `llm4s-testkit`'s scripted client,
 * which streams its reply eight characters at a time. Each text delta prints on its own line as it arrives, then the
 * turn's answer.
 *
 * To run: sbt "samples/runMain org.llm4s.samples.catseffect.OfflineAgentStreamIOExample"
 */
object OfflineAgentStreamIOExample extends IOApp.Simple:

  val Question = "Explain monads in two sentences."
  val Answer =
    "A monad wraps a value in a context, such as a possible failure. " +
      "Its flatMap chains steps that each return such a value, so the context is carried for you."

  /** The model: one scripted reply, streamed eight characters at a time. */
  def scripted: ScriptedLLMClient = ScriptedLLMClient.sequence(Reply.text(Answer)).withChunkSize(8)

  /**
   * Streams one turn over `client`, handing each text delta to `onDelta` as it arrives: the deltas, in order, and the
   * turn's answer.
   */
  def streamTurn(client: LLMClient, onDelta: String => IO[Unit] = _ => IO.unit): IO[(Vector[String], String)] =
    for
      agent <- LLMClientIO[IO](client).agent("offline-agent-stream-io")(_.withStreaming())
      collected <- agent
        .stream(ThreadId("offline-agent-stream-io"), Question)
        .evalTap {
          case AgentStreamItem.Event(AgentEvents.TextDelta(d)) => onDelta(d.text)
          case _                                               => IO.unit
        }
        .compile
        .fold((Vector.empty[String], Option.empty[AgentResult])) {
          case ((deltas, done), AgentStreamItem.Event(AgentEvents.TextDelta(d))) => (deltas :+ d.text, done)
          case ((deltas, _), AgentStreamItem.Done(result))                       => (deltas, Some(result))
          case (acc, _)                                                          => acc
        }
      (deltas, done) = collected
    yield (deltas, done.fold("(the stream ended without a result)")(AgentResults.answerOrStatus))

  def run: IO[Unit] =
    streamTurn(scripted, delta => IO.println(s"delta: $delta")).flatMap { case (_, answer) =>
      IO.println(s"answer: $answer")
    }
