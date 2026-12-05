package org.llm4s.agent.a2a

import org.llm4s.agent.AgentRun
import org.llm4s.agent.graph.{ TenantId, ThreadId }

/** One A2A task: a turn on `context`. Its mutable fields are read and written only under its [[TaskStore]]'s lock. */
final private[a2a] class TaskRecord(val id: String, val context: ThreadId, val scope: A2aScope):
  var state: TaskState                  = TaskState.Submitted
  var run: Option[AgentRun]             = None
  var answer: Option[String]            = None
  var message: Option[ujson.Obj]        = None
  var pending: Vector[PendingInterrupt] = Vector.empty

/**
 * The tasks a server remembers, in the order they were created, at most `maxTasks`: adding one past that forgets the
 * oldest finished task. Every read and write of a [[TaskRecord]] takes this store's lock.
 */
final private[a2a] class TaskStore(maxTasks: Int):

  private val tasks = scala.collection.mutable.LinkedHashMap.empty[String, TaskRecord]

  def add(task: TaskRecord, run: AgentRun): Unit = synchronized {
    task.state = TaskState.Working
    task.run = Some(run)
    tasks.update(task.id, task)
    while tasks.size > maxTasks && evictOne() do ()
  }

  private def evictOne(): Boolean =
    tasks.valuesIterator.find(_.state.terminal) match
      case Some(oldest) =>
        tasks.remove(oldest.id)
        true
      case None => false

  /** The task `id`, when it was created in `tenant`'s scope. */
  def get(id: String, tenant: Option[TenantId]): Option[TaskRecord] = synchronized {
    tasks.get(id).filter(_.scope.tenant == tenant)
  }

  /** A task of `context`, in `tenant`'s scope, that waits for input. */
  def awaitingInput(context: ThreadId, tenant: Option[TenantId]): Option[TaskRecord] = synchronized {
    tasks.valuesIterator.find(t =>
      t.context == context && t.scope.tenant == tenant && t.state == TaskState.InputRequired
    )
  }

  /**
   * Takes a task waiting for input for one resume: its interrupts, the task marked working so that no second resume
   * races it.
   */
  def claim(task: TaskRecord): Either[RpcError, Vector[PendingInterrupt]] = synchronized {
    task.state match
      case TaskState.InputRequired =>
        task.state = TaskState.Working
        Right(task.pending)
      case state if state.terminal =>
        Left(
          RpcError.unsupported(s"task '${task.id}' is ${state.wire}; send a message without a taskId for a new task")
        )
      case _ => Left(RpcError.unsupported(s"task '${task.id}' is not waiting for input"))
  }

  /** Undoes a [[claim]] whose resume was refused before it started. */
  def release(task: TaskRecord, pending: Vector[PendingInterrupt]): Unit = synchronized {
    task.state = TaskState.InputRequired
    task.pending = pending
  }

  /** A claimed task's resume has started as `run`. */
  def resumed(task: TaskRecord, run: AgentRun): Unit = synchronized {
    task.run = Some(run)
    task.message = None
  }

  /** Records how `run` ended, unless that was recorded already; `true` for the call that recorded it. */
  def settle(
    task: TaskRecord,
    run: AgentRun,
    state: TaskState,
    answer: Option[String],
    message: Option[ujson.Obj],
    pending: Vector[PendingInterrupt]
  ): Boolean = synchronized {
    if !task.run.exists(_ eq run) then false
    else
      task.run = None
      task.state = state
      task.answer = answer
      task.message = message
      task.pending = pending
      true
  }

  def read[A](task: TaskRecord)(f: TaskRecord => A): A = synchronized(f(task))

  /** The task as A2A 1.0 JSON. History is not kept here: the thread owns it. */
  def json(task: TaskRecord): ujson.Obj = synchronized {
    val json = ujson.Obj(
      "id"        -> task.id,
      "contextId" -> task.context.value,
      "status"    -> Wire.status(task.state, task.message)
    )
    task.answer.foreach(text => json("artifacts") = ujson.Arr(Wire.artifact(task.id, text)))
    json
  }
