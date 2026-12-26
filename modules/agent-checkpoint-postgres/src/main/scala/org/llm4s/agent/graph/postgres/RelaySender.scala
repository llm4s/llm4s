package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ withLock, RelayFrame, RelaySettings }
import org.llm4s.agent.metrics.RelayMetrics
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory

import java.sql.{ Connection, PreparedStatement }
import java.util.concurrent.locks.ReentrantLock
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

  /** The sending connection's backend process id, which each of its notifications carries. */
  def pid: Option[Int] = current.map(_.pid)

  /** Queues `frame`, or drops it if there is no room. Never waits. */
  def offer(frame: RelayFrame): Unit =
    val taken = withLock(lock) {
      val room = !closed && outbound.size < settings.outboundFrames
      if room then
        outbound.enqueue(frame)
        if thread.isEmpty then
          val started = Thread.ofPlatform().daemon(true).name(s"llm4s-relay-send-$channel").unstarted(() => run())
          thread = Some(started)
          started.start()
        offered.signal()
      room
    }
    if !taken then counts.dropped("outbound_full", RelayFrame.events(frame))

  /** Sends no more, and closes the connection; what waits is dropped, and not counted. */
  def close(): Unit =
    closed = true
    withLock(lock) {
      outbound.clear()
      offered.signalAll()
    }
    current.foreach(sending => ChannelListener.abort(sending.connection))

  /** The next frame, once there is one; `None` once closed. */
  private def next(): Option[RelayFrame] = withLock(lock) {
    while !closed && outbound.isEmpty do offered.awaitUninterruptibly()
    Option.when(!closed)(outbound.dequeue())
  }

  /** Another frame if one waits that has at most `room` parts. */
  private def another(room: Int): Option[Outgoing] =
    withLock(lock)(outbound.headOption).map(Outgoing(_)).filter(_.parts.size <= room).filter { _ =>
      // this thread is the only one to take frames, but `close` may have emptied the queue meanwhile
      withLock(lock)(outbound.removeHeadOption().isDefined)
    }

  // ---- the sending thread's from here on

  private var retryAt = nanoTime()
  private var backoff = ChannelListener.InitialBackoff
  private var warned  = Map.empty[String, Long] // when each kind of trouble was last said
  private var usageAt = Option.empty[Long]
  private var crowded = false

  private def run(): Unit =
    var going = true
    while going do
      next() match
        case None => going = false
        case Some(frame) =>
          val batch = together(Outgoing(frame))
          counts.outbound(withLock(lock)(outbound.size))
          send(batch.flatMap(_.parts)).foreach { reason =>
            batch.foreach(sent => counts.dropped(reason, RelayFrame.events(sent.frame)))
          }
    current.foreach(sending => ChannelListener.abort(sending.connection))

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

  /** A frame, and the payloads of its parts. */
  final private case class Outgoing(frame: RelayFrame):
    val parts: Vector[String] = RelayPart.of(frame).map(_.payload)

  final private case class Sending(connection: Connection, pid: Int, statement: PreparedStatement)
