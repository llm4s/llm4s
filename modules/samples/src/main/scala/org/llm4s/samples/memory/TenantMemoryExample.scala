package org.llm4s.samples.memory

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ RunConfig, TenantId, ThreadId }
import org.llm4s.agent.harness.memory.SemanticMemoryMiddleware
import org.llm4s.agent.memory.{ InMemoryStore, SimpleMemoryManager }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, SystemMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

import scala.util.Using

/**
 * Shows long-term memory shared by two threads of one tenant, but not by another tenant. Alice records her favourite
 * colour in `thread-a` and asks about it in `thread-b`; Bob asks the same question in `thread-c` and recalls nothing
 * of Alice's. The model is scripted, so the sample is deterministic and needs no API key or network access.
 *
 * Run with:
 * `sbt "samples/runMain org.llm4s.samples.memory.TenantMemoryExample"`
 */
object TenantMemoryExample {

  /**
   * One turn and the system prompt its first model call received. With no base system prompt, that prompt is exactly
   * the middleware's recalled-memory section; `None` means the model received no system prompt.
   */
  final case class Turn(tenant: String, thread: String, recalledSystemPrompt: Option[String])

  private val Alice    = TenantId("alice")
  private val Bob      = TenantId("bob")
  private val ThreadA  = ThreadId("thread-a")
  private val ThreadB  = ThreadId("thread-b")
  private val ThreadC  = ThreadId("thread-c")
  private val Fact     = "My favourite colour is teal"
  private val Question = "What is my favourite colour?"

  private def scriptedClient: ScriptedClient = new ScriptedClient((_, callNumber) =>
    Right(
      AssistantMessage(callNumber match {
        case 1 => "Noted."
        case 2 => "Your favourite colour is teal."
        case _ => "I do not know."
      })
    )
  )

  private def systemPrompt(conversation: Conversation): Option[String] =
    conversation.messages.collectFirst { case SystemMessage(content) => content }

  def run(): Result[Vector[Turn]] = {
    val client = scriptedClient
    val memory = new SemanticMemoryMiddleware(
      stores = _ => Right(InMemoryStore.empty),
      manager = (store, _) => SimpleMemoryManager.withStore(store),
      client = client
    )

    Using.resource(memory) { memory =>
      for {
        agent <- Agent.builder("tenant-memory-example", client).withMiddleware(memory).build()
        _     <- agent.run(ThreadA, Fact, RunConfig().withTenantId(Alice))
        _     <- agent.run(ThreadB, Question, RunConfig().withTenantId(Alice))
        _     <- agent.run(ThreadC, Question, RunConfig().withTenantId(Bob))
        calls <- Either.cond(
          client.calls.size == 3,
          client.calls,
          ValidationError("tenant memory example", s"expected three model calls, got ${client.calls.size}")
        )
      } yield Vector(
        Turn(Alice.value, ThreadA.value, systemPrompt(calls(0)._1)),
        Turn(Alice.value, ThreadB.value, systemPrompt(calls(1)._1)),
        Turn(Bob.value, ThreadC.value, systemPrompt(calls(2)._1))
      )
    }
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(turns) =>
        turns.foreach { turn =>
          println(s"${turn.tenant}/${turn.thread}:")
          println(turn.recalledSystemPrompt.fold("nothing recalled")(section => section.indent(2).stripTrailing))
        }
      case Left(error) =>
        println(s"Tenant memory example failed: ${error.formatted}")
        sys.exit(1)
    }
}
