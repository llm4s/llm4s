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
 * fuller than `queueGuard`, is dropped and counted. The connection is in autocommit, so each part of a frame is a
 * transaction of its own, which holds the lock that every committing `NOTIFY` takes only for an instant: a transaction
 * that writes nothing does not wait for a flush. One that fails is discarded, and another tried after a backoff from
 * 100 ms up to `callTimeout`.
 *
 * @param sending told before each frame is sent
 */
final private[postgres] class RelaySender(
  channel: String,
  connect: () => Connection,
  callTimeout: FiniteDuration,
  settings: RelaySettings,
  queueGuard: Double,
  counts: RelayMetrics,
  sending: () => Unit,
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

  /** Sends no more, and closes the connection; what waits is dropped. */
  def close(): Unit =
    closed = true
    withLock(lock) {
      outbound.clear()
      offered.signalAll()
    }
    current.foreach(sending => ChannelListener.abort(sending.connection))

  /** The next frame, and how many wait behind it; `None` once closed. */
  private def next(): Option[(RelayFrame, Int)] = withLock(lock) {
    while !closed && outbound.isEmpty do offered.awaitUninterruptibly()
    Option.when(!closed)((outbound.dequeue(), outbound.size))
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
        case Some((frame, waiting)) =>
          counts.outbound(waiting)
          send(frame).foreach(reason => counts.dropped(reason, RelayFrame.events(frame)))
    current.foreach(sending => ChannelListener.abort(sending.connection))

  /** Sends `frame`; why it was dropped, if it was. */
  private def send(frame: RelayFrame): Option[String] =
    connected() match
      case None => Some("send_failed")
      case Some(to) =>
        Try {
          if isCrowded(to) then Some("queue_guard")
          else
            sending()
            RelayPart.of(frame).foreach(part => notify(to, part.payload))
            None
        } match
          case Success(outcome) => outcome
          case Failure(e) =>
            current = None
            ChannelListener.abort(to.connection)
            failed(e)
            Some("send_failed")

  private def connected(): Option[Sending] =
    if current.isEmpty && !closed && nanoTime() - retryAt >= 0 then
      Try(connect()).flatMap { c =>
        val opened = Try {
          c.setAutoCommit(true)
          Sending(c, c.unwrap(classOf[PGConnection]).getBackendPID, c.prepareStatement(ChangeNotifier.NotifySql))
        }
        if opened.isFailure then ChannelListener.abort(c)
        opened
      } match
        case Failure(e) => failed(e)
        case Success(opened) =>
          backoff = ChannelListener.InitialBackoff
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

  private def notify(to: Sending, payload: String): Unit = ChannelListener.bounded(to.connection, callTimeout) {
    to.statement.setString(1, channel)
    to.statement.setString(2, payload)
    to.statement.execute(): Unit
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

  /** How often that is read, at most. */
  private val UsageEvery: FiniteDuration = 1.second

  final private case class Sending(connection: Connection, pid: Int, statement: PreparedStatement)
