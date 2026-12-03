package org.llm4s.agent.graph

import org.llm4s.annotation.Experimental
import org.llm4s.agent.delegation.ChildRef
import org.llm4s.error.LLMError
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import upickle.default.ReadWriter

import scala.annotation.unused

/**
 * A handle to a node that consumes `I`, issued by a [[GraphBuilder]].
 *
 * Handles are the only way to route: a node cannot name another by string. `Goto` takes a
 * `NodeRef[Unit]` and `Send` a payload of the target's input type, so a mis-typed route does not
 * compile. A handle from another builder is rejected when the graph compiles, or when a node
 * returns it at run time.
 */
@Experimental
final class NodeRef[I] private[graph] (
  val id: NodeId,
  private[graph] val owner: GraphOwner,
  private[graph] val codec: ReadWriter[I],
  private[graph] val inputVersion: SchemaVersion
):
  override def toString: String = s"NodeRef(${id.value})"

/**
 * A barrier that schedules `target` once every source node has completed a task since its last
 * release. Each source counts once per activation, however many of its tasks complete.
 */
@Experimental
final class StaticJoin private[graph] (
  val id: JoinId,
  val sources: Set[NodeId],
  val target: NodeRef[Unit],
  private[graph] val owner: GraphOwner
):
  override def toString: String = s"StaticJoin(${id.value})"

/**
 * A barrier attached to a fan-out. A [[Route.FanOut]] opens an activation recording the task id
 * of every child it schedules; `target` is scheduled once all of them have completed. An empty
 * fan-out releases immediately.
 */
@Experimental
final class DynamicJoin private[graph] (
  val id: JoinId,
  val target: NodeRef[Unit],
  private[graph] val owner: GraphOwner
):
  override def toString: String = s"DynamicJoin(${id.value})"

/** Identity of the builder that issued a handle; handles compare owners by reference. */
final private[graph] class GraphOwner(val graphId: String)

/**
 * A routing decision returned by a node; scheduled for the next superstep. Its cases are closed: each is exactly its
 * target and what it sends.
 */
@Experimental
enum Route:
  case Goto(target: NodeRef[Unit])
  case Send[I](target: NodeRef[I], payload: I) extends Route

  /** One child task per payload, in order, each counted by the join's activation. */
  case FanOut[I](join: DynamicJoin, target: NodeRef[I], payloads: Vector[I]) extends Route

/**
 * A node's state update and routes. Static edges declared on the builder are additive: they are
 * scheduled before the command's routes. A command with no routes and no outgoing edges ends
 * that branch; the run completes when no branch has work left.
 */
@Experimental
final case class Command private (update: StateUpdate, routes: List[Route]):
  def withUpdate(value: StateUpdate): Command = copy(update = value)
  def withRoutes(value: List[Route]): Command = copy(routes = value)

  def update[A, U](key: StateKey[A, U], value: U): Command = copy(update = update.update(key, value))
  def remove(key: StateKey[?, ?]): Command                 = copy(update = update.remove(key))
  def goto(target: NodeRef[Unit]): Command                 = copy(routes = routes :+ Route.Goto(target))
  def send[I](target: NodeRef[I], payload: I): Command     = copy(routes = routes :+ Route.Send(target, payload))
  def fanOut[I](join: DynamicJoin, target: NodeRef[I], payloads: Vector[I]): Command =
    copy(routes = routes :+ Route.FanOut(join, target, payloads))

@Experimental
object Command:

  def apply(update: StateUpdate, routes: List[Route]): Command =
    new Command(update, routes)

  val empty: Command = Command(StateUpdate.empty, Nil)

/**
 * What a node task produced. Its cases are closed, each exactly what the instruction takes; what a node writes and
 * where it routes grow on [[Command]] and [[StateUpdate]].
 */
@Experimental
enum NodeResult:
  case Continue(command: Command)

  /**
   * Parks this task's work until `question` is answered. `update` commits with the superstep like
   * any other; the run then pauses at the end of the superstep - siblings finish and commit, but
   * no further superstep starts until a resume. The answer schedules `resumeAt` with
   * `Resumed(question, answer)`. That continuation stands in for this task: it fills this task's
   * join arrival, so a barrier this task belongs to stays closed until the continuation completes.
   */
  case Suspend[Q, A](update: StateUpdate, question: Q, resumeAt: ResumeRef[Q, A]) extends NodeResult

  /** Fails the run, leaving its checkpoint `Running`, so `recover` runs this task again. */
  case Fail(error: LLMError)

  /**
   * Ends the run as a finished failure with `error`, which is what a guardrail's Block is. `update`
   * commits with the superstep like any other, together with every sibling's result, and the run's
   * closing checkpoint is [[CheckpointStatus.Failed]]: the thread is usable afterwards and `recover`
   * refuses it. The caller receives `error` itself, not a [[GraphError.NodeFailed]] around it. A
   * blocked task records no pending write, so a process that dies before the closing commit runs
   * the task again.
   */
  case Block(update: StateUpdate, error: LLMError)

@Experimental
object NodeResult:
  def fromResult(result: Result[Command]): NodeResult = result.fold(Fail(_), Continue(_))

/** Where a task's events go; the runtime gives each task its own. */
private[graph] trait NodeEventSink:
  def custom(name: String, version: Int, payload: ujson.Value): Unit
  def progress(name: String, version: Int, payload: ujson.Value): Unit

  /**
   * Forwards a delegated child's event to the task's thread's nested subscribers (design 4.47), live, as `progress`
   * does; a no-op outside a runtime.
   */
  def nested(event: StreamEvent.Nested): Unit = ()

  /**
   * Sends `child`'s live `TaskStarted` (`name`, `version`, `payload`) as `progress` does, and remembers the child as
   * running until its call's `TaskEnded` is handed over or the run releases the thread, for a nested subscriber that
   * attaches meanwhile (design 4.47, #2074).
   */
  def childStarted(@unused child: ChildRef, name: String, version: Int, payload: ujson.Value): Unit =
    progress(name, version, payload)

  /** Drops the custom events buffered so far: the attempt that emitted them failed and is retried. */
  def discardCustom(): Unit

  /**
   * Settles `child`, a child thread of the task's thread that no call will reattach, as `outcome`, fenced by the run's
   * claim (`GraphRuntime.settleUnreachable`, #2098): the run that settled it. Outside a runtime there is no child to
   * settle: `None`.
   */
  def settleChild(
    @unused child: ThreadId,
    @unused outcome: RunOutcome,
    @unused message: String
  ): Result[Option[RunId]] =
    Right(None)

private[graph] object NodeEventSink:
  val none: NodeEventSink = new NodeEventSink:
    def custom(name: String, version: Int, payload: ujson.Value): Unit   = ()
    def progress(name: String, version: Int, payload: ujson.Value): Unit = ()
    def discardCustom(): Unit                                            = ()

/**
 * A node's behaviour. It reads the superstep's committed snapshot - never another task's
 * uncommitted writes - and returns its effects as data.
 */
@Experimental
trait GraphNode[I]:
  def run(input: I, state: ThreadState, context: RunContext): NodeResult

/** A suspended task's question with the answer it was resumed with. */
@Experimental
final case class Resumed[Q, A](question: Q, answer: A)

/**
 * A handle to a node that continues suspended work: it consumes `Resumed[Q, A]`. Issued by
 * [[GraphBuilder.declareResume]]; a node may suspend only to a resume handle. The question and
 * answer codecs belong to the graph - a checkpoint stores the question as JSON and a resume
 * supplies the answer as JSON, and both are decoded here.
 */
@Experimental
final class ResumeRef[Q, A] private[graph] (
  val node: NodeRef[Resumed[Q, A]],
  private[graph] val questionCodec: ReadWriter[Q],
  private[graph] val answerCodec: ReadWriter[A],
  private[graph] val questionVersion: SchemaVersion
):
  /** Encodes an answer for [[CompiledGraph.resume]] or [[GraphRuntime.resume]]. */
  def answer(value: A): ujson.Value = upickle.default.writeJs(value)(using answerCodec)

  override def toString: String = s"ResumeRef(${node.id.value})"

  private[graph] def encodeQuestion(question: Any): VersionedJson =
    VersionedJson(questionVersion.current, upickle.default.writeJs(question.asInstanceOf[Q])(using questionCodec))

  private[graph] def decodeQuestion(json: VersionedJson): Result[Q] =
    questionVersion
      .upgrade(json.version, json.value)
      .flatMap(v => scala.util.Try(upickle.default.read[Q](v)(using questionCodec)).toResult)

  private[graph] def decodeAnswer(json: ujson.Value): Result[A] =
    scala.util.Try(upickle.default.read[A](json)(using answerCodec)).toResult

private[graph] object ResumeRef:
  def resumedCodec[Q, A](using q: ReadWriter[Q], a: ReadWriter[A]): ReadWriter[Resumed[Q, A]] =
    upickle.default
      .readwriter[ujson.Value]
      .bimap[Resumed[Q, A]](
        r =>
          ujson.Obj("question" -> upickle.default.writeJs(r.question), "answer" -> upickle.default.writeJs(r.answer)),
        json => Resumed(upickle.default.read[Q](json("question")), upickle.default.read[A](json("answer")))
      )

/**
 * A parked continuation, as reported by a suspended run. For a task a static breakpoint holds,
 * `breakpoint` is its phase, `resumeNode` is the held task's own node, and `question` is the task's
 * input before it ran, or JSON `null` after; answer it with [[Breakpoint.proceed]], [[Breakpoint.skip]] or
 * (before) [[Breakpoint.edit]].
 */
@Experimental
final case class PendingInterrupt private (
  id: InterruptId,
  resumeNode: NodeId,
  question: ujson.Value,
  breakpoint: Option[BreakpointPhase]
):
  def withId(value: InterruptId): PendingInterrupt                     = copy(id = value)
  def withResumeNode(value: NodeId): PendingInterrupt                  = copy(resumeNode = value)
  def withQuestion(value: ujson.Value): PendingInterrupt               = copy(question = value)
  def withBreakpoint(value: BreakpointPhase): PendingInterrupt         = copy(breakpoint = Some(value))
  def withBreakpoint(value: Option[BreakpointPhase]): PendingInterrupt = copy(breakpoint = value)

@Experimental
object PendingInterrupt:
  def apply(
    id: InterruptId,
    resumeNode: NodeId,
    question: ujson.Value,
    breakpoint: Option[BreakpointPhase] = None
  ): PendingInterrupt =
    new PendingInterrupt(id, resumeNode, question, breakpoint)
