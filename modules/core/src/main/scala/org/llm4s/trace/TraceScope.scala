package org.llm4s.trace

import org.llm4s.annotation.Experimental

/**
 * The span a call on this thread runs under (#2950), so a traced client can place its event in the caller's trace
 * without a change to its signature: an agent runs each model call under the run's `chat` span, and a
 * [[TracingLLMClient]] called inside places its [[TraceEvent.CompletionReceived]] - the call's content, which a
 * backend records only when it captures content - as a child of that span.
 *
 * {{{
 * TraceScope.under(callSpan) {
 *   tracedClient.complete(conversation)   // its event is a child of callSpan
 * }
 * }}}
 *
 * The scope is the calling thread's, for the duration of `body`: work `body` hands to another thread does not see it,
 * and it is restored when `body` returns or throws. Scopes nest.
 */
@Experimental
object TraceScope {

  private val parent = new ThreadLocal[Option[TraceContext]] {
    override def initialValue(): Option[TraceContext] = None
  }

  /** The span calls on this thread run under, if any. */
  def current: Option[TraceContext] = parent.get()

  /** Runs `body` with `span` as the span calls on this thread run under, restoring the previous one after. */
  def under[A](span: TraceContext)(body: => A): A = {
    val previous = parent.get()
    parent.set(Some(span))
    // scalafix:off DisableSyntax.NoKeywordFinally
    try body
    finally parent.set(previous)
    // scalafix:on
  }
}
