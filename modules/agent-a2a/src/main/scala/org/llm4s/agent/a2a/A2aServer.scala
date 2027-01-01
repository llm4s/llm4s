package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentResult, AgentRun, AgentStatus }
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.{ GraphError, InterruptId, StreamEvent }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ValidationError }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.util.concurrent.atomic.AtomicReference
import scala.util.{ Failure, Try }
import scala.util.control.Exception.allCatch

/**
 * An llm4s [[org.llm4s.agent.Agent Agent]] as an A2A 1.0 agent over the JSON-RPC binding, with no transport: a server
 * passes each request's body to [[handle]] with the request's [[A2aScope]], and writes the [[A2aReply]] back; it
 * serves [[card]]'s JSON at [[A2aAgentCard.WellKnownPath]].
 *
 * The mapping (design: `docs/superpowers/specs/2026-12-05-a2a-protocol-design.md`):
 *
 *  - an A2A **context** is an llm4s thread (its `ThreadId` is [[A2aScope.threadId]] of the `contextId`, so it belongs
 *    to the scope that named it; a message without a `contextId` starts a new one), and an A2A **task** is one turn
 *    on it, from the user's message to its end: one run, or several when it waits for input and is resumed;
 *  - `SendMessage` runs the turn in this process and answers the task when it ends or waits for input; with
 *    `configuration.returnImmediately` it answers the working task at once and the turn goes on, up to
 *    [[A2aOptions.maxImmediateTasks]] at a time (`GetTask` and `CancelTask` follow it);
 *    `SendStreamingMessage` answers the task at once, then streams the answer's text as artifact updates and the
 *    final status;
 *  - a suspended turn (approvals, questions, breakpoints, a subagent's interrupts) is `TASK_STATE_INPUT_REQUIRED`,
 *    its interrupts listed in the status message's data part; a message with the task's id answers them
 *    ([[org.llm4s.agent.Agent.resume Agent.resume]]);
 *  - `CancelTask` cancels the running turn and abandons it, so the context takes its next message. On a task that
 *    waits for input it closes the task and leaves the thread suspended, since only an answer continues a suspended
 *    turn: that context takes no further message. A task that waits longer than [[A2aOptions.inputTimeout]] is
 *    canceled the same way.
 *
 * `GetTask` reads what this server remembers ([[A2aOptions.maxTasks]]); the thread itself, its history included, is
 * the agent's, so a task carries no history and `historyLength` has nothing to limit. Tasks are in memory: after a
 * restart a context whose turn was suspended or cut short takes no further message, and its client starts another.
 * `ListTasks` pages through the tasks remembered for the request's scope. `SubscribeToTask` streams a task that has not
 * finished: the task, then its answer and final status (no text deltas). Push notifications and the
 * extended card are refused with the A2A error for an unsupported operation. Thread-safe.
 */
@Experimental
final class A2aServer private (agent: Agent, val card: A2aAgentCard, options: A2aOptions):

  private val tasks = new TaskStore(options.maxTasks, options.maxTasksPerTenant, options.inputTimeout)

  // one permit for each running task that was started with `returnImmediately`; it comes back when the task is settled
  private val immediate = new java.util.concurrent.Semaphore(options.maxImmediateTasks)

  /**
   * The reply to one JSON-RPC request `body`, made in `scope` by a client that names `version`: the value of the
   * request's `A2A-Version` header (or request parameter), `None` when it has none. A version other than
   * [[A2aAgentCard.ProtocolVersion]] is answered `VersionNotSupported` and nothing runs; a patch number (`1.0.1`) is
   * ignored, and a missing or empty version is 0.3, as A2A has it (specification 3.6). A caller in the same process
   * passes `Some(A2aAgentCard.ProtocolVersion)`. A body longer than [[A2aOptions.maxRequestChars]], or whose JSON nests
   * deeper than 64 levels, is refused unparsed (`InvalidRequest`).
   */
  def handle(body: String, scope: A2aScope, version: Option[String]): A2aReply =
    A2aServer.unsupported(version) match
      case None => handle(body, scope)
      case Some(error) =>
        Request.parse(body, options.maxRequestChars) match
          case Left(None)               => A2aReply.NoReply
          case Left(Some((id, broken))) => A2aReply.Single(Wire.error(id, broken))
          case Right(request)           => A2aReply.Single(Wire.error(request.id, error))

  /** The reply to a request whose version is already checked. Internal, so that no server skips the check. */
  private[a2a] def handle(body: String, scope: A2aScope): A2aReply =
    Request.parse(body, options.maxRequestChars) match
      case Left(None)              => A2aReply.NoReply
      case Left(Some((id, error))) => A2aReply.Single(Wire.error(id, error))
      case Right(request) =>
        request.method match
          case "SendMessage"          => A2aReply.Single(send(request, scope))
          case "SendStreamingMessage" => A2aReply.Events(write => stream(request, scope, write))
          case "GetTask"              => A2aReply.Single(reply(request.id, getTask(request.params, scope)))
          case "CancelTask"           => A2aReply.Single(reply(request.id, cancelTask(request.params, scope)))
          case "ListTasks" =>
            A2aReply.Single(reply(request.id, TaskQuery.of(request.params).map(tasks.list(_, scope))))
          case "SubscribeToTask" => A2aReply.Events(write => subscribe(request, scope, write))
          case "GetExtendedAgentCard" =>
            A2aReply.Single(Wire.error(request.id, RpcError.unsupported(s"${request.method} is not supported")))
          case "CreateTaskPushNotificationConfig" | "GetTaskPushNotificationConfig" |
              "ListTaskPushNotificationConfigs" | "DeleteTaskPushNotificationConfig" =>
            A2aReply.Single(Wire.error(request.id, RpcError.pushNotSupported))
          case other => A2aReply.Single(Wire.error(request.id, RpcError.methodNotFound(other)))

  private def reply(id: ujson.Value, result: Either[RpcError, ujson.Value]): String =
    result.fold(Wire.error(id, _), Wire.result(id, _))

  // ---- SendMessage and SendStreamingMessage ----

  private def send(request: Request, scope: A2aScope): String =
    if returnsImmediately(request.params) then sendImmediately(request, scope)
    else
      begin(request.params, scope, None) match
        case Left(error) => Wire.error(request.id, error)
        case Right((task, run)) =>
          settle(task, run, outcome(run))
          Wire.result(request.id, ujson.Obj("task" -> tasks.json(task)))

  /**
   * `SendMessage` with `returnImmediately`: the task as it starts, and a thread of its own settles it, so `GetTask` and
   * `CancelTask` follow the run. Past [[A2aOptions.maxImmediateTasks]] it is refused before its run starts. Whatever
   * ends the run, even a throw from the store, settles the task, and the permit comes back.
   */
  private def sendImmediately(request: Request, scope: A2aScope): String =
    if !immediate.tryAcquire() then
      Wire.error(
        request.id,
        RpcError.internal(
          s"the server runs as many tasks with returnImmediately as it keeps (${options.maxImmediateTasks}); send the message again later"
        )
      )
    else
      // the permit is this call's until the settling thread has it: a guardrail that throws here must not keep it
      var handedOver = false
      // scalafix:off DisableSyntax.NoKeywordFinally
      try
        begin(request.params, scope, None) match
          case Left(error) => Wire.error(request.id, error)
          case Right((task, run)) =>
            val answer = Wire.result(request.id, ujson.Obj("task" -> tasks.json(task)))
            val _ = Thread.ofVirtual().name(s"a2a-task-${task.id}").start { () =>
              // every throw, not Try's: a LinkageError or an InterruptedException would leave the task working
              val ended = caught(outcome(run)).fold(t => Failure(t).toResult, identity)
              val _     = caught(settle(task, run, ended))
              immediate.release()
            }
            handedOver = true
            answer
      finally if !handedOver then immediate.release()
      // scalafix:on DisableSyntax.NoKeywordFinally

  private def caught[A](body: => A): Either[Throwable, A] =
    CancelledError.catchInterrupt(allCatch.either(body)).fold(Left(_), identity)

  /**
   * Whether `configuration.returnImmediately` is true: `SendMessage` then answers the task as it starts and the run
   * goes on. `SendStreamingMessage` ignores it, as A2A has it (specification 3.2.2). Read before
   * [[configuration]] checks its type: a value that is not a boolean is false here and is refused there.
   */
  private def returnsImmediately(params: ujson.Obj): Boolean =
    params.value
      .get("configuration")
      .collect { case config: ujson.Obj => config }
      .flatMap(_.value.get("returnImmediately"))
      .flatMap(_.boolOpt)
      .contains(true)

  /**
   * How `run` ended. An interrupt of this thread (the transport giving up on the request) ends the wait and not the
   * run, so the run is cancelled and waited for: the task is never recorded canceled while its run goes on.
   */
  private def outcome(run: AgentRun): Result[AgentResult] = run.await() match
    case Left(_: CancelledError) if Thread.interrupted() =>
      run.cancel()
      val ended = run.await()
      Thread.currentThread().interrupt()
      ended
    case ended => ended

  /** A start or resume that threw, where the agent's API returns its failures, as the failure it is. */
  private def started(run: => Result[AgentRun]): Result[AgentRun] = Try(run).toResult.flatten

  private def stream(request: Request, scope: A2aScope, write: String => Unit): Unit =
    val out = new Out(write, request.id)
    begin(request.params, scope, Some(out)) match
      case Left(error) => out.direct(Wire.error(request.id, error))
      case Right((task, run)) =>
        val turn = tasks.read(task)(_.turn) // before the client knows the task, so no resume has replaced it
        out.started(run, Wire.result(request.id, ujson.Obj("task" -> tasks.json(task))))
        settle(task, run, outcome(run))
        val (answer, status) = closing(request.id, task, turn.join())
        out.finish(answer, status)

  /** How a task's turn ended, as the last responses of a stream: the whole answer, if it has one, then the status. */
  private def closing(id: ujson.Value, task: TaskRecord, end: TurnEnd): (Option[String], String) =
    (
      end.answer.map(text => Wire.result(id, Wire.artifactUpdate(task.id, task.contextId, text, false, true))),
      Wire.result(id, Wire.statusUpdate(task.id, task.contextId, end.status))
    )

  // ---- SubscribeToTask ----

  /**
   * `SubscribeToTask`: the task as it is, then, for one that is working, how its turn ends; a task waiting for input is
   * sent and the stream ends, as `SendStreamingMessage` ends there. A finished task is refused (specification 3.1.6).
   * The run is not the subscriber's: one that leaves, by a failed write or an interrupt of this thread, only ends its
   * own stream.
   */
  private def subscribe(request: Request, scope: A2aScope, write: String => Unit): Unit =
    val found = for
      id   <- taskId(request.params)
      task <- tasks.get(id, scope).toRight(RpcError.taskNotFound(id))
      // read once, under the store's lock: the snapshot sent and whether to wait for more agree
      now <- tasks.read(task)(t =>
        if t.state.terminal then Left(RpcError.unsupported(s"task '$id' is ${t.state.wire}; read it with GetTask"))
        else Right((Option.when(t.state == TaskState.Working)(t.turn), tasks.json(t)))
      )
    yield (task, now)
    found match
      case Left(error) => write(Wire.error(request.id, error))
      case Right((task, (turn, snapshot))) =>
        write(Wire.result(request.id, ujson.Obj("task" -> snapshot)))
        // waited for outside the store's lock: inside it, a virtual thread would keep its carrier (JDK 21)
        turn.foreach { future =>
          CancelledError.catchInterrupt(future.get()) match
            case Left(_) => Thread.currentThread().interrupt()
            case Right(end) =>
              val (answer, status) = closing(request.id, task, end)
              answer.foreach(write)
              write(status)
        }

  /** The task a message starts or resumes, and its run, started; `out` hears the run's text, when streaming. */
  private def begin(params: ujson.Obj, scope: A2aScope, out: Option[Out]): Either[RpcError, (TaskRecord, AgentRun)] =
    for
      _       <- configuration(params)
      message <- params.value.get("message").flatMap(_.objOpt).toRight(RpcError.invalidParams("'message' is missing"))
      parsed  <- Request.message(message)
      started <- parsed.taskId match
        case Some(taskId) => resume(taskId, parsed, scope, out)
        case None         => start(parsed, scope, out)
    yield started

  private def configuration(params: ujson.Obj): Either[RpcError, Unit] =
    for
      settings <- Field(params, "configuration", "an object") {
        case settings: ujson.Obj => Some(settings)
        case _                   => None
      }
      config = settings.getOrElse(ujson.Obj())
      _ <- Field.historyLength(config)
      _ <- Field(config, "returnImmediately", "a boolean")(_.boolOpt)
      modes <- Field(config, "acceptedOutputModes", "an array of strings")(
        _.arrOpt.map(_.toVector.map(_.strOpt)).filter(_.forall(_.isDefined)).map(_.flatten.map(A2aServer.mediaType))
      )
      _ <-
        if modes.exists(m => m.nonEmpty && !m.exists(A2aServer.TextModes.contains)) then
          Left(RpcError.contentType("the agent answers in text/plain, which acceptedOutputModes leaves out"))
        else Right(())
    yield ()

  private def start(
    message: Request.Message,
    scope: A2aScope,
    out: Option[Out]
  ): Either[RpcError, (TaskRecord, AgentRun)] =
    val contextId = message.contextId.getOrElse(java.util.UUID.randomUUID().toString)
    val thread    = scope.threadId(contextId)
    val task      = new TaskRecord(java.util.UUID.randomUUID().toString, contextId, thread, scope)
    if message.text.trim.isEmpty then Left(RpcError.invalidParams("the message has no text or data part"))
    else if tasks.awaitingInput(thread) then
      // the task's id is not repeated here: the client that started it was given it
      Left(
        RpcError.invalidParams(
          s"context '$contextId' has a task waiting for input: answer it with a message carrying its taskId"
        )
      )
    else if !tasks.reserve(task) then
      Left(RpcError.internal("too many tasks are unfinished; send the message again when one has ended"))
    else
      val config = scope.runConfig
      val run = undoUnlessStarted(tasks.remove(task))(
        started(out match
          case Some(o) => agent.stream(thread, message.text, config)(o.listener(task))
          case None    => agent.start(thread, message.text, config)
        )
      )
      run.left.map(refused(contextId, _)).map { r =>
        tasks.started(task, r)
        task -> r
      }

  private def resume(taskId: String, message: Request.Message, scope: A2aScope, out: Option[Out]) =
    for
      task <- tasks.get(taskId, scope).toRight(RpcError.taskNotFound(taskId))
      _ <- Either.cond(
        message.contextId.forall(_ == task.contextId),
        (),
        RpcError.invalidParams(
          s"task '$taskId' belongs to context '${task.contextId}', not '${message.contextId.mkString}'"
        )
      )
      pending <- tasks.claim(task)
      run <- undoUnlessStarted(tasks.release(task, pending))(
        Interrupts
          .answers(pending, message.parts)
          .flatMap(startResume(task, _, scope, out).left.map(refused(task.contextId, _)))
      )
    yield
      tasks.resumed(task, run)
      task -> run

  private def startResume(task: TaskRecord, answers: Map[InterruptId, ujson.Value], scope: A2aScope, out: Option[Out]) =
    started(out match
      case Some(o) => agent.streamResume(task.thread, answers, scope.runConfig)(o.listener(task))
      case None    => agent.startResume(task.thread, answers, scope.runConfig)
    )

  /** `run`, with `undo` when it starts none: on a `Left`, and on a throw `started` lets through, which goes on up. */
  private def undoUnlessStarted[E](undo: => Unit)(run: => Either[E, AgentRun]): Either[E, AgentRun] =
    var ok = false
    // scalafix:off DisableSyntax.NoKeywordFinally
    try
      val result = run
      ok = result.isRight
      result
    finally if !ok then undo
    // scalafix:on DisableSyntax.NoKeywordFinally

  /** A refused start or resume as the JSON-RPC error a client can act on, hiding internals unless `exposeErrors`. */
  private def refused(contextId: String, error: LLMError): RpcError = error match
    case _: GraphError.TenantMismatch => RpcError.invalidParams(s"unknown contextId '$contextId'")
    case _: GraphError.ThreadBusy     => RpcError.unsupported(s"context '$contextId' is busy with another task")
    // a turn this server holds no task for: it was suspended or cut short before a restart, or its task was canceled
    // while it waited for input. No message continues it, so the client is told to move on.
    case _: GraphError.PendingInterrupts | _: GraphError.IncompleteRun =>
      RpcError.unsupported(
        s"context '$contextId' has an unfinished turn that this server can no longer continue: " +
          "send the message without a contextId, or with a new one"
      )
    case e: ValidationError          => RpcError.invalidParams(e.message)
    case e: GraphError.InvalidResume => RpcError.invalidParams(e.message)
    case e => RpcError.internal(if options.exposeErrors then e.message else "the agent could not start the task")

  // ---- settling a run's outcome ----

  /**
   * Records how `run` ended, once: whichever of the run's caller and a `CancelTask` gets there first does it, and the
   * other returns when it is done.
   */
  private def settle(task: TaskRecord, run: AgentRun, outcome: Result[AgentResult]): Unit =
    val (state, answer, message, pending) = outcome match
      case Right(result) => settled(task, result.status)
      case Left(_: GraphError.Cancelled) | Left(_: CancelledError) =>
        (TaskState.Canceled, None, Some(says(task, "The task was canceled.")), Vector.empty)
      case Left(error) =>
        val text = if options.exposeErrors then s"The task failed: ${error.message}" else "The task failed."
        (TaskState.Failed, None, Some(says(task, text)), Vector.empty)
    if tasks.ending(task, run) then
      // a canceled or failed turn leaves its thread incomplete; abandoning it lets the context take its next message.
      // Only then is the task settled: a client that sees it over may send that message at once.
      // scalafix:off DisableSyntax.NoKeywordFinally
      try
        if state == TaskState.Canceled || state == TaskState.Failed then
          val _ = agent.abandon(task.thread, config = task.scope.runConfig)
      finally tasks.settle(task, state, answer, message, pending)
      // scalafix:on DisableSyntax.NoKeywordFinally

  private def settled(task: TaskRecord, status: AgentStatus) = status match
    case AgentStatus.Completed(answer) => (TaskState.Completed, Some(answer), None, Vector.empty)
    case AgentStatus.Truncated(partial) =>
      (
        TaskState.Completed,
        Some(partial),
        Some(says(task, "The answer was cut off at the model's output limit.")),
        Vector.empty
      )
    case AgentStatus.Blocked(guardrail, _) =>
      (TaskState.Rejected, None, Some(says(task, s"The guardrail '$guardrail' blocked the task.")), Vector.empty)
    case AgentStatus.StepLimitReached =>
      (TaskState.Failed, None, Some(says(task, "The agent reached its step limit before answering.")), Vector.empty)
    case AgentStatus.TokenLimitReached =>
      (TaskState.Failed, None, Some(says(task, "The agent reached its token budget before answering.")), Vector.empty)
    case AgentStatus.Suspended(suspension) =>
      val pending = Interrupts.pending(suspension)
      (
        TaskState.InputRequired,
        None,
        Some(Wire.agentMessage(task.id, task.contextId, Interrupts.parts(pending))),
        pending
      )

  private def says(task: TaskRecord, text: String): ujson.Obj =
    Wire.agentMessage(task.id, task.contextId, Vector(Wire.text(text)))

  // ---- GetTask and CancelTask ----

  private def taskId(params: ujson.Obj): Either[RpcError, String] =
    params.value.get("id").flatMap(_.strOpt).filter(_.nonEmpty).toRight(RpcError.invalidParams("'id' is missing"))

  private def getTask(params: ujson.Obj, scope: A2aScope): Either[RpcError, ujson.Value] =
    for
      id   <- taskId(params)
      _    <- Field.historyLength(params)
      task <- tasks.get(id, scope).toRight(RpcError.taskNotFound(id))
    yield tasks.json(task)

  private def cancelTask(params: ujson.Obj, scope: A2aScope): Either[RpcError, ujson.Value] =
    for
      id   <- taskId(params)
      task <- tasks.get(id, scope).toRight(RpcError.taskNotFound(id))
      _    <- cancel(task)
    yield tasks.json(task)

  @scala.annotation.tailrec
  private def cancel(task: TaskRecord): Either[RpcError, Unit] = tasks.current(task) match
    case (TaskState.Working, Some(run)) =>
      run.cancel()
      Right(settle(task, run, outcome(run)))
    // answered between the two reads: look again, at the resume it started
    case (TaskState.InputRequired, _) => if tasks.cancelWaiting(task) then Right(()) else cancel(task)
    case (state, _)                   => Left(RpcError.taskNotCancelable(task.id, s"it is ${state.wire}"))

  /** Serialises a stream's writes, holding the run's text until the task itself has been written. */
  final private class Out(write: String => Unit, id: ujson.Value):
    private var opened  = false
    private var gone    = false
    private var over    = false
    private var held    = Vector.empty[String]
    private var fresh   = true
    private var attempt = -1
    private val runRef  = new AtomicReference[AgentRun](null)

    def direct(json: String): Unit = synchronized(send(json))

    /**
     * The whole answer, if there is one, and the final status. Text still to be written is dropped: a run waits only so
     * long for a slow client (`AgentRun.await`), and after the whole answer it would be added to it again.
     */
    def finish(answer: Option[String], status: String): Unit = synchronized {
      over = true
      answer.foreach(send)
      send(status)
    }

    def started(run: AgentRun, task: String): Unit = synchronized {
      runRef.set(run)
      send(task)
      opened = true
      held.foreach(send)
      held = Vector.empty
    }

    private def send(json: String): Unit =
      if !gone && Try(write(json)).isFailure then
        gone = true
        Option(runRef.get).foreach(_.cancel())

    def listener(task: TaskRecord)(event: StreamEvent): Unit = event match
      case StreamEvent.Live(_) =>
        AgentEvents.ModelCallStarted.unapply(event).foreach(_ => synchronized { fresh = true })
        AgentEvents.TextDelta.unapply(event).filter(_.text.nonEmpty).foreach { delta =>
          synchronized {
            val replace = fresh || delta.attempt != attempt
            fresh = false
            attempt = delta.attempt
            val json = Wire.result(
              id,
              Wire.artifactUpdate(task.id, task.contextId, delta.text, append = !replace, last = false)
            )
            if !opened then held = held :+ json
            else if !over then send(json)
          }
        }
      case _ => ()

object A2aServer:

  private val TextModes = Set("text/plain", "text/*", "*/*")

  /** The `Major.Minor` of a version, with the patch number A2A says to ignore. */
  private val Version = """(\d+\.\d+)(?:\.\d+)?""".r

  /** The error for a request of `version`, or `None` when it is the one the adapter speaks. */
  private def unsupported(version: Option[String]): Option[RpcError] =
    val speaks = s"this agent speaks A2A ${A2aAgentCard.ProtocolVersion}"
    version.map(_.trim).filter(_.nonEmpty) match
      case Some(Version(A2aAgentCard.ProtocolVersion)) => None
      case Some(Version(other)) => Some(RpcError.versionNotSupported(s"A2A $other is not supported: $speaks"))
      case Some(_) => Some(RpcError.versionNotSupported(s"the A2A-Version is not a Major.Minor version: $speaks"))
      case None =>
        Some(RpcError.versionNotSupported(s"the request has no A2A-Version, which means 0.3: $speaks"))

  /**
   * An accepted output mode as the media type it names: without parameters such as `; charset=utf-8`, and in lower
   * case, since type and subtype are case-insensitive (RFC 9110, 8.3.1).
   */
  private def mediaType(mode: String): String =
    mode.takeWhile(_ != ';').trim.toLowerCase(java.util.Locale.ROOT)

  /**
   * A server for `agent`, refused when `card` is not valid ([[A2aAgentCard.validated]]) or one of `options.maxTasks`,
   * `maxTasksPerTenant`, `inputTimeout`, `maxRequestChars` and `maxImmediateTasks` is not positive.
   */
  @Experimental
  def apply(agent: Agent, card: A2aAgentCard, options: A2aOptions = A2aOptions.default): Result[A2aServer] =
    def positive(name: String, value: Long) =
      Either.cond(value > 0, (), ValidationError(s"a2a.$name", s"must be positive, was $value"))
    for
      _     <- positive("maxTasks", options.maxTasks)
      _     <- positive("maxTasksPerTenant", options.maxTasksPerTenant)
      _     <- positive("inputTimeout", options.inputTimeout.toNanos)
      _     <- positive("maxRequestChars", options.maxRequestChars)
      _     <- positive("maxImmediateTasks", options.maxImmediateTasks)
      valid <- card.validated
    yield new A2aServer(agent, valid, options)
