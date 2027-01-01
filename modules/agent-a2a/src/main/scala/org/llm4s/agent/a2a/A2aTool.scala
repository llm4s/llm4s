package org.llm4s.agent.a2a

import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolOutcome }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ValidationError }
import org.llm4s.toolapi.Schema
import upickle.default.ReadWriter

import scala.concurrent.duration.FiniteDuration

/**
 * A remote A2A agent as a tool: the model writes a message, [[A2aClient]] sends it, and the remote agent's answer is the
 * call's result.
 *
 *  - '''What the model reads.''' `name` and `description` are the application's. The remote agent's card has both too, but
 *    another party wrote them, and a tool's description is read as instructions.
 *  - '''Conversation.''' Each call starts a new one, so the message has to say everything the remote agent needs.
 *  - '''Failures''' to reach the agent, or of its task, are an error the model sees, and the run goes on. One run
 *    of the tool sends the message once, since the agent may have acted on it.
 *  - '''Repeats.''' The runtime may run a call again: `recover` after a crash, a failure or a cancellation, or a retrying
 *    wrapper. The message is sent again then, with the same `messageId`, the call's `idempotencyKey`. Only an agent that
 *    checks the id notices the repeat, and A2A does not make it do so.
 *  - '''Cancel.''' When the run is cancelled, or the tool's timeout ends the call, the remote task is cancelled too if
 *    the agent has named it by then: with its first event, or only at the end when the agent does not stream.
 *  - '''Questions.''' A task that asks for input or a sign-in is cancelled, and the model sees what it asked: it can call
 *    again with the answer in its message.
 *
 * The answer is another party's text and reaches the model as it is, as a web page read by a tool would.
 */
@Experimental
object A2aTool:

  /** The arguments of one call. */
  final case class Args(message: String) derives ReadWriter

  /**
   * The tool over `client`. Its spec takes the usual settings through the returned tool's `spec`; `timeout` bounds one
   * call, in place of the longer [[A2aClientOptions.callTimeout]].
   *
   * @param name        the tool's name, which must match `[a-zA-Z0-9_-]{1,64}`.
   * @param description what the remote agent can do, and when to ask it.
   */
  def apply(
    client: A2aClient,
    name: String,
    description: String,
    timeout: Option[FiniteDuration] = None
  ): AgentTool[Args] =
    val spec = AgentToolSpec[Args](
      name,
      description,
      Schema
        .`object`[Args]("The message to the agent")
        .withRequiredField(
          "message",
          Schema.string("What to ask the agent. It sees only this message, so include everything it needs.")
        )
    ).withValidation(args => Either.cond(!args.message.isBlank, (), ValidationError("message", "must not be blank")))
      .withTimeout(timeout)
    AgentTool(spec)((args, context) => ask(client, args.message, context.idempotencyKey.asString))

  private def ask(client: A2aClient, message: String, messageId: String): ToolOutcome =
    client.deliver(messageId, message)(_ => ()) match
      case Right(answer) if answer.state == A2aTaskState.InputRequired =>
        answer.taskId.foreach(client.cancel)
        failed(s"The remote agent asked for input, which this call cannot give: ${answer.text}")
      case Right(answer)               => ToolOutcome.success(ToolContent.Json(ujson.Str(shown(answer))))
      case Left(error: CancelledError) => ToolOutcome.Fatal(error)
      case Left(error) =>
        unfinished(error).foreach(client.cancel)
        failed(error.message)

  /** The remote task that may still be there after `error`, waiting or running with nobody to hear of it. */
  private def unfinished(error: LLMError): Option[String] = error match
    case A2aError.NotCompleted(A2aTaskState.AuthRequired, taskId, _, _) => Some(taskId)
    case A2aError.NoAnswer(taskId, _, _, _)                             => Some(taskId)
    case _                                                              => None

  /** The answer's text, and the names of the parts the client did not read, so the model does not take it for all. */
  private def shown(answer: A2aAnswer): String =
    val left = Option.when(answer.otherParts.nonEmpty)(s"[Not shown: ${answer.otherParts.mkString(", ")}]")
    val text = Option.when(!answer.text.isBlank)(answer.text)
    if text.isEmpty && left.isEmpty then "[The remote agent finished without an answer.]"
    else (text ++ left).mkString("\n")

  private def failed(problem: String): ToolOutcome = ToolOutcome.Error(problem)
