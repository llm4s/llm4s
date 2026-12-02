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
 * leaves its usage out wherever the agent's tracer reaches, and the call is billed once (#3438): a client whose
 * tracer is a separate backend, or a composition with parts the agent does not trace to, keeps the usage for those
 * parts. A scope of your own leaves the usage on the call, unless it says otherwise.
 *
 * The scope is the calling thread's, for the duration of `body`: work `body` hands to another thread does not see it,
 * and it is restored when `body` returns or throws. Scopes nest.
 */
@Experimental
object TraceScope {

  /**
   * `accountedBy` is the tracer that reports the usage, when `accounted` names one: only what it reaches leaves the
   * usage out. `deferredFor` is the run whose tracing releases a completion made in the scope: an agent's model step.
   */
  final private case class Scope(
    span: TraceContext,
    onFailure: TraceContext,
    accounted: Boolean,
    accountedBy: Option[Tracing] = None,
    deferredFor: Option[String] = None
  )

  private val parent = new ThreadLocal[Option[Scope]] {
    override def initialValue(): Option[Scope] = None
  }

  /** The span calls on this thread run under, if any. */
  def current: Option[TraceContext] = parent.get().map(_.span)

  /** The span a call on this thread that fails is placed under, if any: [[current]] unless the scope names another. */
  def failureParent: Option[TraceContext] = parent.get().map(_.onFailure)

  /**
   * Whether another observation reports the usage of a call on this thread: an agent's model step says so, for the
   * parts of a traced client's tracer that the agent's own tracer reaches.
   */
  def usageAccountedElsewhere: Boolean = parent.get().exists(_.accounted)

  /** The tracer that reports the usage of a call on this thread, when the scope names one: an agent's model step. */
  private[trace] def usageAccountedBy: Option[Tracing] = parent.get().filter(_.accounted).flatMap(_.accountedBy)

  /** Whether the scope says the usage of a call on this thread is reported elsewhere for every tracer. */
  private[trace] def usageAccountedEverywhere: Boolean = parent.get().exists(s => s.accounted && s.accountedBy.isEmpty)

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
   * run's tracing [[Pending.release releases]] it - placed under `span`, without its usage wherever `accountedBy`
   * reaches (#3438), once the step's `ModelCallCompleted`, which `accountedBy` reports with the usage, is committed and
   * `span` with it - or, at the run's end, [[Pending.releaseAll releases the rest]] under `onFailure` with their
   * usage: a call whose step never committed is still in the trace, billed once. `run` names the run, the run span's
   * id; `accountedBy` is the agent's tracer, which emits the run's spans.
   */
  private[llm4s] def deferred[A](span: TraceContext, onFailure: TraceContext, run: String, accountedBy: Tracing)(
    body: => A
  ): A =
    within(Scope(span, onFailure, accounted = true, Some(accountedBy), Some(run)))(body)

  /** The run a completion on this thread is held for, when an agent's model step runs it. */
  private[trace] def deferredFor: Option[(String, TraceContext)] =
    parent.get().flatMap(s => s.deferredFor.map(_ -> s.span))

  /**
   * Completions held for their run's tracing, by run and by the span they go under once committed. Only a run whose
   * tracing is live in this JVM - it [[register registered]] the run and has not [[deregister deregistered]] it -
   * or is being started here by an agent that traces it, holds anything: a model step of a run traced elsewhere, or
   * not at all, emits at once, so nothing is held that no one will release.
   */
  private[llm4s] object Pending {

    /** The most held for one run; beyond it a completion is traced at once, as if its step never committed. */
    val MaxPerRun: Int = 10000

    // by run; a run is present while its tracing is live. Guarded by `this`, so a hold never lands after a deregister
    private val held =
      scala.collection.mutable.Map.empty[String, scala.collection.mutable.Map[String, Vector[Boolean => Unit]]]

    // how many registrations each run has: its tracing's, and that of whoever starts it, taken before its thread runs
    private val registrations = scala.collection.mutable.Map.empty[String, Int]

    /**
     * The run's tracing is live here, or is about to be: its model steps' completions are held for it. Registrations
     * count, each ended by one [[deregister]]: an agent registers a run before it starts it, so that a model step that
     * completes before the run's tracing has attached is held for that tracing, not traced at once as a run's that no
     * one traces - with its usage, which the tracing's `chat` span then reports a second time (#3459).
     */
    def register(run: String): Unit = synchronized {
      registrations.update(run, registrations.getOrElse(run, 0) + 1)
      held.getOrElseUpdate(run, scala.collection.mutable.Map.empty): Unit
    }

    /**
     * Ends one registration of the run. With its last one the run's tracing has ended: what is still held is emitted
     * uncommitted, and nothing is held for it again.
     */
    def deregister(run: String): Unit = {
      val drained = synchronized {
        val left = registrations.getOrElse(run, 0) - 1
        if (left > 0) {
          registrations.update(run, left)
          Vector.empty
        } else {
          registrations.remove(run)
          take(run, forget = true)
        }
      }
      drained.foreach(emit => Try(emit(false)))
    }

    /**
     * Holds `emit` - `true` when its step committed - for `span` of `run`. Emits it at once, uncommitted, when the run
     * has no live tracing here or holds [[MaxPerRun]] already.
     */
    def hold(run: String, span: String, emit: Boolean => Unit): Unit = {
      val isHeld = synchronized {
        held.get(run) match {
          case Some(forRun) if forRun.size < MaxPerRun =>
            forRun.update(span, forRun.getOrElse(span, Vector.empty) :+ emit)
            true
          case _ => false
        }
      }
      if (!isHeld) Try(emit(false)): Unit
    }

    /** Emits what is held for `span` of `run`, its step committed. */
    def release(run: String, span: String): Unit =
      synchronized(held.get(run).flatMap(_.remove(span))).foreach(_.foreach(emit => Try(emit(true))))

    /** Emits everything still held for `run`, whose steps never committed; the run stays registered. */
    def releaseAll(run: String): Unit =
      synchronized(take(run, forget = false)).foreach(emit => Try(emit(false)))

    // what is held for `run`, no longer held; call it holding the lock
    private def take(run: String, forget: Boolean): Vector[Boolean => Unit] = {
      val forRun = held.get(run).toVector.flatMap(_.values.flatten)
      if (forget) held.remove(run): Unit
      else held.get(run).foreach(_.clear())
      forRun
    }

    /** Whether `run` has a live tracing here, or anything held: for a spec. */
    private[llm4s] def tracks(run: String): Boolean = synchronized(held.contains(run))
  }
}
