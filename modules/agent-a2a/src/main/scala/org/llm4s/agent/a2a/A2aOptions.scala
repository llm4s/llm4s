package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental

import scala.concurrent.duration.{ DurationInt, FiniteDuration }

/**
 * How an [[A2aServer]] behaves.
 *
 * @param exposeErrors    put an llm4s error's message in a failed task's status message and in a JSON-RPC error; off
 *                        by default, because the message can name internals (a store, a provider, a tool's
 *                        arguments). The task's state is the same either way.
 * @param maxTasks        how many tasks the server remembers. Past it the task that finished longest ago (completed,
 *                        failed, canceled or rejected) is forgotten, one of the same tenant if there is one, and
 *                        a `GetTask` for it answers `TaskNotFoundError`. A task still working or awaiting input is never
 *                        forgotten: when every remembered task is one of those, a message that would start another is
 *                        refused until one finishes. The thread a task ran on is kept by the agent's checkpointer either
 *                        way.
 * @param maxTasksPerTenant how many of those may belong to one tenant ([[A2aScope.Tenant]]), all its principals together,
 *                        so that no tenant takes every place. Past it that tenant's own task that finished longest ago is
 *                        forgotten, and its message is refused when none has finished; other tenants are not affected.
 *                        `Unscoped` requests have `maxTasks` alone.
 * @param inputTimeout    how long a task may wait for input. Past it the task is canceled, as by `CancelTask`, so a
 *                        client that never answers does not hold a task (and its tool arguments) for ever.
 * @param maxRequestChars the longest request body [[A2aServer.handle]] reads, in characters; a longer one is refused
 *                        unparsed. A transport should also cap the bytes it reads before it has the body.
 * @param maxImmediateTasks how many tasks started with `returnImmediately` may run at once. A blocking `SendMessage`
 *                        holds a server thread for its run and an immediate one holds none, so this is what bounds
 *                        them: past it a message with `returnImmediately` is refused (`InternalError`) before its run
 *                        starts, until one of those tasks ends.
 */
@Experimental
final case class A2aOptions private (
  exposeErrors: Boolean,
  maxTasks: Int,
  inputTimeout: FiniteDuration,
  maxRequestChars: Int,
  maxImmediateTasks: Int,
  maxTasksPerTenant: Int
):
  def withExposeErrors(value: Boolean): A2aOptions        = copy(exposeErrors = value)
  def withMaxTasks(value: Int): A2aOptions                = copy(maxTasks = value)
  def withMaxTasksPerTenant(value: Int): A2aOptions       = copy(maxTasksPerTenant = value)
  def withInputTimeout(value: FiniteDuration): A2aOptions = copy(inputTimeout = value)
  def withMaxRequestChars(value: Int): A2aOptions         = copy(maxRequestChars = value)
  def withMaxImmediateTasks(value: Int): A2aOptions       = copy(maxImmediateTasks = value)

@Experimental
object A2aOptions:

  /** The default number of tasks remembered. */
  val DefaultMaxTasks: Int = 10000

  /** The default number of tasks remembered for one tenant. */
  val DefaultMaxTasksPerTenant: Int = 1000

  /** The default time a task may wait for input: a day. */
  val DefaultInputTimeout: FiniteDuration = 24.hours

  /** The default longest request body: 1,048,576 characters. */
  val DefaultMaxRequestChars: Int = 1024 * 1024

  /** The default number of tasks that may run at once with `returnImmediately`. */
  val DefaultMaxImmediateTasks: Int = 100

  /** Errors hidden, and the defaults above. */
  val default: A2aOptions = apply()

  def apply(
    exposeErrors: Boolean = false,
    maxTasks: Int = DefaultMaxTasks,
    inputTimeout: FiniteDuration = DefaultInputTimeout,
    maxRequestChars: Int = DefaultMaxRequestChars,
    maxImmediateTasks: Int = DefaultMaxImmediateTasks,
    maxTasksPerTenant: Int = DefaultMaxTasksPerTenant
  ): A2aOptions =
    new A2aOptions(exposeErrors, maxTasks, inputTimeout, maxRequestChars, maxImmediateTasks, maxTasksPerTenant)
