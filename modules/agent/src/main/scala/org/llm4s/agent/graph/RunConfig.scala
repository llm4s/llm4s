package org.llm4s.agent.graph

import org.llm4s.agent.graph.tool.{ ClientTool, ClientTools }
import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.{ Experimental, Stable }
import org.llm4s.agent.delegation.ChildRef
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.llmconnect.model.{ TokenUsage, UsageSummary }
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.FiniteDuration

/**
 * Limits on one run; each `start`, `recover` or `resume` brings its own. Every value is validated
 * on the way in: `apply` and the `with*` setters throw `IllegalArgumentException` for a
 * non-positive one, and [[RunBudgets.of]] returns it as a `ValidationError`.
 *
 * `maxTokens` is the input and output tokens the run may use, counted from the thread's usage when
 * the run was admitted: before each model call - the loop's own and every one a middleware makes
 * through `next` or `ModelContext.accounted` - the run's tokens so far are compared with it, and at
 * or above it the turn ends `TokenLimitReached` without calling the model. A model call in flight is
 * never interrupted, so a run can overshoot the budget by the calls in flight when it is crossed: one, or one per
 * task running in the same superstep (parallel subagents, a middleware's calls beside the model's). A completion without usage is
 * charged an estimate of its whole request and answer. A retrying client (`ReliableClient`) is one
 * call: its failed attempts carry no usage and are not counted, so set `maxTokens` with retries in
 * mind. `None`, the default, sets no token budget. A plain graph's nodes never read it.
 */
@Stable
final case class RunBudgets private (
  maxSupersteps: Int,
  timeout: Option[FiniteDuration],
  maxConcurrency: Int,
  maxTokens: Option[Long]
):
  def withMaxSupersteps(n: Int): RunBudgets              = RunBudgets(n, timeout, maxConcurrency, maxTokens)
  def withTimeout(t: FiniteDuration): RunBudgets         = RunBudgets(maxSupersteps, Some(t), maxConcurrency, maxTokens)
  def withTimeout(t: Option[FiniteDuration]): RunBudgets = RunBudgets(maxSupersteps, t, maxConcurrency, maxTokens)
  def withMaxConcurrency(n: Int): RunBudgets             = RunBudgets(maxSupersteps, timeout, n, maxTokens)
  def withMaxTokens(n: Long): RunBudgets                 = RunBudgets(maxSupersteps, timeout, maxConcurrency, Some(n))
  def withMaxTokens(n: Option[Long]): RunBudgets         = RunBudgets(maxSupersteps, timeout, maxConcurrency, n)

object RunBudgets:
  private def problems(
    maxSupersteps: Int,
    timeout: Option[FiniteDuration],
    maxConcurrency: Int,
    maxTokens: Option[Long]
  ): List[String] =
    List(
      Option.when(maxSupersteps <= 0)(s"maxSupersteps must be positive, was $maxSupersteps"),
      timeout.filter(_.length <= 0).map(t => s"timeout must be positive, was $t"),
      Option.when(maxConcurrency <= 0)(s"maxConcurrency must be positive, was $maxConcurrency"),
      maxTokens.filter(_ <= 0).map(n => s"maxTokens must be positive, was $n")
    ).flatten

  /** Throws `IllegalArgumentException` for a non-positive value; use [[of]] for untrusted input. */
  def apply(
    maxSupersteps: Int = 1000,
    timeout: Option[FiniteDuration] = None,
    maxConcurrency: Int = 16,
    maxTokens: Option[Long] = None
  ): RunBudgets =
    val found = problems(maxSupersteps, timeout, maxConcurrency, maxTokens)
    require(found.isEmpty, found.mkString("; "))
    new RunBudgets(maxSupersteps, timeout, maxConcurrency, maxTokens)

  def of(
    maxSupersteps: Int = 1000,
    timeout: Option[FiniteDuration] = None,
    maxConcurrency: Int = 16,
    maxTokens: Option[Long] = None
  ): Result[RunBudgets] =
    problems(maxSupersteps, timeout, maxConcurrency, maxTokens) match
      case Nil   => Right(new RunBudgets(maxSupersteps, timeout, maxConcurrency, maxTokens))
      case found => Left(ValidationError("budgets", found))

  val default: RunBudgets = apply()

/**
 * The identity and limits of one run. `RunConfig()` is evaluated per call, so each gets a fresh
 * [[RunId]]. The tenant is part of the thread's identity: it is recorded on every checkpoint, and
 * admission refuses a run whose `tenantId` differs from the latest checkpoint's
 * ([[GraphError.TenantMismatch]]; `None` and `Some` differ). The principal is recorded on the run's
 * `RunStarted`, `RunRecovered` and `RunResumed` events and is never checked.
 *
 * `metadata`, when not empty, is the thread's [[ThreadMetadata]] (design 4.52): a top-level `start` sets it in its
 * claim commit, replacing what the thread had, and refuses metadata that breaks its limits with a `ValidationError`
 * before it claims anything. `recover`, `resume` and a child thread's run leave it as it is; change it with
 * [[GraphRuntime.updateMetadata]].
 *
 * `interruptBefore` and `interruptAfter` are the run's static breakpoints ([[BreakpointPhase]]): a
 * task of a node in `interruptBefore` is held before it runs, and one of a node in `interruptAfter`
 * after it ran, each as an interrupt of its own that [[GraphRuntime.resume]] answers with a
 * [[Breakpoint]] answer. They belong to the run, like its budgets: a resume or recover brings its
 * own, and a continuation already past a breakpoint is not held by it again. Admission refuses a
 * node the graph does not have with a `ValidationError`.
 */
@Stable
final case class RunConfig private (
  runId: RunId,
  tenantId: Option[TenantId],
  principal: Option[Principal],
  budgets: RunBudgets,
  metadata: Map[String, String],
  interruptBefore: Set[NodeId],
  interruptAfter: Set[NodeId],
  retention: Option[RetentionPolicy],
  childRetention: Int,
  traceContext: Option[TraceContext]
):
  def withRunId(id: RunId): RunConfig                 = copy(runId = id)
  def withTenantId(t: TenantId): RunConfig            = copy(tenantId = Some(t))
  def withTenantId(t: Option[TenantId]): RunConfig    = copy(tenantId = t)
  def withPrincipal(p: Principal): RunConfig          = copy(principal = Some(p))
  def withPrincipal(p: Option[Principal]): RunConfig  = copy(principal = p)
  def withBudgets(b: RunBudgets): RunConfig           = copy(budgets = b)
  def withMetadata(m: Map[String, String]): RunConfig = copy(metadata = m)

  /** Holds every task of these nodes before it runs, replacing the nodes set before. */
  @Experimental
  def withInterruptBefore(nodes: Set[NodeId]): RunConfig = copy(interruptBefore = nodes)

  /** Holds every task of these nodes after it ran, replacing the nodes set before. */
  @Experimental
  def withInterruptAfter(nodes: Set[NodeId]): RunConfig = copy(interruptAfter = nodes)

  /**
   * Prunes the thread to `policy` ([[Checkpointer.prune]]) as the run is admitted: once the store has granted its claim
   * and before the run commits anything, so a run refused at admission - a blank query, a busy thread, a pending
   * interrupt, another tenant's thread - leaves the thread unchanged, nothing else writes to the thread while it prunes,
   * and nothing of the run exists yet to be pruned, by any limit, so its own replay is whole. Pruning never removes the
   * latest checkpoint or its pending writes, so what the run continues from is unchanged; earlier runs' checkpoints and
   * events beyond the policy are removed, raising the replay floor for their handles. `RetentionPolicy.keepAll`
   * removes nothing and is skipped. A prune that fails is logged at WARN and the run goes on: retention is
   * housekeeping.
   *
   * A child thread's run (design 4.42) is the exception: its admission prunes only after the claim commit, which stores
   * the usage folded from the earlier attempts' terminal events, and before the run is launched. A run refused at
   * admission, or whose claim commit fails, still leaves the thread unchanged; but the claim's own checkpoint and event
   * exist by then and count against the limits (`maxEvents` is at least 1 on a child), and `maxAge` may remove that
   * event, raising the replay floor above the run's start.
   */
  def withRetention(policy: RetentionPolicy): RunConfig = copy(retention = Some(policy))

  /** [[withRetention]], or no pruning for `None`. */
  def withRetention(policy: Option[RetentionPolicy]): RunConfig = copy(retention = policy)

  /**
   * How many settled (`Completed` or `Failed`) child threads of the run's thread to keep (design 4.41, default
   * [[RunConfig.DefaultChildRetention]]): once the run's terminal checkpoint commits, and at a later `start` on the
   * settled thread, older settled children are deleted, each with everything below it. At that `start` a child an
   * earlier run left `Running` or `Suspended` can never be reattached, so it is first settled
   * `RunOutcome.Failed("abandoned", ...)` and then counts; otherwise one is never deleted, and nothing is at
   * `recover` or `resume`. Throws `IllegalArgumentException` below 0.
   */
  @Experimental
  def withChildRetention(n: Int): RunConfig =
    require(n >= 0, s"childRetention must not be negative, was $n")
    copy(childRetention = n)

  /**
   * The trace context this run continues (design 4.58): the run's span takes it as its remote parent, so the run is
   * in that context's trace - a submitter's request, a queue entry's recorded context, the original run's context for
   * a recovery on another machine. `None`, the default, starts a trace of the run's own, derived from its [[RunId]]. A
   * delegated child's run is given the context its origin recorded ([[RunOrigin.trace]]), whatever is set here.
   * Tracing reads it; nothing else in the run does.
   */
  def withTraceContext(c: TraceContext): RunConfig         = copy(traceContext = Some(c))
  def withTraceContext(c: Option[TraceContext]): RunConfig = copy(traceContext = c)

object RunConfig:
  def apply(
    runId: RunId = RunId.random(),
    tenantId: Option[TenantId] = None,
    principal: Option[Principal] = None,
    budgets: RunBudgets = RunBudgets.default,
    metadata: Map[String, String] = Map.empty,
    interruptBefore: Set[NodeId] = Set.empty,
    interruptAfter: Set[NodeId] = Set.empty,
    retention: Option[RetentionPolicy] = None,
    childRetention: Int = DefaultChildRetention,
    traceContext: Option[TraceContext] = None
  ): RunConfig =
    require(childRetention >= 0, s"childRetention must not be negative, was $childRetention")
    new RunConfig(
      runId,
      tenantId,
      principal,
      budgets,
      metadata,
      interruptBefore,
      interruptAfter,
      retention,
      childRetention,
      traceContext
    )

  /** Settled child threads a thread keeps unless its run says otherwise ([[RunConfig.withChildRetention]]). */
  val DefaultChildRetention: Int = 64

/**
 * Where a task runs. `checkpointId` is the checkpoint whose frontier it belongs to; `""` outside a
 * [[GraphRuntime]]. `fencingToken` is the token of the run's claim on the thread ([[RunClaim]]),
 * `None` outside a runtime: a node that writes to an external system able to fence can pass it on,
 * so that system too refuses a run that has lost its claim.
 */
@Experimental
final case class RunPosition private (
  threadId: ThreadId,
  runId: RunId,
  checkpointId: String,
  taskId: TaskId,
  nodeId: NodeId,
  superstep: Int,
  fencingToken: Option[FencingToken]
):
  def withThreadId(t: ThreadId): RunPosition                 = copy(threadId = t)
  def withRunId(r: RunId): RunPosition                       = copy(runId = r)
  def withCheckpointId(c: String): RunPosition               = copy(checkpointId = c)
  def withTaskId(t: TaskId): RunPosition                     = copy(taskId = t)
  def withNodeId(n: NodeId): RunPosition                     = copy(nodeId = n)
  def withSuperstep(s: Int): RunPosition                     = copy(superstep = s)
  def withFencingToken(t: FencingToken): RunPosition         = copy(fencingToken = Some(t))
  def withFencingToken(t: Option[FencingToken]): RunPosition = copy(fencingToken = t)

@Experimental
object RunPosition:
  def apply(
    threadId: ThreadId,
    runId: RunId,
    checkpointId: String,
    taskId: TaskId,
    nodeId: NodeId,
    superstep: Int,
    fencingToken: Option[FencingToken] = None
  ): RunPosition = new RunPosition(threadId, runId, checkpointId, taskId, nodeId, superstep, fencingToken)

@Experimental
object RunContext:

  /**
   * A context on `threadId` outside any runtime, for code that calls a harness target directly
   * (`llm4s-agent-testkit`'s `LongTermStoreContract`): its effect records are kept in memory, it carries no
   * claim (so a [[ReplayGuard]] passes the target token `0`), and its events go nowhere.
   */
  private[agent] def outsideRuntime(threadId: ThreadId, config: RunConfig = RunConfig()): RunContext =
    new RunContext(
      config,
      RunPosition(threadId, config.runId, "", TaskId("task"), NodeId("node"), 0),
      NodeEventSink.none
    )

/**
 * What a running task knows: the run's [[RunConfig]], its own [[RunPosition]], and its event channels.
 *
 * `emit` records a durable custom event: it is committed with this task's result, given a
 * per-thread sequence number in that commit, delivered only after the commit and replayed to
 * later subscribers. It is discarded if the task fails. `progress` is live-only, for token deltas
 * and similar high-volume progress, and carries a name and version like `emit`: delivered at once to current subscribers, never persisted or
 * replayed. Outside a [[GraphRuntime]] both are no-ops.
 */
@Experimental
final class RunContext private[graph] (
  val config: RunConfig,
  val position: RunPosition,
  sink: NodeEventSink,
  /**
   * Answers to middleware questions, by asking middleware id, as (question, answer) JSON: set when a
   * hook runs again after its questions were answered; see `AgentMiddleware.Asking`.
   */
  private[agent] val answers: Map[String, (ujson.Value, ujson.Value)] = Map.empty,
  /** The model usage this task's hooks and model calls recorded; see `ModelContext`. */
  private[agent] val usage: TaskUsage = new TaskUsage,
  /** Where this task's [[ReplayGuard]]s keep effect records: the thread's store in a runtime, memory outside one. */
  private[graph] val journal: EffectJournal = EffectJournal.local(),
  /** The task effect records belong to: the task a continuation stands in for, else this one (design §4.24). */
  owner: Option[(TaskId, String)] = None,
  /** A resume continuation's identity, kept with its task ([[CompiledGraph.resumeDigest]]). */
  private[agent] val resumeDigest: Option[String] = None,
  /**
   * When the run's `RunBudgets.timeout` expires, by the clock of the [[GraphRuntime]] running it: fixed as the run
   * is admitted, so each `start`, `recover` and `resume` has its own. `None` for a run without a timeout, and
   * outside a runtime, which enforces no timeout. A task that starts work of its own bounded in time (a child run)
   * ends it no later than this.
   */
  val deadline: Option[Instant] = None,
  /** The thread's state as the run was admitted: what the run's own usage is counted from. `None` outside a runtime. */
  private[agent] val admitted: Option[ThreadState] = None,
  /**
   * The model calls the current agent turn may still make, for a tool call of an agent's tool loop: the active
   * agent's step limit less the model calls the turn has made at the task's snapshot (design 4.45). It can be zero or
   * less when the call came from the turn's last allowed step, or after a handoff to an agent with a lower limit.
   * A delegated task caps its child's steps by it. `None` in any other task.
   */
  val remainingSteps: Option[Int] = None,
  /** Whether a stop of the run has been recorded (#3253): read by [[isCancelled]] beside the interrupt flag. */
  stopped: () => Boolean = () => false,
  /** The client tools the run offers (RFC 0017): the request's own, so none for a delegated child, and never stored. */
  private[agent] val clientTools: ClientTools = ClientTools.none
):
  /** This context with `next` as the answers its hooks see, recording usage in the same task's accumulator. */
  private[agent] def withAnswers(next: Map[String, (ujson.Value, ujson.Value)]): RunContext =
    new RunContext(
      config,
      position,
      sink,
      next,
      usage,
      journal,
      owner,
      resumeDigest,
      deadline,
      admitted,
      remainingSteps,
      stopped,
      clientTools
    )

  /** This context with `steps` as its [[remainingSteps]], recording usage in the same task's accumulator. */
  private[agent] def withRemainingSteps(steps: Option[Int]): RunContext =
    new RunContext(
      config,
      position,
      sink,
      answers,
      usage,
      journal,
      owner,
      resumeDigest,
      deadline,
      admitted,
      steps,
      stopped,
      clientTools
    )

  /** This context knowing `tool` too, recording usage in the same task's accumulator: to take an answer to its call. */
  private[agent] def withClientTool(tool: ClientTool): RunContext =
    new RunContext(
      config,
      position,
      sink,
      answers,
      usage,
      journal,
      owner,
      resumeDigest,
      deadline,
      admitted,
      remainingSteps,
      stopped,
      clientTools.including(tool)
    )

  /**
   * An object unique to this run incarnation: the same for every task of one run of a runtime (or one execution of a
   * graph outside one), and never for two runs - though two runtimes over different stores can issue one thread the
   * same run id and fencing token. Compared by reference; a cache of something read once per run keys on it.
   */
  private[agent] def incarnation: AnyRef = journal

  /** The task this task's effect records belong to ([[Commit.releasesEffect]]). */
  private[graph] def effectOwner: TaskId = owner.fold(position.taskId)(_._1)

  /** The lineage of the task this task's effect records belong to (design §4.24). */
  private[graph] def effectLineage: String = owner.fold("")(_._2)

  /**
   * This task's key: the SHA-256 of the thread and the id of the logical task (design §4.24) - for a
   * continuation, the task it stands in for, so a hook that runs again after an answer, an approval or a
   * breakpoint keeps its key. It is the same in every run of the task: a retry, `recover`, `recover`
   * after `updateState`, and a resumed continuation. The base of a hook's [[effectKey]]s, and the key a
   * hook gives an external system. It identifies the task among the thread's live tasks, not for all
   * time: after `deleteThread`, or work after the last durable checkpoint planned again under
   * `Async`/`OnExit`, a task id can name new work.
   */
  lazy val taskKey: IdempotencyKey = IdempotencyKeys.ofTask(position.threadId, effectOwner, effectLineage)

  /**
   * The key of one external effect of this task - `operation`, such as `memory.record`, on what
   * `discriminator` names - for [[ReplayGuard]]. A tool uses `ToolContext.effectKey`, whose base is its
   * call's [[org.llm4s.toolapi.IdempotencyKey]]. Give each effect of a task its own operation or discriminator, and pass
   * a set (memory ids) sorted.
   */
  def effectKey(operation: String, discriminator: String*): EffectKey =
    EffectKey.derive(position.threadId, taskKey, operation, discriminator)

  /** The key of an effect under `base`, by this task's thread. */
  private[graph] def effectKeyUnder(base: IdempotencyKey, operation: String, discriminator: Seq[String]): EffectKey =
    EffectKey.derive(position.threadId, base, operation, discriminator)

  /** Records a durable custom event; `payload` is snapshotted at the call, so the node may reuse it. */
  def emit(name: String, version: Int, payload: ujson.Value): Unit = sink.custom(name, version, payload)

  /**
   * Offers live progress named `name`, version `version`; `payload` is snapshotted at the call. A no-op once the
   * task's run has ended - released the thread, or lost its claim - so a node that keeps its context, or a thread of
   * its own, past its run sends nothing into a later run's subscriptions (#1737).
   */
  def progress(name: String, version: Int, payload: ujson.Value): Unit = sink.progress(name, version, payload)

  /** Forwards a delegated child's event to this task's thread's nested subscribers (design 4.47). */
  private[agent] def nested(event: StreamEvent.Nested): Unit = sink.nested(event)

  /**
   * Sends `child`'s live `TaskStarted` (`name`, `version`, `payload`), as [[progress]] does, and remembers the child as
   * running until its call's `TaskEnded` is handed over or the run releases the thread: a nested subscriber attaching
   * meanwhile gets it and a gap (design 4.47, #2074).
   */
  private[agent] def childStarted(child: ChildRef, name: String, version: Int, payload: ujson.Value): Unit =
    sink.childStarted(child, name, version, payload)

  /**
   * Settles `child`, a child thread of this task's thread that no call will reattach, as `outcome`, under its own
   * claim and fenced by the run's (#2098): the run that settled it, `None` for a child with no checkpoint and outside a
   * runtime. A busy child is `GraphError.ThreadBusy`.
   */
  private[agent] def settleChild(child: ThreadId, outcome: RunOutcome, message: String): Result[Option[RunId]] =
    sink.settleChild(child, outcome, message)

  /**
   * Whether the task is to stop: its thread's interrupt flag, read without clearing it, or a stop of the run recorded
   * by its runtime (#3253) - so a node or library that swallowed the interrupt still sees the cancel.
   */
  def isCancelled: Boolean = Thread.currentThread().isInterrupted || stopped()

  /**
   * The run's own span (design 4.58, #2950), as its tracing names it: from the run's incarnation - its thread, run id
   * and claim - under the trace it continues. `None` outside a runtime, where a task holds no claim.
   */
  private[agent] def runSpan: Option[org.llm4s.trace.TraceContext] =
    position.fencingToken.map(token =>
      org.llm4s.agent.AgentTraceSpans.run(position.threadId, position.runId, Some(token), config.traceContext)
    )

  /** Forgets the durable events a failed attempt emitted, before the node is run again. */
  private[graph] def discardAttempt(): Unit = sink.discardCustom()

/**
 * The model usage one task recorded, from every thread the task runs hooks on. A task that commits adds it to its
 * own update; the runtime puts a failed task's on the run's `RunFailed` (design §4.22).
 */
final private[agent] class TaskUsage:
  private val recorded = new AtomicReference(UsageSummary())

  /** Child runs' roll-ups (design 4.42): committed with the task, never lost usage, since each child keeps its own. */
  private val delegated = new AtomicReference(UsageSummary())

  def add(model: ModelName, usage: TokenUsage, cost: Option[BigDecimal]): Unit =
    recorded.updateAndGet(_.add(model, usage, cost)): Unit

  /** Adds usage counted before this task ran: an admission stage's own model calls (#2854). */
  def addAll(other: UsageSummary): Unit = recorded.updateAndGet(_.merge(other)): Unit

  /** Whether the task made an agent's model step: its own model call, not a hook's (design 4.45). */
  private val stepped = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Marks the task as an agent's model step, which a failed task reports as a lost step. */
  def step(): Unit = stepped.set(true)

  /** The agent model steps a failed task loses: one for a model step that called the model, else none. */
  def lostSteps: Long = if stepped.get then 1L else 0L

  /** Whether an accounted call was refused at the run's token budget (#2084): the model step then ends the turn. */
  private val refusedAtLimit = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Marks the task as having refused a model call at `RunBudgets.maxTokens`. */
  def refuse(): Unit = refusedAtLimit.set(true)

  /** Whether the task refused a model call at `RunBudgets.maxTokens`. */
  def refused: Boolean = refusedAtLimit.get

  /** Serializes the task's model calls under a token budget, so each is admitted against every earlier one's usage. */
  private val calls = new java.util.concurrent.locks.ReentrantLock(true)

  /**
   * `body` - a model call's admission, the call and its recording - run while no other model call of the task runs
   * (#2084). An interrupt while waiting is `Left(CancelledError)`, with the flag restored.
   */
  def serialized[A](body: => Result[A]): Result[A] =
    CancelledError.catchInterrupt(calls.lockInterruptibly()) match
      case Left(_) =>
        Thread.currentThread().interrupt()
        Left(CancelledError("model"))
      case Right(_) =>
        given scala.util.Using.Releasable[java.util.concurrent.locks.ReentrantLock] = _.unlock()
        scala.util.Using.resource(calls)(_ => body)

  /**
   * Adds a child run's roll-up (design 4.42). It commits with the task's result, as the rest does; a task that fails
   * drops it rather than reporting it as the run's lost usage, because the child thread keeps that usage itself and the
   * call's replay, which reattaches the child, adds it then.
   */
  def merge(other: UsageSummary, child: ThreadId): Unit =
    // once per child per task: a wrapper may run the call - and so reattach the child - more than once
    if !children.getAndUpdate(_ + child.value).contains(child.value) then delegated.updateAndGet(_.merge(other)): Unit

  /** The child threads whose roll-ups [[merge]] added. */
  private val children = new AtomicReference(Set.empty[String])

  /** The child threads whose roll-ups this task's result commits. */
  def countedChildren: Set[String] = children.get

  private val background         = new AtomicReference(UsageSummary())
  private val backgroundChildren = new AtomicReference(Set.empty[String])
  private val startedBackground  = new AtomicReference(Set.empty[String])

  /** Adds a terminal background child's roll-up once per task. Returns whether this call newly added it. */
  def mergeBackground(other: UsageSummary, child: ThreadId): Boolean =
    val fresh = !backgroundChildren.getAndUpdate(_ + child.value).contains(child.value)
    if fresh then background.updateAndGet(_.merge(other)): Unit
    fresh

  /** BackgroundTaskStarted is emitted at most once per child in a task, even through repeating wrappers. */
  def backgroundStarted(child: ThreadId): Boolean =
    !startedBackground.getAndUpdate(_ + child.value).contains(child.value)

  /** Usage counted by the run token budget: own model calls and synchronous children only. */
  def budgetSummary: UsageSummary = recorded.get.merge(delegated.get)

  /** The part of the committed usage excluded from this run's token budget. */
  def backgroundTokens: Long =
    val collected = background.get
    collected.inputTokens + collected.outputTokens

  /** Everything the task's result commits, including background collection. */
  def summary: UsageSummary = budgetSummary.merge(background.get)

  def isEmpty: Boolean =
    recorded.get.requestCount == 0 && delegated.get.requestCount == 0 && background.get.requestCount == 0

  /** What a failed task loses: its own model calls only ([[merge]]). */
  def lost: UsageSummary = recorded.get

  def lostIsEmpty: Boolean = recorded.get.requestCount == 0
