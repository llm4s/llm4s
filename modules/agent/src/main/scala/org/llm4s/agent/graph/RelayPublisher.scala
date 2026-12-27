package org.llm4s.agent.graph

import org.llm4s.agent.harness.Text
import org.llm4s.agent.metrics.RelayMetrics
import org.llm4s.util.BoundedJson

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import scala.annotation.tailrec
import scala.collection.mutable
import scala.util.{ Try, Using }

/**
 * Sends a runtime's own live events through its [[LiveRelay]] (RFC 0015, section 6). The [[EventHub]] tells it, holding
 * its lock, of each live event it offers its subscribers ([[offer]]), of each hand-over of a commit ([[handedOver]]) and
 * of each thread a run lets go of ([[forget]]), so a frame never holds events from both sides of a commit. Those only
 * queue a frame. The hub then calls [[send]], which has a thread of the publisher's give the relay the frames in the
 * order they were closed.
 */
final private[graph] class RelayPublisher(relay: LiveRelay, origin: RelayOrigin, clock: Clock):
  private val settings = relay.settings
  private val metrics  = new RelayMetrics(relay.metrics)

  /** Guards the state below; taken holding the hub's lock, so nothing outside this class is called holding it. */
  private val lock = new ReentrantLock()

  /** The claim each thread's live events are sent under, until its run ends or lets the thread go. */
  private var claims = Map.empty[ThreadId, Claim]

  /** Frames closed and not yet given to the relay, in order: at most `outboundFrames`. */
  private val outbox = mutable.Queue.empty[RelayBody]

  /** Whether a sender thread is at the outbox; guarded by `lock`. */
  private var sending = false

  /**
   * Events lost and events sent since the metrics were last recorded, and whether the outbox changed since; guarded by
   * `lock`. A metrics collector is the application's code, so only the recorder, a thread of the publisher's, calls it
   * ([[record]]): one that is slow holds up that thread only, never a run, a commit, the hub or the sender, whose
   * callers may hold a thread's commit lock or the runtime's lock on its runs.
   */
  private var lost      = Map.empty[String, Long]
  private var sent      = 0L
  private var changed   = false
  private var recording = false

  /** Numbers each batch, so a flush thread knows its own without keeping it, and its events, alive. */
  private var batches = 0L

  private def drop(reason: String, events: Long): Unit =
    if events > 0 && metrics.active then lost = lost.updated(reason, lost.getOrElse(reason, 0L) + events)

  /** Notes that the metrics have something new; whether a recorder must be started for it; holding `lock`. */
  private def noted(): Boolean =
    val start = metrics.active && !recording
    changed = metrics.active
    if start then recording = true
    start

  /** How many threads it keeps a claim for; for tests. */
  private[graph] def threads: Int = withLock(lock)(claims.size)

  /** Whether nothing waits to be given to the relay, and no sender is at it; for tests. */
  private[graph] def idle: Boolean = withLock(lock)(outbox.isEmpty && !sending)

  final private class Claim(val threadId: ThreadId, val tenantId: Option[TenantId], val token: FencingToken):
    /** Live events sent under the claim, lost ones included. */
    var counted  = 0L
    var relaySeq = 0L

    /** Where its newest frame goes: an empty last one goes there too, behind the frames before it. */
    var afterSeq             = 0L
    var ended                = false
    var batch: Option[Batch] = None

  /** The frame events are added to. */
  final private class Batch(val firstIndex: Long, val number: Long):
    val events = Vector.newBuilder[LiveEvent]
    var bytes  = 0L

  /** How many bytes `event`'s JSON takes; `None` when it may not be sent. Holding no lock: it writes the JSON. */
  def sized(event: LiveEvent): Option[Int] =
    Option
      .when(Text.depthWithin(event.payload, BoundedJson.MaxDepth))(
        upickle.default.write(event).getBytes(UTF_8).length
      )
      .filter(_ <= settings.maxEventBytes)

  /** Adds `event`, which takes `bytes`, sent once the thread had `afterSeq`; holding the hub's lock. */
  def offer(
    threadId: ThreadId,
    tenantId: Option[TenantId],
    event: LiveEvent,
    bytes: Option[Int],
    afterSeq: Long
  ): Unit =
    withLock(lock) {
      val claim = claims.get(threadId).filter(_.token == event.token).getOrElse {
        claims.get(threadId).foreach(close(_, last = false))
        val started = new Claim(threadId, tenantId, event.token)
        claims = claims.updated(threadId, started)
        started
      }
      // sent by a node that outlived its run's end: no subscriber may be shown it
      if !claim.ended then
        bytes match
          case None =>
            // a frame's events follow one another, so what comes after the lost one goes in the next
            close(claim, last = false)
            claim.counted += 1
            drop("too_large", 1)
          case Some(size) =>
            if claim.batch.exists(b => b.bytes > 0 && b.bytes + size > settings.maxFrameBytes) then
              close(claim, last = false)
            val batch = claim.batch.getOrElse(begun(claim, afterSeq))
            batch.events += event
            batch.bytes += size
            claim.counted += 1
            if batch.bytes >= settings.maxFrameBytes then close(claim, last = false)
    }

  /** The commit of `records` was handed over: what was sent before it is closed; holding the hub's lock. */
  def handedOver(threadId: ThreadId, records: Vector[EventRecord]): Unit =
    withLock(lock) {
      claims.get(threadId).filterNot(_.ended).foreach { claim =>
        val last = records.exists(r => r.token == claim.token && RelayReceiver.terminal(r.event))
        // a run that sent nothing has no subscriber waiting for its last frame
        close(claim, last && claim.counted > 0)
        claim.ended = last
      }
    }

  /** The run on the thread has let it go: whatever it still had is closed, and its claim forgotten. */
  def forget(threadId: ThreadId): Unit =
    withLock(lock) {
      claims.get(threadId).foreach(close(_, last = false))
      claims = claims - threadId
    }

  /** Begins a frame, closed after `flushEvery` unless it is sooner; holding `lock`. */
  private def begun(claim: Claim, afterSeq: Long): Batch =
    batches += 1
    val batch = new Batch(claim.counted, batches)
    claim.batch = Some(batch)
    claim.afterSeq = afterSeq
    val number = batch.number
    val flush: Runnable = () =>
      TimeUnit.NANOSECONDS.sleep(settings.flushEvery.toNanos)
      withLock(lock)(if claim.batch.exists(_.number == number) then close(claim, last = false))
      send()
    // with no thread to be had the frame waits for a commit, or for its events to fill it
    Try(Thread.ofVirtual().name(s"llm4s-relay-flush-${claim.threadId.value}").start(flush)): Unit
    batch

  /** Queues `claim`'s frame, or with `last` an empty one if it has none; holding `lock`. */
  private def close(claim: Claim, last: Boolean): Unit =
    val batch = claim.batch
    claim.batch = None
    if batch.isDefined || last then
      val events = batch.fold(Vector.empty[LiveEvent])(_.events.result())
      if outbox.size >= settings.outboundFrames then drop("outbound_full", events.size)
      else
        claim.relaySeq += 1
        outbox.enqueue(
          RelayBody(
            claim.threadId,
            claim.tenantId,
            claim.token,
            origin,
            claim.relaySeq,
            // stamped as it is sent
            java.time.Instant.EPOCH,
            claim.afterSeq,
            batch.fold(claim.counted)(_.firstIndex),
            last,
            events
          )
        )

  /**
   * Gives the relay every frame queued, in order, from a virtual thread of its own, started if none is at it. So a
   * relay that is slow, against its contract, holds up that thread only: never a run, a commit or the hub, whose locks
   * the callers may hold. Its frames then wait in the outbox, and past `outboundFrames` are dropped.
   */
  def send(): Unit =
    val (start, recorder) = withLock(lock) {
      val idle = outbox.nonEmpty && !sending
      if idle then sending = true
      // also while a sender is stuck in `publish`, when the depth is what matters
      (idle, noted())
    }
    if start && Try(Thread.ofVirtual().name("llm4s-relay-send").start(() => sender())).isFailure then
      withLock(lock) { sending = false }
    if recorder then record()

  /** [[drain]], and if it ends by a throw past `Try` (a fatal one), the next [[send]] starts another sender. */
  private def sender(): Unit =
    var drained = false
    Using.resource(new AutoCloseable {
      def close(): Unit = if !drained then withLock(lock) { sending = false }
    }) { _ =>
      drain()
      drained = true
    }

  @tailrec private def drain(): Unit =
    val (next, recorder) = withLock(lock) {
      val body = Option.when(outbox.nonEmpty)(outbox.dequeue())
      if body.isEmpty then sending = false
      (body, noted())
    }
    if recorder then record()
    next match
      case None       => ()
      case Some(body) =>
        // `publish` must not throw; one that does loses its frame, never the run
        val published = Try(relay.publish(RelayFrame.of(body.withSentAt(clock.instant())))).isSuccess
        if metrics.active then
          val recorder = withLock(lock) {
            if published then sent += body.events.size else drop("send_failed", body.events.size)
            noted()
          }
          if recorder then record()
        drain()

  /** Starts the recorder, which gives the collector what was noted until nothing new is. */
  private def record(): Unit =
    val recorder: Runnable = () =>
      var done = false
      // ended by a throw past `Try` (a fatal one): the next note starts another
      Using.resource(new AutoCloseable {
        def close(): Unit = if !done then withLock(lock) { recording = false }
      }) { _ =>
        recorded()
        done = true
      }
    if Try(Thread.ofVirtual().name("llm4s-relay-metrics").start(recorder)).isFailure then
      withLock(lock) { recording = false }

  /**
   * Records what was noted, on the recorder's thread, then again while more was noted meanwhile. Only one recorder runs
   * at a time, and it reads the depth as it records it, so the gauge never goes back to an older depth.
   */
  @tailrec private def recorded(): Unit =
    val taken = withLock(lock) {
      if !changed then
        recording = false
        None
      else
        changed = false
        val got = (lost, sent, outbox.size)
        lost = Map.empty
        sent = 0
        Some(got)
    }
    taken match
      case None => ()
      case Some((dropped, events, waiting)) =>
        dropped.foreach((reason, n) => metrics.dropped(reason, n))
        metrics.published(events)
        metrics.outbound("runtime", waiting)
        recorded()
