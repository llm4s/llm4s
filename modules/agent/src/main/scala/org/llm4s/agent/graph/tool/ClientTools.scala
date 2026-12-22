package org.llm4s.agent.graph.tool

import org.llm4s.agent.harness.Text
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.ContentPart
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import upickle.default.ReadWriter

/**
 * A tool the caller of one run declares and runs itself, such as an AG-UI front end's (RFC 0017): what the model is
 * told of it. Given to a run with [[org.llm4s.agent.Agent.withClientTools]], on an agent built
 * [[org.llm4s.agent.AgentBuilder.withClientToolSupport]]. A call to it suspends the run, listed in
 * [[org.llm4s.agent.Suspension.clientCalls]], and is answered with a [[ClientToolResult]]. Built with
 * [[ClientToolSpec.of]] only, so every name and schema is checked.
 *
 * @param parameters the JSON Schema of the arguments, which each call is checked against; do not mutate it
 */
@Experimental
final case class ClientToolSpec private (name: String, description: String, parameters: ujson.Obj)

@Experimental
object ClientToolSpec:

  /**
   * A `ValidationError` for a name that does not match `[a-zA-Z0-9_-]{1,64}`, or for `parameters` whose root is not
   * `type: object` or that are nested more than 64 levels deep; empty `parameters` are read as `{"type": "object"}`.
   * `parameters` is copied.
   */
  def of(name: String, description: String, parameters: ujson.Obj): Result[ClientToolSpec] =
    if !AgentToolSpec.isValidName(name) then
      Left(ValidationError("client tool", s"invalid tool name '${shown(name)}': must match [a-zA-Z0-9_-]{1,64}"))
    else if parameters.value.isEmpty then Right(new ClientToolSpec(name, description, ujson.Obj("type" -> "object")))
    else if !parameters.value.get("type").contains(ujson.Str("object")) then
      Left(ValidationError("client tool", s"tool '$name': argument schema must be an object (type: object)"))
    else if !Text.depthWithin(parameters, MaxDepth) then
      Left(ValidationError("client tool", s"tool '$name': argument schema is nested deeper than $MaxDepth levels"))
    else Right(new ClientToolSpec(name, description, ujson.copy(parameters).obj))

  /** How deep a client tool's schema may nest: it comes from a client, so its depth is bounded before it is walked. */
  private[agent] val MaxDepth: Int = 64

  /** `text`, which a client wrote, as an error quotes it: its first 64 characters. */
  private[agent] def shown(text: String): String = if text.length <= 64 then text else text.take(64) + "..."

  /** A path into a client's schema, as an error quotes it: its last 64 characters, which name the keyword at fault. */
  private[agent] def shownPath(path: String): String =
    if path.length <= 64 then path else "..." + path.takeRight(64)

/**
 * The client's answer to a call in [[org.llm4s.agent.Suspension.clientCalls]]: `result.reply(id, ClientToolResult(...))`.
 * `content` becomes the call's result. With `error` the call failed: the model sees the error, then the content's text.
 */
@Experimental
final case class ClientToolResult private (content: ToolContent, error: Option[String] = None) derives ReadWriter:
  def withContent(value: ToolContent): ClientToolResult  = copy(content = value)
  def withError(value: String): ClientToolResult         = withError(Some(value))
  def withError(value: Option[String]): ClientToolResult = copy(error = value)

@Experimental
object ClientToolResult:
  def apply(content: ToolContent, error: Option[String] = None): ClientToolResult =
    new ClientToolResult(content, error)

/**
 * The loop's stand-in for a client tool: it runs nothing, and asks the client to. Its answer needs no more than the
 * call's name, so a run that does not repeat the tool can still take it ([[ClientTool.named]]).
 */
final private[agent] class ClientTool private (
  tool: AgentToolSpec[ujson.Value],
  parameters: ujson.Value,
  /** Whether a schema keyword the checking validator does not support is let through, unchecked. */
  lenient: Boolean
) extends AgentTool.Asking[ujson.Value, ujson.Value, ClientToolResult](tool):

  def execute(args: ujson.Value, context: ToolContext): ToolOutcome = ask(ClientTool.question(spec.name))

  /**
   * The schema a call's arguments are checked against by `validator`, the agent's: the one the model is told, less what
   * `validator` cannot check when the schema is lenient.
   */
  def checked(validator: ToolArgumentValidator): ujson.Value =
    if lenient then ClientTool.checkable(parameters, validator) else parameters

  def resume(args: ujson.Value, question: ujson.Value, answer: ClientToolResult, context: ToolContext): ToolOutcome =
    // JSON `null` decodes to `null`. As the answer or its content it would fail the run past here, and the stored answer
    // every `recover` of the thread after it; as the content's parts it is told the same way
    def empty = answer.content match
      case null | ToolContent.Parts(null) => true
      case _                              => false
    if answer == null || (empty && answer.error.isEmpty) then
      ToolOutcome.Error(s"Invalid answer for '${spec.name}': it has no content")
    else answered(answer)

  private def answered(answer: ClientToolResult): ToolOutcome =
    answer.error match
      case None => ToolOutcome.success(answer.content)
      case Some(error) =>
        val detail = answer.content match
          case null | ToolContent.Parts(null) => Vector.empty
          // stored as `""`, which says nothing after the error
          case ToolContent.Json(ujson.Str("")) => Vector.empty
          case ToolContent.Json(value)         => Vector(ToolErrors.storedText(value))
          case ToolContent.Parts(parts)        => parts.collect { case ContentPart.Text(text) => text }
        val told = (error +: detail).filter(_.trim.nonEmpty)
        ToolOutcome.Error(if told.isEmpty then s"'${spec.name}' failed, and gave no reason" else told.mkString("\n"))

private[agent] object ClientTool:

  /** The question every client call asks: the tool's name, under a key no front end has to read. */
  def question(name: String): ujson.Value = ujson.Obj("clientTool" -> name)

  def of(spec: ClientToolSpec, lenient: Boolean = false): ClientTool =
    new ClientTool(
      AgentToolSpec[ujson.Value](spec.name, spec.description, Schema.raw(spec.parameters)),
      spec.parameters,
      lenient
    )

  /**
   * `schema` without each `pattern` Java cannot compile, as a JavaScript one may be, and each `type` that JSON Schema
   * does not have: a validator passes over the other keywords it does not support, but refuses every value for these,
   * so the tool could never be called. Which those are is `validator`'s to say.
   */
  private def checkable(schema: ujson.Value, validator: ToolArgumentValidator): ujson.Value = schema match
    case ujson.Obj(fields) =>
      ujson.Obj.from(fields.toVector.collect {
        case ("properties", ujson.Obj(props)) =>
          "properties" -> ujson.Obj.from(props.toVector.map((name, sub) => name -> checkable(sub, validator)))
        case ("items", sub)                => "items" -> checkable(sub, validator)
        case ("anyOf", ujson.Arr(schemas)) => "anyOf" -> ujson.Arr.from(schemas.map(checkable(_, validator)))
        case (key, value) if !Set("pattern", "type")(key) || validator.unsupported(ujson.Obj(key -> value)).isEmpty =>
          key -> value
      })
    case other => other

  /** The stand-in that takes the answer of a stored call to `name`, whatever the client declared. */
  def named(name: String): ClientTool =
    val schema = ujson.Obj("type" -> "object")
    new ClientTool(AgentToolSpec[ujson.Value](name, "", Schema.raw(schema)), schema, lenient = false)

/** The client tools of one run, as `RunContext` carries them to the loop's nodes: never stored. */
final private[agent] class ClientTools(
  val specs: Vector[ClientToolSpec],
  val tools: Vector[ClientTool],
  /** Whether a schema keyword the agent's validator does not support is let through, unchecked. */
  val lenient: Boolean = false
):
  private val byName: Map[String, ClientTool] = tools.map(t => t.spec.name -> t).toMap
  def isEmpty: Boolean                        = tools.isEmpty
  def get(name: String): Option[ClientTool]   = byName.get(name)

  /** These tools and `tool`, for the task that takes the answer to a call of it. */
  def including(tool: ClientTool): ClientTools =
    new ClientTools(specs, tools.filterNot(_.spec.name == tool.spec.name) :+ tool, lenient)

private[agent] object ClientTools:
  val none: ClientTools = new ClientTools(Vector.empty, Vector.empty)
  def of(specs: Vector[ClientToolSpec], lenient: Boolean = false): ClientTools =
    new ClientTools(specs, specs.map(ClientTool.of(_, lenient)), lenient)
