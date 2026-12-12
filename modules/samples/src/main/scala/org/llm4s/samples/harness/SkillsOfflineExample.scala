package org.llm4s.samples.harness

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.tool.ToolSet
import org.llm4s.agent.harness.{ FileTools, SkillsMiddleware, StaticFileBackend, VPath }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, SystemMessage, ToolCall, ToolCallId, ToolMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * Lists [agent skills](../guide/agents/harness/#skills) from an in-memory directory, skips a malformed skill
 * and uses `read_file` to load the selected skill's instructions on demand.
 *
 * Run offline with no API key:
 * `sbt "samples/runMain org.llm4s.samples.harness.SkillsOfflineExample"`
 */
object SkillsOfflineExample {
  final case class Demo(prompt: String, toolResult: String, answer: String)

  private def skill(name: String, description: String, body: String): String =
    s"""|---
        |name: $name
        |description: $description
        |---
        |$body""".stripMargin

  private def missing(what: String): ValidationError = ValidationError("skills", s"Expected $what")

  def run(): Result[Demo] =
    for {
      directory <- VPath("/skills")
      release   <- VPath("/skills/release-notes/SKILL.md")
      sql       <- VPath("/skills/sql-review/SKILL.md")
      broken    <- VPath("/skills/broken/SKILL.md")
      backend <- StaticFileBackend(
        Map(
          release -> skill("release-notes", "Write release notes.", "Start with the word Added and use one sentence."),
          sql     -> skill("sql-review", "Review a query.", "Check the query plan."),
          // A skill's name must match its parent folder.
          broken -> skill("wrong-name", "Describe a change.", "Write a paragraph.")
        )
      )
      tools <- ToolSet.of(FileTools(backend)*)
      read = ToolCall(ToolCallId("read-skill"), "read_file", ujson.Obj("path" -> release.value))
      client = new ScriptedClient((_, step) =>
        Right(if (step == 1) AssistantMessage(None, Seq(read)) else AssistantMessage("Added CSV export."))
      )
      agent <- Agent
        .builder("writer", client)
        .withMiddleware(new SkillsMiddleware(Vector(directory), backend))
        .withToolSet(tools)
        .build()
      result <- agent.run("Write a release note for the new CSV export feature.")
      prompt <- client.calls.headOption
        .flatMap { case (request, _) =>
          request.messages.collectFirst { case system: SystemMessage => system.content }
        }
        .toRight(missing("a system prompt on the first request"))
      body <- client.calls
        .lift(1)
        .flatMap { case (request, _) =>
          request.messages.collectFirst { case tool: ToolMessage => tool.content }
        }
        .toRight(missing("a read_file result on the second request"))
      answer <- result.answer.toRight(missing("a final answer"))
    } yield Demo(prompt, body, answer)

  def main(args: Array[String]): Unit =
    run() match {
      case Right(demo) =>
        println(demo.prompt)
        println(
          s"Malformed skill /skills/broken/SKILL.md (name mismatch) listed in the prompt: ${demo.prompt.contains("/skills/broken/")}"
        )
        println(s"read_file returned:\n${demo.toolResult}")
        println(s"Answer: ${demo.answer}")
      case Left(error) =>
        System.err.println(error.formatted)
        sys.exit(1)
    }
}
