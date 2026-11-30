package org.llm4s.trace

import org.llm4s.annotation.Experimental

import scala.util.Try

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
 * A scope may also say that another observation accounts for the call's usage ([[usageAccountedElsewhere]]): an
 * agent's `chat` span reports each model call's tokens, so a traced client called inside the agent's model step
 * leaves its usage out, and the call is billed once. A scope of your own leaves the usage on the call.
 *
 * The scope is the calling thread's, for the duration of `body`: work `body` hands to another thread does not see it,
 * and it is restored when `body` returns or throws. Scopes nest.
 */
@Experimental
object TraceScope {

  /** `deferredFor` is the run whose tracing releases a completion made in the scope: an agent's model step. */
  final private case class Scope(
    span: TraceContext,
    onFailure: TraceContext,
    accounted: Boolean,
    deferredFor: Option[String] = None
  )

  private val parent = new ThreadLocal[Option[Scope]] {
    override def initialValue(): Option[Scope] = None
  }

  /** The span calls on this thread run under, if any. */
  def current: Option[TraceContext] = parent.get().map(_.span)

  /** The span a call on this thread that fails is placed under, if any: [[current]] unless the scope names another. */
  def failureParent: Option[TraceContext] = parent.get().map(_.onFailure)

  /** Whether another observation reports the usage of a call on this thread: an agent's model step says so. */
  def usageAccountedElsewhere: Boolean = parent.get().exists(_.accounted)

  /** Runs `body` with `span` as the span calls on this thread run under, restoring the previous one after. */
  def under[A](span: TraceContext)(body: => A): A = under(span, span, usageAccountedElsewhere = false)(body)

  /**
   * Runs `body` with `span` as the span calls on this thread run under and `onFailure` as the one a call that fails
   * is placed under; `usageAccountedElsewhere` when another observation reports the calls' usage. The previous scope
   * is restored after.
   */
  def under[A](span: TraceContext, onFailure: TraceContext, usageAccountedElsewhere: Boolean)(body: => A): A =
    within(Scope(span, onFailure, usageAccountedElsewhere))(body)

  private def within[A](scope: Scope)(body: => A): A = {
    val previous = parent.get()
    parent.set(Some(scope))
    // scalafix:off DisableSyntax.NoKeywordFinally
    try body
    finally parent.set(previous)
    // scalafix:on
  }

  /**
   * Runs `body` as an agent's model step does (#2950): a call that completes in it is held, not traced, until the
   * run's tracing [[Pending.release releases]] it - placed under `span`, without its usage, once the step's
   * `ModelCallCompleted`, which reports the usage, is committed and `span` with it - or, at the run's end,
   * [[Pending.releaseAll releases the rest]] under `onFailure` with their usage: a call whose step never committed
   * is still in the trace, billed once. `run` names the run, the run span's id.
   */
  private[llm4s] def deferred[A](span: TraceContext, onFailure: TraceContext, run: String)(body: => A): A =
    within(Scope(span, onFailure, accounted = true, Some(run)))(body)

  /** The run a completion on this thread is held for, when an agent's model step runs it. */
  private[trace] def deferredFor: Option[(String, TraceContext)] =
    parent.get().flatMap(s => s.deferredFor.map(_ -> s.span))

  /** Completions held for their run's tracing, by run and by the span they go under once committed. */
  private[llm4s] object Pending {

    /** The most held for one run; beyond it a completion is traced at once, as if its step never committed. */
    val MaxPerRun: Int = 10000

    private val held =
      new java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.ConcurrentHashMap[String, Vector[
        Boolean => Unit
      ]]]()

    /** Holds `emit` - `true` when its step committed - for `span` of `run`; emits it uncommitted when the run is full. */
    def hold(run: String, span: String, emit: Boolean => Unit): Unit = {
      val forRun = held.computeIfAbsent(run, _ => new java.util.concurrent.ConcurrentHashMap())
      if (forRun.size >= MaxPerRun) emit(false)
      else forRun.merge(span, Vector(emit), _ ++ _): Unit
    }

    /** Emits what is held for `span` of `run`, its step committed. */
    def release(run: String, span: String): Unit =
      Option(held.get(run)).flatMap(r => Option(r.remove(span))).foreach(_.foreach(emit => Try(emit(true))))

    /** Emits everything still held for `run`, whose steps never committed, and forgets the run. */
    def releaseAll(run: String): Unit =
      Option(held.remove(run)).foreach(_.values.forEach(_.foreach(emit => Try(emit(false)))))
  }
}
