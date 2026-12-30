package org.llm4s.agent.a2a

import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.types.Result
import org.llm4s.util.Redaction

import scala.collection.mutable

/**
 * The remote side of one message, put together from what the agent sends about it: a task and its updates, or a plain
 * message. `onUpdate` hears each change. Used by one thread at a time.
 */
final private[a2a] class RemoteTask(onUpdate: A2aUpdate => Unit):
  import RemoteTask.*

  private var taskId    = Option.empty[String]
  private var contextId = Option.empty[String]
  private var lastState = Option.empty[A2aTaskState]
  private var status    = Vector.empty[Part]
  private var replied   = false // with a message in place of a task
  private val artifacts = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[Part]]

  def id: Option[String] = taskId

  /** Whether there is nothing more to wait for. */
  def settled: Boolean = replied || lastState.exists(_.settled)

  /** Takes in one `SendMessage` or stream result: a `task`, `message`, `statusUpdate` or `artifactUpdate`. */
  def receive(result: Json): Result[Unit] =
    for
      task     <- result.obj("task")
      message  <- result.obj("message")
      status   <- result.obj("statusUpdate")
      artifact <- result.obj("artifactUpdate")
      _ <- (task, message, status, artifact) match
        case (Some(t), _, _, _) => whole(t)
        case (_, Some(m), _, _) => reply(m)
        case (_, _, Some(s), _) => belongs(s, "taskId").flatMap(_ => update(s))
        case (_, _, _, Some(a)) => belongs(a, "taskId").flatMap(_ => piece(a))
        case _ => Left(ValidationError("a2a.response", "the result is neither a task, a message nor an update of one"))
    yield ()

  /** A whole task, as `SendMessage`, a stream's first event, `GetTask` and `CancelTask` give it. */
  def whole(task: Json): Result[Unit] =
    for
      _     <- belongs(task, "id")
      _     <- update(task)
      found <- task.objects("artifacts")
      _     <- each(found)(store(_, append = false))
    yield ()

  private def belongs(json: Json, idField: String): Result[Unit] =
    for
      id      <- json.string(idField)
      context <- json.optString("contextId")
      _ <- Either.cond(
        taskId.forall(_ == id),
        (),
        ValidationError("a2a.response", "the agent answered with another task than the one it started")
      )
    yield
      contextId = context.orElse(contextId)
      if taskId.isEmpty then
        taskId = Some(id)
        onUpdate(A2aUpdate.Started(id, contextId))

  private def reply(message: Json): Result[Unit] =
    for
      context <- message.optString("contextId")
      found   <- parts(message)
    yield
      contextId = context.orElse(contextId)
      status = found
      replied = true
      onUpdate(A2aUpdate.Status(A2aTaskState.Completed, textOf(found)))

  private def update(json: Json): Result[Unit] =
    for
      status  <- json.obj("status").flatMap(_.toRight(ValidationError("a2a.response", "a task has no status")))
      wire    <- status.string("state")
      message <- status.obj("message")
      found   <- message.fold[Result[Vector[Part]]](Right(Vector.empty))(parts)
      state <- A2aTaskState.values
        .find(_.wire == wire)
        .toRight(ValidationError("a2a.response", "a task is in a state that A2A 1.0 does not have"))
    yield
      lastState = Some(state)
      this.status = found
      onUpdate(A2aUpdate.Status(state, textOf(found)))

  private def piece(json: Json): Result[Unit] =
    for
      append   <- json.boolean("append")
      artifact <- json.obj("artifact")
      _        <- each(artifact.toVector)(store(_, append))
    yield ()

  private def store(artifact: Json, append: Boolean): Result[Unit] =
    for
      id    <- artifact.string("artifactId")
      found <- parts(artifact)
    yield
      val stored = artifacts.getOrElseUpdate(id, mutable.ArrayBuffer.empty)
      if !append then stored.clear()
      stored ++= found
      onUpdate(A2aUpdate.Text(id, textOf(found).getOrElse(""), append))

  /** The answer of a settled task, or why it has none. */
  def answer: Result[A2aAnswer] =
    val state = if replied then Some(A2aTaskState.Completed) else lastState
    (state, taskId) match
      case (Some(state @ (A2aTaskState.Completed | A2aTaskState.InputRequired)), _) =>
        val texts = artifacts.values.flatMap(parts => textOf(parts)).toVector
        Right(
          A2aAnswer(
            state,
            if texts.nonEmpty then texts.mkString("\n") else textOf(status).getOrElse(""),
            textOf(status),
            taskId,
            contextId,
            (artifacts.values.flatten ++ status).collect { case Part.Other(name) => name }.toVector
          )
        )
      case (Some(state), Some(id)) if state.settled =>
        Left(A2aError.NotCompleted(state, id, contextId, textOf(status).map(Redaction.safeBody(_))))
      case _ => Left(lost(None))

  /** The error for an answer that was lost for `cause`, or because the reply just ended. */
  def lost(cause: Option[LLMError]): LLMError =
    taskId.fold(cause.getOrElse(ValidationError("a2a.response", "the reply ended without a task or a message")))(
      A2aError.NoAnswer(_, contextId, lastState, cause)
    )

  def state: Option[A2aTaskState] = lastState

private[a2a] object RemoteTask:

  /** A part of a message or an artifact: its text, or the name of what else it is. */
  enum Part:
    case Text(value: String)
    case Other(name: String)

  /** The text of `parts` joined as it is: a streamed artifact's parts are pieces of one text. */
  private def textOf(parts: Iterable[Part]): Option[String] =
    val texts = parts.collect { case Part.Text(value) => value }
    Option.when(texts.nonEmpty)(texts.mkString)

  private def parts(json: Json): Result[Vector[Part]] = json.objects("parts").flatMap { all =>
    all.foldLeft[Result[Vector[Part]]](Right(Vector.empty))((done, p) => done.flatMap(d => part(p).map(d :+ _)))
  }

  private def part(json: Json): Result[Part] =
    if json.has("text") then json.optString("text").map(text => Part.Text(text.getOrElse("")))
    else
      for
        file <- json.optString("filename")
        kind <- json.optString("mediaType")
      yield
        val what = if json.has("data") then "data" else if json.has("url") then "file link" else "file"
        Part.Other((Vector(what) ++ file ++ kind.map(k => s"($k)")).mkString(" "))

  private def each[A](all: Vector[A])(f: A => Result[Unit]): Result[Unit] =
    all.foldLeft[Result[Unit]](Right(()))((done, a) => done.flatMap(_ => f(a)))
