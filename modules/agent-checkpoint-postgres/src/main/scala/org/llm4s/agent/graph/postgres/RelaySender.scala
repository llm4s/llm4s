package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ withLock, RelayFrame, RelaySettings }
import org.llm4s.agent.metrics.RelayMetrics
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory

import java.sql.{ Connection, PreparedStatement }
import java.util.concurrent.locks.ReentrantLock
import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.duration.*
import scala.util.{ Failure, Success, Try, Using }

/**
 * The sending half of a [[PostgresLiveRelay]]: a queue of at most `outboundFrames` frames, and one connection of its own
 * that `NOTIFY`s them in order, on a daemon thread that starts with the first.
 *
 * Whoever offers a frame never waits: one that finds no room, or no connection, or PostgreSQL's notification queue
 * fuller than `queueGuard`, is dropped and counted.
 *
 * What waits is sent together, in one statement and so one transaction, of at most `MaxParts` notifications. Every
 * transaction that notifies takes one lock of the whole server to commit, and a checkpoint's holds it while it is
 * flushed to disk. The relay's own does not wait for a flush and holds the lock for an instant, but
 * it waits its turn behind them: with a transaction for each frame, a slow disk would let through only as many frames as
 * the store commits. A connection that fails is discarded, and another tried after a backoff from 100 ms up to
 * `callTimeout`.
 *
 * @param sending told before each transaction
 * @param notSent told when the transaction that `sending` was told of failed
 */
final private[postgres] class RelaySender(
  channel: String,
  connect: () => Connection,
  callTimeout: FiniteDuration,
  settings: RelaySettings,
  queueGuard: Double,
  counts: RelayMetrics,
  sending: () => Unit,
  notSent: () => Unit,
  nanoTime: () => Long
):
  import RelaySender.*

  private val lock     = new ReentrantLock()
  private val offered  = lock.newCondition()
  private val outbound = mutable.Queue.empty[RelayFrame]

  private var thread: Option[Thread] = None // guarded by `lock`, as `outbound` is
  @volatile private var closed       = false

  @volatile private var current: Option[Sending] = None

  /**
   * Events dropped, by reason, since they were last recorded; whether they or the depth of `outbound` changed since; and
   * whether a recorder is at it. Guarded by `lock`.
   */
  private var lost      = Map.empty[String, Long]
  private var changed   = false
  private var recording = false

  /** The sending connection's backend process id, which each of its notifications carries. */
  def pid: Option[Int] = current.map(_.pid)

  /** Queues `frame`, or drops it if there is no room. Never waits. */
  def offer(frame: RelayFrame): Unit =
    val taken = withLock(lock) {
      val room = !closed && outbound.size < settings.outboundFrames
      if room then
        outbound.enqueue(frame)
        offered.signal()
      room
    }
    if taken then note() else dropped("outbound_full", Vector(frame))
    // last, as it throws where no thread is to be had; also with no room, which a sender that ended may have left
    withLock(lock)(ensureSender())

  /** Starts a sending thread if frames wait and there is none; holding `lock`. */
  private def ensureSender(): Unit =
    if thread.isEmpty && !closed && outbound.nonEmpty then
      val started = Thread.ofPlatform().daemon(true).name(s"llm4s-relay-send-$channel").unstarted(() => run())
      started.start()
      thread = Some(started)

  /** Sends no more, and closes the connection; what waits is dropped, and not counted. */
  def close(): Unit =
    closed = true
    withLock(lock) {
      outbound.clear()
      offered.signalAll()
    }
    note()
    current.foreach(sending => ChannelListener.abort(sending.connection))

  /** Counts the events of `frames`, which are not sent, because of `reason`. */
  private def dropped(reason: String, frames: Vector[RelayFrame]): Unit =
    if counts.active then
      val events = frames.map(RelayFrame.events(_).toLong).sum
      note { lost = lost.updated(reason, lost.getOrElse(reason, 0L) + events) }

  /**
   * Has the depth of the queue and what was dropped recorded, by a virtual thread that lives while there is something to
   * record. A collector is the application's code: it may be slow or broken, and neither whoever offers a frame nor the
   * sending thread calls it for these. The sending thread may also be held up in a `NOTIFY`, which is when the depth matters. One
   * recorder runs at a time and reads the depth as it records it, so the gauge never goes back to an older one.
   */
  private def note(change: => Unit = ()): Unit =
    val start = counts.active && withLock(lock) {
      // with `changed`, in one hold of the lock: a recorder between the two would clear what it did not record
      change
      val idle = !recording
      changed = true
      recording = true
      idle
    }
    if start then
      unlessDone(withLock(lock) { recording = false }) {
        Try(Thread.ofVirtual().name("llm4s-relay-metrics").start(() => record())).isSuccess
      }

  private def record(): Unit =
    @tailrec def next(): Unit =
      val noted = withLock(lock) {
        val now = Option.when(changed)((lost, outbound.size))
        lost = Map.empty
        changed = false
        recording = now.isDefined
        now
      }
      noted match
        case None => ()
        case Some((dropped, waiting)) =>
          dropped.foreach((reason, events) => counts.dropped(reason, events))
          counts.outbound("transport", waiting)
          next()
    // ended by a throw past `Try` (a fatal one): the next change starts another
    unlessDone(withLock(lock) { recording = false }) {
      next()
      true
    }

  /** The next frame, once there is one; `None` once closed. */
  private def next(): Option[RelayFrame] = withLock(lock) {
    while !closed && outbound.isEmpty do offered.awaitUninterruptibly()
    Option.when(!closed)(taken(outbound.dequeue()))
  }

  /** Another frame if one waits that has at most `room` parts. */
  private def another(room: Int): Option[Outgoing] =
    withLock(lock)(outbound.headOption).map(Outgoing(_)).filter(_.parts.size <= room).filter { _ =>
      // this thread is the only one to take frames, but `close` may have emptied the queue meanwhile
      withLock(lock)(outbound.removeHeadOption().map(taken).isDefined)
    }

  // ---- the sending thread's from here on

  /** The frames taken from the queue and neither sent nor counted as dropped yet. */
  private var inHand = Vector.empty[RelayFrame]

  private def taken(frame: RelayFrame): RelayFrame =
    inHand :+= frame
    frame

  private var retryAt = nanoTime()
  private var backoff = ChannelListener.InitialBackoff
  private var warned  = Map.empty[String, Long] // when each kind of trouble was last said
  private var usageAt = Option.empty[Long]
  private var crowded = false

  /**
   * Sends until closed. Ended by a throw past `Try` instead (a fatal one: no memory, or a frame nested too deep to be
   * written, which no runtime sends), it counts what it had taken, and another thread goes on with what waits.
   */
  private def run(): Unit =
    unlessDone(replaced()) {
      sendAll()
      current.foreach(sending => ChannelListener.abort(sending.connection))
      true
    }

  /** Hands over from the sending thread, which is ending though the relay is open, to another. */
  private def replaced(): Unit =
    val connection = current.map(_.connection)
    val unsent     = inHand
    // the next thread's from when `thread` is free
    current = None
    inHand = Vector.empty
    // also when no thread is to be had: the next frame offered starts one then
    Using.resource(new AutoCloseable {
      def close(): Unit =
        connection.foreach(ChannelListener.abort)
        dropped("send_failed", unsent)
    }) { _ =>
      withLock(lock) {
        thread = None
        ensureSender()
      }
    }

  private def sendAll(): Unit =
    var going = true
    while going do
      next() match
        case None => going = false
        case Some(frame) =>
          val batch = together(Outgoing(frame))
          note()
          val refused = send(batch.flatMap(_.parts))
          inHand = Vector.empty
          refused.foreach(reason => dropped(reason, batch.map(_.frame)))

  /** `first`, and what waits behind it, up to `MaxParts` notifications; a longer frame goes alone. */
  private def together(first: Outgoing): Vector[Outgoing] =
    val batch = Vector.newBuilder[Outgoing] += first
    var room  = MaxParts - first.parts.size
    var going = true
    while going do
      another(room) match
        case Some(more) =>
          batch += more
          room -= more.parts.size
        case None => going = false
    batch.result()

  /** Sends `parts` in one transaction; why they were dropped, if they were. */
  private def send(parts: Vector[String]): Option[String] =
    connected() match
      case None => Some("send_failed")
      case Some(to) =>
        var announced = false
        Try {
          if isCrowded(to) then Some("queue_guard")
          else
            announced = true
            sending()
            notify(to, parts)
            // only now: a server that takes connections and no NOTIFY, a standby say, is not asked again and again
            backoff = ChannelListener.InitialBackoff
            None
        } match
          case Success(outcome) => outcome
          case Failure(e) =>
            current = None
            ChannelListener.abort(to.connection)
            if announced then notSent()
            failed(e)
            Some("send_failed")

  private def connected(): Option[Sending] =
    if current.isEmpty && !closed && nanoTime() - retryAt >= 0 then
      Try(connect()).flatMap { c =>
        val opened = Try {
          c.setAutoCommit(true)
          Sending(c, c.unwrap(classOf[PGConnection]).getBackendPID, c.prepareStatement(NotifySql))
        }
        if opened.isFailure then ChannelListener.abort(c)
        opened
      } match
        case Failure(e) => failed(e)
        case Success(opened) =>
          usageAt = None
          current = Some(opened)
          // one that `close` could not see yet
          if closed then ChannelListener.abort(opened.connection)
    current

  private def failed(e: Throwable): Unit =
    retryAt = nanoTime() + backoff.toNanos
    backoff = (backoff * 2).min(callTimeout.max(ChannelListener.InitialBackoff))
    if !closed then
      warn(
        "failed",
        s"cannot send on channel $channel, dropping live events until it can: ${ChannelListener.describe(e)}"
      )

  private def notify(to: Sending, parts: Vector[String]): Unit = ChannelListener.bounded(to.connection, callTimeout) {
    val payloads = to.connection.createArrayOf("text", parts.toArray[AnyRef])
    to.statement.setString(1, channel)
    to.statement.setArray(2, payloads)
    to.statement.execute()
    payloads.free()
  }

  /**
   * Whether PostgreSQL's notification queue is too full to add to, read once a second at most: it is one for the whole
   * server, and once it is full the store's own commits fail.
   */
  private def isCrowded(to: Sending): Boolean =
    val now = nanoTime()
    if usageAt.forall(at => now - at >= UsageEvery.toNanos) then
      val usage = ChannelListener.bounded(to.connection, callTimeout) {
        Using.Manager { use =>
          val rows = use(use(to.connection.createStatement()).executeQuery(UsageSql))
          if rows.next() then rows.getDouble(1) else 0.0
        }.get
      }
      usageAt = Some(now)
      crowded = usage > queueGuard
      if crowded then
        warn(
          "crowded",
          f"PostgreSQL's notification queue is ${usage * 100}%.0f%% full: dropping live events until it is not, so that commits do not fail. A session that listens and stays in a transaction keeps it from being emptied"
        )
    crowded

  private def warn(kind: String, message: => String): Unit =
    val now = nanoTime()
    if warned.get(kind).forall(at => now - at >= ChannelListener.WarnEvery.toNanos) then
      warned = warned.updated(kind, now)
      logger.warn(message)

private[postgres] object RelaySender:
  private val logger = LoggerFactory.getLogger(classOf[PostgresLiveRelay])

  /** The fraction of the server's notification queue that is in use. */
  val UsageSql: String = "SELECT pg_notification_queue_usage()"

  /** Notifies a channel of each text of an array, in the array's order, which is the order they arrive in. */
  val NotifySql: String =
    "SELECT count(pg_notify(?, part)) FROM " +
      "(SELECT part FROM unnest(?) WITH ORDINALITY AS parts(part, place) ORDER BY place) AS ordered"

  /** The most notifications of one transaction, unless one frame takes more: under 2 MB, sent in a few milliseconds. */
  val MaxParts: Int = 256

  /** How often [[UsageSql]] is read, at most. */
  private val UsageEvery: FiniteDuration = 1.second

  /** Runs `body`, and `otherwise` unless it answered true: also when it threw what no `Try` catches. */
  private def unlessDone(otherwise: => Unit)(body: => Boolean): Unit =
    var done = false
    Using.resource(new AutoCloseable { def close(): Unit = if !done then otherwise })(_ => done = body)

  /** A frame, and the payloads of its parts. */
  final private case class Outgoing(frame: RelayFrame):
    val parts: Vector[String] = RelayPart.of(frame).map(_.payload)

  final private case class Sending(connection: Connection, pid: Int, statement: PreparedStatement)
