package org.llm4s.javaapi

import org.llm4s.agent.{ Agent, AgentEventBuffer, AgentResult, AgentRun }
import org.llm4s.agent.graph.{ InterruptId, Principal, RunBudgets, RunConfig, StreamEvent, TenantId, ThreadId }
import org.llm4s.error.Safety
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.types.Result

import scala.concurrent.duration.{ FiniteDuration, NANOSECONDS }
import scala.jdk.CollectionConverters.*

import java.util.Objects
import java.util.concurrent.{ CompletableFuture, Executor }

/**
 * Java-friendly wrapper around [[org.llm4s.agent.Agent Agent]].
 *
 * Exposes `run(query)` and `continueConversation(previous, query)`, returning
 * [[LlmResult]]`[`[[JAgentResult]]`]` so Java callers do not need to deal with
 * Scala's `Either` or `Result` types directly, nor read a Scala value: a [[JAgentResult]]'s accessors
 * return `String`s, JDK types and this package's own types. A conversation is a thread of the
 * agent's runtime, kept until [[forget]] removes it: in memory, or in the store of [[JAgentBuilder.checkpointer]], where
 * it outlives the process and `run(threadId, query)` continues it by its id (#4499).
 *
 * `run`, `continueConversation`, `resume` and `recover` block the calling thread and never throw.
 * Interrupting that thread cancels the turn: the call returns a failed result whose error is a
 * [[org.llm4s.error.CancelledError CancelledError]], with the interrupt flag still set, once the
 * turn has ended (it waits up to 5 seconds for the turn to end, for a provider that ignores its
 * interrupt), and the
 * conversation's thread is left for `recover`. A thread already interrupted starts no turn.
 * `InterruptedException` is never thrown, so the methods declare no checked exception and `javac`
 * rejects a `catch (InterruptedException e)` around them - test the result for a `CancelledError`
 * instead. To cancel a turn without interrupting a thread, `stream` it and call [[AgentStream.cancel]].
 *
 * A turn whose tools need approval, whose tools or middleware ask a question, or whose task a static
 * breakpoint holds, ends `SUSPENDED`: its status's `pending()` - or [[JAgent.pending]] - lists what it
 * waits for, and `resume(threadId, answers)` answers some or all of it and continues. A turn that
 * failed or was cancelled continues with `recover(threadId)`. Both block, as `run` does.
 *
 * {{{
 * LlmResult<JAgentResult> turn = agent.run("Deploy the release");
 * List<Answer> answers = new ArrayList<>();
 * for (PendingInterrupt p : turn.get().status().pending()) answers.add(Answer.approve(p.id()));
 * if (!answers.isEmpty()) turn = agent.resume(turn.get().threadId(), answers);
 * }}}
 *
 * `stream`, `streamResume` and `streamRecover` run a turn on a thread you name and hand its events
 * to an [[AgentStreamListener]] as they happen, returning an [[AgentStream]] at once - to await the
 * turn's result, or to cancel it. From Java a thread id is a `String`.
 *
 * `runAsync`, `continueConversationAsync`, `resumeAsync` and `recoverAsync` return a `CompletableFuture` at once and
 * run the turn on another thread - a new virtual thread per turn, or the executor [[withAsyncExecutor]] names. The
 * future completes with the [[JAgentResult]], or exceptionally with the [[LlmException]] the blocking call's result
 * would hold. `cancel(true)` interrupts the turn, which then ends as the blocking call interrupted does: cancelled, the
 * thread of a continued, resumed or recovered conversation left for `recover`.
 *
 * Every turn and continuation - `run`, `stream`, `resume`, `recover`, `abandon`, `forget` - runs under the agent's
 * tenant, principal and budgets, set with [[withTenant]], [[withPrincipal]], [[withTimeout]] and [[withMaxTokens]]
 * (#3409). The tenant is part of a thread's identity: a thread is refused (`GraphError.TenantMismatch`) to an agent of
 * another tenant, or of none, so one agent can serve several tenants over one durable store.
 *
 * Obtain instances via [[Llm4s.createAgent]].
 *
 * {{{
 * JAgent agent = Llm4s.createAgent(client);
 * LlmResult<JAgentResult> result = agent.run("Summarise the news today");
 * result.ifSuccess(r -> System.out.println(r.answer().orElse("(" + r.status().kind() + ")")))
 *       .ifFailure(e -> System.err.println(e.getMessage()));
 * }}}
 */
final class JAgent private[javaapi] (
  token: FacadeToken,
  underlying: Result[Agent],
  asyncExecutor: Executor,
  // how long a stream's cancel waits for the turn to end: None, as the facade builds every agent, is the agent
  // runtime's bound (5 seconds); tests of that bound give a short one. One constructor and no defaults, because a
  // second constructor, or a default's getter, would be Java-visible
  streamCancelWait: Option[FiniteDuration],
  // the tenant, principal and budgets every turn runs under (#3409); JAgent.TurnSettings.None, as the facade builds
  // every agent, sets none
  settings: JAgent.TurnSettings
) {

  FacadeToken.check(token, "JAgent")

  /**
   * Runs `query` as the first turn of a new conversation. A `null` query yields a failed result.
   *
   * Blocks the calling thread until the turn ends. If that thread is interrupted while it waits, the
   * turn is cancelled: the result is a failure whose error is a
   * [[org.llm4s.error.CancelledError CancelledError]], returned once the turn has ended (it waits up to
   * 5 seconds for the turn to end), and the thread's interrupt flag is left set. A turn that had
   * already begun committing its outcome is not cancelled, and that outcome is returned, the flag still
   * set. A thread already interrupted starts no turn. The conversation's id is not in a failed result, so a failed or
   * cancelled turn's conversation is forgotten. `InterruptedException` is never thrown, and the
   * method declares none.
   */
  def run(query: String): LlmResult[JAgentResult] =
    if (query == null) LlmResult.failure(ValidationError.required("query"))
    else turn("JAgent.run")(_.run(query, config()))

  /**
   * Runs `query` as the next turn of `previous`'s conversation - only its `threadId()` is read. A `null`
   * argument yields a failed result.
   * Blocks and handles an interrupt as [[run]] does: the turn is cancelled and the result is a
   * `CancelledError`, the interrupt flag left set, never an `InterruptedException`; the conversation's
   * thread is left for [[recover]].
   */
  def continueConversation(previous: JAgentResult, query: String): LlmResult[JAgentResult] =
    if (previous == null) LlmResult.failure(ValidationError.required("previous"))
    else if (query == null) LlmResult.failure(ValidationError.required("query"))
    else turn("JAgent.continueConversation")(_.run(ThreadId(previous.threadId), query, config(), Nil))

  /**
   * Runs `query` as the next turn of the conversation `threadId`, or as the first turn of a new one with that id
   * (#4499). The id is yours to choose, such as a customer's or a chat's; with a durable
   * [[JAgentBuilder.checkpointer]] it is all a new process needs to continue. A `null` argument yields a failed result.
   *
   * One turn runs on a conversation at a time: a second is refused with `GraphError.ThreadBusy`. A turn that failed, or
   * that a stopped process left unfinished, is continued with [[recover]] or closed with [[abandon]] first; until then
   * the thread refuses a new turn with `GraphError.IncompleteRun`. A turn that waits for an approval or an answer goes on
   * with [[resume]]; until then a new turn, and [[recover]], are refused with `GraphError.PendingInterrupts`. Blocks and
   * handles an interrupt as [[continueConversation]] does.
   */
  def run(threadId: String, query: String): LlmResult[JAgentResult] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else if (query == null) LlmResult.failure(ValidationError.required("query"))
    else turn("JAgent.run")(_.run(ThreadId(threadId), query, config(), Nil))

  /**
   * Runs `query` as a turn on `threadId`, first importing `history` - a saved conversation, built with `JMessage.user`
   * and `JMessage.assistant` or taken from an earlier `JAgentResult`'s `messages()` - into it (#3410), as
   * `Agent.run(threadId, query, config, history)` does. The thread must be new: a thread that already holds a
   * conversation refuses the import. Input guardrails run over the imported user messages as over the query. A `SYSTEM`
   * message in `history`, a `null` argument or element, or a tool call whose arguments are not JSON is a failed result.
   * Blocks and handles an interrupt as [[continueConversation]] does: the thread is left for [[recover]].
   */
  def run(threadId: String, query: String, history: java.util.List[JMessage]): LlmResult[JAgentResult] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else if (query == null) LlmResult.failure(ValidationError.required("query"))
    else
      imported(history).fold(
        LlmResult.failure,
        messages => turn("JAgent.run")(_.run(ThreadId(threadId), query, config(), messages))
      )

  /**
   * [[stream]], first importing `history` into the new thread `threadId` (#3410), as `run(threadId, query, history)`
   * does. A refused import - a `SYSTEM` message, a `null` element, a thread that already holds a conversation - is a
   * failed result, and `listener` hears nothing.
   */
  def stream(
    threadId: String,
    query: String,
    history: java.util.List[JMessage],
    listener: AgentStreamListener
  ): LlmResult[AgentStream] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else if (query == null) LlmResult.failure(ValidationError.required("query"))
    else
      imported(history).fold(
        LlmResult.failure,
        messages =>
          streaming(listener)((agent, onEnd, l) =>
            agent.streamEnding(ThreadId(threadId), query, config(), messages, onEnd)(l)
          )
      )

  /** `history` as the messages a turn imports; a `SYSTEM` message is refused, since the agent sends its own prompt. */
  private def imported(history: java.util.List[JMessage]): Result[Seq[org.llm4s.llmconnect.model.Message]] =
    FacadeInternals.history(
      history,
      "must not be a SYSTEM message: the agent sends its own system prompt (the builder's systemPrompt)"
    )

  /** Removes `previous`'s conversation from the agent's runtime. A `null` argument yields a failed result. */
  def forget(previous: JAgentResult): LlmResult[Void] =
    if (previous == null) LlmResult.failure(ValidationError.required("previous"))
    else forgetThread(previous.threadId)

  /**
   * Removes the conversation on `threadId` from the agent's runtime - one you named for `stream`, say,
   * whose turn failed, so no result carries its id. Forgetting an unknown thread succeeds; a thread
   * whose turn is still running is refused (`GraphError.ThreadBusy`), and nothing is removed. A `null`
   * argument yields a failed result.
   */
  def forget(threadId: String): LlmResult[Void] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else forgetThread(threadId)

  private def forgetThread(threadId: String): LlmResult[Void] =
    call("JAgent.forget")(_.forget(ThreadId(threadId), config()).map(_ => null))

  /**
   * Runs `query` as one turn on `threadId` - a new conversation, or the next turn of one - handing
   * every event of the turn to `listener`, then its result or error; see [[AgentStreamListener]].
   * Returns at once with the running [[AgentStream]]. A refused start (a blank query, a busy thread,
   * a `null` argument) is a failed result, and `listener` hears nothing.
   */
  def stream(threadId: String, query: String, listener: AgentStreamListener): LlmResult[AgentStream] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else if (query == null) LlmResult.failure(ValidationError.required("query"))
    else
      streaming(listener)((agent, onEnd, l) => agent.streamEnding(ThreadId(threadId), query, config(), Nil, onEnd)(l))

  /**
   * Answers some of `threadId`'s pending approvals, questions and breakpoints and continues, as a stream;
   * see [[stream]]. Build each answer with [[Answer.approve]], [[Answer.reject]], [[Answer.edit]],
   * [[Answer.reply]] or [[Answer.proceed]], e.g. `List.of(Answer.approve(id))`; for an id answered twice, the last answer
   * counts. A `null` or malformed answer is a failed result, and `listener` hears nothing.
   */
  def streamResume(
    threadId: String,
    answers: java.util.List[Answer],
    listener: AgentStreamListener
  ): LlmResult[AgentStream] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else if (answers == null) LlmResult.failure(ValidationError.required("answers"))
    else
      decoded(answers).fold(
        LlmResult.failure,
        byId =>
          streaming(listener)((agent, onEnd, l) =>
            agent.streamResumeEnding(ThreadId(threadId), byId, config(), onEnd)(l)
          )
      )

  /**
   * Answers some of `threadId`'s pending approvals, questions and breakpoints - read them with
   * `result.status().pending()` -
   * and continues the turn, returning its result; unanswered ones stay pending, so the result can be
   * `Suspended` again. Build each answer with [[Answer.approve]], [[Answer.reject]], [[Answer.edit]],
   * [[Answer.reply]] or [[Answer.proceed]]; for an id answered twice, the last answer counts. A `null` or malformed answer,
   * an empty answers list (`GraphError.InvalidResume`), an answer to an id the thread does not wait
   * for, or a thread that is not suspended is a failed result. Blocks and handles an interrupt as [[run]] does: the
   * turn is cancelled, the result is a `CancelledError` with the interrupt flag left set, and the
   * thread is left for [[recover]].
   */
  def resume(threadId: String, answers: java.util.List[Answer]): LlmResult[JAgentResult] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else if (answers == null) LlmResult.failure(ValidationError.required("answers"))
    else
      decoded(answers).fold(
        LlmResult.failure,
        byId => turn("JAgent.resume")(_.resume(ThreadId(threadId), byId, config()))
      )

  /**
   * Continues `threadId`'s failed or cancelled turn - a `stream` that was cancelled, a run that failed
   * on a provider error - re-running only the work that did not finish, and returns its result. A
   * thread with nothing to recover is a failed result. Blocks and handles an interrupt as [[run]] does:
   * the recovered turn is cancelled and the thread is left for another `recover`.
   */
  def recover(threadId: String): LlmResult[JAgentResult] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else turn("JAgent.recover")(_.recover(ThreadId(threadId), config()))

  /**
   * Closes `threadId`'s failed or cancelled turn without continuing it - the other answer to [[recover]], for a turn
   * that would only fail again: each tool call the turn left without a result is recorded as abandoned, no tool runs
   * and no model is called, and the thread is left at rest, so its next `stream` or `continueConversation` works. A
   * thread with no such turn (at rest, or unknown), one waiting on approvals (answer it with [[resume]]) and one whose
   * turn is still running are failed results, the thread unchanged. Never throws.
   */
  def abandon(threadId: String): LlmResult[Void] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else call("JAgent.abandon")(_.abandon(ThreadId(threadId), Agent.AbandonedResult, config()).map(_ => null))

  /**
   * `abandon(threadId)`, recording `reason` as the result of each tool call left without one. The model reads it on
   * the thread's next turn, so say what it should conclude. A blank reason is a failed result.
   */
  def abandon(threadId: String, reason: String): LlmResult[Void] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else if (reason == null) LlmResult.failure(ValidationError.required("reason"))
    else call("JAgent.abandon")(_.abandon(ThreadId(threadId), reason, config()).map(_ => null))

  /**
   * `run(query)` on another thread: returns at once with a future of the turn's result. The future completes
   * exceptionally with the [[LlmException]] the blocking call's failed result would hold - of the same
   * [[LlmErrorKind]] - and never with another exception, except the `CancellationException` of a future cancelled
   * yourself. `cancel(true)`, or completing the future yourself (`orTimeout`), interrupts the turn: it is cancelled as
   * an interrupted `run` is. `cancel(false)` lets the turn finish and discards its result.
   */
  def runAsync(query: String): CompletableFuture[JAgentResult] =
    FacadeAsync.run(asyncExecutor, "JAgent.runAsync")(run(query))

  /** `run(threadId, query)` on another thread, as `runAsync(query)`; a failed turn's conversation is kept. */
  def runAsync(threadId: String, query: String): CompletableFuture[JAgentResult] =
    FacadeAsync.run(asyncExecutor, "JAgent.runAsync")(run(threadId, query))

  /** `continueConversation(previous, query)` on another thread, as [[runAsync]]. */
  def continueConversationAsync(previous: JAgentResult, query: String): CompletableFuture[JAgentResult] =
    FacadeAsync.run(asyncExecutor, "JAgent.continueConversationAsync")(continueConversation(previous, query))

  /** `resume(threadId, answers)` on another thread, as [[runAsync]]. */
  def resumeAsync(threadId: String, answers: java.util.List[Answer]): CompletableFuture[JAgentResult] =
    FacadeAsync.run(asyncExecutor, "JAgent.resumeAsync")(resume(threadId, answers))

  /** `recover(threadId)` on another thread, as [[runAsync]]. */
  def recoverAsync(threadId: String): CompletableFuture[JAgentResult] =
    FacadeAsync.run(asyncExecutor, "JAgent.recoverAsync")(recover(threadId))

  /**
   * This agent with its `*Async` turns run on `executor` rather than a new virtual thread each. It is the same agent -
   * its conversations are shared - and never shuts `executor` down. Cancelling a future interrupts the thread running
   * its turn, whatever the executor; an executor that refuses a turn fails its future at once with kind `OTHER`.
   *
   * @throws NullPointerException when `executor` is `null`
   */
  def withAsyncExecutor(executor: Executor): JAgent =
    new JAgent(
      FacadeToken.INSTANCE,
      underlying,
      Objects.requireNonNull(executor, "executor must not be null"),
      streamCancelWait,
      settings
    )

  /**
   * This agent with every turn and continuation run for `tenantId` (#3409): a thread it creates belongs to the tenant,
   * and a thread of another tenant, or of none, is refused (`GraphError.TenantMismatch`) by every method - `run`,
   * `continueConversation`, `stream`, `resume`, `recover`, `abandon`, `forget` - with nothing changed. It is the same
   * agent: its conversations, executor and other settings are shared. Give each tenant its own `withTenant(id)`; the
   * thread id alone does not isolate tenants.
   *
   * @throws NullPointerException when `tenantId` is `null`
   * @throws IllegalArgumentException when `tenantId` is blank
   */
  def withTenant(tenantId: String): JAgent =
    withSettings(settings.copy(tenant = Some(TenantId(nonBlank(tenantId, "tenantId")))))

  /**
   * This agent with every turn run on behalf of `principal`, recorded on each run's `RunStarted`, `RunRecovered` and
   * `RunResumed` events (#3409). It is recorded, never checked: use [[withTenant]] to keep tenants apart.
   *
   * @throws NullPointerException when `principal` is `null`
   * @throws IllegalArgumentException when `principal` is blank
   */
  def withPrincipal(principal: String): JAgent =
    withSettings(settings.copy(principal = Some(Principal(nonBlank(principal, "principal")))))

  /**
   * This agent with each turn's run bounded by `timeout`, measured from its claim (#3409): a run past it is stopped, and
   * fails with `GraphError.DeadlineExceeded`, its thread left for [[recover]] (a one-shot [[run]]'s is forgotten).
   *
   * @throws NullPointerException when `timeout` is `null`
   * @throws IllegalArgumentException when `timeout` is zero or negative
   */
  def withTimeout(timeout: java.time.Duration): JAgent = {
    Objects.requireNonNull(timeout, "timeout must not be null")
    require(!timeout.isNegative && !timeout.isZero, s"timeout must be positive, was $timeout")
    withSettings(settings.copy(timeout = Some(FiniteDuration(timeout.toNanos, NANOSECONDS))))
  }

  /**
   * This agent with each turn's run allowed at most `maxTokens` input and output tokens (#3409): at or above it, the
   * turn ends `TOKEN_LIMIT_REACHED` without calling the model again.
   *
   * @throws IllegalArgumentException when `maxTokens` is below 1
   */
  def withMaxTokens(maxTokens: Long): JAgent = {
    require(maxTokens >= 1L, s"maxTokens must be at least 1, was $maxTokens")
    withSettings(settings.copy(maxTokens = Some(maxTokens)))
  }

  private def withSettings(next: JAgent.TurnSettings): JAgent =
    new JAgent(FacadeToken.INSTANCE, underlying, asyncExecutor, streamCancelWait, next)

  private def nonBlank(value: String, name: String): String = {
    Objects.requireNonNull(value, s"$name must not be null")
    require(!value.isBlank, s"$name must not be blank")
    value
  }

  /** A fresh run's config, with this agent's settings: each call gets its own run id. */
  private def config(): RunConfig = settings.config()

  /** `answers` by interrupt id, the last answer to an id winning; or the first answer that is not one. */
  private def decoded(answers: java.util.List[Answer]): Result[Map[InterruptId, ujson.Value]] =
    answers.asScala.foldLeft[Result[Map[InterruptId, ujson.Value]]](Right(Map.empty)) { (byId, answer) =>
      for {
        sofar <- byId
        pair  <- Option(answer).toRight(ValidationError.required("answer")).flatMap(_.underlying)
      } yield sofar + pair
    }

  /** Continues `threadId`'s failed or cancelled turn, as a stream; see [[stream]]. */
  def streamRecover(threadId: String, listener: AgentStreamListener): LlmResult[AgentStream] =
    if (threadId == null) LlmResult.failure(ValidationError.required("threadId"))
    else streaming(listener)((agent, onEnd, l) => agent.streamRecoverEnding(ThreadId(threadId), config(), onEnd)(l))

  /**
   * Starts the turn with a buffer's listener, ending the buffer when the turn's subscription ends - so
   * the stream ends even for a turn that commits no terminal event - and delivers the buffer's events
   * to `listener` on the stream's own thread. The buffer's listener never blocks, so a slow `listener`
   * loses live events (`StreamEvent.LiveGap`) rather than holding the turn up.
   */
  private def streaming(listener: AgentStreamListener)(
    start: (Agent, () => Unit, StreamEvent => Unit) => Result[AgentRun]
  ): LlmResult[AgentStream] =
    if (listener == null) LlmResult.failure(ValidationError.required("listener"))
    else
      call("JAgent.stream") { agent =>
        val buffer = AgentEventBuffer(JAgent.BufferSize)
        start(agent, () => buffer.end(), buffer.listener)
          .map(new AgentStream(FacadeToken.INSTANCE, _, buffer, listener, streamCancelWait))
      }

  /** [[call]] for a turn: its result as a [[JAgentResult]]. */
  private def turn(operation: String)(body: Agent => Result[AgentResult]): LlmResult[JAgentResult] =
    call(operation)(agent => body(agent).map(FacadeInternals.agentResult))

  /**
   * `body` as a result that never throws. An `InterruptedException` escaping it - the runtime answers
   * an interrupt with `Left(CancelledError)` itself - becomes a `CancelledError` named `operation`,
   * with the interrupt flag restored, so no caller meets a checked exception the method does not
   * declare (#1591).
   */
  private def call[A](operation: String)(body: Agent => Result[A]): LlmResult[A] =
    FacadeInternals.result(
      CancelledError.attempt(operation)(underlying.flatMap(agent => Safety.safely(body(agent)).flatMap(identity)))
    )
}

object JAgent {

  /** Events buffered between a streamed turn's subscription and its listener, as for the fs2 and ZIO streams. */
  private val BufferSize: Int = 256

  /** The tenant, principal and budgets an agent's turns run under (#3409). */
  final private[javaapi] case class TurnSettings(
    tenant: Option[TenantId],
    principal: Option[Principal],
    timeout: Option[FiniteDuration],
    maxTokens: Option[Long]
  ) {
    def config(): RunConfig = {
      val budgets = RunBudgets.default.withTimeout(timeout).withMaxTokens(maxTokens)
      RunConfig().withTenantId(tenant).withPrincipal(principal).withBudgets(budgets)
    }
  }

  private[javaapi] object TurnSettings {

    /** No tenant, principal or budget beyond the runtime's defaults: `RunConfig()`. */
    val None: TurnSettings = TurnSettings(scala.None, scala.None, scala.None, scala.None)
  }

  /**
   * What `result`'s turn waits for: for a `SUSPENDED` turn, its pending approvals, then its tool questions,
   * middleware questions and breakpoints, as [[PendingInterrupt]]s; an empty list for a turn that completed, was blocked, reached its step
   * limit, or a `null` result. The list is unmodifiable. A shortcut for `result.status().pending()`.
   * Answer them with [[Answer]] and continue with [[JAgent.resume]] or [[JAgent.streamResume]].
   */
  def pending(result: JAgentResult): java.util.List[PendingInterrupt] =
    if (result == null) java.util.List.of() else result.status.pending
}
