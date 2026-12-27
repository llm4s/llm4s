package org.llm4s.agent.a2a

import java.time.Instant
import java.time.temporal.ChronoUnit
import scala.util.Try

/**
 * What a `ListTasks` request asks for: the tasks of `contextId`, in the state named `status`, updated at `since` or
 * later, each when given; of those, the first `pageSize` updated before `before`, the last page's end.
 */
final private[a2a] case class TaskQuery(
  contextId: Option[String],
  status: Option[String],
  since: Option[Instant],
  before: Option[Instant],
  pageSize: Int,
  artifacts: Boolean
):
  /** Whether `task` is one asked for, on any page. */
  def matches(task: TaskRecord): Boolean =
    contextId.forall(_ == task.contextId) && status.forall(_ == task.state.wire) &&
      since.forall(!task.updated.isBefore(_))

private[a2a] object TaskQuery:

  val DefaultPageSize = 50
  val MaxPageSize     = 100

  /** The states a client may ask for: those a task here can have, and the one A2A has besides, which matches none. */
  private val States = TaskState.values.map(_.wire).toSet + "TASK_STATE_AUTH_REQUIRED"

  /** `params` as a query. A filter that cannot be read is refused: ignored, it would list more than was asked for. */
  def of(params: ujson.Obj): Either[RpcError, TaskQuery] =
    def field[A](name: String, form: String)(read: ujson.Value => Option[A]): Either[RpcError, Option[A]] =
      params.value.get(name).filterNot(_.isNull) match
        case None        => Right(None)
        case Some(value) => read(value).map(Some(_)).toRight(RpcError.invalidParams(s"'$name' must be $form"))
    for
      contextId <- field("contextId", "a string")(_.strOpt)
      status    <- field("status", "a task state")(_.strOpt.filter(s => States(s) || s == Unspecified))
      since     <- field("statusTimestampAfter", "an ISO 8601 timestamp")(_.strOpt.flatMap(instant))
      size <- field("pageSize", s"a whole number from 1 to $MaxPageSize")(
        _.numOpt.filter(n => n.isWhole && n >= 1 && n <= MaxPageSize).map(_.toInt)
      )
      before    <- field("pageToken", "a nextPageToken of this agent")(_.strOpt.flatMap(cursor))
      artifacts <- field("includeArtifacts", "a boolean")(_.boolOpt)
    yield TaskQuery(
      contextId.filter(_.nonEmpty),
      status.filter(_ != Unspecified),
      since,
      before.flatten,
      size.getOrElse(DefaultPageSize),
      artifacts.contains(true)
    )

  /** The token of the page after a task updated at `last`: that time, in microseconds. */
  def token(last: Instant): String = ChronoUnit.MICROS.between(Instant.EPOCH, last).toString

  /** A token's time; an empty token is one that is not set, as in A2A's Protocol Buffer definition. */
  private def cursor(token: String): Option[Option[Instant]] =
    if token.isEmpty then Some(None)
    else token.toLongOption.map(micros => Some(Instant.EPOCH.plus(micros, ChronoUnit.MICROS)))

  private def instant(text: String): Option[Instant] = Try(Instant.parse(text)).toOption

  private val Unspecified = "TASK_STATE_UNSPECIFIED"
