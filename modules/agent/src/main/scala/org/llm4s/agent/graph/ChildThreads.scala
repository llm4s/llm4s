package org.llm4s.agent.graph

import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.middleware.GuardrailBlocked
import org.llm4s.annotation.Experimental
import org.llm4s.error.LLMError
import org.llm4s.trace.TraceContext
import upickle.default.ReadWriter

import java.time.Instant

/**
 * Where a child thread came from (design 4.41): the thread whose run started it (`parent`), the tool call of that run
 * that started it (`call`, the call's [[org.llm4s.toolapi.IdempotencyKey]]), the agent it runs (`agent`), when it was first admitted
 * (`startedAt`, by the runtime's clock: [[GraphRuntime.startChild]] stamps it, whatever the caller passed), and how
 * deep it is: `1` for a child of a top-level thread, one more for each level below.
 *
 * A thread is a child thread exactly when its latest checkpoint records an origin ([[Checkpoint.origin]]), never
 * because of its id's shape. The origin is written with the child's first checkpoint and copied onto every later one,
 * as the tenant is.
 *
 * `trace` is the trace context of the parent's tool call that started the child (design 4.58): every run of the child
 * - its first, and each recovery or resume, on whichever machine - takes it as its span's parent, so the child stays
 * in the trace of the run that started it. `None` on a child first admitted before it existed, whose runs continue the
 * context of the call that drives them. A child thread is driven only through its parent's run: `start`, `recover`, `resume`, `fork`,
 * `updateState` and `deleteThread` on it are refused with [[GraphError.ChildThread]].
 *
 * `background` is the agent whose call started the child in the background (#2452): `None` for a child its call waits
 * for (a `task` call). A background child may outlive the parent's run that started it, so it is registered under the
 * parent's claim and then driven without it ([[GraphRuntime.registerChild]]), and child retention neither settles it
 * as abandoned nor prunes it. Written from checkpoint format 10; a checkpoint written before reads with `None`.
 */
@Experimental
final case class RunOrigin private (
  parent: ThreadId,
  call: IdempotencyKey,
  agent: AgentId,
  startedAt: Instant,
  depth: Int,
  trace: Option[TraceContext] = None,
  background: Option[AgentId] = None
):
  def withParent(p: ThreadId): RunOrigin            = copy(parent = p)
  def withCall(c: IdempotencyKey): RunOrigin        = copy(call = c)
  def withAgent(a: AgentId): RunOrigin              = copy(agent = a)
  def withStartedAt(at: Instant): RunOrigin         = copy(startedAt = at)
  def withDepth(d: Int): RunOrigin                  = RunOrigin(parent, call, agent, startedAt, d, trace, background)
  def withTrace(t: TraceContext): RunOrigin         = copy(trace = Some(t))
  def withTrace(t: Option[TraceContext]): RunOrigin = copy(trace = t)
  def withBackground(a: AgentId): RunOrigin         = copy(background = Some(a))
  def withBackground(a: Option[AgentId]): RunOrigin = copy(background = a)

  /** Whether the child was started in the background ([[background]] is set). */
  def isBackground: Boolean = background.isDefined

@Experimental
object RunOrigin:

  /** Throws `IllegalArgumentException` for a `depth` below 1: a child is at least one level below its parent. */
  def apply(
    parent: ThreadId,
    call: IdempotencyKey,
    agent: AgentId,
    startedAt: Instant,
    depth: Int = 1,
    trace: Option[TraceContext] = None,
    background: Option[AgentId] = None
  ): RunOrigin =
    require(depth >= 1, s"depth must be at least 1, was $depth")
    new RunOrigin(parent, call, agent, startedAt, depth, trace, background)

  /** The `apply` before `background` (#2452): a child its call waits for. */
  def apply(
    parent: ThreadId,
    call: IdempotencyKey,
    agent: AgentId,
    startedAt: Instant,
    depth: Int,
    trace: Option[TraceContext]
  ): RunOrigin = apply(parent, call, agent, startedAt, depth, trace, None)

  private given ReadWriter[Instant] = upickle.default.readwriter[String].bimap(_.toString, Instant.parse)

  given ReadWriter[RunOrigin] = upickle.default.macroRW

/**
 * One direct child of a thread, as [[Checkpointer.children]] lists it: its id, its [[RunOrigin]], and its latest
 * checkpoint's status, id and creation time.
 */
@Experimental
final case class ChildThread private (
  threadId: ThreadId,
  origin: RunOrigin,
  status: CheckpointStatus,
  latest: String,
  updatedAt: Instant
):
  def withThreadId(value: ThreadId): ChildThread       = copy(threadId = value)
  def withOrigin(value: RunOrigin): ChildThread        = copy(origin = value)
  def withStatus(value: CheckpointStatus): ChildThread = copy(status = value)
  def withLatest(value: String): ChildThread           = copy(latest = value)
  def withUpdatedAt(value: Instant): ChildThread       = copy(updatedAt = value)

@Experimental
object ChildThread:

  def apply(
    threadId: ThreadId,
    origin: RunOrigin,
    status: CheckpointStatus,
    latest: String,
    updatedAt: Instant
  ): ChildThread =
    new ChildThread(threadId, origin, status, latest, updatedAt)

  private given ReadWriter[Instant] = upickle.default.readwriter[String].bimap(_.toString, Instant.parse)

  given ReadWriter[ChildThread] = upickle.default.macroRW

  /** The child `checkpoint` describes, if it is a child thread's: `None` for a top-level thread's checkpoint. */
  def of(checkpoint: Checkpoint): Option[ChildThread] =
    checkpoint.origin.map(origin =>
      ChildThread(ThreadId(checkpoint.threadId), origin, checkpoint.status, checkpoint.id, checkpoint.createdAt)
    )

/**
 * How a run settled, recorded on the terminal (`Completed` or `Failed`) checkpoint that closed it
 * ([[Checkpoint.outcome]]), so a settled run's result can be rebuilt from the thread alone, after a restart as well
 * as live (design 4.41). A later run's first checkpoint carries none.
 *
 * The answer itself is in the thread's state, so `Answered` carries none. A graph that is not an agent turn records
 * `Answered` when it completes and `Failed` when a node blocks it; any graph records `Blocked` for a
 * `GuardrailBlocked` Block and `OutputInvalid` for a `GraphError.OutputInvalid` one.
 *
 * An outcome is stored, so it holds no text a guardrail refused (#2853): `Blocked` names the guardrail and never
 * its reason. `OutputInvalid` and `Failed` do hold error text, which
 * [[org.llm4s.agent.encryption.EncryptingCheckpointer EncryptingCheckpointer]] seals.
 */
@Experimental
enum RunOutcome derives ReadWriter:

  /** The run completed with an answer, which is in the thread's state. */
  case Answered

  /** An agent turn reached its step limit (`AgentBuilder.withMaxSteps`). */
  case StepLimitReached

  /** An agent turn reached its run's token budget (`RunBudgets.maxTokens`). */
  case TokenLimitReached

  /** An agent turn's answer, which is in the thread's state, was cut off at the model's output limit. */
  case Truncated

  /**
   * A guardrail blocked the run: its name. The reason it gave is not stored (#2853) - a reason may quote the text
   * the guardrail refused - so it is on the result of the run that was blocked and nowhere else: a status rebuilt
   * from this outcome has none.
   */
  case Blocked(guardrail: String)

  /**
   * The agent's typed answer failed its output schema twice (`GraphError.OutputInvalid`): every problem it was
   * reported with, which the error's message abbreviates.
   */
  case OutputInvalid(errors: Vector[String])

  /** The run settled as a failure: the error's kind (its class's simple name) and message. */
  case Failed(kind: String, message: String)

@Experimental
object RunOutcome:

  /** The outcome of a run a node blocked with `error` ([[NodeResult.Block]]). */
  private[agent] def blocked(error: LLMError): RunOutcome = error match
    case guardrail: GuardrailBlocked       => Blocked(guardrail.guardrail)
    case invalid: GraphError.OutputInvalid => OutputInvalid(invalid.errors)
    case other                             => failed(other)

  /** The outcome of a run that settled as the failure `error`. */
  private[agent] def failed(error: LLMError): RunOutcome = Failed(error.getClass.getSimpleName, error.message)
