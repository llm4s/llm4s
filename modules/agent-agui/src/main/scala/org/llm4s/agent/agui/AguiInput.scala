package org.llm4s.agent.agui

import org.llm4s.agent.graph.ThreadId
import org.llm4s.agent.graph.tool.{ ClientToolResult, ToolContent }
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.*
import org.llm4s.media.{ AudioMediaType, DocumentMediaType, ImageMediaType, MediaSource, MediaType }
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson

import java.net.URI
import java.util.Base64
import scala.collection.immutable.TreeMap
import scala.util.Try

/**
 * One answer of a `RunAgentInput.resume` (AG-UI `ResumeEntry`): an interrupt `resolved` with its `payload`, or
 * `cancelled`. The entry's `metadata` is not kept.
 */
@Experimental
enum AguiResume:
  case Resolved(interruptId: String, payload: Option[ujson.Value])
  case Cancelled(interruptId: String)

  def interruptId: String

/**
 * A decoded AG-UI `RunAgentInput` (design, decision 7), what [[AguiRun.stream]] runs. Growth-prone: built by
 * [[AguiInput.parse]], or by `apply` and the `with*` setters.
 *
 * @param threadId the client's thread; the server checks that the caller owns it before running anything
 * @param runId the client's label for the run, as sent: [[AguiRun]] checks it and echoes it, and never passes it to
 *   llm4s as a run id
 * @param protocolVersion the `protocolVersion` the client sent, if any
 * @param message the trailing message, when it is a `user` message whose content llm4s holds (text, and images,
 *   audio or documents from data, a URL or a provider file)
 * @param seed the messages before the trailing one that can seed a new thread: `user`, `assistant` (text and tool
 *   calls) and `tool`; `reasoning` and `activity` messages are dropped
 * @param unseedable the roles of earlier messages that cannot seed a thread: `system` and `developer` always, and
 *   `user`, `assistant` or `tool` for one whose content llm4s does not hold. They are ignored unless a new thread is
 *   seeded, which [[AguiRun]] then refuses
 * @param resume the answers to the thread's pending interrupts, in the order sent
 * @param ignored the fields llm4s ignores that the client sent with a value: `state`, `tools`, `context`,
 *   `forwardedProps`; `tools` only without [[AguiOptions.clientTools]]
 * @param clientTools `tools` as the client sent it, unchecked; `None` when it was absent or empty. [[AguiRun]] checks it
 *   against [[AguiOptions.clientTools]]
 * @param clientResults what the input's `tool` messages say each call returned, the last one per call, and not one of
 *   an earlier turn: an answer and then more of the conversation, or a call with the same id, behind it shows that it
 *   is. [[AguiRun]] takes only those for calls that wait on the client
 * @param answeredResults the calls of `clientResults` whose result has nothing behind it but an answer, with how many
 *   results the input has for that id in all. The answer is a text of the front end's own or, from a client whose list
 *   is behind the thread, an earlier turn's: [[AguiRun]] takes such a result only when the thread holds fewer for the id
 */
@Experimental
final case class AguiInput private (
  threadId: ThreadId,
  runId: String,
  protocolVersion: Option[String],
  message: Option[UserMessage],
  seed: Vector[Message],
  unseedable: Vector[String],
  resume: Vector[AguiResume],
  ignored: Set[String],
  clientTools: Option[ujson.Value],
  clientResults: Map[ToolCallId, ClientToolResult],
  answeredResults: Map[ToolCallId, Int]
):
  def withThreadId(value: ThreadId): AguiInput                               = copy(threadId = value)
  def withRunId(value: String): AguiInput                                    = copy(runId = value)
  def withProtocolVersion(value: Option[String]): AguiInput                  = copy(protocolVersion = value)
  def withProtocolVersion(value: String): AguiInput                          = copy(protocolVersion = Some(value))
  def withMessage(value: Option[UserMessage]): AguiInput                     = copy(message = value)
  def withMessage(value: UserMessage): AguiInput                             = copy(message = Some(value))
  def withSeed(value: Vector[Message]): AguiInput                            = copy(seed = value)
  def withUnseedable(value: Vector[String]): AguiInput                       = copy(unseedable = value)
  def withResume(value: Vector[AguiResume]): AguiInput                       = copy(resume = value)
  def withIgnored(value: Set[String]): AguiInput                             = copy(ignored = value)
  def withClientTools(value: Option[ujson.Value]): AguiInput                 = copy(clientTools = value)
  def withClientTools(value: ujson.Value): AguiInput                         = copy(clientTools = Some(value))
  def withClientResults(value: Map[ToolCallId, ClientToolResult]): AguiInput = copy(clientResults = value)
  def withAnsweredResults(value: Map[ToolCallId, Int]): AguiInput            = copy(answeredResults = value)

@Experimental
object AguiInput:

  /** Call ids in the order of their text, for sorted maps keyed by them. */
  private[agui] given Ordering[ToolCallId] = Ordering.by(_.asString)

  /** The fields llm4s ignores: client state is not written into the thread, and `tools` needs a [[ClientToolPolicy]]. */
  val IgnoredFields: Vector[String] = Vector("state", "tools", "context", "forwardedProps")

  def apply(
    threadId: ThreadId,
    runId: String,
    protocolVersion: Option[String] = None,
    message: Option[UserMessage] = None,
    seed: Vector[Message] = Vector.empty,
    unseedable: Vector[String] = Vector.empty,
    resume: Vector[AguiResume] = Vector.empty,
    ignored: Set[String] = Set.empty,
    clientTools: Option[ujson.Value] = None,
    clientResults: Map[ToolCallId, ClientToolResult] = Map.empty,
    answeredResults: Map[ToolCallId, Int] = Map.empty
  ): AguiInput =
    new AguiInput(
      threadId,
      runId,
      protocolVersion,
      message,
      seed,
      unseedable,
      resume,
      ignored,
      clientTools,
      clientResults,
      answeredResults
    )

  /**
   * [[parse]] of a request body; text that is not JSON is a `ValidationError`, as is a body nested deeper than
   * `BoundedJson.MaxDepth`, which is refused before it is parsed so nothing that handles it later overflows the stack
   * (#4171).
   */
  def parse(body: String): Result[AguiInput] =
    BoundedJson.read(body) match
      case Left(BoundedJson.TooDeep()) =>
        Left(ValidationError("input", s"the body nests JSON more than ${BoundedJson.MaxDepth} levels deep"))
      case Left(e)     => Left(ValidationError("input", s"the body is not JSON (${e.message})"))
      case Right(json) => parse(json)

  /**
   * Decodes a `RunAgentInput`. `threadId`, `runId` and `messages` are required; every message must have the shape
   * AG-UI's 1.0 schema gives its role, else the input is a `ValidationError`, as is a `resume` entry that is
   * malformed or names an interrupt twice. An earlier message whose content llm4s does not hold is not an error: it
   * is listed in `unseedable`, and matters only when it would seed a new thread.
   * What the run then refuses (an invalid `runId`, an unsupported version, no user message) is [[AguiRun]]'s.
   */
  def parse(json: ujson.Value): Result[AguiInput] =
    for
      root     <- objectAt(json, "input")
      threadId <- string(root, "threadId", "input")
      runId    <- string(root, "runId", "input")
      version  <- optString(root, "protocolVersion", "input")
      raw      <- array(root, "messages", "input")
      decoded  <- traverse(raw.zipWithIndex.toVector)((m, i) => decode(m, s"messages[$i]"))
      resume   <- resumeOf(root.value.get("resume"))
    yield
      val (earlier, last)     = if decoded.isEmpty then (decoded, None) else (decoded.init, decoded.lastOption)
      val (results, answered) = resultsOf(raw.toVector.zip(decoded))
      val ignored             = IgnoredFields.filter(f => root.value.get(f).exists(meaningful)).toSet
      new AguiInput(
        ThreadId(threadId),
        runId,
        version,
        last.collect { case Decoded.Taken(u: UserMessage) => u },
        earlier.collect { case Decoded.Taken(m) => m },
        earlier.collect { case Decoded.Refused(role) => role },
        resume,
        ignored,
        root.value.get("tools").filter(meaningful),
        results,
        answered
      )

  /**
   * The last result of each call, without those of an earlier turn, which a call id used again would match. A result is
   * of one when an answer (an assistant message with no call) and then a user message or another call follow it, or a
   * call with its id. An answer alone is not enough, as a front end may add a text of its own, and nor is a message
   * with other calls, as it may set each result behind its own call's message. The second map has the calls whose result
   * an answer alone follows: the thread tells those apart ([[AguiInput.answeredResults]]).
   *
   * Linear in the messages, which are as many as a client sends.
   */
  private def resultsOf(
    messages: Vector[(ujson.Value, Decoded)]
  ): (Map[ToolCallId, ClientToolResult], Map[ToolCallId, Int]) =
    val indexed = messages.zipWithIndex
    // where each call's last result is, and where its id was last used for a call
    val sent = indexed.collect {
      case ((raw, _), i) if raw("role").str == "tool" => ToolCallId(raw("toolCallId").str) -> i
    }
    val last = TreeMap.from(sent)
    val made = TreeMap.from(indexed.collect { case ((_, Decoded.Taken(a: AssistantMessage)), i) =>
      a.toolCalls.map(_.id -> i)
    }.flatten)
    // the last answer, and the last one that the conversation goes on after
    val answers = indexed.collect { case ((_, Decoded.Taken(a: AssistantMessage)), i) if a.toolCalls.isEmpty => i }
    val goesOn = indexed.reverseIterator.collectFirst {
      case ((_, Decoded.Taken(_: UserMessage)), i)                              => i
      case ((_, Decoded.Taken(a: AssistantMessage)), i) if a.toolCalls.nonEmpty => i
    }
    val lastAnswer = answers.lastOption.getOrElse(-1)
    val turnEnd    = answers.reverseIterator.find(i => goesOn.exists(_ > i)).getOrElse(-1)
    val current    = last.filter((id, i) => i > turnEnd && !made.get(id).exists(_ > i))
    // a call has one result, so one id's in a row are the same one, sent twice
    val groups = messages.scanLeft(0)((n, m) => if m._1("role").str == "tool" then n else n + 1)
    val counts = sent.foldLeft(TreeMap.empty[ToolCallId, (Int, Int)]) { case (counted, (id, i)) =>
      counted.get(id) match
        case Some((group, _)) if group == groups(i) => counted
        case Some((_, n))                           => counted.updated(id, groups(i) -> (n + 1))
        case None                                   => counted.updated(id, groups(i) -> 1)
    }
    (
      current.map((id, i) => id -> resultOf(messages(i))),
      current.collect { case (id, i) if i < lastAnswer => id -> counts(id)._2 }
    )

  private def resultOf(message: (ujson.Value, Decoded)): ClientToolResult =
    val (raw, decoded) = message
    // a front end may send a blank error with a good result
    val error = raw.obj.get("error").flatMap(_.strOpt).filter(_.trim.nonEmpty)
    decoded match
      case Decoded.Taken(t: ToolMessage) => ClientToolResult(contentOf(t.parts), error)
      // said to have failed, and not left out: a call that gets no answer would be sent to the client again
      case _ => ClientToolResult(ToolContent.Json(ujson.Str(error.getOrElse(""))), Some(UnheldResult))

  private val UnheldResult: String = "the client's result holds content llm4s does not hold"

  private def contentOf(parts: Seq[ContentPart]): ToolContent = parts match
    case Seq(ContentPart.Text(text)) => ToolContent.Json(ujson.Str(text))
    case _                           => ToolContent.Parts(parts.toVector)

  private enum Decoded:
    case Taken(message: Message)
    case Refused(role: String)
    case Dropped

  private def meaningful(v: ujson.Value): Boolean = v match
    case ujson.Null       => false
    case ujson.Arr(items) => items.nonEmpty
    case ujson.Obj(items) => items.nonEmpty
    case _                => true

  /**
   * A message of the shape the schema gives its role. One whose content llm4s does not hold (a video part, a file with
   * no provider, tool-call arguments that are not JSON, an assistant message with neither text nor calls) is
   * `Refused` by its role: it matters only if it would seed a new thread (design, decision 7).
   */
  private def decode(json: ujson.Value, at: String): Result[Decoded] =
    objectAt(json, at).flatMap { m =>
      string(m, "role", at).flatMap {
        case role @ "user" =>
          content(m, at).map(_.fold(Decoded.Refused(role))(parts => Decoded.Taken(UserMessage(parts))))
        case role @ "assistant" =>
          for
            text  <- optString(m, "content", at)
            calls <- m.value.get("toolCalls").filter(_ != ujson.Null).fold(Right(Some(Vector.empty)))(toolCalls(_, at))
          yield calls.map(AssistantMessage(text, _)).filter(_.validate.isRight) match
            case Some(msg) => Decoded.Taken(msg)
            case None      => Decoded.Refused(role)
        case role @ "tool" =>
          for
            id    <- string(m, "toolCallId", at)
            parts <- content(m, at)
            _     <- optString(m, "error", at)
          yield parts.fold(Decoded.Refused(role))(held => Decoded.Taken(ToolMessage(held, ToolCallId(id))))
        case role @ ("system" | "developer") => string(m, "content", at).map(_ => Decoded.Refused(role))
        case "reasoning" | "activity"        => Right(Decoded.Dropped)
        case other                           => Left(ValidationError(at, s"unknown role '$other'"))
      }
    }

  /** The calls; `None` when an `arguments` string is not JSON, which llm4s cannot hold. */
  private def toolCalls(json: ujson.Value, at: String): Result[Option[Vector[ToolCall]]] =
    json match
      case ujson.Arr(items) =>
        traverse(items.toVector.zipWithIndex) { (c, i) =>
          val where = s"$at.toolCalls[$i]"
          for
            call <- objectAt(c, where)
            id   <- string(call, "id", where)
            function <- call.value
              .get("function")
              .toRight(ValidationError(where, "no function"))
              .flatMap(objectAt(_, s"$where.function"))
            name      <- string(function, "name", s"$where.function")
            arguments <- string(function, "arguments", s"$where.function")
            parsed    <- argumentsOf(arguments, s"$where.function.arguments")
          yield parsed.map(ToolCall(ToolCallId(id), name, _))
        }.map(calls => Option.when(calls.forall(_.isDefined))(calls.flatten))
      case _ => Left(ValidationError(at, "toolCalls is not an array"))

  /**
   * A call's `arguments`, parsed: `None` when they are not JSON, which llm4s cannot hold. Arguments nested deeper than
   * `BoundedJson.MaxDepth` are a `ValidationError` instead (#4171).
   */
  private def argumentsOf(arguments: String, at: String): Result[Option[ujson.Value]] =
    BoundedJson.read(arguments) match
      case Right(json) => Right(Some(json))
      case Left(BoundedJson.TooDeep()) =>
        Left(ValidationError(at, s"nested JSON more than ${BoundedJson.MaxDepth} levels deep"))
      case Left(_) => Right(None)

  /** A message's `content`, a string or AG-UI parts; `None` when a part is one llm4s does not hold. */
  private def content(m: ujson.Obj, at: String): Result[Option[Vector[ContentPart]]] =
    m.value.get("content") match
      case Some(ujson.Str(text)) => Right(Some(Vector(ContentPart.Text(text))))
      case Some(ujson.Arr(parts)) =>
        traverse(parts.toVector.zipWithIndex)((p, i) => part(p, s"$at.content[$i]")).map(ps =>
          Option.when(ps.forall(_.isDefined))(ps.flatten)
        )
      case _ => Left(ValidationError(at, "content is neither a string nor an array of parts"))

  private def part(json: ujson.Value, at: String): Result[Option[ContentPart]] =
    objectAt(json, at).flatMap { p =>
      string(p, "type", at).flatMap {
        case "text" => string(p, "text", at).map(t => Some(ContentPart.Text(t)))
        case kind @ ("image" | "audio" | "document") =>
          val source = s"$at.source"
          p.value.get("source").toRight(ValidationError(at, "no source")).flatMap(objectAt(_, source)).flatMap { s =>
            for
              sort  <- string(s, "type", source)
              value <- string(s, "value", source)
              mime  <- optString(s, "mimeType", source)
              prov  <- optString(s, "provider", source)
            yield media(kind, sort, value, mime, prov)
          }
        case "video" => Right(None)
        case other   => Left(ValidationError(at, s"unknown part type '$other'"))
      }
    }

  private def media(
    kind: String,
    sort: String,
    value: String,
    mime: Option[String],
    provider: Option[String]
  ): Option[ContentPart] =
    val source: Option[MediaSource] = sort match
      case "data" => Try(Base64.getDecoder.decode(value)).toOption.map(b => MediaSource.Inline(IArray.from(b)))
      case "url"  => Try(URI.create(value)).toOption.map(MediaSource.Url(_))
      case "file" => provider.map(MediaSource.ProviderFile(_, value))
      case _      => None
    val mediaType =
      mime.flatMap(MediaType.fromMimeType).orElse(Option.when(sort == "url")(value).flatMap(MediaType.fromPath))
    for
      src <- source
      mt  <- mediaType
      held <- (kind, mt) match
        case ("image", t: ImageMediaType)       => ContentPart.image(src, t).toOption
        case ("audio", t: AudioMediaType)       => ContentPart.audio(src, t).toOption
        case ("document", t: DocumentMediaType) => ContentPart.document(src, t).toOption
        case _                                  => None
    yield held

  private def resumeOf(json: Option[ujson.Value]): Result[Vector[AguiResume]] =
    json match
      case None | Some(ujson.Null) => Right(Vector.empty)
      case Some(ujson.Arr(items)) =>
        traverse(items.toVector.zipWithIndex) { (e, i) =>
          val at = s"resume[$i]"
          for
            entry  <- objectAt(e, at)
            id     <- string(entry, "interruptId", at)
            status <- string(entry, "status", at)
            answer <- status match
              case "resolved"  => Right(AguiResume.Resolved(id, entry.value.get("payload").filter(_ != ujson.Null)))
              case "cancelled" => Right(AguiResume.Cancelled(id))
              case other       => Left(ValidationError(at, s"status '$other' is neither resolved nor cancelled"))
          yield answer
        }.flatMap { entries =>
          entries.groupBy(_.interruptId).collectFirst { case (id, es) if es.size > 1 => id } match
            case Some(id) => Left(ValidationError("resume", s"interrupt '$id' is answered twice"))
            case None     => Right(entries)
        }
      case Some(_) => Left(ValidationError("resume", "resume is not an array"))

  private def objectAt(json: ujson.Value, at: String): Result[ujson.Obj] = json match
    case o: ujson.Obj => Right(o)
    case _            => Left(ValidationError(at, "not a JSON object"))

  private def string(o: ujson.Obj, key: String, at: String): Result[String] =
    o.value.get(key) match
      case Some(ujson.Str(s)) => Right(s)
      case Some(_)            => Left(ValidationError(s"$at.$key", "not a string"))
      case None               => Left(ValidationError(s"$at.$key", "required"))

  private def optString(o: ujson.Obj, key: String, at: String): Result[Option[String]] =
    o.value.get(key) match
      case None | Some(ujson.Null) => Right(None)
      case Some(ujson.Str(s))      => Right(Some(s))
      case Some(_)                 => Left(ValidationError(s"$at.$key", "not a string"))

  private def array(o: ujson.Obj, key: String, at: String): Result[collection.Seq[ujson.Value]] =
    o.value.get(key) match
      case Some(ujson.Arr(items)) => Right(items)
      case Some(_)                => Left(ValidationError(s"$at.$key", "not an array"))
      case None                   => Left(ValidationError(s"$at.$key", "required"))

  private def traverse[A, B](as: Vector[A])(f: A => Result[B]): Result[Vector[B]] =
    as.foldLeft[Result[Vector[B]]](Right(Vector.empty))((acc, a) => acc.flatMap(bs => f(a).map(bs :+ _)))
