package org.llm4s.toolapi

import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

/**
 * Sorts what a running tool throws into the tool's own failure and everything else, for the code that runs tools:
 * [[ToolRegistry]], [[ToolExecutor]], the agent runtime and `MCPServer` (#4353, #4691).
 *
 * A tool has failed, and its call is an error its caller is given, when it throws a `NonFatal` exception, a
 * `LinkageError` or a `StackOverflowError`. `Try` and `NonFatal` let the last two through:
 *  - a `LinkageError` (`NoClassDefFoundError`, `NoSuchMethodError`) is a tool whose jar is missing, or was built
 *    against another version of a library; the JVM is sound, and other tools still work;
 *  - a `StackOverflowError` is a tool that recursed too deep, on input as deep as a model or a peer chose; by the
 *    time it is caught the stack is unwound.
 *
 * An `InterruptedException` is a cancellation, which each caller maps itself. Any other `VirtualMachineError`, such
 * as an `OutOfMemoryError`, is the JVM's, not the tool's, and is thrown on, as are `ControlThrowable`s.
 */
private[llm4s] object ToolThrowables {

  /** Whether a tool that threw `thrown` has failed, rather than been cancelled or met an error of the JVM. */
  def failedTool(thrown: Throwable): Boolean = thrown match {
    case _: LinkageError | _: StackOverflowError => true
    case NonFatal(_)                             => true
    case _                                       => false
  }

  /** Runs `body`, returning what it throws as `Failure` when [[failedTool]] holds; anything else is thrown on. */
  def attempt[A](body: => A): Try[A] = {
    // scalafix:off DisableSyntax.NoKeywordCatch
    val outcome: Try[A] =
      try Success(body)
      catch { case thrown: Throwable if failedTool(thrown) => Failure(thrown) }
    // scalafix:on DisableSyntax.NoKeywordCatch
    outcome
  }
}
