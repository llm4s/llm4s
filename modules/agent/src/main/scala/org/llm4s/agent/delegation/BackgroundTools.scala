package org.llm4s.agent.delegation

import org.llm4s.agent.{ AgentId, AgentTraceSpans }
import org.llm4s.agent.events.{ BackgroundTaskStarted, SubagentEvents }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.{ ModelContext, PromptSection }
import org.llm4s.agent.graph.tool.*
import org.llm4s.agent.graph.toolloop.{ AgentInput, ToolLoop }
import org.llm4s.error.ValidationError
import org.llm4s.toolapi.{ Schema, SchemaDefinition, StringSchema }
import org.llm4s.types.Result
import upickle.default.ReadWriter

import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.duration.*

/** Model tools over real background child threads. No report or task registry is kept on the parent. */
final private[agent] class BackgroundTools(
  subagents: Vector[BoundAgent[?, ?]],
  config: DelegationConfig,
  background: BackgroundConfig,
  parentAgent: AgentId,
  depth: Int,
  maxSteps: Int,
  turnTaskNames: Set[String],
  catalog: BackgroundCatalog,
  driver: BackgroundDriver
):
  private val eligible = if depth == 0 then subagents.filter(_.definition.backgroundEligible) else Vector.empty
  private val shaped   = eligible.filter(_.definition.takesTaskRequest)
  private val typed    = eligible.filterNot(_.definition.takesTaskRequest)

  val startNames: Set[String] = if depth == 0 then BackgroundTools.startNames(eligible.map(_.definition)) else Set.empty

  val tools: Vector[AgentTool[?]] =
    if depth != 0 then Vector.empty
    else
      val starts = Option
        .when(shaped.nonEmpty)(
          BackgroundTool(BackgroundTools.startSpec(shaped.map(_.definition)), config.maxReportBytes) { (args, ctx) =>
            sharedStart(args, ctx)
          }
        )
        .toVector ++ typed.map { bound =>
        BackgroundTool(BackgroundTools.typedStartSpec(bound.definition), config.maxReportBytes) { (input, ctx) =>
          start(bound, input, ctx)
        }
      }
      starts ++ Vector(
        BackgroundTool(BackgroundTools.checkSpec, config.maxReportBytes)((args, ctx) => check(args, ctx)),
        BackgroundTool(BackgroundTools.listSpec, config.maxReportBytes)((args, ctx) => list(args, ctx)),
        BackgroundTool(BackgroundTools.cancelSpec, config.maxReportBytes)((args, ctx) => cancel(args, ctx))
      )

  private def error(message: String): ToolOutcome =
    ToolOutcome.Error(ToolErrors.bounded(message, config.maxReportBytes))
  private def json(value: ujson.Value): ToolOutcome    = ToolOutcome.success(ToolContent.Json(value))
  private def childConfig(ctx: ToolContext): RunConfig = ctx.run.config.withTenantId(ctx.run.config.tenantId)

  private def sharedStart(args: BackgroundTools.StartCall, ctx: ToolContext): ToolOutcome =
    shaped.find(_.id.value == args.subagent_type) match
      case None => error(s"no background-eligible subagent '${args.subagent_type}' takes a task description")
      case Some(bound) =>
        TaskTools.fromRequest(TaskRequest(args.description))(using bound.definition.inputCodec) match
          case Left(problem) => error(problem)
          case Right(input)  => start(bound, input, ctx)

  private def start[I, O](bound: BoundAgent[I, O], input: I, ctx: ToolContext): ToolOutcome =
    val name     = bound.id.value
    val position = TaskTools.positionInTurn(ctx, turnTaskNames)
    if position > config.maxTasksPerTurn then
      error(
        s"background task for subagent '$name' refused: this turn's task calls are over maxTasksPerTurn = ${config.maxTasksPerTurn}"
      )
    else
      val startedAt = bound.agent.runtime.now()
      BackgroundLimits.at(
        bound.definition.inheritance.budget,
        maxSteps,
        bound.definition.ownMaxSteps,
        background,
        ctx,
        startedAt
      ) match
        case Left(problem) => error(problem)
        case Right(grant) =>
          val callSpan = AgentTraceSpans.toolCall(
            AgentTraceSpans.run(
              ctx.run.position.threadId,
              ctx.run.position.runId,
              ctx.run.position.fencingToken,
              ctx.run.config.traceContext
            ),
            ctx.idempotencyKey
          )
          val origin = RunOrigin(
            ctx.run.position.threadId,
            ctx.idempotencyKey,
            bound.id,
            startedAt,
            depth + 1,
            Some(callSpan),
            Some(parentAgent)
          )
          val query    = AgentInput(bound.definition.rendered(input))
          val digest   = DelegationKeys.digest(query)
          val child    = ThreadId.child(origin.parent, origin.agent, origin.call)
          val existing = bound.agent.runtime.storedCheckpoint(child, childConfig(ctx))
          existing match
            case Left(error) => ToolOutcome.Fatal(error)
            case Right(None) =>
              unsettled(ctx, bound) match
                case Left(error) => ToolOutcome.Fatal(error)
                case Right(count) if count >= background.maxBackgroundTasks =>
                  error(
                    s"background task refused: maxBackgroundTasks = ${background.maxBackgroundTasks} unsettled children"
                  )
                case Right(_) => register(bound, input, origin, grant, digest, ctx)
            case Right(Some(_)) => register(bound, input, origin, grant, digest, ctx)

  private def register[I, O](
    bound: BoundAgent[I, O],
    input: I,
    origin: RunOrigin,
    grant: ChildGrant,
    digest: String,
    ctx: ToolContext
  ): ToolOutcome =
    val timeout = grant.deadline.map(d => java.time.Duration.between(origin.startedAt, d).toNanos.nanos)
    val runConfig = RunConfig(
      tenantId = ctx.run.config.tenantId,
      principal = ctx.run.config.principal,
      budgets = ctx.run.config.budgets
        .withTimeout(timeout)
        .withMaxTokens(grant.tokens)
        .withMaxConcurrency(grant.concurrency.getOrElse(ctx.run.config.budgets.maxConcurrency)),
      childRetention = config.childRetention,
      traceContext = origin.trace
    )
    driver.register(
      bound,
      input,
      origin,
      runConfig,
      grant,
      digest,
      ctx.run.position.fencingToken,
      parentRun = Some(ctx.run.position.runId)
    ) match
      case Left(problem: ValidationError) => error(problem.message)
      case Left(error)                    => ToolOutcome.Fatal(error)
      case Right(id) =>
        bound.agent.runtime.storedCheckpoint(id, runConfig) match
          case Left(error) => ToolOutcome.Fatal(error)
          case Right(None) =>
            ToolOutcome.Fatal(ValidationError("task_id", s"registered child '${id.value}' disappeared"))
          case Right(Some(checkpoint)) =>
            val ref   = ChildRef(id, RunId(checkpoint.runId), bound.id, Some(ctx.toolCallId), origin.depth)
            val event = BackgroundTaskStarted(ref)
            if ctx.run.usage.backgroundStarted(id) then SubagentEvents.BackgroundTaskStarted.emit(ctx.run, event)
            json(
              ujson.Obj(
                "task_id"       -> BackgroundTools.taskId(id),
                "subagent_type" -> bound.id.value,
                "status"        -> "running"
              )
            )

  private def unsettled(ctx: ToolContext, bound: BoundAgent[?, ?]): Result[Int] =
    allChildren(ctx.run.position.threadId, ctx.run.config, bound.agent.runtime).map(
      _.count(c =>
        c.origin.isBackground && (c.status == CheckpointStatus.Running || c.status == CheckpointStatus.Suspended)
      )
    )

  private def allChildren(parent: ThreadId, config: RunConfig, runtime: GraphRuntime): Result[Vector[ChildThread]] =
    def page(after: Option[ThreadId], acc: Vector[ChildThread]): Result[Vector[ChildThread]] =
      runtime.children(parent, after, 100, config).flatMap { found =>
        val all = acc ++ found
        if found.size < 100 then Right(all) else page(found.lastOption.map(_.threadId), all)
      }
    page(None, Vector.empty)

  final private case class Resolved(bound: BoundAgent[?, ?], checkpoint: Checkpoint, execution: Execution)

  private def resolve(taskId: String, ctx: ToolContext): Result[Resolved] =
    for
      _           <- BackgroundTools.validTaskId(taskId)
      originAgent <- AgentId.of(taskId.takeWhile(_ != '/')).left.map(e => ValidationError("task_id", e.message))
      parent = ctx.run.position.threadId
      child  = ThreadId(s"${parent.value}/~task/$taskId")
      // The first catalog member supplies only the runtime/store for tenant-safe lookup; the graph comes from origin.
      probe <- catalog.probe.toRight(ValidationError("task_id", "no background subagents are bound"))
      checkpoint <- probe.agent.runtime
        .storedCheckpoint(child, ctx.run.config)
        .flatMap(
          _.toRight(ValidationError("task_id", s"unknown background task '$taskId'"))
        )
      origin <- checkpoint.origin.toRight(ValidationError("task_id", s"'$taskId' is not a background child"))
      _ <- Either.cond(
        origin.parent == parent && origin.background.nonEmpty && origin.agent == originAgent,
        (),
        ValidationError("task_id", s"'$taskId' is not this thread's background child")
      )
      bound     <- catalog.resolve(origin)
      execution <- restoreResolved(bound, child, ctx)
    yield Resolved(bound, checkpoint, execution)

  private def restoreResolved[I, O](bound: BoundAgent[I, O], child: ThreadId, ctx: ToolContext): Result[Execution] =
    bound.agent.runtime.childAtRest(child, bound.agent.loop.graph, ctx.run.config).flatMap {
      case Some((_, execution)) => Right(execution)
      case None                 => Left(ValidationError("task_id", s"unknown background task '${child.value}'"))
    }

  private def check(args: BackgroundTools.TaskIdCall, ctx: ToolContext): ToolOutcome =
    resolve(args.task_id, ctx) match
      case Left(problem)   => error(problem.message)
      case Right(resolved) => terminalCheck(resolved.bound, resolved, ctx)

  private def terminalCheck[I, O](bound: BoundAgent[I, O], resolved: Resolved, ctx: ToolContext): ToolOutcome =
    val child = ThreadId(resolved.checkpoint.threadId)
    if resolved.checkpoint.status == CheckpointStatus.Running then
      driver.ensureRunning(bound, child, ctx.run.config) match
        case Left(_: GraphError.ThreadBusy) => ()
        case Left(error)                    => return ToolOutcome.Fatal(error)
        case Right(_)                       => ()
    // Re-read after an ownership attempt so a fast child is reported terminal when it has already settled.
    bound.agent.runtime.childAtRest(child, bound.agent.loop.graph, ctx.run.config) match
      case Left(error) => ToolOutcome.Fatal(error)
      case Right(None) => error("background task disappeared")
      case Right(Some((checkpoint, execution))) =>
        val status = BackgroundTools.status(checkpoint)
        checkpoint.status match
          case CheckpointStatus.Running | CheckpointStatus.Suspended =>
            json(
              ujson.Obj(
                "task_id"       -> BackgroundTools.taskId(child),
                "subagent_type" -> bound.id.value,
                "status"        -> status
              )
            )
          case CheckpointStatus.Completed | CheckpointStatus.Failed =>
            val ref = ChildRef(
              child,
              RunId(checkpoint.runId),
              bound.id,
              Some(ctx.toolCallId),
              checkpoint.origin.fold(1)(_.depth)
            )
            bound.backgroundOutcome(checkpoint, execution, ref, ctx.run.config) match
              case Left(error) => ToolOutcome.Fatal(error)
              case Right((outcome, usage, ended)) =>
                val result = ujson.Obj(
                  "task_id"       -> BackgroundTools.taskId(child),
                  "subagent_type" -> bound.id.value,
                  "status"        -> status
                )
                outcome match
                  case TaskOutcome.Reported(report, _, _) =>
                    val reportJson = upickle.default.writeJs(report)(using bound.definition.outputCodec)
                    val bytes      = ToolErrors.storedText(reportJson).getBytes(StandardCharsets.UTF_8).length
                    if bytes > config.maxReportBytes then
                      // An oversized terminal report still commits a collecting tool error, so its usage/event follow it.
                      collect(checkpoint, child, usage, ended, result, ctx) match
                        case fatal: ToolOutcome.Fatal => fatal
                        case _ =>
                          error(
                            s"subagent '${bound.id.value}' report over ${config.maxReportBytes} bytes ($bytes); child thread ${child.value}"
                          )
                    else
                      result("report") = reportJson
                      collect(checkpoint, child, usage, ended, result, ctx)
                  case TaskOutcome.Refused(_, reason, _) =>
                    result("error") = reason.describe
                    collect(checkpoint, child, usage, ended, result, ctx)
                  case TaskOutcome.Suspended(_, _) =>
                    result("status") = "waiting"
                    json(result)
                  case TaskOutcome.NotStarted(_, reason) =>
                    result("error") = reason.describe
                    json(result)

  private def collect(
    checkpoint: Checkpoint,
    child: ThreadId,
    usage: org.llm4s.llmconnect.model.UsageSummary,
    ended: org.llm4s.agent.events.TaskEnded,
    result: ujson.Obj,
    ctx: ToolContext
  ): ToolOutcome =
    // Resolve the graph again through the actual bound agent to keep collection and report on the same child.
    catalog.resolve(checkpoint.origin.get) match
      case Left(error) => ToolOutcome.Fatal(error)
      case Right(bound) =>
        bound.agent.runtime.collectBackgroundChild(
          child,
          bound.agent.loop.graph,
          ctx.idempotencyKey,
          ctx.run.config
        ) match
          // A concurrent collector owns the child claim: read the report without collecting a second time.
          case Left(_: GraphError.ThreadBusy) => json(result)
          case Left(error)                    => ToolOutcome.Fatal(error)
          case Right((_, authorized)) if authorized =>
            if ctx.run.usage.mergeBackground(usage, child) then SubagentEvents.TaskEnded.emit(ctx.run, ended)
            json(result)
          case Right(_) => json(result)

  private def cancel(args: BackgroundTools.TaskIdCall, ctx: ToolContext): ToolOutcome =
    resolve(args.task_id, ctx) match
      case Left(problem)   => error(problem.message)
      case Right(resolved) => cancelResolved(resolved.bound, resolved.checkpoint, ctx)

  private def cancelResolved[I, O](bound: BoundAgent[I, O], checkpoint: Checkpoint, ctx: ToolContext): ToolOutcome =
    val child = ThreadId(checkpoint.threadId)
    driver.cancel(bound, child, ctx.run.config) match
      case Left(error) => ToolOutcome.Fatal(error)
      case Right(_) =>
        bound.agent.runtime.storedCheckpoint(child, ctx.run.config) match
          case Left(error) => ToolOutcome.Fatal(error)
          case Right(None) => error("background task disappeared")
          case Right(Some(latest)) =>
            json(ujson.Obj("task_id" -> BackgroundTools.taskId(child), "status" -> BackgroundTools.status(latest)))

  private def list(args: BackgroundTools.ListCall, ctx: ToolContext): ToolOutcome =
    args.status.filterNot(BackgroundTools.Statuses.contains) match
      case Some(bad) => error(s"unknown background task status '$bad'")
      case None =>
        catalog.probe match
          case None => json(ujson.Obj("tasks" -> ujson.Arr()))
          case Some(probe) =>
            allChildren(ctx.run.position.threadId, ctx.run.config, probe.agent.runtime) match
              case Left(error) => ToolOutcome.Fatal(error)
              case Right(children) =>
                val ours = children.filter(c => c.origin.isBackground && c.origin.parent == ctx.run.position.threadId)
                val driven =
                  ours.filter(_.status == CheckpointStatus.Running).foldLeft[Result[Unit]](Right(())) { (acc, child) =>
                    acc.flatMap(_ =>
                      catalog.resolve(child.origin).flatMap(bound => driveResolved(bound, child.threadId, ctx))
                    )
                  }
                driven match
                  case Left(_: GraphError.ThreadBusy) => jsonList(ours, args.status, ctx)
                  case Left(error)                    => ToolOutcome.Fatal(error)
                  case Right(_)                       => jsonList(ours, args.status, ctx)

  private def driveResolved[I, O](bound: BoundAgent[I, O], child: ThreadId, ctx: ToolContext): Result[Unit] =
    driver.ensureRunning(bound, child, ctx.run.config) match
      case Left(_: GraphError.ThreadBusy) => Right(())
      case other                          => other

  private def jsonList(children: Vector[ChildThread], filter: Option[String], ctx: ToolContext): ToolOutcome =
    catalog.probe match
      case None => json(ujson.Obj("tasks" -> ujson.Arr()))
      case Some(_) =>
        val statuses = children.foldLeft[Result[Vector[(ChildThread, String)]]](Right(Vector.empty)) { (acc, child) =>
          acc.flatMap(found => storedStatus(child, ctx.run.config).map(status => found :+ (child -> status)))
        }
        statuses match
          case Left(error) => ToolOutcome.Fatal(error)
          case Right(found) =>
            val tasks = found.filter((_, status) => filter.forall(_ == status)).map { (child, status) =>
              ujson.Obj(
                "task_id"       -> BackgroundTools.taskId(child.threadId),
                "subagent_type" -> child.origin.agent.value,
                "status"        -> status,
                "started_at"    -> child.origin.startedAt.toString
              )
            }
            json(ujson.Obj("tasks" -> ujson.Arr.from(tasks)))

  private def storedStatus(child: ChildThread, config: RunConfig): Result[String] =
    if child.status != CheckpointStatus.Failed then Right(BackgroundTools.status(child))
    else
      catalog.probe match
        case None => Right("failed")
        case Some(probe) =>
          probe.agent.runtime.storedCheckpoint(child.threadId, config).map {
            case Some(checkpoint) => BackgroundTools.status(checkpoint)
            case None             => "failed"
          }

  def prompt(context: ModelContext): Result[Vector[PromptSection]] =
    if depth != 0 then Right(Vector.empty)
    else
      catalog.probe match
        case None => Right(Vector.empty)
        case Some(probe) =>
          allChildren(context.run.position.threadId, context.run.config, probe.agent.runtime).flatMap { children =>
            val backgroundChildren =
              children.filter(c => c.origin.isBackground && c.origin.parent == context.run.position.threadId)
            // Reads are the B2 re-drive trigger for orphans left by a different replan.
            backgroundChildren
              .filter(_.status == CheckpointStatus.Running)
              .foldLeft[Result[Unit]](Right(())) { (acc, child) =>
                acc.flatMap(_ =>
                  catalog.resolve(child.origin).flatMap(bound => driveModel(bound, child.threadId, context))
                )
              }
              .flatMap { _ =>
                val visible = backgroundChildren.filter { child =>
                  if child.status == CheckpointStatus.Running || child.status == CheckpointStatus.Suspended then true
                  else collected(child, context.run.config).getOrElse(false) == false
                }
                if visible.isEmpty then Right(Vector.empty)
                else
                  visible
                    .foldLeft[Result[Vector[String]]](Right(Vector.empty)) { (acc, child) =>
                      acc.flatMap(lines =>
                        storedStatus(child, context.run.config).map(status =>
                          lines :+ s"- ${BackgroundTools.taskId(child.threadId)} | ${child.origin.agent.value} | $status"
                        )
                      )
                    }
                    .map { lines =>
                      val text = ("## Background tasks" +:
                        "Tasks can complete without any message being written to this conversation. Use check_task to read a result; never wait in a loop." +: lines)
                        .mkString("\n")
                      Vector(PromptSection("background-tasks", text, cacheable = false))
                    }
              }
          }

  private def driveModel[I, O](bound: BoundAgent[I, O], child: ThreadId, context: ModelContext): Result[Unit] =
    driver.ensureRunning(bound, child, context.run.config) match
      case Left(_: GraphError.ThreadBusy) => Right(())
      case other                          => other

  private def collected(child: ChildThread, config: RunConfig): Result[Boolean] =
    catalog.resolve(child.origin).flatMap(bound => collectedResolved(bound, child.threadId, config))

  private def collectedResolved[I, O](bound: BoundAgent[I, O], child: ThreadId, config: RunConfig): Result[Boolean] =
    bound.agent.runtime.childAtRest(child, bound.agent.loop.graph, config).flatMap {
      case None                 => Right(false)
      case Some((_, execution)) => execution.state.get(DelegationKeys.collected).map(_.nonEmpty)
    }

final private class BackgroundTool[A](base: AgentToolSpec[A], val maxErrorBytes: Int)(
  run: (A, ToolContext) => ToolOutcome
) extends AgentTool[A]
    with BoundedErrors:
  def spec: AgentToolSpec[A]                              = base
  def execute(args: A, context: ToolContext): ToolOutcome = run(args, context)

private[agent] object BackgroundTools:
  final case class StartCall(subagent_type: String, description: String) derives ReadWriter
  final case class TaskIdCall(task_id: String) derives ReadWriter
  final case class ListCall(status: Option[String] = None) derives ReadWriter

  val StartTask              = "start_task"
  val CheckTask              = "check_task"
  val ListTasks              = "list_tasks"
  val CancelTask             = "cancel_task"
  val ReadNames: Set[String] = Set(CheckTask, ListTasks, CancelTask)
  val Statuses: Set[String]  = Set("running", "waiting", "completed", "failed", "cancelled")
  private val IdPattern      = "^[a-zA-Z0-9_-]{1,52}/[0-9a-fA-F]{24}$".r

  def startToolName(definition: TypedAgent[?, ?]): String =
    if definition.takesTaskRequest then StartTask else s"${StartTask}_${definition.id.value}"
  def startNames(definitions: Vector[TypedAgent[?, ?]]): Set[String] = definitions.map(startToolName).toSet
  def allNames(definitions: Vector[TypedAgent[?, ?]]): Set[String] =
    startNames(definitions.filter(_.backgroundEligible)) ++ ReadNames

  def startSpec(shaped: Vector[TypedAgent[?, ?]]): AgentToolSpec[StartCall] =
    val schema = Schema
      .`object`[StartCall]("Start a background task for one subagent")
      .withRequiredField(
        "subagent_type",
        StringSchema("The background-eligible subagent").withEnum(shaped.map(_.id.value))
      )
      .withRequiredField("description", Schema.string("The self-contained task"))
    AgentToolSpec(
      StartTask,
      "Starts an eligible subagent without waiting for its report; returns its durable task id.",
      schema
    )
      .withResources(args => Vector(ToolResource(Operation.Invoke, s"task:${args.subagent_type}")))
      .withLocks(_ => Set(LockKey("background-start")))

  def typedStartSpec[I](definition: TypedAgent[I, ?]): AgentToolSpec[I] =
    AgentToolSpec(
      startToolName(definition),
      s"Starts this subagent in the background: ${definition.description}",
      definition.inputSchema
    )(using definition.inputCodec)
      .withResources(_ => Vector(ToolResource(Operation.Invoke, s"task:${definition.id.value}")))
      .withLocks(_ => Set(LockKey("background-start")))

  private val idSchema: SchemaDefinition[TaskIdCall] = Schema
    .`object`[TaskIdCall]("A background task id")
    .withRequiredField("task_id", Schema.string("The <subagent>/<24 hex> task id returned by start_task"))

  def checkSpec: AgentToolSpec[TaskIdCall] =
    AgentToolSpec(
      CheckTask,
      "Reads a background task without waiting; a terminal read collects its result once.",
      idSchema
    )

  def cancelSpec: AgentToolSpec[TaskIdCall] =
    AgentToolSpec(CancelTask, "Settles a background task as cancelled without collecting its report.", idSchema)
      .withResources(args =>
        agentSegment(args.task_id).map(agent => ToolResource(Operation.Invoke, s"task:$agent")).toVector
      )

  def listSpec: AgentToolSpec[ListCall] =
    val schema = Schema
      .`object`[ListCall]("List background tasks")
      .withOptionalField("status", StringSchema("Optional status filter").withEnum(Statuses.toVector.sorted))
    AgentToolSpec(
      ListTasks,
      "Lists this thread's background task ids and statuses, without reports or collection.",
      schema
    )

  def specs(definitions: Vector[TypedAgent[?, ?]]): Vector[AgentToolSpec[?]] =
    val eligible = definitions.filter(_.backgroundEligible)
    val shaped   = eligible.filter(_.takesTaskRequest)
    val typed    = eligible.filterNot(_.takesTaskRequest)
    Option.when(shaped.nonEmpty)(startSpec(shaped)).toVector ++ typed.map(d => typedStartSpec(d)) ++ Vector(
      checkSpec,
      listSpec,
      cancelSpec
    )

  def validTaskId(id: String): Result[Unit] =
    Either.cond(IdPattern.matches(id), (), ValidationError("task_id", s"malformed background task id '$id'"))
  def agentSegment(id: String): Option[String] = Option.when(IdPattern.matches(id))(id.takeWhile(_ != '/'))
  def taskId(child: ThreadId): String = {
    val delimiter = "/~task/"
    val suffix    = child.value.lastIndexOf(delimiter)
    if suffix < 0 then child.value else child.value.substring(suffix + delimiter.length)
  }

  def status(checkpoint: Checkpoint): String = checkpoint.status match
    case CheckpointStatus.Running   => "running"
    case CheckpointStatus.Suspended => "waiting"
    case CheckpointStatus.Completed => "completed"
    case CheckpointStatus.Failed =>
      checkpoint.outcome match
        case Some(RunOutcome.Failed(kind, _)) if kind.equalsIgnoreCase("Cancelled") => "cancelled"
        case _                                                                      => "failed"
  def status(child: ChildThread): String =
    if child.status == CheckpointStatus.Failed then "failed"
    else if child.status == CheckpointStatus.Running then "running"
    else if child.status == CheckpointStatus.Suspended then "waiting"
    else "completed"

private[delegation] object BackgroundLimits:
  def at(
    budget: TaskBudget,
    parentMaxSteps: Int,
    ownMaxSteps: Option[Int],
    config: BackgroundConfig,
    ctx: ToolContext,
    now: Instant
  ): Either[String, ChildGrant] =
    val steps  = budget.maxSteps.orElse(ownMaxSteps).getOrElse(parentMaxSteps)
    val parent = ctx.run.config.budgets
    val remaining: Either[String, Option[Long]] = parent.maxTokens match
      case None => Right(None)
      case Some(max) =>
        ToolLoop.runTokens(ctx.state, ctx.run) match
          case Left(error) => Left(error.message)
          case Right(used) =>
            val left = max - used
            if left <= 0 then Left("the parent run has no tokens left to start a background child")
            else Right(Some(left))
    remaining.map { left =>
      val tokens   = (budget.maxTokens ++ left).reduceOption(_ min _)
      val lifetime = budget.timeout.fold(config.maxLifetime)(_.min(config.maxLifetime))
      ChildGrant(
        Some(steps),
        tokens,
        Some(now.plusNanos(lifetime.toNanos)),
        Some(budget.maxConcurrency.fold(parent.maxConcurrency)(_.min(parent.maxConcurrency)))
      )
    }
