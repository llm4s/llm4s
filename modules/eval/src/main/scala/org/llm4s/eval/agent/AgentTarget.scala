package org.llm4s.eval.agent

import org.llm4s.agent.{ Agent, AgentResult, AgentRun, AgentStatus }
import org.llm4s.agent.delegation.ChildRef
import org.llm4s.agent.events.{ AgentEvents, SubagentEvents, ToolExecuted, ToolExecutionOutcome }
import org.llm4s.agent.graph.{ RunConfig, RunEvent, RunId, StreamEvent, Subscription, ThreadId }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError }
import org.llm4s.eval.{ CanonicalJson, CaseContext, Hashing, Target, TargetFingerprint, TargetOutput }
import org.llm4s.llmconnect.model.{ AssistantMessage, ToolCall, ToolCallId, UsageSummary }
import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import upickle.default.{ ReadWriter, readwriter }

import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import scala.concurrent.duration.{ FiniteDuration, NANOSECONDS }
import scala.jdk.CollectionConverters._
import scala.util.Try
import scala.util.control.Exception.ultimately

/**
 * An agent as an evaluation target (docs/design/llm4s-eval.md, "Targets"). Needs `llm4s-agent` on the classpath, which
 * `llm4s-eval` declares optional.
 */
@Experimental
object AgentTarget {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Runs `agent` once per case, on the case's input as the query, on a fresh `ThreadId`, with `config` and a fresh
   * `RunId` each time (one `RunConfig` value would otherwise give every case the same run id). So
   * `AgentResult.messages` is this case's run alone. The turn is streamed with its delegated children's events
   * (`Agent.stream(..., nested = true)`), which is how the outcome learns whether each tool call succeeded and which
   * tools a delegated subagent called: a child's messages stay in its own thread. The thread, its children included,
   * is forgotten once its outcome is read, whatever it was, so a long dataset does not fill the agent's runtime; a
   * suspended thread is not left to resume.
   *
   * A fresh thread does not isolate memory: a long-term store or semantic memory middleware recalls across threads by
   * tenant, so concurrent cases on one agent can leak into each other. Evaluate an agent with no memory, or give each
   * case a store of its own.
   *
   * Every tool call the run caused, at every depth, is recorded once with its result, whatever ids the provider sends
   * (a provider may give every turn's first call `call_0`) and whether or not its task committed, or else the case is
   * an error, never a pass. Lost events follow three rules (docs/design/llm4s-eval.md, "Choices made in slice (e)"):
   *  - (a) a child's `Nested(child, LiveGap(0))` for a run the stream saw no event of is a run never followed (the run
   *    that settles a failed child is one): it is read back from the child's durable log before the thread is
   *    forgotten;
   *  - (b) a `LiveGap` for a child run the stream saw events of (a forwarder that fell behind), a `LiveGap` with a
   *    count, any `Disconnected`, and events of a run after it was reported not followed make the case an error, with
   *    no read-back;
   *  - (c) a read-back run whose log does not show every call its model asked for, or whose thread has any child of its
   *    own, makes the case an error; nothing is read back recursively.
   *
   * The run's `Left` (a provider, tool-loop or middleware failure, or a cancelled run at the case's timeout) is the
   * case's error. A guardrail block, a cut-off answer, a spent step or token budget and a suspension are outcomes, returned as an [[AgentOutcome]] for the scorers to judge. The case meter records `AgentResult.runUsage`,
   * the calls the run committed; a failed run's calls are only in the run meter (`Eval.meter` on the agent's client).
   *
   * llm4s cannot see the agent's model or system prompt, so the target is not cached unless
   * `EvalOptions.cacheOpaqueTargets` is set; then bump `version` whenever the agent changes.
   *
   * @param name    the target's name in the record
   * @param version the agent's version, which the caller bumps when its prompt, tools or model change
   * @param agent   the agent to run
   * @param config  the run's tenant, budgets and the like; its `runId` is replaced per case
   */
  def apply(
    name: String,
    version: String,
    agent: Agent,
    config: RunConfig = RunConfig()
  ): Target[String, AgentOutcome] =
    new AgentRunTarget(name, version, agent, config, _ => (), identity)

  /**
   * [[apply]] for tests: `beforeReadBack` runs on the case's thread before each child run is read back, and
   * `subscription` wraps each read-back's subscription, so a test can see it cancelled.
   */
  private[agent] def withReadBackHook(name: String, version: String, agent: Agent, config: RunConfig)(
    beforeReadBack: ChildRef => Unit,
    subscription: Subscription => Subscription = identity
  ): Target[String, AgentOutcome] =
    new AgentRunTarget(name, version, agent, config, beforeReadBack, subscription)

  final private class AgentRunTarget(
    name: String,
    version: String,
    agent: Agent,
    config: RunConfig,
    beforeReadBack: ChildRef => Unit,
    wrapSubscription: Subscription => Subscription
  ) extends Target[String, AgentOutcome] {

    private val options: ujson.Obj = {
      val o = ujson.Obj("agent" -> agent.id.value, "maxSupersteps" -> config.budgets.maxSupersteps)
      config.budgets.maxTokens.foreach(n => o("maxTokens") = ujson.Num(n.toDouble))
      o
    }

    val fingerprint: TargetFingerprint = TargetFingerprint(name, version, None, options)

    def cacheKey(input: String): String =
      Hashing.sha256Hex(
        ujson.Obj(
          "kind"    -> "agent",
          "name"    -> name,
          "version" -> version,
          "options" -> options,
          "input"   -> CanonicalJson.writeJs(input)
        )
      )

    def promptHash(input: String): Option[String] = None

    def run(input: String, context: CaseContext): Result[TargetOutput[AgentOutcome]] = {
      val threadId  = ThreadId(java.util.UUID.randomUUID().toString)
      val runConfig = config.withRunId(RunId.random())
      val seen      = new Seen
      val startedAt = System.nanoTime()
      val result = Try(agent.stream(threadId, input, runConfig, Nil, true)(seen.record)).toEither.left
        .map(e => ProcessingError("agent-target", s"the agent threw ${LLMError.describeCause(e)}", Some(e)))
        .flatten
        .flatMap(awaitTurn)
      // A child run the stream never followed is read back from its durable log before the thread is forgotten. The
      // forget runs whatever happens here, an interrupt at the case's timeout included.
      // scalafix:off DisableSyntax.NoKeywordFinally
      try if (result.isRight) readBack(seen, runConfig)
      finally forget(threadId, runConfig)
      // scalafix:on DisableSyntax.NoKeywordFinally
      val latency = FiniteDuration(math.max(0L, System.nanoTime() - startedAt), NANOSECONDS)
      for {
        r       <- result
        outcome <- outcome(r, agent.id.value, seen)
      } yield {
        context.meter.record(r.runUsage)
        TargetOutput(outcome, latency, r.runUsage.byModel.keySet)
      }
    }

    /**
     * Reads back every child run the stream never followed, each up to its end, and only then lists its thread's
     * children, so a child started during the wait is listed. Stops at an interrupt, which leaves the case lost.
     */
    private def readBack(seen: Seen, runConfig: RunConfig): Unit =
      seen.unfollowed.foreach { path =>
        if (Thread.currentThread().isInterrupted)
          seen.replayed(path, Left("the case was interrupted"), Right(Vector.empty))
        else {
          beforeReadBack(path.last)
          val log = replay(path.last, runConfig)
          val below = Try(agent.children(path.last.threadId, runConfig)).toEither.left
            .map(e => s"its children could not be listed: ${LLMError.describeCause(e)}")
            .flatMap(_.left.map(e => s"its children could not be listed: ${e.message}"))
            .map(_.map(_.threadId))
          seen.replayed(path, log, below)
        }
      }

    /** `run.await()`, and on a cancellation the turn's end, as a blocking `Agent.run` waits for it. */
    private def awaitTurn(run: AgentRun): Result[AgentResult] =
      run.await() match {
        case cancelled @ Left(_: CancelledError) =>
          if (run.cancelAndAwaitEnd()) run.awaitEnded().fold(_ => cancelled, Right(_)) else cancelled
        case other => other
      }

    /**
     * The durable events of the child run `ref`, which the parent's stream announced but could not follow (a
     * `Nested(ref, LiveGap(0))`: a run this call did not drive, such as the one that settles a failed child), read
     * with `Agent.subscribeChild` up to that run's terminal event; `Left` if it does not come within [[ReplayWait]].
     */
    private def replay(ref: ChildRef, runConfig: RunConfig): Either[String, Vector[RunEvent.Custom]] = {
      val done         = new CountDownLatch(1)
      val events       = new ConcurrentLinkedQueue[RunEvent.Custom]()
      val disconnected = new java.util.concurrent.atomic.AtomicReference[Option[String]](None)
      val run          = ref.runId.value
      val subscribed = agent.subscribeChild(ref, 0L, runConfig) {
        case StreamEvent.Durable(record) if record.runId == run =>
          record.event match {
            case custom: RunEvent.Custom => events.add(custom): Unit
            case RunEvent.RunCompleted | RunEvent.RunSuspended(_) | RunEvent.RunFailed(_) | RunEvent.RunCancelled(_) |
                RunEvent.RunTimedOut(_) =>
              done.countDown()
            case _ => ()
          }
        // the subscription ended before the run's end: fail at once rather than wait for it
        case StreamEvent.Disconnected(_, why) =>
          disconnected.set(Some(s"its log's subscription ended ($why)"))
          done.countDown()
        case _ => ()
      }
      subscribed.left.map(e => s"its log could not be read: ${e.message}").map(wrapSubscription).flatMap {
        subscription =>
          // A `catch`, not `Try`: `Try` does not catch an InterruptedException. The interrupt (the case's timeout) is
          // kept: the flag is set again once the subscription is cancelled, so no paid judge runs after it.
          var interrupted = false
          // scalafix:off DisableSyntax.NoKeywordCatch, DisableSyntax.NoKeywordFinally
          val ended =
            try Right(done.await(ReplayWait.toMillis, TimeUnit.MILLISECONDS))
            catch {
              case _: InterruptedException =>
                interrupted = true
                Left("reading its log was interrupted")
            } finally subscription.cancel()
          // scalafix:on DisableSyntax.NoKeywordCatch, DisableSyntax.NoKeywordFinally
          if (interrupted) Thread.currentThread().interrupt()
          ended.flatMap { reached =>
            if (!reached) Left(s"its log did not reach the run's end in $ReplayWait")
            else disconnected.get.fold[Either[String, Vector[RunEvent.Custom]]](Right(events.asScala.toVector))(Left(_))
          }
      }
    }

    /**
     * Forgets the case's thread and its children, with the interrupt flag cleared and set again afterwards, also when
     * the forget throws, as `AgentRun.uninterrupted` does for `Agent.forgetUnnamed`, so a case cancelled at its timeout
     * still removes its thread.
     */
    private def forget(threadId: ThreadId, runConfig: RunConfig): Unit = {
      val interrupted = Thread.interrupted()
      val forgot = ultimately(if (interrupted) Thread.currentThread().interrupt())(
        Try(agent.forget(threadId, runConfig)).toEither
      )
      forgot.fold(e => Left(LLMError.describeCause(e)), _.left.map(_.message)).left.foreach { why =>
        logger.warn(s"llm4s-eval: the thread ${threadId.value} of a case was not forgotten: $why")
      }
    }
  }

  /** How long [[AgentRunTarget.replay]] waits for a child run's log to reach its end. */
  private val ReplayWait: FiniteDuration = FiniteDuration(5, java.util.concurrent.TimeUnit.SECONDS)

  /** The tool name the agent records for a tool it does not have (`ToolLoop.UnknownTool`). */
  private val UnknownTool: String = "<unknown>"

  /**
   * The outcome of `result`, a run by agent `root`, with what its stream reported; `Left` when the stream lost an event,
   * since a lost event could be a call a check must see.
   */
  private[agent] def outcome(result: AgentResult, root: String, seen: Seen): Result[AgentOutcome] =
    seen.problem match {
      case Some(why) =>
        Left(
          ProcessingError(
            "agent-target",
            s"the run's event stream dropped events ($why), so its tool calls are not known"
          )
        )
      case None =>
        val turns = result.messages.collect { case m: AssistantMessage => m }.toVector
        Right(
          AgentOutcome(
            answer = result.answer,
            status = OutcomeStatus.of(result.status),
            toolCalls = seen.calls(turns.flatMap(_.toolCalls), root),
            steps = turns.size,
            tokens = AgentTokens.of(result.runUsage)
          )
        )
    }

  /**
   * What the turn's stream reported, recorded by the listener's thread and read, after `await`, by the case's.
   *
   * The run's own results are kept in arrival order and matched to its assistant messages' calls in order, by call id
   * and tool, each result used once, so a provider that gives every turn's first call the same id (`call_0`) still gets
   * each call its own result. A delegated child's call is entered on its live `ToolCallStarted`, with no result, and
   * given one by its `ToolExecuted`, matched by idempotency key, else to the earliest open entry with its id and tool;
   * a result with no entry (a tool the child does not have, which is announced only by its result, as `<unknown>`) is
   * added. So a call whose task failed before it committed, and so has no `ToolExecuted`, is still recorded.
   *
   * A child is registered when its parent announces it (`SubagentEvents.TaskStarted`), so one that makes no call
   * still takes the place of its delegating call. Lost events follow the rules [[AgentTarget.apply]] gives: a child's
   * `LiveGap(0)` for a run the stream saw no event of is listed in [[unfollowed]], to be read back ([[replayed]]);
   * one for a run it saw events of, a `LiveGap` with a count, any `Disconnected`, and events of a run after it was
   * listed as not followed make the case lost.
   */
  final private[agent] class Seen {
    final private case class Entry(
      id: ToolCallId,
      name: String,
      arguments: ujson.Value,
      agent: String,
      key: Option[IdempotencyKey],
      outcome: Option[ToolExecutionOutcome]
    )
    final private case class Child(path: Vector[ChildRef], first: Long, calls: Vector[Entry])

    private val lock                             = new Object
    private var arrivals: Long                   = 0L
    private var root: Vector[ToolExecuted]       = Vector.empty
    private var children: Map[ThreadId, Child]   = Map.empty
    private var unseen: Vector[Vector[ChildRef]] = Vector.empty
    private var followed: Set[(ThreadId, RunId)] = Set.empty
    private var lostWhy: Option[String]          = None

    def record(event: StreamEvent): Unit = lock.synchronized {
      arrivals += 1
      visit(event, Vector.empty)
    }

    private def lose(why: String): Unit = if (lostWhy.isEmpty) lostWhy = Some(why)

    private def run(ref: ChildRef): (ThreadId, RunId) = (ref.threadId, ref.runId)

    private def visit(event: StreamEvent, path: Vector[ChildRef]): Unit = event match {
      // an event of the child run `ref`, a grandchild's included: the stream follows that run
      case StreamEvent.Nested(ref, inner) if inner != StreamEvent.LiveGap(0) =>
        if (unseen.exists(p => run(p.last) == run(ref)))
          lose(
            s"events of the child run ${ref.runId.value} of ${ref.agent.value} came after it was reported not followed"
          )
        followed += run(ref)
        visit(inner, path :+ ref)
      case StreamEvent.Nested(ref, gap) => visit(gap, path :+ ref)
      // A child run the stream saw no event of: one this call did not drive, such as the run that settles a failed
      // child; read back from its log. One it saw events of and then lost (a forwarder that fell behind) is not read
      // back: what came after the gap, a grandchild's calls included, cannot be vouched for.
      case StreamEvent.LiveGap(0) if path.nonEmpty =>
        val ref = path.last
        if (followed.contains(run(ref))) lose(s"the child run ${ref.runId.value} of ${ref.agent.value} fell behind")
        else {
          child(path)
          if (!unseen.exists(p => run(p.last) == run(ref))) unseen = unseen :+ path
        }
      case StreamEvent.LiveGap(n)           => lose(s"a LiveGap of $n")
      case StreamEvent.Disconnected(_, why) => lose(s"disconnected: $why")
      case AgentEvents.ToolExecuted(t) =>
        if (path.isEmpty) {
          val same = t.idempotencyKey.map(k => root.indexWhere(_.idempotencyKey.contains(k))).getOrElse(-1)
          root = if (same >= 0) root.updated(same, t) else root :+ t
        } else executed(path, t, ujson.Null)
      // a child takes its slot when its parent announces it, so one that makes no call still pairs with its task call
      case SubagentEvents.TaskStarted(t) =>
        child(path :+ t.child): Unit
      case AgentEvents.ToolCallStarted(s) if path.nonEmpty =>
        val c = child(path)
        children = children.updated(
          c.path.last.threadId,
          c.copy(calls = c.calls :+ Entry(s.toolCallId, s.tool, s.arguments, c.path.last.agent.value, None, None))
        )
      case _ => ()
    }

    private def child(path: Vector[ChildRef]): Child = {
      val c = children.getOrElse(path.last.threadId, Child(path, arrivals, Vector.empty))
      children = children.updated(path.last.threadId, c)
      c
    }

    private def executed(path: Vector[ChildRef], t: ToolExecuted, arguments: ujson.Value): Unit = {
      val c     = child(path)
      val byKey = t.idempotencyKey.map(k => c.calls.indexWhere(_.key.contains(k))).getOrElse(-1)
      def open = c.calls.indexWhere(e => e.outcome.isEmpty && e.key.isEmpty && e.id == t.toolCallId && e.name == t.tool)
      val at   = if (byKey >= 0) byKey else open
      val calls =
        if (at >= 0)
          c.calls.updated(at, c.calls(at).copy(agent = t.agent, key = t.idempotencyKey, outcome = Some(t.outcome)))
        else c.calls :+ Entry(t.toolCallId, t.tool, arguments, t.agent, t.idempotencyKey, Some(t.outcome))
      children = children.updated(path.last.threadId, c.copy(calls = calls))
    }

    /** The child runs this stream could not follow, each with its path from the root. */
    def unfollowed: Vector[Vector[ChildRef]] = lock.synchronized(unseen)

    /**
     * Adds the calls of the child run at the end of `path`, a run the stream saw no event of, read from its durable
     * log: its `ToolExecuted` events. `below` lists the child thread's own children, listed after the log reached the
     * run's end. A call that left no result in the log (one whose task failed, or a handoff) cannot be seen, and nothing
     * here recurses into a subagent, so the case is lost unless the run's model calls asked for exactly the calls it
     * stored and the child thread has no child of its own, whichever runs made it. This errs to an error, never to a
     * pass. Whether a call delegated is never read from its tool's name, since a typed subagent is offered as
     * `task_<id>`.
     *
     * The count is sound because every model step of an agent's tool loop that issues calls stores its
     * `ModelCallCompleted` (`ModelContext`), whose `toolCalls` counts them; the loop's model node has no `CachePolicy`,
     * which would answer it without running it and so without that event. A graph node cached that way would make the
     * count too low, never too high, so it would lose the case rather than pass a missing call, unless the cached step's
     * calls also left no result.
     */
    def replayed(
      path: Vector[ChildRef],
      log: Either[String, Vector[RunEvent.Custom]],
      below: Either[String, Vector[ThreadId]]
    ): Unit = lock.synchronized {
      val ref  = path.last
      val what = s"the child run ${ref.runId.value} of ${ref.agent.value} was not followed"
      (log, below) match {
        case (Left(why), _) => lose(s"$what and $why")
        case (_, Left(why)) => lose(s"$what and $why")
        case (Right(events), Right(threads)) =>
          def payloads[A](kind: org.llm4s.agent.graph.EventType[A]): Vector[A] =
            events.filter(e => e.name == kind.name && e.version == kind.version).flatMap(e => kind.decode(e.payload))
          val results = payloads(AgentEvents.ToolExecuted)
          val asked   = payloads(AgentEvents.ModelCallCompleted).map(_.toolCalls).sum
          if (asked != results.size) lose(s"$what, and its log does not show every call it asked for")
          else if (threads.nonEmpty) lose(s"$what, and its thread has subagents, whose calls are not read back")
          else results.foreach(t => executed(path, t, ujson.Null))
      }
    }

    /** Why the case cannot be vouched for, if a lost event or an unreadable child run makes it so. */
    def problem: Option[String] = lock.synchronized(lostWhy)

    /** Whether an event was lost. */
    def lost: Boolean = problem.isDefined

    /**
     * Every call: the run's own, `own` from its assistant messages in order, each matched to its result, then each
     * subagent's, by the order of the parent's call that delegated to it (a reused id matched in turn), and in each
     * child its calls in order, followed by its own subagents' in the same way.
     */
    def calls(own: Vector[ToolCall], rootAgent: String): Vector[CalledTool] = lock.synchronized {
      val used = scala.collection.mutable.Set.empty[Int]
      val mine = own.map { c =>
        val at = root.indices.find { i =>
          !used(i) && root(i).toolCallId == c.id && (root(i).tool == c.name || root(i).tool == UnknownTool)
        }
        at.foreach(used += _)
        val ran = at.map(root)
        CalledTool(c.name, c.arguments, ran.fold(rootAgent)(_.agent), 0, ran.flatMap(t => succeeded(t.outcome)))
      }
      mine ++ below(None, own.map(_.id))
    }

    /** The calls of the children of `parent` (the root for `None`), placed by `parentCalls`, the parent's call ids. */
    private def below(parent: Option[ThreadId], parentCalls: Vector[ToolCallId]): Vector[CalledTool] = {
      val kids = children.values.toVector.filter(_.path.init.lastOption.map(_.threadId) == parent).sortBy(_.first)
      val placed = kids.groupBy(_.path.last.toolCallId).toVector.flatMap { case (id, group) =>
        val slots = id.fold(Vector.empty[Int])(i => parentCalls.indices.filter(parentCalls(_) == i).toVector)
        group.sortBy(_.first).zipWithIndex.map { case (k, n) => (slots.lift(n).getOrElse(Int.MaxValue), k.first, k) }
      }
      // a child with no delegating call to pair with (the parent's turn was blocked) is placed by agent and thread id
      placed
        .sortBy { case (slot, first, k) =>
          if (slot == Int.MaxValue) (slot, 0L, k.path.last.agent.value, k.path.last.threadId.value)
          else (slot, first, "", "")
        }
        .flatMap { case (_, _, k) =>
          val ref = k.path.last
          k.calls.map(e => CalledTool(e.name, e.arguments, e.agent, ref.depth, e.outcome.flatMap(succeeded))) ++
            below(Some(ref.threadId), k.calls.map(_.id))
        }
    }
  }

  /** Whether a tool's recorded outcome is a success: `None` while it waits for an approval or an answer. */
  private[agent] def succeeded(outcome: ToolExecutionOutcome): Option[Boolean] = outcome match {
    case ToolExecutionOutcome.Succeeded                                                             => Some(true)
    case ToolExecutionOutcome.Errored | ToolExecutionOutcome.Denied | ToolExecutionOutcome.Rejected => Some(false)
    case ToolExecutionOutcome.NeedsApproval | ToolExecutionOutcome.Asked                            => None
  }
}

/**
 * How an agent's turn ended, as a run record stores it: `AgentStatus` without its payloads. `Blocked` keeps the
 * guardrail's name and never its reason, which may quote what it refused (#2853); `Suspended` drops the pending
 * interrupts.
 *
 * Written as the case's name (`"Completed"`, `"StepLimitReached"`), and `Blocked` as `{"blocked": "<guardrail>"}`; part
 * of run-record format 1.
 */
@Experimental
enum OutcomeStatus {

  /** The agent gave a final answer. */
  case Completed

  /** The final answer was cut off at the model's output limit. */
  case Truncated

  /** The turn used the agent's `maxSteps` model calls without a final answer. */
  case StepLimitReached

  /** The run used its token budget without a final answer. */
  case TokenLimitReached

  /** The turn is waiting on approvals, questions or breakpoints. */
  case Suspended

  /** A guardrail, or a middleware, named `guardrail` refused the turn. */
  case Blocked(guardrail: String)
}

@Experimental
object OutcomeStatus {

  /** `status` without its payloads. */
  def of(status: AgentStatus): OutcomeStatus = status match {
    case AgentStatus.Completed(_)      => Completed
    case AgentStatus.Truncated(_)      => Truncated
    case AgentStatus.StepLimitReached  => StepLimitReached
    case AgentStatus.TokenLimitReached => TokenLimitReached
    case AgentStatus.Suspended(_)      => Suspended
    case AgentStatus.Blocked(name, _)  => Blocked(name)
  }

  /** The status for a person: its case's name, and `Blocked(<guardrail>)`. */
  def label(status: OutcomeStatus): String = status match {
    case Blocked(guardrail) => s"Blocked($guardrail)"
    case other              => other.toString
  }

  private val byName: Map[String, OutcomeStatus] =
    Seq(Completed, Truncated, StepLimitReached, TokenLimitReached, Suspended).map(s => s.toString -> s).toMap

  private[eval] def toJson(status: OutcomeStatus): ujson.Value = status match {
    case Blocked(guardrail) => ujson.Obj("blocked" -> guardrail)
    case other              => ujson.Str(other.toString)
  }

  private[eval] def fromJson(json: ujson.Value): Either[String, OutcomeStatus] = json match {
    case ujson.Str(name) => byName.get(name).toRight(s"unknown status '$name'")
    case ujson.Obj(fields) if fields.keySet == Set("blocked") =>
      fields("blocked").strOpt.map(Blocked(_)).toRight("blocked: not a string")
    case other => Left(s"not a status: ${other.render()}")
  }

  /** The record's encoding: the case's name as a string; `Blocked` as `{"blocked": "<guardrail>"}`. */
  given ReadWriter[OutcomeStatus] =
    readwriter[ujson.Value].bimap[OutcomeStatus](toJson, json => fromJson(json).fold(AgentOutcome.refuse, identity))
}

/**
 * A tool call the agent made: the tool's name and arguments, which agent called it, at which depth of delegation, and
 * whether it succeeded. The provider's call id is left out: it differs on every live run, and the record keeps only
 * what a diff should show.
 *
 * @param name      the tool's name; a subagent's call of a tool it does not have is recorded as `<unknown>`, the name
 *                  the agent's events give it (the name the model invented is content, which they leave out)
 * @param arguments its arguments, as the model gave them; `null` for a subagent's call known only by its result (a tool
 *                  it does not have, or a call of a child run read back from its log)
 * @param agent     the id of the agent that called it: the root agent, one a handoff moved the turn to, or a subagent
 * @param depth     0 for a call in the run's own thread; 1 for a subagent's, 2 for a subagent's subagent, and so on
 * @param succeeded `Some(true)` when the tool returned a success; `Some(false)` when it failed: an error result, a
 *                  failed argument check, an unknown tool, a denial or a rejection; `None` when it has no result: it
 *                  waits for an approval or an answer, never ran (the turn ended first, or it was a handoff), its task
 *                  failed before it committed (a `Fatal` tool, a middleware that threw), or the outcome was built without
 *                  one
 */
@Experimental
final case class CalledTool private (
  name: String,
  arguments: ujson.Value,
  agent: String,
  depth: Int,
  succeeded: Option[Boolean]
) {
  def withName(name: String): CalledTool                    = copy(name = name)
  def withArguments(arguments: ujson.Value): CalledTool     = copy(arguments = arguments)
  def withAgent(agent: String): CalledTool                  = copy(agent = agent)
  def withDepth(depth: Int): CalledTool                     = copy(depth = depth)
  def withSucceeded(succeeded: Boolean): CalledTool         = copy(succeeded = Some(succeeded))
  def withSucceeded(succeeded: Option[Boolean]): CalledTool = copy(succeeded = succeeded)
}

@Experimental
object CalledTool {

  /** A call; the defaults (no arguments, the root agent `agent`, a success) suit a scorer's own tests. */
  def apply(
    name: String,
    arguments: ujson.Value = ujson.Obj(),
    agent: String = "agent",
    depth: Int = 0,
    succeeded: Option[Boolean] = Some(true)
  ): CalledTool = new CalledTool(name, arguments, agent, depth, succeeded)
}

/**
 * The tokens a run used, as `AgentResult.runUsage` counts them, subagents included. The cost and the per-model split
 * are in the record's `cost` section, which the case meter feeds.
 *
 * @param input    input tokens
 * @param output   output tokens
 * @param thinking thinking tokens (0 when the provider reports none)
 */
@Experimental
final case class AgentTokens private (input: Long, output: Long, thinking: Long) {
  def withInput(input: Long): AgentTokens       = copy(input = input)
  def withOutput(output: Long): AgentTokens     = copy(output = output)
  def withThinking(thinking: Long): AgentTokens = copy(thinking = thinking)
}

@Experimental
object AgentTokens {
  def apply(input: Long = 0L, output: Long = 0L, thinking: Long = 0L): AgentTokens =
    new AgentTokens(input, output, thinking)

  /** The token counts of `usage`. */
  def of(usage: UsageSummary): AgentTokens =
    new AgentTokens(usage.inputTokens, usage.outputTokens, usage.thinkingTokens)
}

/**
 * What an agent target returns for one case, and what the record stores as its output.
 *
 * @param answer    the final answer, when the turn `Completed` (`AgentResult.answer`)
 * @param status    how the turn ended
 * @param toolCalls the run's own calls (depth 0), in the order of its assistant messages: every call the model made,
 *                  whether it ran, failed, or waits for an approval; then each delegated subagent's calls (depth 1 and
 *                  more), in the order they ran. A block removes the turn's messages, so for `Blocked` there are no
 *                  calls of depth 0
 * @param steps     the model turns the run committed in its own thread (its assistant messages), of any agent a handoff
 *                  moved it to; not a delegated subagent's. 0 for `Blocked`
 * @param tokens    the tokens of `AgentResult.runUsage`: the calls the run committed, subagents included
 */
@Experimental
final case class AgentOutcome private (
  answer: Option[String],
  status: OutcomeStatus,
  toolCalls: Vector[CalledTool],
  steps: Int,
  tokens: AgentTokens
) {
  def withAnswer(answer: String): AgentOutcome                   = copy(answer = Some(answer))
  def withAnswer(answer: Option[String]): AgentOutcome           = copy(answer = answer)
  def withStatus(status: OutcomeStatus): AgentOutcome            = copy(status = status)
  def withToolCalls(toolCalls: Vector[CalledTool]): AgentOutcome = copy(toolCalls = toolCalls)
  def withSteps(steps: Int): AgentOutcome                        = copy(steps = steps)
  def withTokens(tokens: AgentTokens): AgentOutcome              = copy(tokens = tokens)
}

@Experimental
object AgentOutcome {

  /** An outcome; the defaults (no tool call, no step, no token) suit a scorer's own tests. */
  def apply(
    answer: Option[String],
    status: OutcomeStatus,
    toolCalls: Vector[CalledTool] = Vector.empty,
    steps: Int = 0,
    tokens: AgentTokens = AgentTokens()
  ): AgentOutcome = new AgentOutcome(answer, status, toolCalls, steps, tokens)

  private[eval] def refuse(why: String): Nothing = throw new upickle.core.Abort(s"not an agent outcome: $why")

  private def write(o: AgentOutcome): ujson.Value = ujson.Obj(
    "answer" -> o.answer.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "status" -> OutcomeStatus.toJson(o.status),
    "toolCalls" -> ujson.Arr.from(o.toolCalls.map { c =>
      ujson.Obj(
        "name"      -> c.name,
        "arguments" -> c.arguments,
        "agent"     -> c.agent,
        "depth"     -> ujson.Num(c.depth.toDouble),
        "succeeded" -> c.succeeded.fold[ujson.Value](ujson.Null)(ujson.Bool(_))
      )
    }),
    "steps" -> ujson.Num(o.steps.toDouble),
    "tokens" -> ujson.Obj(
      "input"    -> ujson.Num(o.tokens.input.toDouble),
      "output"   -> ujson.Num(o.tokens.output.toDouble),
      "thinking" -> ujson.Num(o.tokens.thinking.toDouble)
    )
  )

  private def read(json: ujson.Value): Either[String, AgentOutcome] = {
    def field(o: ujson.Obj, name: String): Either[String, ujson.Value] = o.value.get(name).toRight(s"no '$name'")
    def count(v: ujson.Value, at: String): Either[String, Long] =
      v.numOpt.filter(n => n.isWhole && n >= 0 && n <= 9.007199254740992e15).map(_.toLong).toRight(s"$at: not a count")
    def call(v: ujson.Value): Either[String, CalledTool] = v match {
      case c: ujson.Obj =>
        for {
          name      <- field(c, "name").flatMap(_.strOpt.toRight("toolCalls: a name is not a string"))
          arguments <- field(c, "arguments")
          agent     <- field(c, "agent").flatMap(_.strOpt.toRight("toolCalls: an agent is not a string"))
          depth     <- field(c, "depth").flatMap(count(_, "toolCalls: depth")).filterOrElse(_ <= Int.MaxValue, "depth")
          succeeded <- field(c, "succeeded").flatMap {
            case ujson.Null => Right(None)
            case b          => b.boolOpt.map(Some(_)).toRight("toolCalls: succeeded is not a boolean")
          }
        } yield CalledTool(name, arguments, agent, depth.toInt, succeeded)
      case _ => Left("toolCalls: a call is not an object")
    }
    for {
      o <- json.objOpt.map(ujson.Obj(_)).toRight("not an object")
      answer <- field(o, "answer").flatMap {
        case ujson.Null => Right(None)
        case v          => v.strOpt.map(Some(_)).toRight("answer: not a string")
      }
      status <- field(o, "status").flatMap(OutcomeStatus.fromJson)
      calls  <- field(o, "toolCalls").flatMap(_.arrOpt.toRight("toolCalls: not an array"))
      tools <- calls.foldLeft[Either[String, Vector[CalledTool]]](Right(Vector.empty))((acc, v) =>
        acc.flatMap(cs => call(v).map(cs :+ _))
      )
      steps    <- field(o, "steps").flatMap(count(_, "steps")).filterOrElse(_ <= Int.MaxValue, "steps: too large")
      tokens   <- field(o, "tokens").flatMap(_.objOpt.map(ujson.Obj(_)).toRight("tokens: not an object"))
      input    <- field(tokens, "input").flatMap(count(_, "tokens.input"))
      output   <- field(tokens, "output").flatMap(count(_, "tokens.output"))
      thinking <- field(tokens, "thinking").flatMap(count(_, "tokens.thinking"))
    } yield new AgentOutcome(answer, status, tools, steps.toInt, AgentTokens(input, output, thinking))
  }

  /**
   * The record's encoding: `{"answer", "status", "steps", "tokens": {"input", "output", "thinking"}, "toolCalls":
   * [{"agent", "arguments", "depth", "name", "succeeded"}]}`, `answer` and `succeeded` `null` when there is none, and
   * `status` as [[OutcomeStatus]] writes it. Cost and the per-model split are not here: they are in the record's `cost`.
   */
  given ReadWriter[AgentOutcome] =
    readwriter[ujson.Value].bimap[AgentOutcome](write, json => read(json).fold(refuse, identity))
}
