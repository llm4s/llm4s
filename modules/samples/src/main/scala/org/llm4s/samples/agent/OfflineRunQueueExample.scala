package org.llm4s.samples.agent

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ Checkpoint, GraphRuntime, InMemoryCheckpointer, ThreadId }
import org.llm4s.agent.service.{ AgentWorker, EntryOutcome, QueueEntry, QueuedAgent, QueuedInput, RunSubmitter, Ticket }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, UserMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

import scala.concurrent.duration.*

/**
 * Shows the durable run queue in one JVM: a [[org.llm4s.agent.service.RunSubmitter RunSubmitter]] queues two questions
 * on two threads, an [[org.llm4s.agent.service.AgentWorker AgentWorker]] takes each entry, runs it on the agent and
 * closes it, and the submitter waits for each ticket's outcome. A scripted model answers each question with a fixed
 * text, so it needs no API key, no network and no database.
 *
 * The queue is the in-memory store's own (`InMemoryCheckpointer.runQueue`); with a shared store such as Postgres the
 * same code lets one instance accept a run and any instance execute it (`docs/guide/agents/multiple-machines.md`).
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.agent.OfflineRunQueueExample"`
 */
object OfflineRunQueueExample {

  /**
   * One question as the queue saw it.
   *
   * @param question  the question submitted
   * @param ticket    what the submitter answered when it queued the question
   * @param entry     the queue entry once it closed, or as it was when the wait timed out
   * @param latest    the latest checkpoint of the question's thread after the wait
   */
  final case class QueuedQuestion(question: String, ticket: Ticket, entry: QueueEntry, latest: Option[Checkpoint])

  /**
   * What the sample did, for `main` to print and for the spec to check.
   *
   * @param questions  each question submitted, in submission order
   * @param modelAsked the question of each model call, in the order the calls were made
   */
  final case class RunQueueResult(questions: Vector[QueuedQuestion], modelAsked: Vector[String])

  /** How long the submitter waits for each entry to close. */
  val AwaitTimeout: FiniteDuration = 10.seconds

  private val AgentName = "offline-run-queue-example"

  /** The questions, each on its own thread, and the fixed answer the scripted model gives to each. */
  private val Script = Vector(
    (ThreadId("order-1001"), "Where is order 1001?", "Order 1001 left the warehouse on Monday."),
    (ThreadId("order-1002"), "Where is order 1002?", "Order 1002 is waiting for a part.")
  )

  private val Answers = Script.map { case (_, question, answer) => question -> answer }.toMap

  private def lastQuestion(conversation: Conversation): Option[String] =
    conversation.messages.collect { case message: UserMessage => message.content }.lastOption

  /** Answers each question with its fixed text, whichever order the worker runs them in. */
  private def scriptedClient: ScriptedClient = new ScriptedClient((conversation, _) =>
    lastQuestion(conversation).flatMap(Answers.get) match {
      case Some(answer) => Right(AssistantMessage(answer))
      case None => Left(ValidationError("run queue example", s"no scripted answer for ${lastQuestion(conversation)}"))
    }
  )

  /** Queues every question, then waits for each entry and reads its thread's latest checkpoint. */
  private def askAll(
    agent: Agent,
    submitter: RunSubmitter,
    store: InMemoryCheckpointer
  ): Result[Vector[QueuedQuestion]] =
    for {
      tickets <- Script.foldLeft[Result[Vector[(String, Ticket)]]](Right(Vector.empty)) {
        case (acc, (threadId, question, _)) =>
          acc.flatMap(done =>
            submitter.submit(threadId, agent.id, QueuedInput.query(question)).map(t => done :+ (question -> t))
          )
      }
      asked <- tickets.foldLeft[Result[Vector[QueuedQuestion]]](Right(Vector.empty)) { case (acc, (question, ticket)) =>
        for {
          done   <- acc
          entry  <- submitter.await(None, ticket.entryId, AwaitTimeout)
          latest <- store.latest(ticket.threadId)
        } yield done :+ QueuedQuestion(question, ticket, entry, latest.map(_.checkpoint))
      }
    } yield asked

  def run(): Result[RunQueueResult] = {
    val store  = InMemoryCheckpointer()
    val client = scriptedClient

    for {
      agent <- Agent.builder(AgentName, client).withRuntime(new GraphRuntime(store)).build()
      submitter = new RunSubmitter(store.runQueue, store)
      questions <- AgentWorker(store.runQueue, store, Seq(QueuedAgent(agent))).flatMap { worker =>
        worker.start()
        val asked = askAll(agent, submitter, store)
        // Also when asking failed: shutdown stops the worker's threads, so the program exits.
        worker.shutdown()
        asked
      }
    } yield RunQueueResult(questions, client.calls.flatMap { case (conversation, _) => lastQuestion(conversation) })
  }

  /** The entry's outcome, without the checkpoint id, which differs from run to run. */
  def describe(outcome: Option[EntryOutcome]): String =
    outcome match {
      case Some(EntryOutcome.Done(_, status)) => s"done, thread ${status.fold("has no checkpoint")(_.toString)}"
      case Some(other)                        => other.toString
      case None                               => s"still open after $AwaitTimeout"
    }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        result.questions.foreach { asked =>
          val ticket = asked.ticket
          println(s"\"${asked.question}\"")
          println(
            s"  ticket:   entry ${ticket.entryId.value} on thread ${ticket.threadId.value}, position ${ticket.position
                .fold("-")(_.toString)}"
          )
          println(s"  outcome:  ${describe(asked.entry.outcome)}")
          println(s"  attempts: ${asked.entry.attempts.size}")
        }
        println(s"model calls: ${result.modelAsked.size}")
      case Left(error) =>
        println(s"Run queue example failed: ${error.formatted}")
        sys.exit(1)
    }
}
