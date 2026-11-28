package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.graph.*
import org.llm4s.agent.testkit.{ CheckpointerContract, ManualClock }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec

import java.nio.file.{ Files, Path }
import java.sql.DriverManager
import java.time.Clock
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/**
 * Fresh database files under one temporary directory, and opening a store that must open. The directory and all
 * in it are deleted when the test JVM (forked, one per test run) exits.
 */
object SqliteFiles:
  lazy val directory: Path =
    val created = Files.createTempDirectory("llm4s-sqlite-checkpointer")
    Runtime.getRuntime.addShutdownHook(Thread.ofPlatform().unstarted(() => deleteTree(created)))
    created

  /** Deletes `root` and everything under it, deepest first; best effort, as a file still open may not go. */
  private def deleteTree(root: Path): Unit =
    if Files.exists(root) then
      Using.resource(Files.walk(root)) { paths =>
        paths.sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Try(Files.deleteIfExists(p)): Unit)
      }

  def fresh(): Path = directory.resolve(s"${UUID.randomUUID()}.db")

  /** Deletes a database file and the WAL and shared-memory files SQLite keeps beside it. */
  def delete(path: Path): Unit =
    Vector("", "-wal", "-shm", "-journal").foreach(suffix => Files.deleteIfExists(Path.of(s"$path$suffix")): Unit)

  def opened(path: Path, clock: Clock): SqliteCheckpointer =
    SqliteCheckpointer.open(path, clock).fold(e => throw new IllegalStateException(e.message), identity)

  /**
   * Installs, through a connection of its own, a trigger refusing to delete any of `threadId`'s checkpoints - or,
   * with `eventsFrom`, its events from that seq on - and hands back what drops it again.
   */
  def refuseDeletes(path: Path, threadId: ThreadId, eventsFrom: Option[Long]): Option[() => Unit] = {
    val id      = threadId.value.replace("'", "''")
    val trigger = s"refuse_prune_${UUID.randomUUID().toString.replace("-", "")}"
    val (table, condition) =
      eventsFrom.fold(("llm4s_checkpoint_history", ""))(seq => ("llm4s_checkpoint_events", s" AND OLD.seq >= $seq"))
    def run(sql: String): Unit =
      Using.resource(DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(path))) { c =>
        Using.resource(c.createStatement())(_.execute(sql)): Unit
      }
    run(
      s"""CREATE TRIGGER $trigger BEFORE DELETE ON $table WHEN OLD.thread_id = '$id'$condition
         |BEGIN SELECT RAISE(ABORT, 'pruning this thread is refused'); END""".stripMargin
    )
    Some(() => run(s"DROP TRIGGER $trigger"))
  }

/**
 * The SQLite store passes the contract every store must pass, each case on a file of its own, and with `reopen`
 * closing the connection and opening the same file again, as a restarted process would.
 */
class SqliteCheckpointerContractSpec extends AnyFlatSpec with CheckpointerContract {

  protected def newCheckpointer(clock: Clock): Checkpointer = SqliteFiles.opened(SqliteFiles.fresh(), clock)

  override protected def refuseDeletes(
    store: Checkpointer,
    threadId: ThreadId,
    eventsFrom: Option[Long]
  ): Option[() => Unit] =
    store match {
      case sqlite: SqliteCheckpointer => SqliteFiles.refuseDeletes(sqlite.path, threadId, eventsFrom)
      case other                      => fail(s"not a SqliteCheckpointer: $other")
    }

  override protected def shortenSweepBudget(store: Checkpointer): Boolean =
    store match {
      case sqlite: SqliteCheckpointer =>
        sqlite.sweepBudget = Duration.Zero
        true
      case other => fail(s"not a SqliteCheckpointer: $other")
    }

  override protected def reopen(store: Checkpointer, clock: ManualClock): Checkpointer =
    store match {
      case sqlite: SqliteCheckpointer =>
        sqlite.close()
        SqliteFiles.opened(sqlite.path, clock)
      case other => fail(s"not a SqliteCheckpointer: $other")
    }

  override protected def sibling(store: Checkpointer, clock: ManualClock): Checkpointer =
    store match {
      case sqlite: SqliteCheckpointer => SqliteFiles.opened(sqlite.path, clock)
      case other                      => fail(s"not a SqliteCheckpointer: $other")
    }

  /**
   * A store with a 300 ms busy timeout, so its documented bound is 600 ms: a write waits up to `busyTimeout` for this
   * store's earlier calls and the file's turn, then up to `busyTimeout` again for SQLite's lock. The storage is made
   * busy as another process would make it: a connection of its own, outside every store, holding a write transaction.
   */
  override protected def boundedStore(clock: Clock): Option[CheckpointerContract.BoundedStore] = {
    val busyTimeout = 300.millis
    val path        = SqliteFiles.fresh()
    val store = SqliteCheckpointer
      .open(path, clock, SqliteCheckpointerConfig(busyTimeout))
      .fold(e => throw new IllegalStateException(e.message), identity)
    Some(
      CheckpointerContract.BoundedStore(
        store,
        busyTimeout * 2,
        () => {
          val writer = DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(path))
          Using.resource(writer.createStatement())(_.execute("BEGIN IMMEDIATE")): Unit
          () => {
            Using.resource(writer.createStatement())(_.execute("ROLLBACK")): Unit
            writer.close()
          }
        }
      )
    )
  }
}

/**
 * Two stores - two connections - over one file, each call going to the next of them in turn: the contract holds
 * when what one connection wrote is read, checked and fenced through the other, and the cases that contend from
 * many threads or several runtimes then contend across connections, through SQLite's own locking.
 */
class SqliteTwoConnectionsContractSpec extends AnyFlatSpec with CheckpointerContract {

  protected def newCheckpointer(clock: Clock): Checkpointer = {
    val path = SqliteFiles.fresh()
    Alternating(path, clock, Vector(SqliteFiles.opened(path, clock), SqliteFiles.opened(path, clock)))
  }

  override protected def refuseDeletes(
    store: Checkpointer,
    threadId: ThreadId,
    eventsFrom: Option[Long]
  ): Option[() => Unit] =
    store match {
      case alternating: Alternating => SqliteFiles.refuseDeletes(alternating.path, threadId, eventsFrom)
      case other                    => fail(s"not an alternating store: $other")
    }

  override protected def shortenSweepBudget(store: Checkpointer): Boolean =
    store match {
      case alternating: Alternating =>
        alternating.stores.foreach(_.sweepBudget = Duration.Zero)
        true
      case other => fail(s"not an alternating store: $other")
    }

  override protected def reopen(store: Checkpointer, clock: ManualClock): Checkpointer =
    store match {
      case alternating: Alternating =>
        alternating.stores.foreach(_.close())
        Alternating(
          alternating.path,
          clock,
          Vector(SqliteFiles.opened(alternating.path, clock), SqliteFiles.opened(alternating.path, clock))
        )
      case other => fail(s"not an alternating store: $other")
    }

  override protected def sibling(store: Checkpointer, clock: ManualClock): Checkpointer =
    store match {
      case alternating: Alternating =>
        Alternating(
          alternating.path,
          clock,
          Vector(SqliteFiles.opened(alternating.path, clock), SqliteFiles.opened(alternating.path, clock))
        )
      case other => fail(s"not an alternating store: $other")
    }

  final private case class Alternating(path: Path, clock: Clock, stores: Vector[SqliteCheckpointer])
      extends Checkpointer
      with AutoCloseable {
    def close(): Unit              = stores.foreach(_.close())
    private val turn               = new AtomicInteger()
    private def next: Checkpointer = stores(Math.floorMod(turn.getAndIncrement(), stores.size))
    def claim(threadId: ThreadId, request: ClaimRequest): Result[RunClaim] = next.claim(threadId, request)
    def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration): Result[RunClaim] =
      next.renew(threadId, token, ttl)
    def release(threadId: ThreadId, token: FencingToken): Result[Unit]          = next.release(threadId, token)
    def commit(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] = next.commit(threadId, commit)
    def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey)        = next.effect(threadId, key)
    def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]]            = next.latest(threadId)
    override private[agent] def effectRecords(threadId: ThreadId)               = next.effectRecords(threadId)
    override private[agent] def rewrite(
      threadId: ThreadId,
      token: FencingToken,
      rewrite: org.llm4s.agent.graph.StoredRewrite
    ): Result[Unit] = next.rewrite(threadId, token, rewrite)
    def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int): Result[Vector[EventRecord]] =
      next.eventsAfter(threadId, afterSeq, limit)
    def compactEvents(threadId: ThreadId, beforeSeq: Long): Result[Unit] = next.compactEvents(threadId, beforeSeq)
    def deleteThread(threadId: ThreadId, token: FencingToken, fence: Option[(ThreadId, FencingToken)]): Result[Unit] =
      next.deleteThread(threadId, token, fence)
    def children(parent: ThreadId, after: Option[ThreadId], limit: Int) = next.children(parent, after, limit)
    def threads(query: org.llm4s.agent.graph.ThreadQuery)               = next.threads(query)
    def incompleteThreads(
      tenantId: Option[org.llm4s.agent.graph.TenantId],
      after: Option[org.llm4s.agent.graph.ThreadCursor],
      limit: Int
    ) = next.incompleteThreads(tenantId, after, limit)
    def latestOfRuns(threadId: org.llm4s.agent.graph.ThreadId, runIds: Set[org.llm4s.agent.graph.RunId]) =
      next.latestOfRuns(threadId, runIds)
    def sweep(
      policy: org.llm4s.agent.graph.SweepPolicy,
      after: Option[org.llm4s.agent.graph.ThreadId],
      guard: org.llm4s.agent.graph.SweepGuard
    ) =
      next.sweep(policy, after, guard)
    def history(threadId: ThreadId, before: Option[String], limit: Int): Result[Vector[Checkpoint]] =
      next.history(threadId, before, limit)
    def checkpoint(threadId: ThreadId, checkpointId: String): Result[Option[Checkpoint]] =
      next.checkpoint(threadId, checkpointId)
    def prune(threadId: ThreadId, policy: RetentionPolicy): Result[Unit] = next.prune(threadId, policy)
  }
}
