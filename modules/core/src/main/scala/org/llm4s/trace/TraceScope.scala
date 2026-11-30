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
 * A scope may name a separate parent for a call that fails ([[failureParent]]): the span the caller places a
 * successful call under may only be emitted when the call succeeds - an agent's `chat` span comes from the call's
 * completion - so a failed call's error goes under a span that exists either way, the agent run's own.
 *
 * The scope is the calling thread's, for the duration of `body`: work `body` hands to another thread does not see it,
 * and it is restored when `body` returns or throws. Scopes nest.
 */
@Experimental
object TraceScope {

  // the span a call is placed under, and the one a failed call is placed under
  private val parent = new ThreadLocal[Option[(TraceContext, TraceContext)]] {
    override def initialValue(): Option[(TraceContext, TraceContext)] = None
  }

  /** The span calls on this thread run under, if any. */
  def current: Option[TraceContext] = parent.get().map(_._1)

  /** The span a call on this thread that fails is placed under, if any: [[current]] unless the scope names another. */
  def failureParent: Option[TraceContext] = parent.get().map(_._2)

  /** Runs `body` with `span` as the span calls on this thread run under, restoring the previous one after. */
  def under[A](span: TraceContext)(body: => A): A = under(span, span)(body)

  /**
   * Runs `body` with `span` as the span calls on this thread run under and `onFailure` as the one a call that fails
   * is placed under, restoring the previous scope after.
   */
  def under[A](span: TraceContext, onFailure: TraceContext)(body: => A): A = {
    val previous = parent.get()
    parent.set(Some(span -> onFailure))
    // scalafix:off DisableSyntax.NoKeywordFinally
    try body
    finally parent.set(previous)
    // scalafix:on
  }
}
