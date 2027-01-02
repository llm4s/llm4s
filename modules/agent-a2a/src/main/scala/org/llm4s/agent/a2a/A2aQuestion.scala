package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental
import upickle.default.ReadWriter

/**
 * What a remote agent asks before it goes on with a task (`INPUT_REQUIRED`). [[A2aClient.answer]] answers it.
 *
 * It can be stored and answered by another process: it holds no credential. Another party wrote the prompt, the data
 * and the ids, so treat them as untrusted input.
 *
 * @param agent      the endpoint of the agent that asks. An answer goes to no other.
 * @param taskId     the task that waits.
 * @param contextId  the conversation it belongs to.
 * @param questionId the id of the message that asks, which tells this question from the task's next one. `None` when the
 *                   agent left it out, against the protocol; the prompt and the data are compared then.
 * @param prompt     the question's text, empty when it has none.
 * @param data       the question's structured parts. An llm4s agent lists there what it waits for, as `interrupts`.
 */
@Experimental
final case class A2aQuestion private[a2a] (
  agent: String,
  taskId: String,
  contextId: Option[String],
  questionId: Option[String],
  prompt: String,
  data: Vector[ujson.Value]
) derives ReadWriter

/**
 * What a remote agent needs somebody to sign in for before it goes on with a task (`AUTH_REQUIRED`).
 *
 * The sign-in happens outside of A2A, with the agent or whom it names; [[A2aClient.signedIn]] then waits for the task.
 * It takes no credential, and there is no way to answer a sign-in with a message.
 *
 * @param agent        the endpoint of the agent that asks.
 * @param taskId       the task that waits.
 * @param contextId    the conversation it belongs to.
 * @param requestId    the id of the message that asks.
 * @param instructions the agent's text. It may hold a link: show whose it is, since another party wrote it.
 */
@Experimental
final case class A2aSignIn private[a2a] (
  agent: String,
  taskId: String,
  contextId: Option[String],
  requestId: Option[String],
  instructions: String
) derives ReadWriter

/** The answer to an [[A2aQuestion]]. */
@Experimental
enum A2aInput:

  /** An answer in words. */
  case Text(value: String)

  /** A structured answer, in the form the agent expects. */
  case Data(value: ujson.Value)
