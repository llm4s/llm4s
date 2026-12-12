package org.llm4s.samples.harness

import org.llm4s.agent.Agent
import org.llm4s.agent.harness.{ InstructionMemoryMiddleware, StaticFileBackend, VPath }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, SystemMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * Shows how [instruction memory](../guide/agents/harness/#instruction-memory) layers user and project `AGENTS.md`
 * files, skips missing files and marks instructions cut by a per-file token limit.
 *
 * Run offline with no API key:
 * `sbt "samples/runMain org.llm4s.samples.harness.InstructionMemoryOfflineExample"`
 */
object InstructionMemoryOfflineExample {
  final case class Prompts(full: String, limited: String)

  private def prompt(projectText: String, maxFileTokens: Int): Result[String] = {
    val client = new ScriptedClient((_, _) => Right(AssistantMessage("I'll use Scala 3.")))
    for {
      user    <- VPath("/user/AGENTS.md")
      project <- VPath("/project/AGENTS.md")
      missing <- VPath("/missing/AGENTS.md")
      backend <- StaticFileBackend(Map(user -> "Answer in British English.", project -> projectText))
      instructions = new InstructionMemoryMiddleware(
        Vector(user, project, missing),
        backend,
        maxFileTokens = maxFileTokens
      )
      agent <- Agent.builder("instructions", client).withMiddleware(instructions).build()
      _     <- agent.run("Which Scala version should I use?")
      system <- client.calls.headOption
        .flatMap { case (request, _) =>
          request.messages.collectFirst { case message: SystemMessage => message.content }
        }
        .toRight(ValidationError("instructions", "Expected a system prompt in the model request"))
    } yield system
  }

  def run(): Result[Prompts] = {
    val project     = "This project uses Scala 3; never suggest Scala 2 syntax."
    val longProject = project + ("\nInclude a runnable example." * 8) + "\nEnd of project instructions."
    for {
      full    <- prompt(project, InstructionMemoryMiddleware.DefaultMaxFileTokens)
      limited <- prompt(longProject, maxFileTokens = 24)
    } yield Prompts(full, limited)
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(prompts) =>
        println(prompts.full)
        println("\nWith a limit of 24 tokens per file:")
        println(prompts.limited)
      case Left(error) =>
        System.err.println(error.formatted)
        sys.exit(1)
    }
}
