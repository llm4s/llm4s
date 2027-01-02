package org.llm4s.deploy

import io.undertow.Undertow
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ GraphRuntime, InMemoryCheckpointer }
import org.llm4s.agent.graph.tool.*
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.toolapi.Schema
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import upickle.default.ReadWriter

import java.time.Instant
import java.util.UUID

/**
 * The example service's A2A routes in front of a scripted agent, for the clients in `modules/deploy-service/a2a-clients`:
 * the A2A JavaScript SDK and Google ADK, which read the protocol independently of llm4s. What a message says decides what
 * the agent does, so the clients need no model and no key. `.github/workflows/a2a-clients.yml` runs them; locally:
 * {{{
 * sbt "deployService/Test/runMain org.llm4s.deploy.A2aClientsServer 8080"
 *
 * cd modules/deploy-service/a2a-clients
 * (cd js && npm ci --ignore-scripts && node check.mjs http://127.0.0.1:8080)
 * python3 -m venv /tmp/adk && /tmp/adk/bin/pip install --require-hashes -r adk/requirements.txt
 * /tmp/adk/bin/python adk/check.py http://127.0.0.1:8080
 * }}}
 */
object A2aClientsServer {

  final case class NoArgs() derives ReadWriter
  final case class Question(prompt: String) derives ReadWriter

  private val askUser = new AgentTool.Asking[NoArgs, Question, String](
    AgentToolSpec[NoArgs]("ask_user", "Asks the user", Schema.`object`[NoArgs]("No arguments"))
  ) {
    def execute(args: NoArgs, context: ToolContext): ToolOutcome = ask(Question("Which colour?"))
    def resume(args: NoArgs, question: Question, answer: String, context: ToolContext): ToolOutcome =
      ToolOutcome.success(ToolContent.Json(ujson.Str(answer)))
  }

  /** "ask" asks a question first, "fail" fails, "sleep:<ms>" answers after that time, and anything else at once. */
  private object Scripted extends LLMClient {

    private def reply(conversation: Conversation): Result[AssistantMessage] = {
      val said = conversation.messages.reverseIterator.collectFirst { case u: UserMessage => u.content }.getOrElse("")
      conversation.messages.lastOption match {
        case Some(t: ToolMessage) => Right(AssistantMessage(s"answered ${t.content}"))
        case _ if said.startsWith("ask") =>
          Right(AssistantMessage(None, Seq(ToolCall(ToolCallId(UUID.randomUUID().toString), "ask_user", ujson.Obj()))))
        case _ if said.startsWith("fail") => Left(ValidationError("model", "secret detail"))
        case _ if said.startsWith("sleep:") =>
          Thread.sleep(said.stripPrefix("sleep:").toLong)
          Right(AssistantMessage("slept"))
        case _ => Right(AssistantMessage("OK"))
      }
    }

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      reply(conversation).map { message =>
        Completion(
          UUID.randomUUID().toString,
          Instant.now(),
          ModelName("scripted"),
          message,
          Some(TokenUsage(0, 0, 0)),
          finishReason = if (message.toolCalls.nonEmpty) FinishReason.ToolCalls else FinishReason.Stop
        )
      }

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      complete(conversation, options).map { completion =>
        val message = completion.message
        if (message.toolCalls.isEmpty) onChunk(StreamedChunk(completion.id, Some(message.content)))
        message.toolCalls.foreach(call => onChunk(StreamedChunk(completion.id, None, toolCallDelta = Some(call))))
        completion
      }

    override def contextWindow: Int     = 128000
    override def reserveCompletion: Int = 4096
  }

  def main(args: Array[String]): Unit = {
    val port   = args.headOption.fold(8080)(_.toInt)
    val config = AgentServiceConfig.default.copy(a2aUrl = s"http://127.0.0.1:$port/a2a")
    val routes = for {
      tools <- ToolSet.of(askUser)
      agent <- Agent
        .builder("scripted", Scripted)
        .withRuntime(new GraphRuntime(new InMemoryCheckpointer()))
        .withStreaming()
        .withToolSet(tools)
        .build()
      routes <- A2aRoutes.of(agent, config)
    } yield routes
    val service = new DeployApp(
      DeployServiceConfig("127.0.0.1", port),
      () => LlmCheckOutcome.Ready("scripted"),
      Seq(routes.fold(e => sys.error(e.message), identity))
    )
    Undertow.builder().addHttpListener(port, "127.0.0.1").setHandler(service.defaultHandler).build().start()
    println(s"The A2A server is ready on http://127.0.0.1:$port")
  }
}
