package org.llm4s.agent.a2a

import org.llm4s.agent.AgentRun
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.error.CancelledError

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration

/**
 * One A2A task: a turn of the context `contextId`, on `thread`. Its mutable fields are read and written only under its
 * [[TaskStore]]'s lock.
 */
final private[a2a] class TaskRecord(val id: String, val contextId: String, val thread: ThreadId, val scope: A2aScope):
  var state: TaskState                  = TaskState.Submitted
  var run: Option[AgentRun]             = None
  var answer: Option[String]            = None
  var message: Option[ujson.Obj]        = None
  var pending: Vector[PendingInterrupt] = Vector.empty
  var waitingSince: Option[Instant]     = None
  var updated: Instant                  = Instant.EPOCH // when its status was recorded, by TaskStore's own clock
  // how the current turn ends; replaced when a resume claims the task
  var turn = new CompletableFuture[TurnEnd]()

/** A turn's end as it was when it ended: the task's answer and status. */
final private[a2a] case class TurnEnd(answer: Option[String], status: ujson.Obj)

/**
 * The tasks a server remembers, in the order they were created: at most `maxTasks`, and at most `maxTasksPerTenant` of
 * one tenant. Keeping one past the tenant's limit forgets that tenant's oldest finished task; past the server's, the
 * tenant's own first, then any tenant's. It is refused when there is none to forget. A task that has
 * waited for input longer than `inputTimeout` is canceled when it is next looked at. Every read and write of a
 * [[TaskRecord]] takes this store's lock.
 */
final private[a2a] class TaskStore(maxTasks: Int, maxTasksPerTenant: Int, inputTimeout: FiniteDuration):

  private val tasks = scala.collection.mutable.LinkedHashMap.empty[String, TaskRecord]

  private var lastUpdate = Instant.EPOCH

  /**
   * Records that `task` has a new status now. No two updates get the same time: one within the microsecond of the last,
   * or after the clock was set back, is a microsecond later than it. So the times alone order the tasks, and a
   * [[TaskQuery]]'s page can start from one.
   */
  private def touch(task: TaskRecord): Unit =
    val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    lastUpdate = if now.isAfter(lastUpdate) then now else lastUpdate.plus(1, ChronoUnit.MICROS)
    task.updated = lastUpdate

  /** Keeps a new task, not yet started; `false`, keeping nothing, when it has no room ([[TaskStore]]). */
  def reserve(task: TaskRecord): Boolean = synchronized {
    tasks.valuesIterator.foreach(expire)
    val tenant                         = tenantOf(task)
    def ownTasks: Iterator[TaskRecord] = tasks.valuesIterator.filter(tenantOf(_) == tenant)
    val room =
      if tenant.nonEmpty && ownTasks.size >= maxTasksPerTenant then forgetOldest(ownTasks)
      else tasks.size < maxTasks || forgetOldest(ownTasks) || forgetOldest(tasks.valuesIterator)
    if room then tasks.update(task.id, task)
    room
  }

  private def tenantOf(task: TaskRecord): Option[TenantId] = task.scope match
    case A2aScope.Tenant(id, _) => Some(id)
    case A2aScope.Unscoped      => None

  /**
   * Forgets the one of `candidates` that finished longest ago; `false` when none has finished. By creation order, a long
   * task would be the first forgotten once it ends.
   */
  private def forgetOldest(candidates: Iterator[TaskRecord]): Boolean =
    candidates.filter(_.state.terminal).minByOption(_.updated).flatMap(oldest => tasks.remove(oldest.id)).nonEmpty

  /** A reserved task's run has started. */
  def started(task: TaskRecord, run: AgentRun): Unit = synchronized {
    task.state = TaskState.Working
    task.run = Some(run)
    touch(task)
  }

  /** Forgets a reserved task whose run was refused. */
  def remove(task: TaskRecord): Unit = synchronized {
    val _ = tasks.remove(task.id)
  }

  private def expire(task: TaskRecord): Unit =
    if task.state == TaskState.InputRequired &&
      task.waitingSince.exists(since => Instant.now().toEpochMilli - since.toEpochMilli > inputTimeout.toMillis)
    then close(task, "The task waited too long for input and was canceled.")

  private def close(task: TaskRecord, text: String): Unit =
    task.state = TaskState.Canceled
    task.pending = Vector.empty
    task.waitingSince = None
    task.message = Some(Wire.agentMessage(task.id, task.contextId, Vector(Wire.text(text))))
    touch(task)
    endTurn(task)

  private def endTurn(task: TaskRecord): Unit =
    val _ = task.turn.complete(TurnEnd(task.answer, Wire.status(task.state, task.message, task.updated)))

  /** The task `id`, when it was created in `scope`: the same tenant and principal. */
  def get(id: String, scope: A2aScope): Option[TaskRecord] = synchronized {
    val found = tasks.get(id).filter(_.scope == scope)
    found.foreach(expire)
    found
  }

  /**
   * The page of `scope`'s tasks that `query` asks for, the latest updated first, as `ListTasks` answers it. A task whose
   * run has not started yet is left out: it is forgotten again if the agent refuses the run.
   */
  def list(query: TaskQuery, scope: A2aScope): ujson.Obj = synchronized {
    val mine = tasks.valuesIterator.filter(t => t.scope == scope && t.state != TaskState.Submitted).toVector
    mine.foreach(expire)
    val matching = mine.filter(query.matches).sortBy(_.updated)(using Ordering[Instant].reverse)
    val rest     = query.before.fold(matching)(cursor => matching.filter(_.updated.isBefore(cursor)))
    val page     = rest.take(query.pageSize)
    ujson.Obj(
      "tasks"         -> ujson.Arr.from(page.map(listed(_, query.artifacts))),
      "nextPageToken" -> page.lastOption.filter(_ => rest.size > page.size).fold("")(t => TaskQuery.token(t.updated)),
      "pageSize"      -> query.pageSize,
      "totalSize"     -> matching.size
    )
  }

  /** A task in a list: `artifacts` left out unless asked for, and then present even when it has none. */
  private def listed(task: TaskRecord, artifacts: Boolean): ujson.Obj =
    val entry = json(task)
    if !artifacts then
      val _ = entry.value.remove("artifacts")
    else if !entry.value.contains("artifacts") then entry("artifacts") = ujson.Arr()
    entry

  /** Whether a task of `thread` waits for input. */
  def awaitingInput(thread: ThreadId): Boolean = synchronized {
    tasks.valuesIterator.exists { t =>
      if t.thread == thread then expire(t)
      t.thread == thread && t.state == TaskState.InputRequired
    }
  }

  /**
   * Takes a task waiting for input for one resume: its interrupts, the task marked working so that no second resume
   * races it.
   */
  def claim(task: TaskRecord): Either[RpcError, Vector[PendingInterrupt]] = synchronized {
    task.state match
      case TaskState.InputRequired =>
        task.state = TaskState.Working
        task.turn = new CompletableFuture[TurnEnd]()
        Right(task.pending)
      case state if state.terminal =>
        Left(
          RpcError.unsupported(s"task '${task.id}' is ${state.wire}; send a message without a taskId for a new task")
        )
      case _ => Left(RpcError.unsupported(s"task '${task.id}' is not waiting for input"))
  }

  /** Undoes a [[claim]] whose resume was refused before it started: the task's status is the one it had, so its time is. */
  def release(task: TaskRecord, pending: Vector[PendingInterrupt]): Unit = synchronized {
    task.state = TaskState.InputRequired
    task.pending = pending
    endTurn(task)
    notifyAll()
  }

  /** A claimed task's resume has started as `run`. */
  def resumed(task: TaskRecord, run: AgentRun): Unit = synchronized {
    task.run = Some(run)
    task.message = None
    task.waitingSince = None
    touch(task)
    notifyAll()
  }

  /**
   * The task's state and run, for `CancelTask`. A task is working without a run while a resume of it is starting, and
   * while its ended run is being closed ([[ending]]), so this waits out that moment, until the resume has started
   * ([[resumed]]) or been refused ([[release]]), or the task is settled ([[settle]]).
   */
  def current(task: TaskRecord): (TaskState, Option[AgentRun]) = synchronized {
    while task.state == TaskState.Working && task.run.isEmpty do wait()
    (task.state, task.run)
  }

  /** Cancels a task that waits for input; `false` when it no longer does. Its thread stays suspended. */
  def cancelWaiting(task: TaskRecord): Boolean = synchronized {
    val waiting = task.state == TaskState.InputRequired
    if waiting then close(task, "The task was canceled while it waited for input.")
    waiting
  }

  /**
   * Takes `run`'s end for the one caller that then closes its turn and [[settle]]s the task: `true` for that caller.
   * The task stays working until it is settled, and any other caller waits for that, so none reports a task over whose
   * context cannot take its next message yet. An interrupt does not end the wait; the flag is set again after it.
   */
  def ending(task: TaskRecord, run: AgentRun): Boolean = synchronized {
    val mine = task.run.exists(_ eq run)
    if mine then task.run = None
    else
      @tailrec def settled(interrupted: Boolean): Boolean =
        if task.state != TaskState.Working || task.run.nonEmpty then interrupted
        else settled(CancelledError.catchInterrupt(wait()).isLeft || interrupted)
      if settled(interrupted = false) then Thread.currentThread().interrupt()
    mine
  }

  /** Records how the run taken by [[ending]] ended. */
  def settle(
    task: TaskRecord,
    state: TaskState,
    answer: Option[String],
    message: Option[ujson.Obj],
    pending: Vector[PendingInterrupt]
  ): Unit = synchronized {
    task.state = state
    task.answer = answer
    task.message = message
    task.pending = pending
    task.waitingSince = Option.when(state == TaskState.InputRequired)(Instant.now())
    touch(task)
    endTurn(task)
    notifyAll()
  }

  def read[A](task: TaskRecord)(f: TaskRecord => A): A = synchronized(f(task))

  /** The task as A2A 1.0 JSON. History is not kept here: the thread owns it. */
  def json(task: TaskRecord): ujson.Obj = synchronized {
    val json = ujson.Obj(
      "id"        -> task.id,
      "contextId" -> task.contextId,
      "status"    -> Wire.status(task.state, task.message, task.updated)
    )
    task.answer.foreach(text => json("artifacts") = ujson.Arr(Wire.artifact(task.id, text)))
    json
  }
