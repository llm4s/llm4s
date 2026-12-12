package org.llm4s.samples.agent

import org.llm4s.agent.{ Agent, AgentResult }
import org.llm4s.agent.graph.{ RunConfig, ThreadId }
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.llmconnect.model.{ AssistantMessage, Message, SystemMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import upickle.default.{ read, write }

import scala.util.Try

/**
 * `ConversationPersistenceExample` with scripted models: no API key, no network and no file.
 *
 * Session 1 runs one turn and saves its messages as JSON. Session 2 is a new agent over a second model: it reads the
 * messages back and imports them as the `history` of a new thread, so its model is asked the follow-up with the first
 * turn in front of it. Last, a `history` that holds a system message is refused, because the system prompt belongs to
 * the agent.
 *
 * Run with: `sbt "samples/runMain org.llm4s.samples.agent.ConversationPersistenceOfflineExample"`
 */
object ConversationPersistenceOfflineExample {

  val FirstQuestion: String  = "My name is Ada. What is 2 + 2?"
  val FirstAnswer: String    = "Nice to meet you, Ada. 2 + 2 is 4."
  val SecondQuestion: String = "What is my name?"
  val SecondAnswer: String   = "Your name is Ada."

  val FirstThread: ThreadId    = ThreadId("session-1")
  val RestoredThread: ThreadId = ThreadId("session-2")

  /**
   * What the two sessions did, for `main` to print and for the spec to check.
   *
   * @param saved          the messages session 1 saved
   * @param json           those messages as JSON, as they would be written to a file
   * @param loaded         the messages read back from `json`
   * @param secondRequest  the conversation session 2's model received
   * @param first          session 1's result
   * @param second         session 2's result
   * @param refusal        what importing a history with a system message gave
   */
  final case class Sessions(
    saved: Vector[Message],
    json: String,
    loaded: Vector[Message],
    secondRequest: Vector[Message],
    first: AgentResult,
    second: AgentResult,
    refusal: Either[LLMError, AgentResult]
  )

  /** Messages are what a thread's history is made of: persist them as JSON. */
  def saveMessages(messages: Seq[Message]): String = write(messages.toVector)

  /** Read saved messages back, for use as a new thread's history. */
  def loadMessages(json: String): Result[Vector[Message]] = Try(read[Vector[Message]](json)).toResult

  def run(): Result[Sessions] = {
    val firstModel  = new ScriptedClient((_, _) => Right(AssistantMessage(FirstAnswer)))
    val secondModel = new ScriptedClient((_, _) => Right(AssistantMessage(SecondAnswer)))
    for {
      // Session 1: one turn, then save what the thread holds.
      agent1 <- Agent.builder("assistant", firstModel).build()
      first  <- agent1.run(FirstThread, FirstQuestion, RunConfig())
      json = saveMessages(first.messages)

      // Session 2: a new agent and model; the saved messages seed a new thread.
      loaded <- loadMessages(json)
      agent2 <- Agent.builder("assistant", secondModel).build()
      second <- agent2.run(RestoredThread, SecondQuestion, RunConfig(), history = loaded)
      secondRequest <- secondModel.calls.headOption
        .map { case (conversation, _) => conversation.messages.toVector }
        .toRight(ValidationError("persistence example", "session 2's model was never called"))

      // A system message is never part of an imported history.
      refusal = agent2.run(
        ThreadId("session-3"),
        SecondQuestion,
        RunConfig(),
        history = SystemMessage("You are a pirate.") +: loaded
      )
    } yield Sessions(first.messages.toVector, json, loaded, secondRequest, first, second, refusal)
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(s) =>
        println(s"Session 1 (${s.first.threadId}) saved ${s.saved.size} messages, ${s.json.length} characters of JSON")
        println()
        println(s"Session 2 (${s.second.threadId}) sent its model:")
        s.secondRequest.foreach(m => println(s"  ${m.role}: ${m.content}"))
        println(s"and got: ${s.second.answer.getOrElse("(no answer)")}")
        println()
        s.refusal match {
          case Left(error)   => println(s"A history with a system message is refused: ${error.message}")
          case Right(result) => println(s"Unexpected: a history with a system message ran, ending ${result.status}")
        }
      case Left(error) =>
        println(s"Conversation persistence example failed: ${error.formatted}")
        sys.exit(1)
    }
}
