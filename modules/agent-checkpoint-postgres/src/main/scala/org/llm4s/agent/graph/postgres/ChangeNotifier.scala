package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ Checkpointer, ThreadId }
import org.llm4s.agent.service.EntryId
import org.llm4s.error.CancelledError
import org.llm4s.types.Result
import org.postgresql.PGNotification
import org.slf4j.LoggerFactory

import java.sql.Connection
import java.util.concurrent.{ ConcurrentHashMap, Semaphore, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * A [[PostgresCheckpointer]]'s change notification (design 4.51): one dedicated connection that `LISTEN`s on the
 * store's channel and wakes the store's waiting [[PostgresCheckpointer.awaitEventsAfter]] calls when a commit through
 * any store over the same database and schema `NOTIFY`s the thread they wait on.
 *
 * A notification is a hint, never data: a woken waiter reads the log again, so a missed, late, duplicated or
 * colliding notification changes when a waiter reads, never what it returns. Waiters never wait on the listener
 * itself, only on their own `timeout`, so a listener that is connecting, lost or stalled leaves each call bounded and
 * the store polling under its callers' `WatchPolicy` until it listens again.
 *
 * The listener ([[ChannelListener]]) starts with the first waiter and lives until [[close]]. As it begins to listen it
 * wakes every waiter, so anything committed before the `LISTEN` took effect is read.
 */
final private[postgres] class ChangeNotifier(
  val channel: String,
  connect: () => Connection,
  callTimeout: FiniteDuration,
  name: String
):
  import ChangeNotifier.*

  private val waiters = new ConcurrentHashMap[String, java.util.Set[Waiter]]()
  private val listener =
    new ChannelListener(channel, connect, callTimeout, s"llm4s-postgres-checkpointer-listener-$name", new Waking(this))

  /** Whether the listener is connected and `LISTEN`ing: a commit then wakes its waiters as soon as it is delivered. */
  def listening: Boolean = listener.listening

  /** The listening connection's backend process id, while it is listening: for tests that kill it. */
  def listenerPid: Option[Int] = listener.pid

  /** How many listening connections it has opened: one, unless one was lost. */
  def connectionsOpened: Int = listener.connectionsOpened

  /**
   * A waiter for commits on `threadId`, registered before the caller reads the log, so a commit that lands after that
   * read wakes it; close it when the call ends. Starts the listener on first use.
   */
  def register(threadId: ThreadId): Waiter = registerKey(payload(threadId))

  /** A waiter for the close of queue entry `entryId` (#3092); see [[register]]. */
  def register(entryId: EntryId): Waiter = registerKey(payload(entryId))

  private def registerKey(key: String): Waiter =
    val waiter = new Waiter(key, this)
    // added inside the map's own update, so a concurrent removal of the key's last waiter cannot orphan this one
    waiters.compute(
      waiter.key,
      { (_, found) =>
        val set = Option(found).getOrElse(ConcurrentHashMap.newKeySet[Waiter]())
        set.add(waiter): Unit
        set
      }
    ): Unit
    listener.start()
    waiter

  private[postgres] def remove(waiter: Waiter): Unit =
    waiters.computeIfPresent(
      waiter.key,
      { (_, set) =>
        set.remove(waiter): Unit
        if set.isEmpty then null else set
      }
    ): Unit

  /** Wakes the waiters on the thread whose payload is `key`. */
  private[postgres] def wake(key: String): Unit =
    Option(waiters.get(key)).foreach(_.asScala.foreach(_.wake()))

  /** Wakes every waiter: each reads its log again. */
  private[postgres] def wakeAll(): Unit = waiters.values().asScala.foreach(_.asScala.foreach(_.wake()))

  /** Stops the listener and closes its connection; every waiter is woken, so it reads again (and finds the store shut). */
  def close(): Unit =
    listener.close()
    wakeAll()

private[postgres] object ChangeNotifier:

  private val logger = LoggerFactory.getLogger(classOf[ChangeNotifier])

  /** What the listener's news means to a store's waiters. */
  final private class Waking(notifier: ChangeNotifier) extends ChannelListener.Heard:
    private def channel = notifier.channel

    def cannotListen(problem: String, forGood: Boolean): Unit =
      if forGood then
        logger.warn(
          s"cannot listen on channel $channel: $problem; the store will poll for commits instead (WatchPolicy.pollInterval)"
        )
      else logger.warn(s"cannot listen on channel $channel, polling until it can: $problem")

    def listening(): Unit =
      logger.info(s"listening for checkpoint commits on channel $channel")
      // a commit made before the LISTEN took effect sent this store nothing: every waiter reads again
      notifier.wakeAll()

    def notified(note: PGNotification): Unit = notifier.wake(note.getParameter)

    def stopped(lost: Boolean): Unit =
      // a waiter that saw the listener up waits on notifications alone: woken now, it sees it down and polls
      notifier.wakeAll()
      if lost then logger.warn(s"lost the connection listening on channel $channel; polling until it is back")

  /**
   * The channel of the stores over `schema`: `llm4s_checkpoint_<schema>` where that fits an identifier, and otherwise
   * a hash of the schema after `llm4s_checkpoint.` (a `.` no schema name has), so stores over two schemas of one
   * database never wake each other's waiters.
   */
  def channelFor(schema: String): String = ChannelListener.channelFor("llm4s_checkpoint", schema)

  /**
   * A thread's notification payload: a 64-bit hash of its id, in hex. Fixed in size and carrying nothing of the thread
   * (rule 10); two threads whose hashes collide only wake each other's waiters, which read again and find nothing.
   */
  def payload(threadId: ThreadId): String = digest(threadId.value)

  /**
   * A queue entry's notification payload, sent when the entry closes (#3092): a hash, as a thread's is, of a name no
   * thread id has (a NUL, which a thread id never holds, then the entry's id).
   */
  def payload(entryId: EntryId): String = digest(s"\u0000queue-entry:${entryId.value}")

  /**
   * `read` (a read of `threadId`'s log), waiting on `waiter` when it finds nothing yet - the body of
   * [[PostgresCheckpointer.awaitEventsAfter]]. `waiter` is registered before the first read, so a commit that lands
   * after a read wakes it; a wake reads again and returns what it finds, or waits on for what is left of `timeout` if
   * the notification brought nothing (a hash collision, or a commit that stored nothing the read wants). It waits
   * only on its own `timeout`, never on the listener, so it returns within `timeout` plus the bound of each read. A
   * failed read is returned at once; an interrupt ends the wait with `CancelledError`, the flag set again.
   */
  def readUntilWoken[A](threadId: ThreadId, waiter: Waiter, timeout: FiniteDuration)(
    read: => Result[Vector[A]]
  ): Result[Vector[A]] =
    val deadline = System.nanoTime() + timeout.toNanos
    @scala.annotation.tailrec
    def await(): Result[Vector[A]] =
      read match
        case Right(found) if found.isEmpty =>
          val remaining = deadline - System.nanoTime()
          if remaining <= 0 then Right(found)
          else
            CancelledError.catchInterrupt(waiter.await(remaining)) match
              case Right(true)       => await()
              case Right(false)      => Right(found)
              case Left(interrupted) => Checkpointer.waitCancelled(threadId, interrupted)
        case other => other
    await()

  /** The statement a commit sends its notification with, inside its transaction, so it is delivered only on commit. */
  val NotifySql: String = "SELECT pg_notify(?, ?)"

  private def digest(value: String): String = org.llm4s.util.Hex.sha256(value).take(16)

  /** One waiting call's wake-up: woken any number of times, each wake ending at most one [[await]]. */
  final class Waiter private[postgres] (private[postgres] val key: String, notifier: ChangeNotifier)
      extends AutoCloseable:
    private val signal = new Semaphore(0)

    private[postgres] def wake(): Unit = signal.release()

    /** Waits up to `nanos` for a wake; whether one came. Throws `InterruptedException` if interrupted. */
    def await(nanos: Long): Boolean =
      val woken = signal.tryAcquire(nanos, TimeUnit.NANOSECONDS)
      // wakes that piled up while the caller read cover what it is about to read again
      if woken then signal.drainPermits(): Unit
      woken

    def close(): Unit = notifier.remove(this)
