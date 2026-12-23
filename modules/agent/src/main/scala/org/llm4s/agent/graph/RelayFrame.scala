package org.llm4s.agent.graph

import org.llm4s.agent.harness.Text
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.llm4s.util.{ BoundedJson, Hex }
import upickle.default.ReadWriter

import java.time.Instant
import scala.util.Try

/**
 * Which thread a [[RelayFrame]] is for, as a transport may see it: 16 hex digits, the first 64 bits of the SHA-256 of the
 * thread's id. It carries nothing of the thread. Two threads with the same route only have their subscribers open, and
 * drop, each other's frames.
 */
opaque type RelayRoute = String

@Experimental
object RelayRoute:
  private val Form = "[0-9a-f]{16}".r

  def of(threadId: ThreadId): RelayRoute = Hex.sha256(threadId.value).take(16)

  /** A route read off the wire: a `ValidationError` unless it is 16 lower-case hex digits. */
  def parse(hex: String): Result[RelayRoute] =
    Either.cond(Form.matches(hex), hex, ValidationError("relay route", "not 16 lower-case hex digits"))

  extension (route: RelayRoute) def value: String = route

  given ReadWriter[RelayRoute] =
    upickle.default.ReadWriter.join(upickle.default.StringReader, upickle.default.StringWriter)

/** The runtime that sent a [[RelayFrame]]: a random id it draws when it is built, by which it knows its own frames. */
opaque type RelayOrigin = String

@Experimental
object RelayOrigin:
  private val Form   = "[0-9a-f]{32}".r
  private val source = new java.security.SecureRandom()

  /** 128 random bits. */
  def random(): RelayOrigin =
    val bytes = new Array[Byte](16)
    source.nextBytes(bytes)
    Hex.of(bytes)

  def parse(value: String): Result[RelayOrigin] =
    Either.cond(Form.matches(value), value, ValidationError("relay origin", "not 32 lower-case hex digits"))

  extension (origin: RelayOrigin) def value: String = origin

  given ReadWriter[RelayOrigin] =
    upickle.default.ReadWriter.join(upickle.default.StringReader, upickle.default.StringWriter)

/**
 * What a [[LiveRelay]] carries: a route it may read, and an envelope it does not look into - a [[RelayBody]] as JSON,
 * or that sealed. Never stored, so its JSON may change between minor releases: a receiver drops a frame it cannot read.
 * `envelope` is shared by every subscriber of a relay in one process; do not mutate it.
 */
@Experimental
final case class RelayFrame private (route: RelayRoute, envelope: ujson.Value):
  def withRoute(value: RelayRoute): RelayFrame     = copy(route = value)
  def withEnvelope(value: ujson.Value): RelayFrame = copy(envelope = value)

@Experimental
object RelayFrame:
  def apply(route: RelayRoute, envelope: ujson.Value): RelayFrame = new RelayFrame(route, envelope)

  /** `body` as a frame to its thread, unsealed. */
  def of(body: RelayBody): RelayFrame = RelayFrame(RelayRoute.of(body.threadId), upickle.default.writeJs(body))

  /** How many events `frame` holds, by its envelope: one, when it does not say, as a sealed one. */
  private[agent] def events(frame: RelayFrame): Int =
    frame.envelope.objOpt.flatMap(_.get("events")).flatMap(_.arrOpt).fold(1)(_.size)

  /** How deep an event's payload is in an envelope: the envelope, its events, the event. */
  private val EnvelopeDepth = 3

  /** Whether `frame`'s envelope nests no deeper than one a run sent, found without recursion: checked before it is read. */
  private[agent] def withinDepth(frame: RelayFrame): Boolean =
    Text.depthWithin(frame.envelope, BoundedJson.MaxDepth + EnvelopeDepth)

  given ReadWriter[RelayFrame] = upickle.default.macroRW

/**
 * A batch of one run's live events, with what places and checks them.
 *
 * @param token the claim the run holds, as on each of `events`
 * @param origin the runtime that sent the frame
 * @param relaySeq 1, 2, ... over the claim's frames: one that is not above the last seen is refused as a replay
 * @param sentAt when the frame was sent, by the sender's clock: one more than [[RelaySettings.maxAge]] away is refused
 * @param afterSeq the last durable event the thread had when the frame was begun: its events are delivered after it
 * @param firstIndex how many live events the run had sent under the claim before this frame's first, lost ones included
 * @param last whether the run had ended when the frame was closed, so that none follows
 */
@Experimental
final case class RelayBody private (
  threadId: ThreadId,
  tenantId: Option[TenantId],
  token: FencingToken,
  origin: RelayOrigin,
  relaySeq: Long,
  sentAt: Instant,
  afterSeq: Long,
  firstIndex: Long,
  last: Boolean,
  events: Vector[LiveEvent]
):
  def withThreadId(value: ThreadId): RelayBody         = copy(threadId = value)
  def withTenantId(value: TenantId): RelayBody         = copy(tenantId = Some(value))
  def withTenantId(value: Option[TenantId]): RelayBody = copy(tenantId = value)
  def withToken(value: FencingToken): RelayBody        = copy(token = value)
  def withOrigin(value: RelayOrigin): RelayBody        = copy(origin = value)
  def withRelaySeq(value: Long): RelayBody             = copy(relaySeq = value)
  def withSentAt(value: Instant): RelayBody            = copy(sentAt = value)
  def withAfterSeq(value: Long): RelayBody             = copy(afterSeq = value)
  def withFirstIndex(value: Long): RelayBody           = copy(firstIndex = value)
  def withLast(value: Boolean): RelayBody              = copy(last = value)
  def withEvents(value: Vector[LiveEvent]): RelayBody  = copy(events = value)

@Experimental
object RelayBody:
  def apply(
    threadId: ThreadId,
    tenantId: Option[TenantId],
    token: FencingToken,
    origin: RelayOrigin,
    relaySeq: Long,
    sentAt: Instant,
    afterSeq: Long,
    firstIndex: Long,
    last: Boolean,
    events: Vector[LiveEvent]
  ): RelayBody =
    new RelayBody(threadId, tenantId, token, origin, relaySeq, sentAt, afterSeq, firstIndex, last, events)

  private given ReadWriter[Instant]  = upickle.default.readwriter[String].bimap(_.toString, Instant.parse)
  private given ReadWriter[TenantId] = upickle.default.readwriter[String].bimap(_.value, TenantId(_))

  given ReadWriter[RelayBody] = upickle.default.macroRW

  final private case class Addressee(threadId: ThreadId, tenantId: Option[TenantId])
  private object Addressee:
    given upickle.default.Reader[Addressee] = upickle.default.macroR

  /** The thread and tenant of `frame`, whose events are not read; `None` when its envelope is not a body in plain. */
  private[agent] def addressee(frame: RelayFrame): Option[(ThreadId, Option[TenantId])] =
    Try(upickle.default.read[Addressee](frame.envelope)).toOption
      // a JSON null is read as a null
      .filter(a => Seq[Any](a.threadId, a.tenantId).forall(_ != null))
      .map(a => (a.threadId, a.tenantId))
