package org.llm4s.agent.graph.postgres

import org.llm4s.error.CancelledError
import org.llm4s.util.Redaction
import org.postgresql.{ PGConnection, PGNotification }

import java.sql.Connection
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/**
 * One dedicated connection that `LISTEN`s on `channel` and tells `heard` what comes, for as long as it is open: the
 * store's change notification ([[ChangeNotifier]]) and [[PostgresLiveRelay]] each have one.
 *
 * It runs on a daemon thread of its own from [[start]] until [[close]]: connect, `LISTEN`, then receive notifications,
 * running a bounded heartbeat (`SELECT 1`, aborted after `callTimeout`) whenever `callTimeout` passes without one, so a
 * connection the network lost silently is noticed. A connection that fails is discarded, and connecting is retried with
 * a backoff from 100 ms up to `callTimeout`; one that is not PostgreSQL's never will be, and is not tried again.
 */
final private[postgres] class ChannelListener(
  val channel: String,
  connect: () => Connection,
  callTimeout: FiniteDuration,
  threadName: String,
  heard: ChannelListener.Heard
):
  import ChannelListener.*

  private val started                                  = new AtomicBoolean(false)
  private val opened                                   = new AtomicInteger(0)
  @volatile private var closed                         = false
  @volatile private var current: Option[Listen]        = None
  @volatile private var listenerThread: Option[Thread] = None

  /** Whether it is connected and `LISTEN`ing. */
  def listening: Boolean = current.isDefined

  /** The listening connection's backend process id, while it is listening. */
  def pid: Option[Int] = current.map(_.pid)

  /** How many connections it has opened: one, unless one was lost. */
  def connectionsOpened: Int = opened.get

  /** Starts it, unless it was started or closed before. */
  def start(): Unit = if !closed && started.compareAndSet(false, true) then
    val thread = Thread.ofPlatform().daemon(true).name(threadName).unstarted(() => run())
    listenerThread = Some(thread)
    thread.start()

  /** Stops it and closes its connection. */
  def close(): Unit =
    closed = true
    current.foreach(listen => abort(listen.connection))
    listenerThread.foreach(_.interrupt())

  private def run(): Unit =
    var backoff              = InitialBackoff
    var warned: Option[Long] = None
    var permanent            = false
    while !closed && !permanent do
      listen() match
        case Left(Unlistenable.Never(problem)) =>
          // a connection that is not PostgreSQL's never will be: said once (#3098)
          heard.cannotListen(problem, forGood = true)
          permanent = true
        case Left(Unlistenable.Now(problem)) =>
          // said at once, then at most once a minute while it lasts, so a database that refuses it is seen (#3098)
          val now = System.nanoTime()
          if warned.forall(at => now - at >= WarnEvery.toNanos) then
            heard.cannotListen(problem, forGood = false)
            warned = Some(now)
          // each attempt is bounded by the connection's own timeouts, and only close interrupts this sleep, after
          // which the loop ends
          CancelledError.catchInterrupt(Thread.sleep(backoff.toMillis)): Unit
          backoff = (backoff * 2).min(callTimeout.max(InitialBackoff))
        case Right(listen) =>
          warned = None
          backoff = InitialBackoff
          current = Some(listen)
          if closed then abort(listen.connection)
          else
            heard.listening()
            receive(listen)
          current = None
          abort(listen.connection)
          heard.stopped(lost = !closed)

  /** A connection `LISTEN`ing on the channel, or why there is none: for now, or for good. */
  private def listen(): Either[Unlistenable, Listen] =
    Try(connect()).toEither.left.map(e => Unlistenable.Now(describe(e))).flatMap { c =>
      opened.incrementAndGet(): Unit
      // the driver's own connection first: one that is not PostgreSQL's never will be
      val listening = Try(c.unwrap(classOf[PGConnection])).toEither.left
        .map(e => Unlistenable.Never(s"its connections are not PostgreSQL JDBC connections (${describe(e)})"))
        .flatMap { pg =>
          Try {
            c.setAutoCommit(true)
            bounded(c, callTimeout)(Using.resource(c.createStatement())(_.execute(s"""LISTEN "$channel"""")): Unit)
            Listen(c, pg)
          }.toEither.left.map(e => Unlistenable.Now(describe(e)))
        }
      if listening.isLeft then abort(c)
      listening
    }

  /** Receives notifications until the connection fails, or the listener is closed. */
  private def receive(listen: Listen): Unit =
    val waitMillis = math.max(1L, callTimeout.toMillis).min(Int.MaxValue.toLong).toInt
    var healthy    = true
    while healthy && !closed do
      Try(listen.pg.getNotifications(waitMillis)) match
        case scala.util.Failure(_) => healthy = false
        case scala.util.Success(found) =>
          val notes = Option(found).toVector.flatten
          if notes.isEmpty then
            // quiet for a whole interval: prove the connection still answers, within the call timeout
            healthy = Try(
              bounded(listen.connection, callTimeout)(Using.resource(listen.connection.createStatement()) {
                _.execute("SELECT 1"): Unit
              })
            ).isSuccess
          else notes.foreach(heard.notified)

private[postgres] object ChannelListener:

  /** What a [[ChannelListener]] tells its owner, on the listener's thread. None of these may throw or block. */
  trait Heard:
    /**
     * It cannot listen, because of `problem`: `forGood`, and it has stopped trying, or for now, which is said at most
     * once a minute while it lasts.
     */
    def cannotListen(problem: String, forGood: Boolean): Unit

    /** It listens from now on: what was sent before did not come. */
    def listening(): Unit

    def notified(note: PGNotification): Unit

    /** It listens no more: its connection was `lost`, and it is trying to get another, or it was closed. */
    def stopped(lost: Boolean): Unit

  val InitialBackoff: FiniteDuration = 100.millis

  /** How often a listener that still cannot listen says so (#3098). */
  val WarnEvery: FiniteDuration = 1.minute

  /** Why there is no listening connection: for now (retried), or for good (never retried). */
  private enum Unlistenable:
    case Now(problem: String)
    case Never(problem: String)

  final private case class Listen(connection: Connection, pg: PGConnection):
    val pid: Int = pg.getBackendPID

  /** PostgreSQL's longest identifier, which a channel name must fit. */
  private val MaxChannel = 63

  /**
   * The channel `<purpose>_<schema>` where that fits an identifier, and otherwise a hash of the schema after
   * `<purpose>.` (a `.` no schema name has), so that the channels of two schemas of one database are never the same.
   */
  def channelFor(purpose: String, schema: String): String =
    val readable = s"${purpose}_$schema"
    if readable.length <= MaxChannel then readable
    else s"$purpose.${org.llm4s.util.Hex.sha256(schema).take(16)}"

  /** A failure's message for a log line, its known secrets scrubbed. */
  def describe(e: Throwable): String =
    Redaction.scrubKnown(Option(e.getMessage).getOrElse(e.getClass.getName))

  def abort(c: Connection): Unit =
    Try(c.abort(command => command.run())): Unit
    Try(c.close()): Unit

  /** `body` on `c`, which is aborted if `body` runs past `callTimeout`. */
  def bounded[A](c: Connection, callTimeout: FiniteDuration)(body: => A): A =
    val watch   = PostgresCheckpointer.Watch.arm(c, callTimeout)
    val outcome = Try(body)
    val fired   = !watch.disarm()
    if fired then throw new java.sql.SQLTimeoutException(PostgresCheckpointer.timedOut(callTimeout))
    outcome.get
