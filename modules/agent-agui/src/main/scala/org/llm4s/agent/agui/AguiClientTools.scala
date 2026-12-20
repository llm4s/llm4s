package org.llm4s.agent.agui

import org.llm4s.agent.graph.tool.{ ClientToolResult, ClientToolSpec, ToolContent }
import org.llm4s.agent.harness.Text
import org.llm4s.annotation.Experimental

import java.nio.charset.StandardCharsets.UTF_8

/**
 * Which of the tools a front end declares in `RunAgentInput.tools` an agent's model may be offered, and how large they
 * and their results may be (RFC 0017; design `docs/superpowers/specs/2026-12-03-agui-client-tools-design.md`,
 * decision 3). Set it with [[AguiOptions.withClientTools]], on an agent built
 * `AgentBuilder.withClientToolSupport()`. Growth-prone: start from [[ClientToolPolicy.strict]] and the `with*` setters.
 *
 * A client's names, descriptions and schemas reach the model's prompt without passing the agent's input guardrails,
 * and go into every model call, so a server turns this on knowingly. Tools over a limit are refused before anything
 * runs, with `RUN_ERROR` `llm4s:invalid_client_tool`. A result over its limit is not read: the model is told it failed.
 *
 * @param allow the only names a client may declare; `None` for any
 * @param maxTools how many tools one input may declare; 0 ignores them and counts the field, as without client tools
 * @param maxDescriptionBytes the longest description, in UTF-8 bytes
 * @param maxSchemaBytes the largest `parameters`, written as JSON, in UTF-8 bytes
 * @param maxSchemaDepth how deep the objects and arrays of `parameters` may nest, itself the first
 * @param maxTotalBytes the most all names, descriptions and schemas of one input may take together
 * @param maxResultBytes the largest result, in UTF-8 bytes: its text, or its parts written as JSON, with its error
 * @param lenientSchemas keep a schema keyword the agent's validator does not support (`oneOf`, `$ref`, `format`),
 *   unchecked, instead of refusing the tool
 */
@Experimental
final case class ClientToolPolicy private (
  allow: Option[Set[String]],
  maxTools: Int,
  maxDescriptionBytes: Int,
  maxSchemaBytes: Int,
  maxSchemaDepth: Int,
  maxTotalBytes: Int,
  maxResultBytes: Int,
  lenientSchemas: Boolean
):
  def withAllow(value: Set[String]): ClientToolPolicy         = copy(allow = Some(value))
  def withAllow(value: Option[Set[String]]): ClientToolPolicy = copy(allow = value)
  def withMaxTools(value: Int): ClientToolPolicy              = copy(maxTools = math.max(0, value))
  def withMaxDescriptionBytes(value: Int): ClientToolPolicy   = copy(maxDescriptionBytes = math.max(0, value))
  def withMaxSchemaBytes(value: Int): ClientToolPolicy        = copy(maxSchemaBytes = math.max(0, value))
  def withMaxSchemaDepth(value: Int): ClientToolPolicy        = copy(maxSchemaDepth = math.max(1, value))
  def withMaxTotalBytes(value: Int): ClientToolPolicy         = copy(maxTotalBytes = math.max(0, value))
  def withMaxResultBytes(value: Int): ClientToolPolicy        = copy(maxResultBytes = math.max(0, value))
  def withLenientSchemas(value: Boolean): ClientToolPolicy    = copy(lenientSchemas = value)

  import ClientToolPolicy.Declared

  /** Whether any client tool is offered. */
  private[agui] def offers: Boolean = maxTools > 0

  /** `tools` as an input sent them, checked; or what is wrong with the first one at fault. */
  private[agui] def decode(tools: ujson.Value): Either[String, Vector[ClientToolSpec]] =
    tools match
      case ujson.Arr(items) if items.size > maxTools =>
        Left(s"${items.size} client tools; at most $maxTools are allowed")
      case ujson.Arr(items) =>
        items.toVector.zipWithIndex
          .foldLeft[Either[String, Declared]](Right(Declared(Vector.empty, 0L))) { case (acc, (item, i)) =>
            for
              before   <- acc
              declared <- tool(item, s"tools[$i]")
              total = before.bytes + declared.bytes
              _ <- Either.cond(
                total <= maxTotalBytes,
                (),
                s"the client tools take more than $maxTotalBytes bytes together"
              )
            yield Declared(before.specs ++ declared.specs, total)
          }
          .map(_.specs)
      case _ => Left("tools is not an array")

  /** One entry and the bytes it counts for. What the client wrote is quoted cut short ([[ClientToolSpec.shown]]). */
  private def tool(json: ujson.Value, at: String): Either[String, Declared] =
    for
      entry <- json.objOpt.toRight(s"$at is not an object")
      name  <- entry.get("name").flatMap(_.strOpt).toRight(s"$at has no name")
      quoted = s"client tool '${ClientToolSpec.shown(name)}'"
      _ <- Either.cond(allow.forall(_.contains(name)), (), s"$quoted is not one this server allows")
      description <- entry.get("description").filterNot(_.isNull) match
        case None                  => Right("")
        case Some(ujson.Str(text)) => Right(text)
        case Some(_)               => Left(s"$quoted: the description is not a string")
      described = ClientToolPolicy.bytes(description)
      _ <- Either.cond(
        described <= maxDescriptionBytes,
        (),
        s"$quoted: the description takes more than $maxDescriptionBytes bytes"
      )
      schema <- entry.get("parameters").filterNot(_.isNull) match
        case None                    => Right(ujson.Obj())
        case Some(schema: ujson.Obj) => Right(schema)
        case Some(_)                 => Left(s"$quoted: parameters is not an object")
      // before anything walks it: a client can nest one deep enough to overflow the stack
      _ <- Either.cond(
        Text.depthWithin(schema, maxSchemaDepth),
        (),
        s"$quoted: parameters is nested deeper than $maxSchemaDepth levels"
      )
      written = ClientToolPolicy.bytes(ujson.write(schema))
      _    <- Either.cond(written <= maxSchemaBytes, (), s"$quoted: parameters takes more than $maxSchemaBytes bytes")
      spec <- ClientToolSpec.of(name, description, schema).left.map(_.message)
    yield Declared(Vector(spec), ClientToolPolicy.bytes(name) + described + written)

  /** Whether `result` is within [[maxResultBytes]]. */
  private[agui] def admits(result: ClientToolResult): Boolean =
    val content = result.content match
      case ToolContent.Json(ujson.Str(text)) => ClientToolPolicy.bytes(text)
      case other                             => ClientToolPolicy.bytes(upickle.default.write(other))
    content + result.error.fold(0L)(ClientToolPolicy.bytes) <= maxResultBytes

@Experimental
object ClientToolPolicy:

  private val Limits = new ClientToolPolicy(
    allow = None,
    maxTools = 32,
    maxDescriptionBytes = 2 * 1024,
    maxSchemaBytes = 16 * 1024,
    maxSchemaDepth = 16,
    maxTotalBytes = 64 * 1024,
    maxResultBytes = 256 * 1024,
    lenientSchemas = false
  )

  /**
   * The default: `tools` is ignored and counted (`llm4s.agui.ignored`). The result of a call that already waits on the
   * client is still taken, so turning client tools off strands no thread.
   */
  val none: ClientToolPolicy = Limits.withMaxTools(0)

  /**
   * Any name, at most 32 tools, descriptions of 2 KiB, schemas of 16 KiB and 16 levels, 64 KiB together, results of
   * 256 KiB, and a schema keyword the agent cannot check refused.
   */
  val strict: ClientToolPolicy = Limits

  /** Tools decoded so far and the bytes they count for. */
  final private case class Declared(specs: Vector[ClientToolSpec], bytes: Long)

  private def bytes(text: String): Long = text.getBytes(UTF_8).length.toLong

/** What a new user message does on a thread that waits on client tools. */
@Experimental
enum AguiUnanswered:

  /**
   * The default: the results the input has are taken, each missing call is answered with an error the model reads, and
   * the resumed turn runs. The message is not taken: `CUSTOM` `llm4s.message_not_taken` says so, and the client sends
   * it again, to a thread that no longer waits. While an approval or a question is pending too, nothing is declined:
   * everything is sent again.
   */
  case Decline

  /**
   * `RUN_ERROR` `llm4s:client_result_missing`, or `llm4s:unsupported_input` when every result came with the message, or
   * some beside a `resume`: the thread waits for input that has the results and no new message.
   */
  case Refuse
