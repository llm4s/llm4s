package org.llm4s.agent.a2a

/** A JSON-RPC error the adapter answers with: the JSON-RPC 2.0 codes and A2A 1.0's own (A2A specification, 9.5). */
final private[a2a] case class RpcError(code: Int, message: String):
  def toJson: ujson.Obj = ujson.Obj("code" -> code, "message" -> message)

private[a2a] object RpcError:
  def parse(message: String): RpcError                     = RpcError(-32700, message)
  def invalidRequest(message: String): RpcError            = RpcError(-32600, message)
  def methodNotFound(method: String): RpcError             = RpcError(-32601, s"method '$method' not found")
  def invalidParams(message: String): RpcError             = RpcError(-32602, message)
  def internal(message: String): RpcError                  = RpcError(-32603, message)
  def taskNotFound(id: String): RpcError                   = RpcError(-32001, s"task '$id' not found")
  def taskNotCancelable(id: String, why: String): RpcError = RpcError(-32002, s"task '$id' cannot be canceled: $why")
  val pushNotSupported: RpcError                           = RpcError(-32003, "push notifications are not supported")
  def unsupported(message: String): RpcError               = RpcError(-32004, message)
  def contentType(message: String): RpcError               = RpcError(-32005, message)
  def versionNotSupported(message: String): RpcError       = RpcError(-32009, message)

/** Fields of a request, read as ProtoJSON does: null is a field that is not set. */
private[a2a] object Field:

  /** The field `name` of `obj`, as `read` takes it. One that cannot be read is refused, not taken as one not set. */
  def apply[A](obj: ujson.Obj, name: String, form: String)(
    read: ujson.Value => Option[A]
  ): Either[RpcError, Option[A]] =
    obj.value.get(name).filterNot(_.isNull) match
      case None        => Right(None)
      case Some(value) => read(value).map(Some(_)).toRight(RpcError.invalidParams(s"'$name' must be $form"))

  /** The int32 field `name` of `obj`, from `min` to `max`: a number, or a string that is one, as in ProtoJSON. */
  def int32(obj: ujson.Obj, name: String, min: Int, max: Int = Int.MaxValue): Either[RpcError, Option[Int]] =
    Field(obj, name, s"a whole number from $min to $max") { value =>
      val number = value.numOpt.orElse(value.strOpt.filter(JsonNumber.matches).map(_.toDouble))
      number.filter(n => n.isWhole && n >= min && n <= max).map(_.toInt)
    }

  /** A number as JSON writes it. `toDouble` alone would also read "10d", " 10" and "0x1p3". */
  private val JsonNumber = """-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""".r

  /** Checks `historyLength`. Its value is not needed: a task here carries no history, which is within any limit. */
  def historyLength(obj: ujson.Obj): Either[RpcError, Unit] =
    int32(obj, "historyLength", min = 0).map(_ => ())

/** A2A 1.0 task states, as ProtoJSON writes them. */
private[a2a] enum TaskState(val wire: String, val terminal: Boolean):
  case Submitted     extends TaskState("TASK_STATE_SUBMITTED", false)
  case Working       extends TaskState("TASK_STATE_WORKING", false)
  case InputRequired extends TaskState("TASK_STATE_INPUT_REQUIRED", false)
  case Completed     extends TaskState("TASK_STATE_COMPLETED", true)
  case Failed        extends TaskState("TASK_STATE_FAILED", true)
  case Canceled      extends TaskState("TASK_STATE_CANCELED", true)
  case Rejected      extends TaskState("TASK_STATE_REJECTED", true)

/** JSON builders for the A2A 1.0 objects the adapter writes. */
private[a2a] object Wire:

  val Version = "2.0"

  def result(id: ujson.Value, result: ujson.Value): String =
    ujson.write(ujson.Obj("jsonrpc" -> Version, "id" -> id, "result" -> result))

  def error(id: ujson.Value, error: RpcError): String =
    ujson.write(ujson.Obj("jsonrpc" -> Version, "id" -> id, "error" -> error.toJson))

  def text(value: String): ujson.Obj = ujson.Obj("text" -> value)

  def data(value: ujson.Value): ujson.Obj =
    ujson.Obj("data" -> value, "mediaType" -> A2aAgentCard.JsonMode)

  def agentMessage(taskId: String, contextId: String, parts: Vector[ujson.Obj]): ujson.Obj =
    ujson.Obj(
      "messageId" -> java.util.UUID.randomUUID().toString,
      "contextId" -> contextId,
      "taskId"    -> taskId,
      "role"      -> "ROLE_AGENT",
      "parts"     -> ujson.Arr.from(parts)
    )

  /** A status recorded `at`, which A2A writes in ISO 8601, in UTC. */
  def status(state: TaskState, message: Option[ujson.Obj], at: java.time.Instant): ujson.Obj =
    val json = ujson.Obj("state" -> state.wire, "timestamp" -> at.toString)
    message.foreach(m => json("message") = m)
    json

  def artifact(taskId: String, text: String): ujson.Obj =
    ujson.Obj("artifactId" -> s"$taskId-answer", "name" -> "answer", "parts" -> ujson.Arr(Wire.text(text)))

  def statusUpdate(taskId: String, contextId: String, status: ujson.Obj): ujson.Obj =
    ujson.Obj("statusUpdate" -> ujson.Obj("taskId" -> taskId, "contextId" -> contextId, "status" -> status))

  def artifactUpdate(taskId: String, contextId: String, text: String, append: Boolean, last: Boolean): ujson.Obj =
    ujson.Obj(
      "artifactUpdate" -> ujson.Obj(
        "taskId"    -> taskId,
        "contextId" -> contextId,
        "artifact"  -> artifact(taskId, text),
        "append"    -> append,
        "lastChunk" -> last
      )
    )
