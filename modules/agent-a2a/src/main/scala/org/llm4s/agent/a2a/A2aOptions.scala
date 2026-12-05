package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental

/**
 * How an [[A2aServer]] behaves.
 *
 * @param exposeErrors put an llm4s error's message in a failed task's status message and in a JSON-RPC error; off by
 *                     default, because the message can name internals (a store, a provider, a tool's arguments). The
 *                     task's state is the same either way.
 * @param maxTasks     how many tasks the server remembers. Past it the oldest finished task (completed, failed,
 *                     canceled or rejected) is forgotten, and a `GetTask` for it answers `TaskNotFoundError`; a task
 *                     still working or awaiting input is never forgotten. The thread a task ran on is kept by the
 *                     agent's checkpointer either way.
 */
@Experimental
final case class A2aOptions private (exposeErrors: Boolean, maxTasks: Int):
  def withExposeErrors(value: Boolean): A2aOptions = copy(exposeErrors = value)
  def withMaxTasks(value: Int): A2aOptions         = copy(maxTasks = value)

@Experimental
object A2aOptions:

  /** The default number of tasks remembered. */
  val DefaultMaxTasks: Int = 10000

  /** Errors hidden, [[DefaultMaxTasks]] tasks remembered. */
  val default: A2aOptions = apply()

  def apply(exposeErrors: Boolean = false, maxTasks: Int = DefaultMaxTasks): A2aOptions =
    new A2aOptions(exposeErrors, maxTasks)
