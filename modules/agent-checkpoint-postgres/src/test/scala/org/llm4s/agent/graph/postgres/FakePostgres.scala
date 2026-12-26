package org.llm4s.agent.graph.postgres

import org.postgresql.{ PGConnection, PGNotification }

import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.nio.charset.StandardCharsets
import java.sql.{ Connection, PreparedStatement, ResultSet, SQLException, Statement }
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, LinkedBlockingQueue, TimeUnit }
import scala.jdk.CollectionConverters.*

/**
 * As much of a PostgreSQL server as `LISTEN`/`NOTIFY` needs, in memory: a `NOTIFY` reaches every connection that is
 * listening on its channel, the sender's own included, with the sender's process id; a payload of 8000 bytes or more is
 * refused, as the server refuses it; and a connection that was aborted fails whatever is asked of it. The relay against a
 * real server is `modules/it`'s `PostgresLiveRelaySpec`.
 */
final private[postgres] class FakePostgres:

  /** What `pg_notification_queue_usage()` says. */
  @volatile var usage: Double = 0.0

  /** Whether a connection is refused. */
  @volatile var down: Boolean = false

  /** Whether it is behind a pooler that shares connections: `LISTEN` succeeds, and nothing ever arrives. */
  @volatile var pooled: Boolean = false

  /** Holds each `NOTIFY` until it is released. */
  @volatile var hold: Option[CountDownLatch] = None

  /** Whether asking for the queue's usage fails. */
  @volatile var usageFails: Boolean = false

  /** Whether a `NOTIFY` fails, as when the server is shutting down. */
  @volatile var refusing: Boolean = false

  /** How many notifications each transaction held, in order. */
  val transactions = new CopyOnWriteArrayList[Int]()

  val attempts     = new AtomicInteger()
  val usageReads   = new AtomicInteger()
  val payloads     = new CopyOnWriteArrayList[String]()
  private val live = new CopyOnWriteArrayList[Session]()

  def connect(): Connection =
    attempts.incrementAndGet()
    if down then throw new SQLException("the server is down")
    val session = new Session(FakePostgres.pids.incrementAndGet())
    live.add(session)
    session.connection

  /** How many connections are open. */
  def open: Int = live.size

  /** Ends the connection of `pid`, as `pg_terminate_backend` does. */
  def kill(pid: Int): Unit = live.asScala.filter(_.pid == pid).foreach(_.end())

  /** A notification from a session that is not the relay's. */
  def notify(channel: String, payload: String, pid: Int = 1): Unit =
    payloads.add(payload)
    if !pooled then live.asScala.filter(_.channels.contains(channel)).foreach(_.inbox.put(Note(channel, pid, payload)))

  final private case class Note(getName: String, getPID: Int, getParameter: String) extends PGNotification

  final private class Session(val pid: Int):
    val inbox                           = new LinkedBlockingQueue[Note]()
    @volatile var channels: Set[String] = Set.empty
    private val ended                   = new CountDownLatch(1)
    private def isEnded: Boolean        = ended.getCount == 0
    private def checkOpen(): Unit       = if isEnded then throw new SQLException("This connection has been closed.")
    def end(): Unit =
      live.remove(this)
      ended.countDown()

    private lazy val statement: Statement = FakePostgres.proxy(classOf[Statement]) { (_, method, args) =>
      method.getName match
        case "execute" =>
          checkOpen()
          args(0).asInstanceOf[String] match
            case s"""LISTEN "$channel"""" => channels += channel
            case "SELECT 1"               => ()
            case other                    => throw new UnsupportedOperationException(other)
          java.lang.Boolean.TRUE
        case "executeQuery" if args(0) == RelaySender.UsageSql =>
          checkOpen()
          usageReads.incrementAndGet()
          if usageFails then throw new SQLException("terminating connection due to administrator command")
          val rows = new AtomicInteger()
          FakePostgres.proxy[ResultSet](classOf[ResultSet]) { (_, call, _) =>
            call.getName match
              case "next"      => java.lang.Boolean.valueOf(rows.getAndIncrement() == 0)
              case "getDouble" => java.lang.Double.valueOf(usage)
              case "close"     => null
              case other       => throw new UnsupportedOperationException(other)
          }
        case "close" => null
        case other   => throw new UnsupportedOperationException(other)
    }

    private def prepared(): PreparedStatement =
      var channel = ""
      var parts   = Vector.empty[String]
      FakePostgres.proxy(classOf[PreparedStatement]) { (_, method, args) =>
        method.getName match
          case "setString" =>
            channel = args(1).asInstanceOf[String]
            null
          case "setArray" =>
            parts = args(1).asInstanceOf[java.sql.Array].getArray.asInstanceOf[Array[AnyRef]].toVector.map(_.toString)
            null
          case "execute" =>
            checkOpen()
            // a held one ends when it is released, or fails when its connection is aborted
            hold.foreach(gate => while !gate.await(5, TimeUnit.MILLISECONDS) do checkOpen())
            if refusing then throw new SQLException("terminating connection due to administrator command")
            // all of a transaction or nothing
            if parts.exists(_.getBytes(StandardCharsets.UTF_8).length >= 8000) then
              throw new SQLException("payload string too long")
            transactions.add(parts.size)
            parts.foreach(FakePostgres.this.notify(channel, _, pid))
            java.lang.Boolean.TRUE
          case "close" => null
          case other   => throw new UnsupportedOperationException(other)
      }

    lazy val connection: Connection = FakePostgres.proxy(classOf[Connection], classOf[PGConnection]) {
      (self, method, args) =>
        method.getName match
          case "unwrap"           => self
          case "setAutoCommit"    => null
          case "createStatement"  => statement
          case "prepareStatement" => prepared()
          case "createArrayOf" =>
            FakePostgres.proxy[java.sql.Array](classOf[java.sql.Array]) { (_, call, _) =>
              call.getName match
                case "getArray" => args(1)
                case "free"     => null
                case other      => throw new UnsupportedOperationException(other)
            }
          case "getBackendPID" => Integer.valueOf(pid)
          case "getNotifications" =>
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(args(0).asInstanceOf[Int].toLong)
            var first = Option.empty[Note]
            while first.isEmpty && System.nanoTime() < until do
              checkOpen()
              first = Option(inbox.poll(5, TimeUnit.MILLISECONDS))
            val rest = new java.util.ArrayList[Note]()
            inbox.drainTo(rest)
            (first.toArray ++ rest.asScala).toArray[PGNotification]
          case "abort" | "close" =>
            end()
            null
          case other => throw new UnsupportedOperationException(other)
    }

private[postgres] object FakePostgres:
  private val pids = new AtomicInteger(1000)

  private def proxy[A](interfaces: Class[?]*)(handle: (AnyRef, Method, Array[AnyRef]) => AnyRef): A =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        interfaces.toArray,
        new InvocationHandler:
          def invoke(p: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
            handle(p, method, Option(args).getOrElse(Array.empty))
      )
      .asInstanceOf[A]
