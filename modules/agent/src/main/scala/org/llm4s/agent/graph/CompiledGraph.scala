package org.llm4s.agent.graph

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ValidationError }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.util.concurrent.TimeUnit
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/**
 * An immutable, validated graph, run in supersteps.
 *
 * Each superstep runs every ready task against the same committed [[ThreadState]], then commits
 * their updates and schedules the next frontier together:
 *
 *  1. Tasks run in frontier order (possibly concurrently); none sees another's writes.
 *  1. If any task fails, the superstep commits nothing and the run fails with the first failure
 *     in frontier order.
 *  1. Each command is checked: every update is to a key in the node's declared write set, every
 *     route targets a node and join of this graph, and a task fans out to a join at most once.
 *  1. Updates apply task by task in frontier order, and in emission order within a task.
 *  1. The next frontier is, for each task in order, its static edges (declaration order) then
 *     its routes (route order, fan-out payloads in item order); then the targets of joins this
 *     commit released - static joins in declaration order, then dynamic activations in the order
 *     they opened.
 *
 * A task that returns [[NodeResult.Suspend]] parks a continuation; its update commits with the
 * superstep, and the run pauses after that superstep ([[RunResult.Suspended]]). A continuation
 * stands in for the suspended task: when it completes it makes that task's join arrivals. The
 * suspended task itself makes no arrival and fires none of its node's static edges.
 *
 * A run's static breakpoints ([[RunConfig.interruptBefore]], [[RunConfig.interruptAfter]]) park a
 * task the same way: before its node runs, it is parked instead of run; after it ran, its update
 * commits and its routes, static edges and join arrivals wait in its continuation. Either way the run
 * pauses after the superstep, and the task's interrupt is answered with a [[Breakpoint]] answer:
 * proceed, skip, or (held before) edit its input.
 *
 * When the frontier is empty the run completes - unless a join is still waiting. A join waiting
 * only for arrivals that parked continuations can make keeps the run suspended; a join waiting for
 * an arrival nothing can make fails the run with [[GraphError.UnsatisfiedJoin]].
 */
@Experimental
final class CompiledGraph[I, O] private[graph] (
  val id: String,
  val version: String,
  val shape: GraphShape,
  legacy: LegacyFingerprint,
  owner: GraphOwner,
  entry: NodeRef[I],
  nodes: Map[NodeId, NodeDef[?]],
  edges: Map[NodeId, Vector[NodeId]],
  staticJoins: Vector[StaticJoin],
  dynamicJoins: Map[JoinId, DynamicJoin],
  resumes: Map[NodeId, ResumeRef[?, ?]],
  keys: Map[StateKeyId, StateKey[?, ?]],
  output: ThreadState => Result[O],
  executorOverride: Option[TaskExecutor],
  sleeper: FiniteDuration => Unit = CompiledGraph.sleepThread,
  ticker: () => Long = () => System.nanoTime(),
  settles: O => RunOutcome = (_: O) => RunOutcome.Answered,
  proceedOnly: Boolean = false
):

  /**
   * The structural fingerprint a snapshot records: the hex SHA-256 of the graph's id, version, entry, nodes, edges,
   * joins, resume nodes and keys. A snapshot written before snapshots recorded a [[shape]] is matched by it.
   */
  val fingerprint: String = legacy.value

  /** One result cache per node that declared a [[CachePolicy]]; process-local and never checkpointed. */
  private val caches: Map[NodeId, NodeCache] =
    nodes.collect { case (nodeId, node) if node.cache.isDefined => nodeId -> new NodeCache(node.cache.get, ticker) }

  /** An execution with only the entry task ready, before any superstep has run. */
  def start(input: I): Execution = startAt(0, ThreadState.empty(keys), input)

  /**
   * Runs one superstep, or finishes or suspends the run if `execution` cannot advance. The superstep
   * runs at most `config.budgets.maxConcurrency` tasks at a time. No superstep limit is checked:
   * a caller driving `step` owns its loop. Outside a [[GraphRuntime]], `emit` and `progress` are
   * no-ops and each task's `checkpointId` is `""`. `config`'s breakpoints hold tasks as in a runtime; one
   * on a node this graph does not have fails the step with a `ValidationError`.
   */
  def step(threadId: ThreadId, execution: Execution, config: RunConfig): Step[O] =
    if execution.owner ne owner then Step.Done(RunResult.Failed(execution.state, GraphError.ForeignExecution(id)))
    else if execution.paused then Step.Done(suspended(execution))
    else if execution.isQuiescent then Step.Done(complete(execution))
    else
      CancelledError.catchInterrupt(checkBreakpoints(config).flatMap(_ => superstep(threadId, execution, config))) match
        case Left(_)                        => Step.Done(cancelled(execution))
        case Right(Left(_: CancelledError)) => Step.Done(cancelled(execution))
        case Right(Left(error))             => Step.Done(RunResult.Failed(execution.state, error))
        case Right(Right((next, None)))     => Step.Next(next)
        // a blocked task ends the run once the superstep is committed: the state keeps its update
        case Right(Right((next, Some(error)))) => Step.Done(RunResult.Failed(next.state, error))

  /** A run cancelled during a superstep: nothing from it commits, and the interrupt flag is set. */
  private def cancelled(execution: Execution): RunResult[O] =
    Thread.currentThread().interrupt()
    RunResult.Failed(execution.state, GraphError.Cancelled(None, None))

  /**
   * Answers some of `execution`'s parked continuations. Each answer is decoded with its resume
   * node's answer codec; each answered continuation is scheduled after the ready frontier, in the
   * order it was parked, with its suspended task's join slot. Unanswered continuations stay
   * parked. A task a breakpoint holds takes a [[Breakpoint]] answer: [[Breakpoint.proceed]] continues
   * it (held before it ran, its continuation runs it; held after, its continuation makes its routes and
   * arrivals); [[Breakpoint.skip]] continues it with no routes and without running its node, so only
   * its static edges and arrivals are made; [[Breakpoint.edit]] runs a task held before with another
   * input. Fails without changing anything if `answers` is empty, names an interrupt that is not
   * parked, or holds an answer that does not decode, a breakpoint answer that is not one of these, an
   * edit of a task held after it ran, or an edited input that does not decode for the held node.
   */
  def resume(execution: Execution, answers: Map[InterruptId, ujson.Value]): Result[Execution] =
    if execution.owner ne owner then Left(GraphError.ForeignExecution(id))
    else if answers.isEmpty then Left(GraphError.InvalidResume(id, List("no answers were given")))
    else
      val parkedIds = execution.parked.map(_.interrupt).toSet
      val unknown   = answers.keys.filterNot(parkedIds.contains).map(i => s"interrupt '${i.value}' is not pending")
      val decoded = execution.parked.filter(p => answers.contains(p.interrupt)).map { p =>
        if p.hold.isDefined then heldAnswer(p, answers(p.interrupt)).map(p -> _)
        else
          resumes(p.resumeNode)
            .decodeAnswer(answers(p.interrupt))
            .left
            .map(e => s"the answer to interrupt '${p.interrupt.value}' does not decode: ${e.message}")
            .map(answer => p -> answer)
      }
      val problems = unknown.toVector.sorted ++ decoded.collect { case Left(problem) => problem }
      if problems.nonEmpty then Left(GraphError.InvalidResume(id, problems.toList))
      else
        val continuations =
          decoded.collect { case Right((p, answer)) => p -> answer }.zipWithIndex.map { case ((p, answer), i) =>
            val taskId = TaskId(s"${execution.superstep}.${execution.frontier.size + i}")
            (p.hold, answer) match
              case (Some(_), HeldAnswer.Skip) =>
                // nothing runs and no route is made: the held task counts as completed for its edges and joins
                Task(taskId, p.resumeNode, (), p.slot, Some(p.origin), replay = Some(Nil))
              case (Some(_), HeldAnswer.Edit(input, asGiven)) =>
                Task(
                  taskId,
                  p.resumeNode,
                  input,
                  p.slot,
                  Some(p.origin),
                  passedBefore = true,
                  // a resume node's continuation is another resume once its input is edited (design §4.24)
                  resumeDigest = p.resumeDigest.map(CompiledGraph.editedDigest(_, asGiven))
                )
              case (Some(Hold.Before(input)), _) =>
                Task(
                  taskId,
                  p.resumeNode,
                  input,
                  p.slot,
                  Some(p.origin),
                  passedBefore = true,
                  resumeDigest = p.resumeDigest
                )
              case (Some(Hold.After(routes)), _) =>
                Task(taskId, p.resumeNode, (), p.slot, Some(p.origin), replay = Some(routes))
              case (None, _) =>
                // the continuation's identity is taken now, from the question as first encoded and the answer as
                // given, and kept with the task: never recomputed from what a later run decodes (design §4.24)
                val digest = CompiledGraph.resumeDigest(p.questionDigest, answers(p.interrupt))
                Task(
                  taskId,
                  p.resumeNode,
                  Resumed(p.question, answer),
                  p.slot,
                  Some(p.origin),
                  resumeDigest = Some(digest)
                )
          }
        Right(
          execution.copy(
            frontier = execution.frontier ++ continuations,
            parked = execution.parked.filterNot(p => answers.contains(p.interrupt)),
            paused = false
          )
        )

  /**
   * The answer `json` to `held`, a task a breakpoint holds, as its continuation takes it; `Left` says why it is
   * refused. An edit's input is decoded with the held node's codec, at its current version, as its question was
   * written ([[pendingInterrupts]]).
   */
  private def heldAnswer(held: Parked, json: ujson.Value): Either[String, HeldAnswer] =
    val name = s"breakpoint '${held.interrupt.value}'"
    Breakpoint.read(json) match
      case None =>
        Left(s"the answer to $name must be Breakpoint.proceed (null), Breakpoint.skip or Breakpoint.edit")
      case Some(Breakpoint.Answer.Proceed) => Right(HeldAnswer.Proceed)
      case Some(_) if proceedOnly =>
        Left(s"the answer to $name must be Breakpoint.proceed (null): graph '$id' does not skip or edit a held task")
      case Some(Breakpoint.Answer.Skip) => Right(HeldAnswer.Skip)
      case Some(Breakpoint.Answer.Edit(input)) =>
        held.hold match
          case Some(Hold.Before(_)) =>
            val node = nodes(held.resumeNode)
            node
              .decode(VersionedJson(node.ref.inputVersion.current, input))
              .left
              .map(e => s"the edited input of $name does not decode for node '${held.resumeNode.value}': ${e.message}")
              .map(HeldAnswer.Edit(_, input))
          case _ =>
            Left(s"$name holds a task after it ran: skip or proceed, and change its update with updateState")

  /** Encodes `execution` as data, using each key's, node's and resume node's codec. */
  def snapshot(execution: Execution): Result[GraphSnapshot] =
    if execution.owner ne owner then Left(GraphError.ForeignExecution(id))
    else
      Try(
        GraphSnapshot(
          graphId = id,
          graphVersion = version,
          fingerprint = fingerprint,
          superstep = execution.superstep,
          state = execution.state.values.map((key, value) => key.value -> keys(key).encode(value)),
          frontier = execution.frontier.map { task =>
            GraphSnapshot.PendingTask(
              task.id.value,
              task.node.value,
              task.replay.fold(nodes(task.node).encode(task.input))(_ => VersionedJson(1, ujson.Null)),
              task.slot.map(_.join.value),
              task.slot.map(_.fanOutTask.value),
              task.origin.map(_.task.value),
              task.origin.map(_.node.value),
              task.passedBefore,
              task.replay.map(_.toVector.map(encodeRoute)),
              task.lineage,
              task.origin.map(_.lineage),
              task.resumeDigest
            )
          },
          staticJoins = execution.staticArrivals.toVector
            .sortBy(_._1.value)
            .map((join, arrived) => GraphSnapshot.StaticArrivals(join.value, arrived.map(_.value).toVector.sorted)),
          dynamicJoins = execution.dynamicActivations.map { a =>
            GraphSnapshot.Activation(
              a.join.value,
              a.fanOutTask.value,
              a.expected.map(_.value),
              a.arrived.map(_.value).toVector.sorted
            )
          },
          parked = execution.parked.map { p =>
            val (question, held) = p.hold match
              case Some(Hold.Before(input)) => (nodes(p.resumeNode).encode(input), Vector.empty)
              case Some(Hold.After(routes)) => (VersionedJson(1, ujson.Null), routes.toVector.map(encodeRoute))
              case None                     => (resumes(p.resumeNode).encodeQuestion(p.question), Vector.empty)
            GraphSnapshot.ParkedContinuation(
              p.interrupt.value,
              p.resumeNode.value,
              question,
              p.origin.task.value,
              p.origin.node.value,
              p.slot.map(_.join.value),
              p.slot.map(_.fanOutTask.value),
              p.hold.map(_.phase),
              held,
              p.origin.lineage,
              p.questionDigest,
              p.resumeDigest
            )
          },
          paused = execution.paused,
          shape = Some(shape)
        )
      ).toResult

  /**
   * Rebuilds an execution from a snapshot, checking it against this graph first: the graph id; that the snapshot's
   * graph has changed only in ways the restored run cannot observe (below); that every state value, pending input
   * and parked question decodes with this graph's codec for it; that every join exists with the right kind and is
   * partially arrived; that every parked continuation names a resume node; and that every arrival a dynamic join
   * still expects will be made by a pending task or a parked continuation in its fan-out. Every problem is reported
   * at once.
   *
   * A snapshot is in flight when it holds a pending task, a parked continuation or a partially arrived join, and at
   * rest otherwise. Against the [[GraphShape]] it records (design §4.29):
   *  - a key added reads its initial value; a key removed is refused if the snapshot holds a value for it;
   *  - no node is removed;
   *  - in flight, the version is unchanged, every stored node keeps its out-edges, every static join over a stored
   *    node is unchanged (none added, none removed), and every stored dynamic join keeps its target. So a node
   *    added is reachable only from other added nodes, and the restored run cannot reach it.
   *  - at rest, the version, edges, joins and entry node may change: the next run starts at the entry node.
   *
   * A snapshot written before snapshots recorded a shape restores only into its own version, and only if this
   * graph's fingerprint matches its own once keys the snapshot holds no value for are left out: the graph only
   * gained keys.
   */
  def restore(snapshot: GraphSnapshot): Result[Execution] = restoring(snapshot, GraphEvolution.Judged.ByContent)

  /**
   * Restores `snapshot` as at rest, whatever it holds, for a run that keeps only its state and superstep and starts
   * again at the entry node: [[GraphRuntime.start]] on a completed or blocked thread. Only the header and the state
   * are checked, and the execution has nothing scheduled.
   */
  private[graph] def restoreAtRest(snapshot: GraphSnapshot): Result[Execution] =
    restoring(snapshot, GraphEvolution.Judged.AtRest)

  /**
   * Restores a stored checkpoint to continue it: `recover`, `resume` and `updateState`. A `Running` or `Suspended`
   * checkpoint is judged in flight whatever its snapshot holds - a `Running` one whose frontier is already empty is a
   * run whose closing commit never landed, and `recover` finishes it under its own version. A settled one is judged by
   * its content, as [[restore]] does.
   */
  private[graph] def restoreStored(checkpoint: Checkpoint): Result[Execution] =
    checkpoint.status match
      case CheckpointStatus.Running | CheckpointStatus.Suspended =>
        restoring(checkpoint.snapshot, GraphEvolution.Judged.InFlight)
      case CheckpointStatus.Completed | CheckpointStatus.Failed =>
        restoring(checkpoint.snapshot, GraphEvolution.Judged.ByContent)

  /**
   * Whether this graph can take `checkpoint` on as a run would (Stage 5 W2, design 4.56): a `Completed` or `Failed`
   * one as a new turn's start does ([[restoreAtRest]]), any other as `recover` and `resume` do ([[restoreStored]]).
   * `GraphError.RestoreRejected` when it cannot - another graph's thread, or a run in flight at another version - so a
   * worker leaves the entry for one whose graph can.
   */
  private[agent] def canContinue(checkpoint: Checkpoint): Result[Unit] =
    checkpoint.status match
      case CheckpointStatus.Completed | CheckpointStatus.Failed => restoreAtRest(checkpoint.snapshot).map(_ => ())
      case _                                                    => restoreStored(checkpoint).map(_ => ())

  private def restoring(snapshot: GraphSnapshot, judged: GraphEvolution.Judged): Result[Execution] =
    val atRest = judged == GraphEvolution.Judged.AtRest
    val evolution = snapshot.shape match
      case Some(stored) => GraphEvolution.problems(stored, shape, snapshot, version, judged)
      case None         => GraphEvolution.legacyProblems(snapshot, version, legacy)
    val header = Option.when(snapshot.graphId != id)(s"snapshot is of graph '${snapshot.graphId}'").toVector ++
      evolution ++ Option.when(snapshot.superstep < 0)(s"superstep ${snapshot.superstep} is negative")
    val storedKeys              = snapshot.shape.fold(Set.empty[String])(_.keys.toSet)
    val (stateProblems, values) = snapshot.state.toVector.sortBy(_._1).partitionMap(restoreValue(_, storedKeys))
    if atRest then
      val problems = header ++ stateProblems
      if problems.nonEmpty then Left(GraphError.RestoreRejected(id, problems.toList))
      else
        Right(
          new Execution(
            owner,
            snapshot.superstep,
            new ThreadState(keys, values.toMap),
            Vector.empty,
            Map.empty,
            Vector.empty,
            Vector.empty,
            paused = false
          )
        )
    else restoreRun(snapshot, header ++ stateProblems, values)

  private def restoreRun(
    snapshot: GraphSnapshot,
    found: Vector[String],
    values: Vector[(StateKeyId, Any)]
  ): Result[Execution] =
    val (taskProblems, tasks)        = snapshot.frontier.partitionMap(restoreTask)
    val (parkedProblems, parked)     = snapshot.parked.partitionMap(restoreParked)
    val (staticProblems, arrivals)   = snapshot.staticJoins.partitionMap(restoreStaticArrivals)
    val (dynamicProblems, activated) = snapshot.dynamicJoins.partitionMap(restoreActivation(_, snapshot))
    val duplicateTasks = snapshot.frontier.map(_.taskId).groupBy(identity).collect {
      case (taskId, copies) if copies.size > 1 => s"task $taskId is pending more than once"
    }
    val duplicateInterrupts = snapshot.parked.map(_.interruptId).groupBy(identity).collect {
      case (interruptId, copies) if copies.size > 1 => s"interrupt $interruptId is parked more than once"
    }
    val duplicateActivations = activated.groupBy(a => (a.join, a.fanOutTask)).collect {
      case ((join, task), copies) if copies.size > 1 =>
        s"dynamic join '${join.value}' has more than one activation for fan-out ${task.value}"
    }
    val savedSlots = snapshot.dynamicJoins.flatMap(a => a.expected.map((a.joinId, a.fanOutTask, _))).toSet
    val orphanTasks = tasks.collect {
      case task @ Task(_, _, _, Some(slot), _, _, _, _, _)
          if !savedSlots.contains((slot.join.value, slot.fanOutTask.value, task.arrivalId.value)) =>
        s"pending task ${task.id.value} belongs to no open activation of dynamic join '${slot.join.value}'"
    }
    val orphanParked = parked.collect {
      case p @ Parked(_, _, _, origin, Some(slot), _, _, _)
          if !savedSlots.contains((slot.join.value, slot.fanOutTask.value, origin.task.value)) =>
        s"interrupt ${p.interrupt.value} belongs to no open activation of dynamic join '${slot.join.value}'"
    }
    val problems = found ++ taskProblems ++ parkedProblems ++ staticProblems ++
      dynamicProblems ++ duplicateTasks.toVector.sorted ++ duplicateInterrupts.toVector.sorted ++
      duplicateActivations.toVector.sorted ++ orphanTasks ++ orphanParked
    if problems.nonEmpty then Left(GraphError.RestoreRejected(id, problems.toList))
    else
      Right(
        new Execution(
          owner,
          snapshot.superstep,
          new ThreadState(keys, values.toMap),
          tasks,
          arrivals.toMap,
          activated,
          parked,
          snapshot.paused
        )
      )

  /** A copy with some of its run-time parts replaced; its structure, and so its fingerprint, unchanged. */
  private def rebuilt(
    executor: Option[TaskExecutor] = this.executorOverride,
    sleeper: FiniteDuration => Unit = this.sleeper,
    ticker: () => Long = this.ticker,
    settles: O => RunOutcome = this.settles,
    proceedOnly: Boolean = this.proceedOnly
  ): CompiledGraph[I, O] =
    new CompiledGraph(
      id,
      version,
      shape,
      legacy,
      owner,
      entry,
      nodes,
      edges,
      staticJoins,
      dynamicJoins,
      resumes,
      keys,
      output,
      executor,
      sleeper,
      ticker,
      settles,
      proceedOnly
    )

  private[graph] def withExecutor(next: TaskExecutor): CompiledGraph[I, O] =
    rebuilt(executor = Some(next))

  /** A copy that waits between a node's attempts with `next`, so a spec need not sleep. */
  private[graph] def withSleeper(next: FiniteDuration => Unit): CompiledGraph[I, O] =
    rebuilt(sleeper = next)

  /** A copy, with empty caches, that reads time from `next` (monotonic nanoseconds), so a spec can expire entries. */
  private[graph] def withTicker(next: () => Long): CompiledGraph[I, O] =
    rebuilt(ticker = next)

  /**
   * A copy whose completed runs settle as `next` says ([[RunOutcome]], recorded on the run's terminal checkpoint);
   * the default is [[RunOutcome.Answered]]. The agent loop's graph maps its turn's outcome.
   */
  private[agent] def withOutcome(next: O => RunOutcome): CompiledGraph[I, O] =
    rebuilt(settles = next)

  /**
   * A copy whose static breakpoints take only [[Breakpoint.proceed]]: [[Breakpoint.skip]] and [[Breakpoint.edit]]
   * are refused with [[GraphError.InvalidResume]]. The agent loop's graph is one: a skipped model or tool step would
   * leave its conversation without the step's reply.
   */
  private[agent] def withProceedOnlyBreakpoints: CompiledGraph[I, O] = rebuilt(proceedOnly = true)

  /** How a run that completed with `output` settled. */
  private[graph] def outcomeOf(output: O): RunOutcome = settles(output)

  /**
   * The graph's declared structure as a Mermaid flowchart. Nodes and joins are ordered by id and a
   * node's edges by declaration, so the text does not depend on the order nodes were declared in.
   * Routes a node returns at run time are values, not declarations, and are not drawn; see
   * [[MermaidExport]].
   */
  def toMermaid: String =
    MermaidExport.render(entry.id, nodes, edges, staticJoins, dynamicJoins.values.toVector, resumes.keySet)

  /**
   * Refuses a breakpoint on a node this graph does not have: a `ValidationError` naming every one, so a
   * mistyped node id is not a breakpoint that silently never holds.
   */
  private[graph] def checkBreakpoints(config: RunConfig): Result[Unit] =
    def unknown(field: String, ids: Set[NodeId]) =
      ids.toVector.map(_.value).sorted.filterNot(n => nodes.contains(NodeId(n))).map { n =>
        s"$field names node '$n', which graph '$id' does not have"
      }
    (unknown("interruptBefore", config.interruptBefore) ++ unknown(
      "interruptAfter",
      config.interruptAfter
    )).toList match
      case Nil      => Right(())
      case problems => Left(ValidationError("breakpoints", problems))

  /** Whether an `interruptBefore` breakpoint of `config` holds `task` instead of running it. */
  private[graph] def holdsBefore(task: Task, config: RunConfig): Boolean =
    config.interruptBefore.contains(task.node) && !task.passedBefore && task.replay.isEmpty

  /** Whether an `interruptAfter` breakpoint of `config` holds `task`'s routes once it completed. */
  private def holdsAfter(task: Task, config: RunConfig): Boolean =
    config.interruptAfter.contains(task.node) && task.replay.isEmpty

  /** The executor a run with `budgets` uses: a test override, else bounded by `maxConcurrency`. */
  private[graph] def executorFor(budgets: RunBudgets): TaskExecutor =
    executorOverride.getOrElse(TaskExecutor.bounded(budgets.maxConcurrency))

  /** Whether `execution` is still at its entry task: the run has committed nothing its entry node writes. */
  private[graph] def atEntry(execution: Execution): Boolean = execution.frontier.map(_.node) == Vector(entry.id)

  /** An execution at `superstep` over `state` with only the entry task ready. */
  private[graph] def startAt(superstep: Int, state: ThreadState, input: I): Execution =
    new Execution(
      owner,
      superstep,
      state,
      Vector(Task(TaskId(s"$superstep.0"), entry.id, input, None)),
      Map.empty,
      Vector.empty,
      Vector.empty,
      paused = false
    )

  private def superstep(
    threadId: ThreadId,
    execution: Execution,
    config: RunConfig
  ): Result[(Execution, Option[LLMError])] =
    val outcomes = executorFor(config.budgets).runAll(execution.frontier.map { task => () =>
      if holdsBefore(task, config) then Right(Settled(task, TaskResult.Held, CompiledGraph.HeldDigest))
      else
        val position = RunPosition(threadId, config.runId, "", task.id, task.node, execution.superstep)
        val context = new RunContext(
          config,
          position,
          NodeEventSink.none,
          journal = execution.journal,
          owner = Some(task.arrivalId -> task.arrivalLineage),
          resumeDigest = task.resumeDigest
        )
        executeTask(task, execution, context).map(settle(task, _))
    })
    // A cancelled task wins over an earlier task's failure: the run was cancelled, not failed.
    outcomes
      .collectFirst { case Left(c: CancelledError) => c }
      .fold(
        sequence(outcomes)
          .flatMap(done => commitSuperstep(execution, done, config).map(next => next -> blockedBy(done)))
      )(Left(_))

  /**
   * The error of the first blocked task in `completed`, in frontier order: the run ends once the superstep is
   * committed, and the caller receives this error.
   */
  private[graph] def blockedBy(completed: Vector[Settled]): Option[LLMError] =
    completed.collectFirst { case Settled(_, TaskResult.Blocked(_, error), _) => error }

  /**
   * Runs one task against the committed snapshot and checks what it returned. A task whose node
   * throws `InterruptedException`, or whose thread is interrupted when its node returns, is
   * cancelled: `Left(CancelledError)` with the flag set, whatever the node returned.
   *
   * A node with a [[RetryPolicy]] is run again after its own failure; a node with a [[CachePolicy]]
   * is not run at all when its input was answered before. Only the result of an attempt that
   * succeeded and passed the kernel's checks is returned, or stored.
   */
  private[graph] def executeTask(task: Task, execution: Execution, context: RunContext): Result[TaskResult] =
    nodes.get(task.node) match
      case None => Left(GraphError.InvalidRoute(task.node, task.id, "node is not part of this graph"))
      // the continuation of a task held after it ran: the node does not run again
      case Some(_) if task.replay.isDefined =>
        val command = Command(StateUpdate.empty, task.replay.get)
        validate(task, command).map(_ => TaskResult.Done(command))
      case Some(node) =>
        val cacheKey = caches.get(task.node).flatMap(store => NodeCache.key(node, task.input).map(store -> _))
        cacheKey.flatMap((store, key) => store.get(key)) match
          case Some(command) => Right(TaskResult.Done(command))
          case None =>
            val operation = s"task ${task.id.value}"
            attempts(node, task, execution, context, operation, failed = 0) match
              case Left(cancelled: CancelledError) => Left(cancelled)
              case Left(failure)                   => Left(GraphError.NodeFailed(task.node, task.id, failure))
              case Right(NodeResult.Continue(command)) =>
                validate(task, command).map { _ =>
                  cacheKey.foreach((store, key) => store.put(key, command))
                  TaskResult.Done(command)
                }
              case Right(NodeResult.Block(update, error)) =>
                undeclaredWrite(task, update).toLeft(TaskResult.Blocked(update, error))
              case Right(NodeResult.Suspend(update, question, resumeAt)) =>
                validateSuspension(task, update, resumeAt).map(_ => TaskResult.Parked(update, question, resumeAt))
              case Right(NodeResult.Fail(error)) => Left(GraphError.NodeFailed(task.node, task.id, error))

  /**
   * Runs the node, and again after a failure its policy retries, waiting between attempts. The wait
   * is interruptible: a cancel or the run's deadline returns `Left(CancelledError)` and no further
   * attempt starts. A failed attempt's durable events are discarded before the next one.
   */
  @tailrec
  private def attempts(
    node: NodeDef[?],
    task: Task,
    execution: Execution,
    context: RunContext,
    operation: String,
    failed: Int
  ): Result[NodeResult] =
    runOnce(node, task, execution, context, operation) match
      // a stopped run never runs the node again, also when the node swallowed the interrupt (#3253)
      case Left(_) if context.isCancelled => Left(CancelledError(operation))
      case Left(error) if node.retry.retries(error, failed + 1) =>
        pause(node.retry.backoffAfter(failed + 1), operation) match
          case Left(cancelled) => Left(cancelled)
          case Right(_) =>
            context.discardAttempt()
            attempts(node, task, execution, context, operation, failed + 1)
      case other => other

  /** One attempt, with a failure - thrown, or returned as [[NodeResult.Fail]] - as a `Left`. */
  private def runOnce(
    node: NodeDef[?],
    task: Task,
    execution: Execution,
    context: RunContext,
    operation: String
  ): Result[NodeResult] =
    CancelledError.attempt(operation)(Try(node.run(task.input, execution.state, context)).toResult) match
      case Left(cancelled: CancelledError) => Left(cancelled)
      case Right(_) if context.isCancelled => Left(CancelledError(operation))
      case Left(thrown)                    => Left(thrown)
      case Right(NodeResult.Fail(error))   => Left(error)
      case Right(result)                   => Right(result)

  /** Waits `delay`; an interrupt ends the wait as `Left(CancelledError)` with the flag set. */
  private def pause(delay: FiniteDuration, operation: String): Result[Unit] =
    CancelledError.attempt(operation)(Right(sleeper(delay)))

  /** Checks a result - such as one decoded from a pending write - as if `task` had just returned it. */
  private[graph] def checkResult(task: Task, result: TaskResult): Result[Unit] =
    result match
      case TaskResult.Done(command)               => validate(task, command)
      case TaskResult.Parked(update, _, resumeAt) => validateSuspension(task, update, resumeAt)
      case TaskResult.Blocked(update, _)          => undeclaredWrite(task, update).toLeft(())
      case TaskResult.Held                        => Right(())

  /**
   * Applies every task's checked result in frontier order and schedules the next frontier, holding
   * what `config`'s `interruptAfter` breakpoints hold. `completed` holds a result for every frontier
   * task, in frontier order.
   */
  private[graph] def commitSuperstep(
    execution: Execution,
    completed: Vector[Settled],
    config: RunConfig
  ): Result[Execution] =
    completed
      .foldLeft[Result[ThreadState]](Right(execution.state))((state, s) =>
        state.flatMap(_.applyUpdate(s.result.update))
      )
      .map(schedule(execution, completed, _, config))

  /**
   * `execution` with `update` applied to its committed state, one superstep on, everything scheduled
   * unchanged: [[GraphRuntime.updateState]]. With `asNode`, the update must stay within that node's
   * declared write set, as if the node had returned it ([[GraphError.UndeclaredWrite]], task
   * `updateState`); without it, within the keys this graph registers ([[GraphError.UnknownStateKey]]).
   * A key's update function that rejects or throws is [[GraphError.StateUpdateFailed]].
   */
  private[graph] def edit(execution: Execution, update: StateUpdate, asNode: Option[NodeRef[?]]): Result[Execution] =
    val node: Result[Option[NodeId]] = asNode match
      case None                                                        => Right(None)
      case Some(ref) if (ref.owner eq owner) && nodes.contains(ref.id) => Right(Some(ref.id))
      case Some(ref) =>
        Left(ValidationError("asNode", s"node '${ref.id.value}' is not part of graph '$id'"))
    for
      _     <- if execution.owner ne owner then Left(GraphError.ForeignExecution(id)) else Right(())
      n     <- node
      _     <- n.flatMap(nodeId => undeclaredWrite(Task(TaskId("updateState"), nodeId, (), None), update)).toLeft(())
      state <- execution.state.applyUpdate(update)
    yield execution.edited(state, execution.superstep + 1)

  /** Completes, suspends or fails an execution with an empty frontier. */
  private[graph] def finish(execution: Execution): RunResult[O] =
    if execution.paused then suspended(execution) else complete(execution)

  /** The interrupts parked in `execution`, with their questions as JSON. */
  private[graph] def pendingInterrupts(execution: Execution): Vector[PendingInterrupt] =
    execution.parked.map { p =>
      p.hold match
        case Some(hold @ Hold.Before(input)) =>
          PendingInterrupt(p.interrupt, p.resumeNode, nodes(p.resumeNode).encode(input).value, Some(hold.phase))
        case Some(hold) => PendingInterrupt(p.interrupt, p.resumeNode, ujson.Null, Some(hold.phase))
        case None =>
          PendingInterrupt(p.interrupt, p.resumeNode, resumes(p.resumeNode).encodeQuestion(p.question).value)
    }

  /** A completed or suspended task's result as data, for a checkpoint's pending writes. */
  private[graph] def encodeWrite(checkpointId: String, task: Task, result: TaskResult): Result[PendingWrite] =
    Try {
      val operations = result.update.operations.map {
        case update: StateOperation.Update[?, ?] =>
          EncodedOperation.Update(update.key.id.value, update.key.encodeUpdate(update.value))
        case StateOperation.Remove(key) => EncodedOperation.Remove(key.id.value)
        // only a Block update restores, and a blocked task has no pending write
        case StateOperation.Restore(key, _) =>
          throw new IllegalStateException(s"task ${task.id.value} restores '${key.id.value}' outside a Block")
      }
      result match
        case TaskResult.Done(command) =>
          PendingWrite(
            checkpointId,
            task.id.value,
            task.node.value,
            operations,
            command.routes.toVector.map(encodeRoute)
          )
        case TaskResult.Parked(_, question, resume) =>
          PendingWrite(
            checkpointId,
            task.id.value,
            task.node.value,
            operations,
            Vector.empty,
            Some(EncodedSuspension(resume.node.id.value, resume.encodeQuestion(question)))
          )
        // a blocked task is never written: the runtime ends the run, and recovery runs the task again
        case TaskResult.Blocked(_, _) =>
          throw new IllegalStateException(s"task ${task.id.value} is blocked and has no pending write")
        // a task a breakpoint holds before it runs did nothing: recovery holds it again, or runs it
        case TaskResult.Held =>
          throw new IllegalStateException(s"task ${task.id.value} is held at a breakpoint and has no pending write")
    }.toResult.map(write => write.withResultDigest(Some(CompiledGraph.writeDigest(write))))

  /** A route as data, its payloads encoded with the target node's input codec. */
  private def encodeRoute(route: Route): EncodedRoute = route match
    case Route.Goto(to)       => EncodedRoute.Goto(to.id.value)
    case Route.Send(to, data) => EncodedRoute.Send(to.id.value, nodes(to.id).encode(data))
    case Route.FanOut(join, to, payloads) =>
      EncodedRoute.FanOut(join.id.value, to.id.value, payloads.map(nodes(to.id).encode))

  /** A route rebound to this graph's nodes and joins, its payloads migrated and decoded; `Left` says why not. */
  private def decodeRoute(route: EncodedRoute): Either[String, Route] =
    def node(nodeId: String) = nodes.get(NodeId(nodeId)).toRight(s"unknown node '$nodeId'")
    def payload(target: NodeDef[?], json: VersionedJson) =
      target.decode(json).left.map(e => s"input for '${target.ref.id.value}' does not decode: ${e.message}")
    route match
      case EncodedRoute.Goto(to) => node(to).map(n => Route.Goto(n.ref.asInstanceOf[NodeRef[Unit]]))
      case EncodedRoute.Send(to, data) =>
        node(to).flatMap(n => payload(n, data).map(p => Route.Send(n.ref.asInstanceOf[NodeRef[Any]], p)))
      case EncodedRoute.FanOut(joinId, to, payloads) =>
        for
          join <- dynamicJoins.get(JoinId(joinId)).toRight(s"unknown dynamic join '$joinId'")
          n    <- node(to)
          ps <- payloads.foldLeft[Either[String, Vector[Any]]](Right(Vector.empty))((acc, p) =>
            acc.flatMap(done => payload(n, p).map(done :+ _))
          )
        yield Route.FanOut(join, n.ref.asInstanceOf[NodeRef[Any]], ps)

  /** Rebinds a pending write to this graph's keys, nodes and joins, migrating encoded values. */
  private[graph] def decodeWrite(write: PendingWrite): Result[TaskResult] =
    def problem(reason: String) =
      GraphError.RestoreRejected(id, List(s"pending write for task ${write.taskId}: $reason"))
    def key(keyId: String) = keys.get(StateKeyId(keyId)).toRight(problem(s"unknown state key '$keyId'"))
    val operations = sequence(write.operations.map {
      case EncodedOperation.Update(keyId, update) =>
        key(keyId).flatMap { k =>
          k.decodeUpdate(update)
            .left
            .map(e => problem(s"update to '$keyId' does not decode: ${e.message}"))
            .map(u => StateOperation.Update(k.asInstanceOf[StateKey[Any, Any]], u): StateOperation)
        }
      case EncodedOperation.Remove(keyId) => key(keyId).map(StateOperation.Remove(_))
    })
    val routes = sequence(write.routes.map(route => decodeRoute(route).left.map(problem)))
    for
      ops <- operations
      rs  <- routes
      result <- write.suspension match
        case None => Right(TaskResult.Done(Command(new StateUpdate(ops), rs.toList)))
        case Some(EncodedSuspension(resumeNode, question)) =>
          for
            resume <- resumes.get(NodeId(resumeNode)).toRight(problem(s"'$resumeNode' is not a resume node"))
            q <- resume
              .decodeQuestion(question)
              .left
              .map(e => problem(s"question for '$resumeNode' does not decode: ${e.message}"))
          yield TaskResult.Parked(new StateUpdate(ops), q, resume)
    yield result

  private def sequence[A](results: Vector[Result[A]]): Result[Vector[A]] =
    results.foldLeft[Result[Vector[A]]](Right(Vector.empty))((acc, r) => acc.flatMap(as => r.map(as :+ _)))

  private def undeclaredWrite(task: Task, update: StateUpdate): Option[GraphError] =
    val writes = nodes.get(task.node).fold(Set.empty[StateKey[?, ?]])(_.writes)
    update.operations
      .find(op => !writes.contains(op.key))
      .map(op => GraphError.UndeclaredWrite(task.node, task.id, op.key.id))

  private def validate(task: Task, command: Command): Result[Unit] =
    val joins = command.routes.collect { case Route.FanOut(join, _, _) => join.id }
    val routeProblem = command.routes.iterator
      .flatMap(routeProblemOf)
      .nextOption()
      .orElse(
        joins.diff(joins.distinct).headOption.map(join => s"it fans out to join '${join.value}' more than once")
      )
      .map(GraphError.InvalidRoute(task.node, task.id, _))
    undeclaredWrite(task, command.update).orElse(routeProblem).toLeft(())

  private def validateSuspension(task: Task, update: StateUpdate, resumeAt: ResumeRef[?, ?]): Result[Unit] =
    val notOurs = Option.unless((resumeAt.node.owner eq owner) && resumes.contains(resumeAt.node.id))(
      GraphError.InvalidRoute(task.node, task.id, s"resume node '${resumeAt.node.id.value}' is not part of this graph")
    )
    undeclaredWrite(task, update).orElse(notOurs).toLeft(())

  private def routeProblemOf(route: Route): Option[String] =
    def target(ref: NodeRef[?]): Option[String] =
      Option.unless((ref.owner eq owner) && nodes.contains(ref.id))(s"node '${ref.id.value}' is not part of this graph")
    route match
      case Route.Goto(to)    => target(to)
      case Route.Send(to, _) => target(to)
      case Route.FanOut(join, to, _) =>
        if (join.owner ne owner) || !dynamicJoins.contains(join.id) then
          Some(s"dynamic join '${join.id.value}' is not part of this graph")
        else target(to)

  private def schedule(
    execution: Execution,
    settled: Vector[Settled],
    state: ThreadState,
    config: RunConfig
  ): Execution =
    val next = execution.superstep + 1
    // what scheduled the next tasks, as data: each task of this superstep, in frontier order, with its lineage
    // and its result's digest. A replan from the same results schedules the same tasks; one from other results,
    // others. The digest was taken where the result was produced or read, never here (design §4.24)
    val content               = KeyDigest.of(settled.flatMap(s => Seq(s.task.id.value, s.task.lineage, s.digest)))
    val results               = settled.map(s => s.task -> s.result)
    def lineageOf(id: TaskId) = Task.scheduledLineage(content, id)
    // a task an interruptAfter breakpoint holds has committed its update, but makes no route, edge or arrival yet
    val heldAfter = results.collect { case (task, TaskResult.Done(_)) if holdsAfter(task, config) => task.id }.toSet
    val completed = results.collect {
      case (task, TaskResult.Done(command)) if !heldAfter.contains(task.id) => task -> command
    }
    val routed = completed.flatMap { (task, command) =>
      edges.getOrElse(task.node, Vector.empty).map(to => (to, (): Any, Option.empty[JoinSlot])) ++
        command.routes.flatMap {
          case Route.Goto(to)       => Vector((to.id, (): Any, None))
          case Route.Send(to, data) => Vector((to.id, data: Any, None))
          case Route.FanOut(join, to, payloads) =>
            payloads.map(data => (to.id, data: Any, Some(JoinSlot(join.id, task.id))))
        }
    }
    val routedTasks = routed.zipWithIndex.map { case ((node, input, slot), i) =>
      val id = TaskId(s"$next.$i")
      Task(id, node, input, slot, lineage = lineageOf(id))
    }

    val arrivedNodes = completed.map(_._1.arrivalNode).toSet
    val (staticReleased, staticArrivals) =
      staticJoins.foldLeft((Vector.empty[NodeId], execution.staticArrivals)) { case ((released, arrivals), join) =>
        val now = arrivals.getOrElse(join.id, Set.empty) ++ join.sources.intersect(arrivedNodes)
        if now == join.sources then (released :+ join.target.id, arrivals - join.id)
        else if now.isEmpty then (released, arrivals)
        else (released, arrivals.updated(join.id, now))
      }

    val arrivedBySlot = completed.flatMap((task, _) => task.slot.map(_ -> task.arrivalId)).groupMap(_._1)(_._2)
    val advanced = execution.dynamicActivations.map { a =>
      a.copy(arrived = a.arrived ++ arrivedBySlot.getOrElse(JoinSlot(a.join, a.fanOutTask), Vector.empty))
    }
    val opened = completed.flatMap { (task, command) =>
      command.routes.collect { case Route.FanOut(join, _, _) =>
        val slot = JoinSlot(join.id, task.id)
        DynamicActivation(join.id, task.id, routedTasks.filter(_.slot.contains(slot)).map(_.id), Set.empty)
      }
    }
    val (released, stillOpen) = (advanced ++ opened).partition(_.isComplete)

    val releasedTasks = (staticReleased ++ released.map(a => dynamicJoins(a.join).target.id)).zipWithIndex.map {
      (node, i) =>
        val id = TaskId(s"$next.${routedTasks.size + i}")
        Task(id, node, (), None, lineage = lineageOf(id))
    }
    def origin(task: Task) = task.origin.getOrElse(Origin(task.id, task.node, task.lineage))
    // one interrupt per task, in frontier order, whatever parked it
    val newlyParked = results.collect {
      case (task, TaskResult.Parked(_, question, resume)) =>
        // the question's digest as the task produced it, kept with the continuation (design §4.24)
        val digest = CompiledGraph.questionDigest(Try(resume.encodeQuestion(question)).toOption)
        Parked(
          InterruptId(task.id.value),
          resume.node.id,
          question,
          origin(task),
          task.slot,
          questionDigest = Some(digest)
        )
      case (task, TaskResult.Held) =>
        Parked(
          InterruptId(task.id.value),
          task.node,
          (),
          origin(task),
          task.slot,
          Some(Hold.Before(task.input)),
          resumeDigest = task.resumeDigest
        )
      case (task, TaskResult.Done(command)) if heldAfter.contains(task.id) =>
        Parked(InterruptId(task.id.value), task.node, (), origin(task), task.slot, Some(Hold.After(command.routes)))
    }
    val nextExecution = new Execution(
      owner,
      next,
      state,
      routedTasks ++ releasedTasks,
      staticArrivals,
      stillOpen,
      execution.parked ++ newlyParked,
      paused = newlyParked.nonEmpty,
      journal = execution.journal
    )
    // the records of tasks that cannot run again go, as a store's commit releases them
    execution.journal.keepOnly(nextExecution.liveTasks)
    nextExecution

  /**
   * A result a task has just produced outside a runtime, with its digest: that of its pending write as encoded
   * here, once ([[CompiledGraph.writeDigest]]). A runtime takes the digest of the write it records instead.
   */
  private def settle(task: Task, result: TaskResult): Settled = result match
    case TaskResult.Held          => Settled(task, result, CompiledGraph.HeldDigest)
    case TaskResult.Blocked(_, e) => Settled(task, result, CompiledGraph.blockedDigest(e))
    case _                        =>
      // a result that does not encode cannot be compared: it is never the same work as another (no false replay)
      Settled(
        task,
        result,
        encodeWrite("", task, result).toOption
          .flatMap(_.resultDigest)
          .getOrElse(s"unencodable:${java.util.UUID.randomUUID()}")
      )

  private def suspended(execution: Execution): RunResult[O] =
    RunResult.Suspended(execution.state, pendingInterrupts(execution), execution)

  private def complete(execution: Execution): RunResult[O] =
    def parkedFor(node: NodeId) = execution.parked.exists(_.origin.node == node)
    def parkedIn(slot: JoinSlot, task: TaskId) =
      execution.parked.exists(p => p.slot.contains(slot) && p.origin.task == task)
    val unsatisfiedStatic = staticJoins.flatMap { join =>
      execution.staticArrivals.get(join.id).flatMap { arrived =>
        val missing = (join.sources -- arrived).filterNot(parkedFor)
        Option.when(missing.nonEmpty)(
          GraphError.UnsatisfiedJoin(join.id, missing.map(n => s"node '${n.value}'").toList.sorted)
        )
      }
    }
    val unsatisfiedDynamic = execution.dynamicActivations.flatMap { a =>
      val slot    = JoinSlot(a.join, a.fanOutTask)
      val missing = a.expected.filterNot(a.arrived.contains).filterNot(parkedIn(slot, _))
      Option.when(missing.nonEmpty)(GraphError.UnsatisfiedJoin(a.join, missing.map(t => s"task ${t.value}").toList))
    }
    (unsatisfiedStatic ++ unsatisfiedDynamic).headOption match
      case Some(unsatisfied)                 => RunResult.Failed(execution.state, unsatisfied)
      case None if execution.parked.nonEmpty => suspended(execution)
      case None =>
        Try(output(execution.state)).toResult.flatten
          .fold(RunResult.Failed(execution.state, _), RunResult.Completed(execution.state, _, execution.superstep))

  private def restoreValue(
    entry: (String, VersionedJson),
    storedKeys: Set[String]
  ): Either[String, (StateKeyId, Any)] =
    val (keyId, json) = entry
    keys.get(StateKeyId(keyId)) match
      case None if storedKeys.contains(keyId) =>
        Left(s"state key '$keyId' was removed from this graph, and the snapshot holds a value for it")
      case None => Left(s"state key '$keyId' is not registered with this graph")
      case Some(key) =>
        key
          .decode(json)
          .left
          .map(e => s"state key '$keyId' does not decode: ${e.message}")
          .map(key.id -> _)

  private def restoreSlot(owner: String, joinId: Option[String], fanOutTask: Option[String]) =
    (joinId, fanOutTask) match
      case (None, None) => Right(None)
      case (Some(join), Some(fanOut)) if dynamicJoins.contains(JoinId(join)) =>
        Right(Some(JoinSlot(JoinId(join), TaskId(fanOut))))
      case (Some(join), Some(_)) => Left(s"$owner belongs to unknown dynamic join '$join'")
      case _                     => Left(s"$owner has half a join slot")

  private def restoreTask(pending: GraphSnapshot.PendingTask): Either[String, Task] =
    val owner = s"pending task ${pending.taskId}"
    for
      node <- nodes
        .get(NodeId(pending.nodeId))
        .toRight(s"$owner targets unknown node '${pending.nodeId}'")
      replay <- restoreRoutes(owner, pending.replay.getOrElse(Vector.empty)).map(rs => pending.replay.map(_ => rs))
      input <-
        if replay.isDefined then Right(())
        else
          node.decode(pending.input).left.map { e =>
            s"$owner input does not decode for node '${pending.nodeId}': ${e.message}"
          }
      slot <- restoreSlot(owner, pending.joinId, pending.fanOutTask)
      origin <- (pending.originTask, pending.originNode) match
        case (None, None) => Right(None)
        case (Some(task), Some(originNode)) if nodes.contains(NodeId(originNode)) =>
          Right(Some(Origin(TaskId(task), NodeId(originNode), pending.originLineage.getOrElse(pending.lineage))))
        case (Some(_), Some(originNode)) => Left(s"$owner continues unknown node '$originNode'")
        case _                           => Left(s"$owner has half an origin")
      // a continuation saved without its digest takes one from its input as stored, never as decoded
      resumeDigest = pending.resumeDigest.orElse(
        Option.when(replay.isEmpty && resumes.contains(node.ref.id))(CompiledGraph.storedDigest(pending.input))
      )
    yield Task(
      TaskId(pending.taskId),
      node.ref.id,
      input,
      slot,
      origin,
      pending.passedBefore,
      replay,
      pending.lineage,
      resumeDigest
    )

  /** Held or replayed routes, rebound to this graph; `Left` names the first that is not. */
  private def restoreRoutes(owner: String, routes: Vector[EncodedRoute]): Either[String, List[Route]] =
    routes
      .foldLeft[Either[String, Vector[Route]]](Right(Vector.empty))((acc, r) =>
        acc.flatMap(done => decodeRoute(r).map(done :+ _))
      )
      .left
      .map(problem => s"$owner holds a route that does not restore: $problem")
      .map(_.toList)

  private def restoreParked(saved: GraphSnapshot.ParkedContinuation): Either[String, Parked] =
    val owner = s"interrupt ${saved.interruptId}"
    saved.breakpoint match
      case Some(phase) => restoreHeld(saved, phase, owner)
      case None        => restoreContinuation(saved, owner)

  /** A task a breakpoint holds: its node, and its input (before) or held routes (after). */
  private def restoreHeld(
    saved: GraphSnapshot.ParkedContinuation,
    phase: BreakpointPhase,
    owner: String
  ): Either[String, Parked] =
    for
      node <- nodes.get(NodeId(saved.resumeNode)).toRight(s"$owner holds unknown node '${saved.resumeNode}'")
      hold <- phase match
        case BreakpointPhase.Before =>
          node
            .decode(saved.question)
            .left
            .map(e => s"$owner input does not decode for node '${saved.resumeNode}': ${e.message}")
            .map(Hold.Before(_))
        case BreakpointPhase.After => restoreRoutes(owner, saved.heldRoutes).map(Hold.After(_))
      _ <- Either.cond(
        nodes.contains(NodeId(saved.originNode)),
        (),
        s"$owner continues unknown node '${saved.originNode}'"
      )
      slot <- restoreSlot(owner, saved.joinId, saved.fanOutTask)
    yield Parked(
      InterruptId(saved.interruptId),
      node.ref.id,
      (),
      Origin(TaskId(saved.originTask), NodeId(saved.originNode), saved.originLineage),
      slot,
      Some(hold),
      resumeDigest = saved.resumeDigest.orElse(
        Option.when(phase == BreakpointPhase.Before && resumes.contains(node.ref.id))(
          CompiledGraph.storedDigest(saved.question)
        )
      )
    )

  private def restoreContinuation(saved: GraphSnapshot.ParkedContinuation, owner: String): Either[String, Parked] =
    for
      resume <- resumes
        .get(NodeId(saved.resumeNode))
        .toRight(s"$owner resumes at '${saved.resumeNode}', not a resume node")
      question <- resume.decodeQuestion(saved.question).left.map { e =>
        s"$owner question does not decode for '${saved.resumeNode}': ${e.message}"
      }
      _ <- Either.cond(
        nodes.contains(NodeId(saved.originNode)),
        (),
        s"$owner continues unknown node '${saved.originNode}'"
      )
      slot <- restoreSlot(owner, saved.joinId, saved.fanOutTask)
    yield Parked(
      InterruptId(saved.interruptId),
      resume.node.id,
      question,
      Origin(TaskId(saved.originTask), NodeId(saved.originNode), saved.originLineage),
      slot,
      // a question saved without its digest takes one from the question as stored, never as decoded
      questionDigest = Some(saved.questionDigest.getOrElse(CompiledGraph.questionDigest(Some(saved.question))))
    )

  private def restoreStaticArrivals(saved: GraphSnapshot.StaticArrivals): Either[String, (JoinId, Set[NodeId])] =
    staticJoins.find(_.id == JoinId(saved.joinId)) match
      case None => Left(s"static join '${saved.joinId}' is not part of this graph")
      case Some(join) =>
        val arrived = saved.arrived.map(NodeId(_)).toSet
        val strays  = (arrived -- join.sources).map(_.value).toVector.sorted
        if strays.nonEmpty then
          Left(s"static join '${saved.joinId}' records arrivals from non-sources ${strays.mkString(", ")}")
        // the scheduler keeps only partial activations: none is not open, all would have released
        else if arrived.isEmpty then Left(s"static join '${saved.joinId}' records no arrivals")
        else if arrived == join.sources then
          Left(s"static join '${saved.joinId}' records every source, so it has already released")
        else Right(join.id -> arrived)

  private def restoreActivation(
    saved: GraphSnapshot.Activation,
    snapshot: GraphSnapshot
  ): Either[String, DynamicActivation] =
    val join = JoinId(saved.joinId)
    if !dynamicJoins.contains(join) then Left(s"dynamic join '${saved.joinId}' is not part of this graph")
    else
      val activation =
        DynamicActivation(
          join,
          TaskId(saved.fanOutTask),
          saved.expected.map(TaskId(_)),
          saved.arrived.map(TaskId(_)).toSet
        )
      def inSlot(joinId: Option[String], fanOutTask: Option[String]) =
        joinId.contains(saved.joinId) && fanOutTask.contains(saved.fanOutTask)
      val unexpected = activation.arrived.filterNot(activation.expected.contains)
      val notPending = activation.expected.filterNot(activation.arrived.contains).filterNot { id =>
        snapshot.frontier.exists(p => p.originTask.getOrElse(p.taskId) == id.value && inSlot(p.joinId, p.fanOutTask)) ||
        snapshot.parked.exists(p => p.originTask == id.value && inSlot(p.joinId, p.fanOutTask))
      }
      if activation.isComplete then
        Left(
          s"dynamic join '${saved.joinId}' (fan-out ${saved.fanOutTask}) has every arrival, so it has already released"
        )
      else if unexpected.nonEmpty then
        Left(
          s"dynamic join '${saved.joinId}' records unexpected arrivals ${unexpected.map(_.value).toVector.sorted.mkString(", ")}"
        )
      else if notPending.nonEmpty then
        Left(
          s"dynamic join '${saved.joinId}' (fan-out ${saved.fanOutTask}) waits for ${notPending.map(_.value).mkString(", ")}, which are not pending"
        )
      else Right(activation)

/** What a task produced, once checked: a command, a suspension with its update, or a block that ends the run. */
private[graph] enum TaskResult:
  case Done(command: Command)
  case Parked(suspendedUpdate: StateUpdate, question: Any, resume: ResumeRef[?, ?])
  case Blocked(blockedUpdate: StateUpdate, error: LLMError)

  /** Held by an `interruptBefore` breakpoint: the node did not run. */
  case Held

  def update: StateUpdate = this match
    case Done(command)        => command.update
    case Parked(update, _, _) => update
    case Blocked(update, _)   => update
    case Held                 => StateUpdate.empty

/** A breakpoint's answer as [[CompiledGraph.resume]] applies it; an edit carries its input decoded and as given. */
private enum HeldAnswer:
  case Proceed
  case Skip
  case Edit(input: Any, asGiven: ujson.Value)

private[graph] object CompiledGraph:

  /** The digest of a task a breakpoint holds before it runs: it did nothing. */
  val HeldDigest: String = "held"

  /** The digest of a blocked task, which has no pending write: its error. */
  def blockedDigest(error: LLMError): String = s"blocked:${error.message}"

  /** The digest of stored JSON `json`, under `tag`; JSON that does not hash is never the same as other JSON. */
  private def digestOf(tag: String, json: ujson.Value): String =
    Try(KeyDigest.of(Seq(tag, KeyDigest.canonical(json))))
      .getOrElse(s"unencodable:${java.util.UUID.randomUUID()}")

  /** The digest of a parked question as first encoded, or as stored; none encoded is never the same as another. */
  def questionDigest(encoded: Option[VersionedJson]): String =
    encoded.fold(s"unencodable:${java.util.UUID.randomUUID()}")(q =>
      digestOf("llm4s-question-v1", upickle.default.writeJs(q))
    )

  /**
   * The identity of a resume (design §4.24): its question's digest, taken when the question was parked, and
   * the answer as given. Taken once, when the answer is applied, and kept with the continuation.
   */
  def resumeDigest(questionDigest: Option[String], answer: ujson.Value): String =
    digestOf(
      "llm4s-resume-v1",
      ujson.Arr(questionDigest.getOrElse(s"unrecorded:${java.util.UUID.randomUUID()}"), answer)
    )

  /**
   * The resume digest of a resume node's continuation whose held input was edited at a breakpoint: of the held
   * continuation's digest and the input as given, so it is never the same resume as the one it was held as.
   */
  def editedDigest(heldDigest: String, input: ujson.Value): String =
    digestOf("llm4s-breakpoint-edit-v1", ujson.Arr(heldDigest, input))

  /** The resume digest of a continuation saved without one: of its input as stored. */
  def storedDigest(input: VersionedJson): String = digestOf("llm4s-resumed-v1", upickle.default.writeJs(input))

  /**
   * The digest of pending write `write` as encoded, its checkpoint id and recorded digest aside: of the bytes a
   * store holds, never of a result decoded from them, which decoding may have migrated (design §4.24). A write
   * that does not hash is never the same work as another.
   */
  def writeDigest(write: PendingWrite): String =
    Try(KeyDigest.canonical(upickle.default.writeJs(write.withCheckpointId("").withResultDigest(None))))
      .fold(
        _ => s"unencodable:${java.util.UUID.randomUUID()}",
        canonical => KeyDigest.of(Seq("llm4s-result-v1", canonical))
      )

  /** Sleeps the calling thread; an interrupt throws `InterruptedException`, as `Thread.sleep` does. */
  def sleepThread(delay: FiniteDuration): Unit = TimeUnit.NANOSECONDS.sleep(delay.toNanos)
