package org.llm4s.agent.graph

import org.llm4s.agent.events.SubagentEvents
import org.llm4s.agent.harness.Text
import org.llm4s.agent.metrics.RelayMetrics
import org.llm4s.util.BoundedJson

import java.time.{ Clock, Instant }
import java.util.concurrent.locks.ReentrantLock
import scala.collection.immutable.TreeMap
import scala.collection.mutable
import scala.util.Try

/**
 * One subscription's side of a [[LiveRelay]] (RFC 0015, sections 5 to 7): which of the frames that arrive it may show,
 * and where among the thread's durable events. [[offer]] is called on the relay's thread and only queues the frame;
 * everything else runs on the subscription's dispatcher thread, once its replay is done:
 *
 *  - [[next]] gives the events whose place has come: those of frames begun after a durable event that has been delivered.
 *    A frame that comes late is given late, in order. Events lost on the way are a [[StreamEvent.LiveGap]] before the
 *    frame that shows it.
 *  - [[delivered]] tells it of each durable event delivered. The highest claim among them is the bar: a frame of an
 *    older claim, from a run that lost the thread, is refused. Only a durable event raises it, so no frame can. A frame
 *    of a claim whose terminal event was delivered is dropped: nothing of a run comes after its end.
 *  - [[awaits]] says whether a terminal event is to wait for its run's last frame.
 *  - [[lostBefore]] gives the gap to deliver before a terminal event, for events of its run there was no room for.
 *
 * @param tenant the tenant whose frames it takes; `None` takes any, for the hub's own tests
 * @param nested whether the subscriber takes delegated children's events: it is told that it misses a relayed child's
 * @param wake called, on the relay's thread, once a frame has been queued, or dropped for lack of room
 */
final private[graph] class RelayReceiver(
  threadId: ThreadId,
  tenant: Option[Option[String]],
  origin: RelayOrigin,
  settings: RelaySettings,
  metrics: RelayMetrics,
  clock: Clock,
  nested: Boolean,
  wake: () => Unit
):
  import RelayReceiver.*

  private val lock  = new ReentrantLock()
  private val inbox = mutable.Queue.empty[Arrived]

  /** Frames in `waiting`, for the bound both share; guarded by `lock`. */
  private var held = 0

  /**
   * How far each claim's live events went in the frames there was no room for, by token: a later frame tells of them in
   * its gap, but none may come after the last. Guarded by `lock`.
   */
  private var turnedAway = TreeMap.empty[Long, TurnedAway]

  /** Queues `frame`, on the relay's thread; dropped when the subscriber is too slow for what comes. */
  def offer(frame: RelayFrame): Unit =
    // this runtime's own, which its hub has delivered already: not worth a place in the queue
    if !frame.envelope.objOpt.flatMap(_.get("origin")).flatMap(_.strOpt).contains(origin.value) then
      val queued = withLock(lock) {
        val room = inbox.size + held < settings.outboundFrames
        if room then inbox.enqueue(Arrived(frame, clock.instant())): Unit
        room
      }
      if queued then wake()
      else
        metrics.dropped("inbox_full", RelayFrame.events(frame))
        turnAway(frame)
        wake() // it may have been the last frame a terminal event waits for

  /** Notes how far the events of `frame` went, if it is one this subscription would have taken. */
  private def turnAway(frame: RelayFrame): Unit =
    val now = clock.instant()
    read(frame).filter(body => ofTenant(body) && within(body.sentAt, now, 1)).foreach { body =>
      val token = body.token.value
      val upTo  = body.firstIndex + body.events.size
      withLock(lock) {
        // one below the bar is of a run that lost the thread, or forged: it must not take the place of the thread's own
        if token >= bar then
          val before = turnedAway.getOrElse(token, TurnedAway(0L, last = false))
          turnedAway = turnedAway.updated(token, TurnedAway(math.max(before.upTo, upTo), before.last || body.last))
          // as for `claims`: only a forged frame has a claim far above the thread's
          if turnedAway.size > MaxClaims then turnedAway = turnedAway.removed(turnedAway.lastKey)
      }
    }

  /** Whether frames have arrived that [[next]] has not looked at; on any thread. */
  def arrived: Boolean = withLock(lock)(inbox.nonEmpty)

  // ---- the dispatcher thread's from here on

  /** When the listener's call under way began, and when its last one returned. */
  private var calledAt   = Instant.MIN
  private var returnedAt = Instant.MIN

  /** The listener is about to be called. */
  def calling(): Unit = calledAt = clock.instant()

  /**
   * The listener has returned. The time it took does not age a frame: the durable event a frame waits for may be queued
   * behind what a slow listener has yet to take. It only pauses the age, so a frame whose event never comes still goes.
   */
  def returned(): Unit =
    returnedAt = clock.instant()
    val took = java.time.Duration.between(calledAt, returnedAt)
    if waiting.nonEmpty && !took.isNegative then waiting = waiting.map(a => a.copy(at = a.at.plus(took)))

  /** Accepted frames whose place has not come, in the order they arrived. */
  private var waiting = Vector.empty[Accepted]

  /** The highest claim among the durable events delivered. Set by the dispatcher only, and read by [[offer]] too. */
  @volatile private var bar = Long.MinValue

  /** The claims whose terminal event was delivered, and when: kept as long as a frame of theirs may still be taken. */
  private var ended = Map.empty[Long, Instant]

  /** What was seen of each claim's frames, by token. */
  private var claims = TreeMap.empty[Long, Claim]

  /** The durable event `record` has been delivered, or was the last of the thread when the subscription was made. */
  def delivered(record: EventRecord): Unit =
    val token = record.token.value
    if token > bar then
      bar = token
      claims = claims.rangeFrom(token)
      withLock(lock) { turnedAway = turnedAway.rangeFrom(token) }
    if terminal(record.event) then
      val now = clock.instant()
      // let go only as a later run ends: its claim is then the bar, below which their frames are superseded
      ended = ended.filter((_, at) => within(at, now, 2)).updated(token, now)
      claims = claims.removed(token)
      withLock(lock) { turnedAway = turnedAway.removed(token) }

  /** Whether a durable event has been delivered, or [[delivered]] told of the thread's last. */
  def placed: Boolean = bar != Long.MinValue

  /** Whether the terminal event `record` is to wait: frames of its run have come, and its last one still may. */
  def awaits(record: EventRecord): Boolean =
    terminal(record.event) && claims.get(record.token.value).exists(!_.finished) &&
      !withLock(lock)(turnedAway.get(record.token.value)).exists(_.last)

  /**
   * What to deliver before the terminal event `record`: the gap for the live events of its run that came when there was
   * no room, if no frame after them has told of it. Nothing of the run comes later that could.
   */
  def lostBefore(record: EventRecord): Option[StreamEvent] =
    val token = record.token.value
    Option
      .when(terminal(record.event))(withLock(lock)(turnedAway.get(token)))
      .flatten
      .flatMap(away => gapOf(away.upTo - claims.get(token).fold(0L)(_.accounted)))

  /** The events to deliver now that `seq` is the last durable event delivered, in order. */
  def next(seq: Long): Vector[StreamEvent] =
    val frames = withLock(lock) {
      val all = inbox.dequeueAll(_ => true).toVector
      held += all.size
      all
    }
    val accepted       = frames.flatMap(accept)
    val now            = clock.instant()
    val (ready, later) = (waiting ++ accepted).partition(_.body.afterSeq <= seq)
    // one the durable event of which does not come - a forged one, say - must not hold its place for good
    val (kept, stale) = later.partition(a => !a.at.plusNanos(settings.maxAge.toNanos).isBefore(now))
    stale.foreach(_ => metrics.rejected("stale"))
    waiting = kept
    withLock(lock) { held = kept.size }
    ready.flatMap(a => shown(a.body))

  /** `arrived`'s frame, if this subscription may show it. */
  private def accept(arrived: Arrived): Option[Accepted] =
    read(arrived.frame) match
      case None                                              => refused("seal")
      case Some(body) if !ofTenant(body)                     => refused("tenant")
      case Some(body) if !within(body.sentAt, arrived.at, 1) => refused("stale")
      case Some(body) =>
        val token = body.token.value
        val claim = claims.getOrElse(token, new Claim)
        if refusable(body) then None
        else if body.relaySeq <= claim.relaySeq then refused("replay")
        else
          claim.relaySeq = body.relaySeq
          claims = claims.updated(token, claim)
          // only a forged frame has a claim far above the thread's: the thread's own go last
          if claims.size > MaxClaims then
            claims.keys.toVector.reverseIterator.find(_ != token).foreach(highest => claims = claims.removed(highest))
          // one that came during a call begins to age when it returned
          Some(Accepted(body, if arrived.at.isAfter(returnedAt) then arrived.at else returnedAt))

  private def refused(reason: String): Option[Nothing] =
    metrics.rejected(reason)
    None

  private def ofTenant(body: RelayBody): Boolean = tenant.forall(_ == body.tenantId.map(_.value))

  /** Whether `body` is of a claim nothing more may be shown of, counted. */
  private def refusable(body: RelayBody): Boolean =
    val token = body.token.value
    if ended.contains(token) then
      metrics.dropped("hold_expired", body.events.size)
      true
    else if token < bar then
      metrics.rejected("superseded")
      true
    else false

  /** `body`'s events, its place having come, behind a gap for those lost before them. */
  private def shown(body: RelayBody): Vector[StreamEvent] =
    if refusable(body) then Vector.empty
    else
      val claim  = claims.getOrElse(body.token.value, new Claim)
      val missed = body.firstIndex - claim.accounted
      val gap    = gapOf(missed)
      // an event is shown once, also if a frame begins before the last one ended
      val events = if missed >= 0 then body.events else body.events.drop(math.min(-missed, Int.MaxValue.toLong).toInt)
      claim.accounted = math.max(claim.accounted, body.firstIndex + body.events.size)
      claim.finished = claim.finished || body.last
      metrics.received(events.size)
      gap.toVector ++ events.flatMap(e => StreamEvent.Live(e) +: childGap(e).toVector)

  private def gapOf(missed: Long): Option[StreamEvent] =
    Option.when(missed > 0)(StreamEvent.LiveGap(math.min(missed, Int.MaxValue.toLong).toInt))

  /** For a nested subscriber, that the live events of the child `event` starts are not sent here. */
  private def childGap(event: LiveEvent): Option[StreamEvent] =
    if nested then
      SubagentEvents.TaskStarted
        .unapply(StreamEvent.Live(event))
        // decoded from what another runtime sent: a JSON null is read as a null
        .flatMap(started => Option(started).flatMap(s => Option(s.child)))
        .map(child => StreamEvent.Nested(child, StreamEvent.LiveGap(0)))
    else None

  /** The body of `frame`, when it can be read and is this thread's, each event its claim's. */
  private def read(frame: RelayFrame): Option[RelayBody] =
    Option
      .when(Text.depthWithin(frame.envelope, BoundedJson.MaxDepth + EnvelopeDepth))(
        // a JSON null is read as a null: checked within the `Try`, so that what throws on one is a frame that cannot be read
        Try(upickle.default.read[RelayBody](frame.envelope))
          .filter(body =>
            Seq[Any](body.sentAt, body.token, body.origin, body.tenantId).forall(_ != null) &&
              body.threadId == threadId && body.firstIndex >= 0 &&
              body.events.forall(e =>
                e.threadId == threadId.value && e.token == body.token &&
                  Seq(e.runId, e.taskId, e.nodeId, e.name).forall(_ != null)
              )
          )
          .toOption
      )
      .flatten

  private def within(at: Instant, now: Instant, ages: Int): Boolean =
    java.time.Duration.between(at, now).abs.compareTo(java.time.Duration.ofNanos(settings.maxAge.toNanos * ages)) <= 0

private[graph] object RelayReceiver:

  /** Whether `event` ends its run: the last durable event of the claim. */
  def terminal(event: RunEvent): Boolean = event match
    case RunEvent.RunCompleted | RunEvent.RunSuspended(_) | RunEvent.RunFailed(_) | RunEvent.RunCancelled(_) |
        RunEvent.RunTimedOut(_) =>
      true
    case _ => false

  /** How deep an event's payload is in an envelope: the envelope, its events, the event. */
  private val EnvelopeDepth = 3

  /** The most claims whose frames are remembered; a thread has one at a time. */
  private val MaxClaims = 64

  final private case class Arrived(frame: RelayFrame, at: Instant)
  final private case class Accepted(body: RelayBody, at: Instant)

  /** The frames of a claim there was no room for: how far their events went, and whether its last was one of them. */
  final private case class TurnedAway(upTo: Long, last: Boolean)

  /** What was seen of one claim's frames. */
  final private class Claim:
    /** The last frame accepted. */
    var relaySeq = 0L

    /** Its live events delivered, or told of in a gap. */
    var accounted = 0L

    /** Its last frame has been delivered. */
    var finished = false
