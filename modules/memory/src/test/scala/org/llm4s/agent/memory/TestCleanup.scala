package org.llm4s.agent.memory

/** Release what a test opened, whatever the test did. */
object TestCleanup {

  /** `body`, then `release`, even if `body` throws; `body`'s throw, if any, is rethrown. */
  def after[A](release: => Unit)(body: => A): A = {
    val result = scala.util.Try(body)
    release
    result.get
  }
}
