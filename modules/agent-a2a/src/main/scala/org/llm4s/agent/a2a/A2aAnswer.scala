package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental
import org.llm4s.error.LLMError
import org.llm4s.util.Redaction

/** The state of a remote A2A task. */
@Experimental
enum A2aTaskState(private[a2a] val wire: String):
  case Submitted     extends A2aTaskState("TASK_STATE_SUBMITTED")
  case Working       extends A2aTaskState("TASK_STATE_WORKING")
  case InputRequired extends A2aTaskState("TASK_STATE_INPUT_REQUIRED")
  case AuthRequired  extends A2aTaskState("TASK_STATE_AUTH_REQUIRED")
  case Completed     extends A2aTaskState("TASK_STATE_COMPLETED")
  case Failed        extends A2aTaskState("TASK_STATE_FAILED")
  case Canceled      extends A2aTaskState("TASK_STATE_CANCELED")
  case Rejected      extends A2aTaskState("TASK_STATE_REJECTED")

  /** Whether the client has nothing more to wait for: the task is over, or waits for its caller. */
  private[a2a] def settled: Boolean = this != Submitted && this != Working

/**
 * What a remote agent answered. Another party wrote all of it, so treat it as untrusted input.
 *
 * @param state         `Completed`, or `InputRequired` when the agent asks something before it goes on.
 * @param text          the text of the task's artifacts, one artifact per line; the [[statusMessage]] when it has none.
 *                      Empty when the agent sent no text.
 * @param statusMessage the text of the task's last status: the question when input is required, or a note such as "the
 *                      answer was cut off".
 * @param taskId        the remote task; `None` when the agent replied with a message and made no task.
 * @param contextId     the conversation, to pass with the next message.
 * @param otherParts    what else the agent sent, one short name per part that is not text, such as
 *                      `file report.pdf (application/pdf)`. The client does not read these parts, except for the
 *                      data of a [[question]].
 * @param question      what the agent asks, when `state` is `InputRequired`; [[A2aClient.answer]] takes it.
 */
@Experimental
final case class A2aAnswer private[a2a] (
  state: A2aTaskState,
  text: String,
  statusMessage: Option[String],
  taskId: Option[String],
  contextId: Option[String],
  otherParts: Vector[String],
  question: Option[A2aQuestion]
)

/** What [[A2aClient.stream]] tells its listener while the remote agent works. */
@Experimental
enum A2aUpdate:

  /** The agent has made a task. The id is what [[A2aClient.cancel]] takes. */
  case Started(taskId: String, contextId: Option[String])

  /** Text of the artifact `artifactId`: added to what it has when `append`, and in place of it otherwise. */
  case Text(artifactId: String, text: String, append: Boolean)

  /** The task's status, with the text of its message. */
  case Status(state: A2aTaskState, message: Option[String])

/**
 * Why a remote agent gave no answer. A failure to reach it at all is one of core's errors instead (`NetworkError`,
 * `TimeoutError`, `ServiceError`), and a reply that is not A2A a `ValidationError`.
 *
 * None is retryable: the agent may have acted on the message already.
 *
 * The remote agent chooses the ids. The fields hold them as they are, since [[A2aClient.cancel]] needs the task's; the
 * text of an error (`formatted`, `context`, `toString`) shows the task's redacted and cut.
 */
@Experimental
sealed trait A2aError extends LLMError:
  // a case class's own would show every field, the remote agent's ids too
  final override def toString: String = formatted

@Experimental
object A2aError:

  /**
   * The task ended without an answer: `state` is `Failed`, `Canceled` or `Rejected`. `reason` is the remote agent's
   * text.
   */
  final case class NotCompleted(
    state: A2aTaskState,
    taskId: String,
    contextId: Option[String],
    reason: Option[String]
  ) extends A2aError:
    def message: String =
      s"The remote task ended (${state.wire})${reason.fold("")(r => s": $r")}"
    override def context: Map[String, String] = Map("taskId" -> Redaction.safeBody(taskId), "state" -> state.wire)

  /**
   * The task waits until somebody has signed in, as [[A2aSignIn.instructions]] say. [[A2aClient.signedIn]] goes on with
   * it then. The text of the error quotes the instructions redacted and cut.
   */
  final case class SignInRequired(signIn: A2aSignIn) extends A2aError:
    def message: String = s"The remote task waits for a sign-in: ${Redaction.safeBody(signIn.instructions)}"
    override def context: Map[String, String] = Map("taskId" -> Redaction.safeBody(signIn.taskId))

  /**
   * The task to go on with is not there: the agent has forgotten it, or does not show it with this client's credentials;
   * A2A does not tell the two apart. The client starts no other, since the agent may have acted on the first.
   */
  final case class TaskUnavailable(taskId: String) extends A2aError:
    def message: String                       = "The remote task is no longer there, or this client may not see it"
    override def context: Map[String, String] = Map("taskId" -> Redaction.safeBody(taskId))

  /**
   * The answer was lost: the reply broke off, or could not be read, with the task in `state` when last heard of. The
   * task may still be running; [[A2aClient.cancel]] stops it.
   */
  final case class NoAnswer(
    taskId: String,
    contextId: Option[String],
    state: Option[A2aTaskState],
    cause: Option[LLMError]
  ) extends A2aError:
    def message: String =
      s"The remote task gave no answer (last state: ${state.fold("unknown")(_.wire)})" +
        cause.fold(": the reply ended early")(c => s": ${c.message}")
    override def context: Map[String, String] = Map("taskId" -> Redaction.safeBody(taskId))

  /** The remote agent refused the request with the JSON-RPC error `rpcCode`. */
  final case class Refused(rpcCode: Int, reason: String) extends A2aError:
    def message: String                       = s"The remote agent refused the request ($rpcCode): $reason"
    override def context: Map[String, String] = Map("rpcCode" -> rpcCode.toString)
