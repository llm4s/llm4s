package org.llm4s.agent.graph.sqlite

import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.agent.graph.*
import org.llm4s.agent.testkit.ManualClock
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError, ValidationError }
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import java.nio.file.attribute.PosixFilePermissions
import java.sql.{ Connection, DriverManager }
import java.time.{ Clock, Instant }
import java.util.concurrent.{ CountDownLatch, CyclicBarrier, LinkedBlockingQueue, TimeUnit }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

class SqliteCheckpointerSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private val start = Instant.parse("2026-10-10T09:00:00Z")
  private val ttl   = 30.seconds

  private def jdbc(path: Path): Connection = DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(path))

  private def scalar[A](path: Path, sql: String)(read: java.sql.ResultSet => A): A =
    Using.resource(jdbc(path)) { c =>
      Using.resource(c.createStatement()) { s =>
        Using.resource(s.executeQuery(sql)) { rows =>
          rows.next() shouldBe true
          read(rows)
        }
      }
    }

  private def exec(path: Path, sql: String*): Unit =
    Using.resource(jdbc(path))(c => Using.resource(c.createStatement())(s => sql.foreach(s.executeUpdate(_): Unit)))

  /** Turns a closed file back into one a version-1 build wrote: no `first_seq` column, at version 1. */
  private def asVersionOne(path: Path): Unit =
    asVersionTwo(path)
    exec(
      path,
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN first_seq",
      "UPDATE llm4s_checkpoint_schema SET version = 1"
    )

  /** The file as a version-16 build left it: no priority or latest take on queue entries (#3370). */
  private def asVersionSixteen(path: Path): Unit =
    SqliteWebhookOutboxSpec.asVersionSeventeen(path)
    exec(
      path,
      "DROP INDEX llm4s_checkpoint_queue_entries_turn",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN priority",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN taken_token",
      "UPDATE llm4s_checkpoint_schema SET version = 16"
    )

  /** The file as a version-15 build left it: no request id or named takeover on claims (#3338). */
  private def asVersionFifteen(path: Path): Unit =
    asVersionSixteen(path)
    exec(
      path,
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN claim_request_id",
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN claim_taken_over_from",
      "UPDATE llm4s_checkpoint_schema SET version = 15"
    )

  /** The file as a version-14 build left it: no checkpoint id on event rows (#3088). */
  private def asVersionFourteen(path: Path): Unit =
    asVersionFifteen(path)
    exec(
      path,
      "DROP INDEX llm4s_checkpoint_events_checkpoint",
      "ALTER TABLE llm4s_checkpoint_events DROP COLUMN checkpoint_id",
      "UPDATE llm4s_checkpoint_schema SET version = 14"
    )

  /** The file as a version-13 build left it: no last applied commit on thread rows (#3262). */
  private def asVersionThirteen(path: Path): Unit =
    asVersionFourteen(path)
    exec(
      path,
      (Vector("last_commit_id", "last_commit_token", "last_commit_first_seq", "last_commit_events").map(column =>
        s"ALTER TABLE llm4s_checkpoint_threads DROP COLUMN $column"
      ) :+ "UPDATE llm4s_checkpoint_schema SET version = 13")*
    )

  /** The file as a version-10 build left it: no stop requests on queue entries (design 4.57). */
  private def asVersionTen(path: Path): Unit =
    asVersionThirteen(path)
    exec(
      path,
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN stop_json",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN not_before_nanos",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN crashes",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN attempt_open",
      "UPDATE llm4s_checkpoint_schema SET version = 10"
    )

  /** The file as a version-12 build left it: no retry accounting on queue entries (#3257). */
  private def asVersionTwelve(path: Path): Unit =
    asVersionThirteen(path)
    exec(
      path,
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN not_before_nanos",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN crashes",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN attempt_open",
      "UPDATE llm4s_checkpoint_schema SET version = 12"
    )

  /** The file as a version-9 build left it: no run queue and no run ids on history rows (design 4.55). */
  private def asVersionNine(path: Path): Unit =
    asVersionThirteen(path)
    exec(
      path,
      "DROP TABLE llm4s_checkpoint_queue_attempts",
      "DROP TABLE llm4s_checkpoint_queue_entries",
      "DELETE FROM llm4s_checkpoint_meta WHERE key IN ('last_entry', 'last_lease')",
      "DROP INDEX llm4s_checkpoint_history_run",
      "ALTER TABLE llm4s_checkpoint_history DROP COLUMN run_id",
      "UPDATE llm4s_checkpoint_schema SET version = 9"
    )

  /** The file as a version-8 build left it: no tombstone reclamation (design 4.53), nor anything after it. */
  private def asVersionEight(path: Path): Unit =
    asVersionNine(path)
    exec(
      path,
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN deleted_nanos",
      "DELETE FROM llm4s_checkpoint_meta WHERE key = 'reclaimed_first'",
      "UPDATE llm4s_checkpoint_schema SET version = 8"
    )

  /** The file as a version-7 build left it: no thread registry (design 4.52). */
  private def asVersionSeven(path: Path): Unit =
    asVersionEight(path)
    exec(
      path,
      (Vector("", "_status", "_agent", "_claimed").map(s => s"DROP INDEX llm4s_checkpoint_threads_registry$s") ++
        Vector("DROP TABLE llm4s_checkpoint_thread_metadata") ++
        Vector("tenant_id", "graph_id", "thread_status", "updated_nanos", "metadata_json").map(column =>
          s"ALTER TABLE llm4s_checkpoint_threads DROP COLUMN $column"
        ) :+ "UPDATE llm4s_checkpoint_schema SET version = 7")*
    )

  /** The file as a version-5 build left it: threads without a parent (#2045). */
  private def asVersionFive(path: Path): Unit =
    asVersionSeven(path)
    exec(
      path,
      "DROP INDEX llm4s_checkpoint_threads_parent",
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN parent_thread_id",
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN child_order",
      "UPDATE llm4s_checkpoint_schema SET version = 5"
    )

  /** The file as a version-4 build left it: claims without their tenant (#1926). */
  private def asVersionFour(path: Path): Unit =
    asVersionFive(path)
    exec(
      path,
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN claim_tenant",
      "ALTER TABLE llm4s_checkpoint_threads DROP COLUMN claim_tenant_token",
      "UPDATE llm4s_checkpoint_schema SET version = 4"
    )

  /** The file as a version-3 build left it: effect records without their task's lineage (#1921 follow-up). */
  private def asVersionThree(path: Path): Unit =
    asVersionFour(path)
    exec(
      path,
      "ALTER TABLE llm4s_checkpoint_effects DROP COLUMN task_lineage",
      "UPDATE llm4s_checkpoint_schema SET version = 3"
    )

  /** The file as a version-2 build left it: no effect records table (#1921). */
  private def asVersionTwo(path: Path): Unit =
    asVersionFour(path)
    exec(path, "DROP TABLE llm4s_checkpoint_effects", "UPDATE llm4s_checkpoint_schema SET version = 2")

  private def checkpoint(thread: ThreadId, id: String, parent: Option[String], token: FencingToken): Checkpoint =
    Checkpoint(
      Checkpoint.CurrentFormat,
      id,
      parent,
      thread.value,
      "run",
      CheckpointStatus.Running,
      start,
      GraphSnapshot("g", "v1", "f", 0, Map.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, false),
      None,
      Some(token)
    )

  private def event(name: String): EventDraft =
    EventDraft("run", None, None, None, start, RunEvent.Custom(name, 1, ujson.Obj("name" -> name)))

  // ---- opening ----

  "Opening a SqliteCheckpointer" should "create the schema at the current version, in WAL mode, on a new file" in {
    val db    = SqliteFiles.fresh()
    val store = SqliteCheckpointer.open(db).value
    store.path shouldBe db
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    scalar(db, "PRAGMA journal_mode")(_.getString(1)) shouldBe "wal"
    scalar(db, "SELECT value FROM llm4s_checkpoint_meta WHERE key = 'last_token'")(_.getLong(1)) shouldBe 0L
    store.close()
    // opening again migrates nothing and keeps one version row
    SqliteCheckpointer.open(db, Clock.systemUTC()).value.close()
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe 1
  }

  it should "let many stores open one new file at once, migrating it exactly once, round after round" in {
    // the race is on a file that does not exist yet: every opener finds it in rollback-journal mode and tries to
    // switch it to WAL at once. One round rarely shows a lost race, so it is run many times, each on a new file.
    val rounds  = 40
    val openers = 8
    val failures = (1 to rounds).flatMap { round =>
      val db      = SqliteFiles.fresh()
      val barrier = new CyclicBarrier(openers)
      val opened  = new LinkedBlockingQueue[Either[String, SqliteCheckpointer]]()
      val threads = (1 to openers).map { _ =>
        Thread.ofPlatform().start { () =>
          barrier.await(10, TimeUnit.SECONDS): Unit
          opened.put(SqliteCheckpointer.open(db).left.map(_.message))
        }
      }
      threads.foreach(_.join(30000))
      val all = Iterator.continually(opened.poll()).takeWhile(_ != null).toVector
      all.foreach(_.foreach(_.close()))
      def read[A](sql: String)(get: java.sql.ResultSet => A): Either[String, A] =
        Try(scalar(db, sql)(get)).toEither.left.map(e => s"round $round: $sql failed: ${e.getMessage}")
      val checks = Vector(
        read("SELECT COUNT(*) FROM llm4s_checkpoint_schema")(_.getInt(1)).filterOrElse(
          _ == 1,
          s"round $round: not exactly one schema version row"
        ),
        // one row each: the last token, the reclamation mark, the last entry and lease issued, the last child place
        // and the last webhook delivery issued (#2447)
        read("SELECT COUNT(*) FROM llm4s_checkpoint_meta")(_.getInt(1)).filterOrElse(
          _ == 6,
          s"round $round: not exactly one row per meta key"
        ),
        read("PRAGMA journal_mode")(_.getString(1)).filterOrElse(_ == "wal", s"round $round: not in WAL mode")
      )
      SqliteFiles.delete(db)
      Option.when(all.size != openers)(s"round $round: ${all.size} of $openers opens returned").toVector ++
        all.collect { case Left(message) => s"round $round: an open failed: $message" } ++
        checks.collect { case Left(problem) => problem }
    }
    withClue(failures.mkString("\n", "\n", "\n"))(failures shouldBe empty)
  }

  it should "refuse a file at a newer schema version, changing nothing" in {
    val db = SqliteFiles.fresh()
    SqliteCheckpointer.open(db).value.close()
    exec(db, "UPDATE llm4s_checkpoint_schema SET version = 99")
    // as the PostgreSQL store refuses its schema (#3101)
    val refused = SqliteCheckpointer.open(db).left.value
    refused shouldBe GraphError.UnsupportedStoreSchema(s"SQLite file $db", 99, SqliteSchema.Current)
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe 99
  }

  it should "store JSON with non-ASCII escaped, and still read a row written unescaped by 1.0.0 (#3097)" in {
    val db     = SqliteFiles.fresh()
    val store  = SqliteCheckpointer.open(db).value
    val thread = ThreadId("escaped")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, 30.seconds)).value.token
    val c1     = checkpoint(thread, "c1", None, token).withRunId("rün")
    store.commit(thread, Commit(token, Some(c1), Vector.empty, Vector(event("ünï")))).value
    // this build's form: every non-ASCII character an escape
    val stored =
      scalar(db, "SELECT checkpoint_json FROM llm4s_checkpoint_threads WHERE thread_id = 'escaped'")(_.getString(1))
    stored should include("\\u00fc")
    (stored should not).include("ü")
    // 1.0.0's form: UTF-8 as it is - still read as before
    exec(
      db,
      "UPDATE llm4s_checkpoint_threads SET checkpoint_json = replace(checkpoint_json, '\\u00fc', 'ü')",
      "UPDATE llm4s_checkpoint_history SET checkpoint_json = replace(checkpoint_json, '\\u00fc', 'ü')",
      "UPDATE llm4s_checkpoint_events SET record_json = replace(replace(record_json, '\\u00fc', 'ü'), '\\u00ef', 'ï')"
    )
    store.close()
    val reopened = SqliteCheckpointer.open(db).value
    reopened.latest(thread).value.value.checkpoint shouldBe c1
    reopened.eventsAfter(thread, 0L, 10).value.map(_.event) shouldBe Vector(event("ünï").event)
    reopened.close()
  }

  it should "refuse an open store's writes once a newer build has migrated the file, reads still answered (#3090)" in {
    val db    = SqliteFiles.fresh()
    val store = SqliteCheckpointer.open(db).value
    store.claim(ThreadId("t1"), ClaimRequest(RunId("r1"), None, 30.seconds)).isRight shouldBe true
    exec(db, "UPDATE llm4s_checkpoint_schema SET version = 99")
    store.claim(ThreadId("t2"), ClaimRequest(RunId("r2"), None, 30.seconds)).left.value shouldBe
      GraphError.UnsupportedStoreSchema(s"SQLite file $db", 99, SqliteSchema.Current)
    store.latest(ThreadId("t1")).isRight shouldBe true
    store.close()
  }

  it should "place new children from the file's counter, carrying the previous version's places on (#3101)" in {
    val db = SqliteFiles.fresh()
    SqliteCheckpointer.open(db).value.close()
    asVersionThirteen(db)
    // a file at the version before the counter's, whose children took places up to 41
    exec(
      db,
      "DELETE FROM llm4s_checkpoint_meta WHERE key = 'last_child'",
      "INSERT INTO llm4s_checkpoint_threads (thread_id, next_seq, earliest_seq, child_order) VALUES ('old', 1, 1, 41)",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN not_before_nanos",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN crashes",
      "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN attempt_open",
      "UPDATE llm4s_checkpoint_schema SET version = 11"
    )
    SqliteCheckpointer.open(db).value.close()
    scalar(db, "SELECT value FROM llm4s_checkpoint_meta WHERE key = 'last_child'")(_.getLong(1)) shouldBe 41L
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
  }

  it should "refuse a file that is not a database, and close the connection it opened" in {
    val db = SqliteFiles.fresh()
    Files.writeString(db, "this is not a SQLite database, not even close" * 100)
    var connection: Option[Connection] = None
    val refused = SqliteCheckpointer
      .openWith(
        db,
        Clock.systemUTC(),
        SqliteCheckpointerConfig.default,
        url => {
          val c = DriverManager.getConnection(url)
          connection = Some(c)
          c
        }
      )
      .left
      .value
    refused shouldBe a[ProcessingError]
    connection.value.isClosed shouldBe true
  }

  it should "refuse a path whose directory does not exist" in {
    SqliteCheckpointer.open(SqliteFiles.directory.resolve("missing").resolve("x.db")).left.value shouldBe
      a[ProcessingError]
  }

  it should "create a new file, and the WAL and shared-memory files beside it, readable only by its owner" in {
    // SQLite alone would create them with the process umask: 0644 with the usual 022 (#3087)
    assume(
      org.llm4s.util.PrivateSqliteFile.supportsPosix(SqliteFiles.directory),
      "the file system has no POSIX permissions (Windows)"
    )
    val db    = SqliteFiles.fresh()
    val store = SqliteCheckpointer.open(db).value
    val files = Vector(db, Path.of(s"$db-wal"), Path.of(s"$db-shm"))
    val modes = files.map(f => f -> PosixFilePermissions.toString(Files.getPosixFilePermissions(f)))
    store.close()
    modes.foreach { case (file, mode) => withClue(file)(mode shouldBe "rw-------") }
  }

  it should "open an existing file with a wider mode and leave that mode alone" in {
    assume(
      org.llm4s.util.PrivateSqliteFile.supportsPosix(SqliteFiles.directory),
      "the file system has no POSIX permissions (Windows)"
    )
    val db = SqliteFiles.fresh()
    SqliteCheckpointer.open(db).value.close()
    Files.setPosixFilePermissions(db, PosixFilePermissions.fromString("rw-r--r--"))
    val reopened = SqliteCheckpointer.open(db)
    reopened.value.close()
    PosixFilePermissions.toString(Files.getPosixFilePermissions(db)) shouldBe "rw-r--r--"
  }

  it should "open the file at exactly its path when the path holds a '?', spaces or other URI characters" in {
    // a `?` in a plain jdbc:sqlite URL would start connection settings: here they would name another file and
    // switch the journal off WAL. Windows file names cannot hold `?`, so there the rest of the name is tested.
    val windows = System.getProperty("os.name").toLowerCase.contains("win")
    val name    = if windows then "runs # 100% & more.db" else "runs ?journal_mode=delete&x=1 # 100%.db"
    val dir     = Files.createDirectories(SqliteFiles.directory.resolve(s"odd path ${java.util.UUID.randomUUID()}"))
    val db      = dir.resolve(name)
    val store   = SqliteCheckpointer.open(db).value
    val thread  = ThreadId("odd-path")
    store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value: Unit
    Files.exists(db) shouldBe true
    new String(Files.readAllBytes(db).take(15), "US-ASCII") shouldBe "SQLite format 3"
    // nothing else was created beside it but SQLite's own WAL and shared-memory files
    Using.resource(Files.list(dir))(_.toArray.map(_.toString).toSet) shouldBe
      Set(db.toString, s"$db-wal", s"$db-shm")
    scalar(db, "PRAGMA journal_mode")(_.getString(1)) shouldBe "wal"
    store.close()
    val again = SqliteFiles.opened(db, Clock.systemUTC())
    again.latest(thread).value shouldBe None
    again.close()
  }

  it should "return CancelledError, with the flag set and the connection closed, when interrupted waiting for a busy file" in {
    // another connection holds the write lock of a new file, still in rollback-journal mode: switching it to WAL
    // fails at once with SQLITE_BUSY, so `open` waits between retries, in `Thread.sleep`, for the busy timeout
    val db      = SqliteFiles.fresh()
    val blocker = jdbc(db)
    Using.resource(blocker.createStatement()) { s =>
      s.executeUpdate("CREATE TABLE other_app (x)"): Unit
      s.execute("BEGIN IMMEDIATE"): Unit
      s.executeUpdate("INSERT INTO other_app VALUES (1)"): Unit
    }
    val opened  = new LinkedBlockingQueue[Connection]()
    val busy    = new CountDownLatch(1)
    val outcome = new LinkedBlockingQueue[(Either[LLMError, SqliteCheckpointer], Boolean)]()
    val opener = Thread.ofPlatform().start { () =>
      val result = SqliteCheckpointer.openWith(
        db,
        Clock.systemUTC(),
        SqliteCheckpointerConfig(1.minute),
        url => {
          val c = DriverManager.getConnection(url)
          opened.add(c)
          c
        },
        onBusy = () => busy.countDown()
      )
      // `add`, not `put`: the interrupt flag is set, and `put` would throw
      outcome.add(result -> Thread.currentThread().isInterrupted): Unit
    }
    // interrupted once it has found the file busy and is about to pause: asleep, or about to sleep, or back in an
    // attempt that fails at once with SQLITE_BUSY - the pause ends with the InterruptedException in every case. The
    // test used to sample the thread's state twice, waiting for one sample and asserting on another, and failed
    // when the opener woke between them (#1951)
    busy.await(10, TimeUnit.SECONDS) shouldBe true
    opener.interrupt()
    val (result, flagged) = Option(outcome.poll(10, TimeUnit.SECONDS)).value
    val cancelled         = result.left.value
    cancelled shouldBe a[CancelledError]
    cancelled.context("operation") shouldBe "sqlite-checkpointer.open"
    flagged shouldBe true
    opened.peek().isClosed shouldBe true
    // nothing of the interrupted open holds the file: once the other connection is done, it opens
    blocker.close()
    SqliteCheckpointer.open(db).value.close()
  }

  // ---- claims ----

  "A claim" should "store its expiry to the nanosecond, so a sub-second ttl lapses exactly when it should" in {
    val db      = SqliteFiles.fresh()
    val begun   = Instant.parse("2026-10-10T09:00:00.123456789Z")
    val clock   = ManualClock(begun)
    val store   = SqliteFiles.opened(db, clock)
    val thread  = ThreadId("sub-second")
    val claimed = store.claim(thread, ClaimRequest(RunId("first"), None, 1500.millis)).value
    claimed.expiresAt shouldBe Instant.parse("2026-10-10T09:00:01.623456789Z")
    scalar(db, "SELECT claim_expires_second, claim_expires_nano FROM llm4s_checkpoint_threads") { rows =>
      (rows.getLong(1), rows.getLong(2))
    } shouldBe ((claimed.expiresAt.getEpochSecond, 623456789L))
    store.close()
    // read back by another store, as after a restart: live one nanosecond before the expiry, lapsed at it
    val reopened = SqliteFiles.opened(db, clock)
    clock.set(claimed.expiresAt.minusNanos(1))
    reopened.claim(thread, ClaimRequest(RunId("second"), None, 1500.millis)).left.value shouldBe
      GraphError.ThreadBusy(thread.value, None, GraphError.BusyHolder.Run(RunId("first")))
    clock.set(claimed.expiresAt)
    val taken = reopened.claim(thread, ClaimRequest(RunId("second"), None, 1500.millis)).value
    taken.token.value should be > claimed.token.value
    // a renewal stores its expiry exactly too
    clock.set(claimed.expiresAt.plusNanos(250))
    reopened.renew(thread, taken.token, 1500.millis).value.expiresAt shouldBe
      Instant.parse("2026-10-10T09:00:03.123457039Z")
    reopened.close()
    val third = SqliteFiles.opened(db, clock)
    third.renew(thread, taken.token, 1.nano).value.expiresAt shouldBe claimed.expiresAt.plusNanos(251)
    third.close()
  }

  it should "spend no token when refused: the next one granted is one past the last, across connections" in {
    val db     = SqliteFiles.fresh()
    val clock  = ManualClock(Instant.parse("2026-10-10T09:00:00Z"))
    val store  = SqliteFiles.opened(db, clock)
    val other  = SqliteFiles.opened(db, clock)
    val thread = ThreadId("refused")
    val first  = store.claim(thread, ClaimRequest(RunId("first"), None, 1.minute)).value
    (1 to 3).foreach(_ =>
      other.claim(thread, ClaimRequest(RunId("refused"), None, 1.minute)).left.value shouldBe a[GraphError.ThreadBusy]
    )
    store.release(thread, first.token).value shouldBe (())
    other.claim(thread, ClaimRequest(RunId("next"), None, 1.minute)).value.token shouldBe FencingToken(
      first.token.value + 1
    )
    store.close()
    other.close()
  }

  // ---- events ----

  "Compacting the event log" should "keep its replay floor in the file, so a reopened store refuses below it" in {
    val db     = SqliteFiles.fresh()
    val store  = SqliteFiles.opened(db, ManualClock(start))
    val thread = ThreadId("compacted")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    store.commit(thread, Commit(token, events = (1 to 5).map(i => event(s"e$i")).toVector)).value: Unit
    store.compactEvents(thread, 4L).value
    store.close()

    val reopened = SqliteFiles.opened(db, ManualClock(start))
    reopened.eventsAfter(thread, 0L, 10).left.value shouldBe GraphError.ReplayUnavailable(thread.value, 4L)
    reopened.eventsAfter(thread, 2L, 10).left.value shouldBe GraphError.ReplayUnavailable(thread.value, 4L)
    reopened.eventsAfter(thread, 3L, 10).value.map(_.seq) shouldBe Vector(4L, 5L)
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_events")(_.getInt(1)) shouldBe 2
    // numbering goes on from where it was, and compacting below the floor does not lower it
    reopened.commit(thread, Commit(token, events = Vector(event("e6")))).value.map(_.seq) shouldBe Vector(6L)
    reopened.compactEvents(thread, 2L).value
    reopened.eventsAfter(thread, 3L, 10).value.map(_.seq) shouldBe Vector(4L, 5L, 6L)
    reopened.close()
  }

  "A version-8 file" should "date its tombstones from the upgrade, and number new threads from 1 until one is reclaimed" in {
    val db    = SqliteFiles.fresh()
    val clock = ManualClock(Instant.now())
    val store = SqliteFiles.opened(db, clock)
    val gone  = ThreadId("gone")
    val token = store.claim(gone, ClaimRequest(RunId("run"), None, ttl)).value.token
    store.commit(gone, Commit(token, Some(checkpoint(gone, "c1", None, token)), events = Vector(event("a")))).value
    store.deleteThread(gone, token, None).value
    store.close()
    asVersionEight(db)

    val reopened = SqliteFiles.opened(db, clock)
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    scalar(db, "SELECT value FROM llm4s_checkpoint_meta WHERE key = 'reclaimed_first'")(_.getLong(1)) shouldBe 1L
    val stamped =
      scalar(db, "SELECT deleted_nanos FROM llm4s_checkpoint_threads WHERE thread_id = 'gone'")(_.getLong(1))
    math.abs(stamped - SqliteCheckpointer.epochNanos(Instant.now())) should be < 60L * 1000000000L
    // a new id numbers from 1, as before the upgrade
    val fresh = ThreadId("fresh")
    val held  = reopened.claim(fresh, ClaimRequest(RunId("run"), None, ttl)).value.token
    reopened.commit(fresh, Commit(held, events = Vector(event("f")))).value.map(_.seq) shouldBe Vector(1L)
    // the tombstone's age counts from the upgrade
    reopened.sweep(SweepPolicy(tombstoneAge = Some(1.hour)), None, SweepGuard.none).value.reclaimed shouldBe 0
    clock.advance(2.hours)
    reopened.sweep(SweepPolicy(tombstoneAge = Some(1.hour)), None, SweepGuard.none).value.reclaimed shouldBe 1
    reopened.eventsAfter(gone, 1L, 10).left.value shouldBe GraphError.ThreadDeleted("gone", 1L, 3L)
    reopened.close()
  }

  "A version-7 file" should "fill the thread registry from each thread's latest checkpoint and its commit time" in {
    val db     = SqliteFiles.fresh()
    val clock  = ManualClock(start)
    val store  = SqliteFiles.opened(db, clock)
    val tenant = Some(TenantId("acme"))
    def committed(thread: ThreadId, status: CheckpointStatus, origin: Option[RunOrigin] = None): Unit =
      val token = store.claim(thread, ClaimRequest(RunId("run"), tenant, ttl)).value.token
      val written = checkpoint(thread, "c1", None, token)
        .withStatus(status)
        .withTenantId(tenant.map(_.value))
        .withOrigin(origin)
        // the producer's clock says next year: the registry orders by the commit time
        .withCreatedAt(start.plusSeconds(365 * 86400))
      store.commit(thread, Commit(token, Some(written))).value
      store.release(thread, token).value
    committed(ThreadId("done"), CheckpointStatus.Completed)
    clock.advance(1.second)
    committed(ThreadId("stopped"), CheckpointStatus.Running)
    val origin = RunOrigin(ThreadId("done"), IdempotencyKey("call"), org.llm4s.agent.AgentId.unsafe("w"), start, 1)
    committed(ThreadId("done/~task/w/1"), CheckpointStatus.Running, Some(origin))
    store.close()
    asVersionSeven(db)

    val reopened = SqliteFiles.opened(db, clock)
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    val listed = reopened.threads(ThreadQuery(tenant)).value.threads
    listed.map(t => (t.threadId.value, t.status, t.agent, t.updatedAt)) shouldBe Vector(
      ("stopped", ThreadStatus.Idle, "g", start.plusSeconds(1)),
      ("done", ThreadStatus.Completed, "g", start)
    )
    listed.map(_.metadata).distinct shouldBe Vector(ThreadMetadata.empty)
    reopened.incompleteThreads(tenant, None, 10).value.threads.map(_.threadId.value) shouldBe Vector("stopped")
    reopened.close()
  }

  "A version-6 file" should "keep judging its rows' age by their producer's timestamps, and new rows' by their commit time" in {
    val db     = SqliteFiles.fresh()
    val clock  = ManualClock(start)
    val store  = SqliteFiles.opened(db, clock)
    val thread = ThreadId("before-commit-times")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    // written by a version-6 build: no commit time, a producer that says it is an hour old
    val hourAgo = start.minusSeconds(3600)
    store
      .commit(
        thread,
        Commit(
          token,
          Some(checkpoint(thread, "c1", None, token).withCreatedAt(hourAgo)),
          events = Vector(event("old").withTimestamp(hourAgo))
        )
      )
      .value: Unit
    store.close()
    asVersionSeven(db)
    exec(
      db,
      "ALTER TABLE llm4s_checkpoint_history DROP COLUMN committed_second",
      "ALTER TABLE llm4s_checkpoint_history DROP COLUMN committed_nano",
      "ALTER TABLE llm4s_checkpoint_events DROP COLUMN committed_second",
      "ALTER TABLE llm4s_checkpoint_events DROP COLUMN committed_nano",
      "UPDATE llm4s_checkpoint_schema SET version = 6"
    )
    val reopened = SqliteFiles.opened(db, clock)
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    // a new row, whose producer says it is from long ago, is as young as its commit
    reopened
      .commit(
        thread,
        Commit(
          token,
          Some(checkpoint(thread, "c2", Some("c1"), token).withCreatedAt(start.minusSeconds(86400))),
          events = Vector(event("new").withTimestamp(start.minusSeconds(86400)))
        )
      )
      .value: Unit
    reopened.prune(thread, RetentionPolicy(maxAge = Some(30.minutes))).value
    reopened.history(thread, None, 10).value.map(_.id) shouldBe Vector("c2")
    reopened.eventsAfter(thread, 1L, 10).value.map(_.seq) shouldBe Vector(2L)
    reopened.close()
  }

  "A version-1 file" should "open at the current version, its threads numbering on, and a deleted thread's id numbering past it" in {
    val db      = SqliteFiles.fresh()
    val thread  = ThreadId("v1-thread")
    val first   = SqliteCheckpointer.open(db).value
    val written = first.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    first.commit(thread, Commit(written, events = Vector(event("a"), event("b")))).value
    first.release(thread, written).value
    first.close()
    asVersionOne(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    scalar(db, "SELECT first_seq FROM llm4s_checkpoint_threads WHERE thread_id = 'v1-thread'")(_.getLong(1)) shouldBe 1L
    reopened.eventsAfter(thread, 0L, 10).value.map(_.seq) shouldBe Vector(1L, 2L)
    val token = reopened.claim(thread, ClaimRequest(RunId("next"), None, ttl)).value.token
    reopened.commit(thread, Commit(token, events = Vector(event("c")))).value.map(_.seq) shouldBe Vector(3L)
    reopened.deleteThread(thread, token, None).value
    // the tombstone keeps the numbering, and nothing else
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_events WHERE thread_id = 'v1-thread'")(_.getInt(1)) shouldBe 0
    scalar(
      db,
      "SELECT checkpoint_json IS NULL AND claim_token IS NULL FROM llm4s_checkpoint_threads WHERE thread_id = 'v1-thread'"
    )(
      _.getBoolean(1)
    ) shouldBe true
    reopened.eventsAfter(thread, 3L, 10).left.value shouldBe GraphError.ThreadDeleted(thread.value, 3L, 5L)
    val again = reopened.claim(thread, ClaimRequest(RunId("again"), None, ttl)).value.token
    reopened.commit(thread, Commit(again, events = Vector(event("d")))).value.map(_.seq) shouldBe Vector(5L)
    reopened.close()
  }

  "A version-3 file" should "open at the current version, its effect records of an empty lineage" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v3-thread")
    val first  = SqliteCheckpointer.open(db).value
    val token  = first.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    first.commit(thread, Commit(token, Some(checkpoint(thread, "c1", None, token)))).value
    val record = EffectRecord
      .fromJson(
        ujson.Obj(
          "format"    -> 1,
          "key"       -> "k",
          "operation" -> "op",
          "scope"     -> "s",
          "taskId"    -> "0.0",
          "intent"    -> ujson.Obj("support" -> "unverifiable")
        )
      )
      .value
    first.commit(thread, Commit(token, effects = Vector(record))).value
    first.close()
    asVersionThree(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    scalar(db, "SELECT task_lineage FROM llm4s_checkpoint_effects")(_.getString(1)) shouldBe ""
    reopened.effect(thread, record.key).value shouldBe Some(record)
    reopened.close()
  }

  "A version-4 file" should "open at the current version, a claim it holds of no tenant: its holder never named" in {
    val db     = SqliteFiles.fresh()
    val clock  = ManualClock(start)
    val thread = ThreadId("v4-thread")
    val b      = Some(TenantId("b"))
    val first  = SqliteFiles.opened(db, clock)
    val held   = first.claim(thread, ClaimRequest(RunId("b-run"), b, ttl)).value
    first.commit(thread, Commit(held.token, Some(checkpoint(thread, "c1", None, held.token)))).value
    first.close()
    asVersionFour(db)

    val reopened = SqliteFiles.opened(db, clock)
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    // the claim is still live and still fences, but its tenant is unknown: not even its own tenant is told its holder
    reopened.claim(thread, ClaimRequest(RunId("b-other"), b, ttl)).left.value shouldBe
      GraphError.ThreadBusy(thread.value, Some("c1"), GraphError.BusyHolder.Unnamed)
    reopened.claim(thread, ClaimRequest(RunId("none"), None, ttl)).left.value shouldBe
      GraphError.ThreadBusy(thread.value, Some("c1"), GraphError.BusyHolder.Unnamed)
    reopened.renew(thread, held.token, ttl).value.tenantId shouldBe None
    clock.advance(ttl)
    val taken = reopened.claim(thread, ClaimRequest(RunId("b-next"), b, ttl)).value
    (taken.tenantId, taken.takenOverFrom) shouldBe ((b, None))
    // a claim made since the migration records its tenant
    clock.advance(ttl)
    reopened.claim(thread, ClaimRequest(RunId("b-last"), b, ttl)).value.takenOverFrom shouldBe Some(RunId("b-next"))
    reopened.close()
  }

  it should "not take the tenant of an earlier claim for a claim a version-4 build wrote over it" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v4-writer")
    val b      = Some(TenantId("b"))
    val store  = SqliteFiles.opened(db, ManualClock(start))
    store.claim(thread, ClaimRequest(RunId("b-run"), b, ttl)).value
    // a version-4 build, still open on the file, replaces the claim: it writes no tenant columns
    exec(
      db,
      "UPDATE llm4s_checkpoint_meta SET value = value + 1 WHERE key = 'last_token'",
      "UPDATE llm4s_checkpoint_threads SET claim_holder = 'old-build', claim_token = claim_token + 1"
    )
    store.claim(thread, ClaimRequest(RunId("b-other"), b, ttl)).left.value shouldBe
      GraphError.ThreadBusy(thread.value, None, GraphError.BusyHolder.Unnamed)
    store.close()
  }

  "A version-2 file" should "open at the current version with no effect records, and keep the ones written after" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v2-thread")
    val first  = SqliteCheckpointer.open(db).value
    val token  = first.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    first.commit(thread, Commit(token, Some(checkpoint(thread, "c1", None, token)))).value
    first.close()
    asVersionTwo(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_effects")(_.getInt(1)) shouldBe 0
    reopened.latest(thread).value.value.checkpoint.id shouldBe "c1"
    val record = EffectRecord
      .fromJson(
        ujson.Obj(
          "format"    -> 1,
          "key"       -> "k",
          "operation" -> "op",
          "scope"     -> "s",
          "taskId"    -> "0.0",
          "intent"    -> ujson.Obj("support" -> "unverifiable")
        )
      )
      .value
    reopened.commit(thread, Commit(token, effects = Vector(record))).value
    reopened.effect(thread, record.key).value shouldBe Some(record)
    reopened.close()
  }

  "A thread holding only effect records" should "keep its row when its claim is released, as the in-memory store does" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("effects-only")
    val store  = SqliteCheckpointer.open(db).value
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    val record = EffectRecord
      .fromJson(
        ujson.Obj(
          "format"    -> 1,
          "key"       -> "k",
          "operation" -> "op",
          "scope"     -> "s",
          "taskId"    -> "0.0",
          "intent"    -> ujson.Obj("support" -> "unverifiable")
        )
      )
      .value
    store.commit(thread, Commit(token, effects = Vector(record))).value
    store.release(thread, token).value
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_threads WHERE thread_id = 'effects-only'")(_.getInt(1)) shouldBe 1
    store.effect(thread, record.key).value shouldBe Some(record)
    // deleted with the thread, the row goes too
    val again = store.claim(thread, ClaimRequest(RunId("again"), None, ttl)).value.token
    store.deleteThread(thread, again, None).value
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_threads WHERE thread_id = 'effects-only'")(_.getInt(1)) shouldBe 0
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_effects WHERE thread_id = 'effects-only'")(_.getInt(1)) shouldBe 0
    store.close()
  }

  "A stored effect record" should "be a ProcessingError naming the file when it does not decode" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("bad-effect")
    val store  = SqliteCheckpointer.open(db).value
    exec(
      db,
      "INSERT INTO llm4s_checkpoint_effects (thread_id, effect_key, task_id, writer_token, record_json) VALUES ('bad-effect', 'k', '0.0', 1, '{\"format\": 1}')"
    )
    val probe = EffectRecord
      .fromJson(
        ujson.Obj(
          "format"    -> 1,
          "key"       -> "k",
          "operation" -> "op",
          "scope"     -> "s",
          "taskId"    -> "0.0",
          "intent"    -> ujson.Obj("support" -> "unverifiable")
        )
      )
      .value
    val error = store.effect(thread, probe.key).left.value
    // a row that does not decode is typed, and not retryable (#3264)
    error shouldBe a[GraphError.StoreCorrupt]
    error.isRetryable shouldBe false
    error.message should include("effect record")
    store.close()
  }

  "The schema migrations" should "run each step in turn up to the target, and report a missing step" in {
    val db = SqliteFiles.fresh()
    val addStep =
      (c: Connection) => Using.resource(c.createStatement())(_.executeUpdate("CREATE TABLE later (x)"): Unit)
    val next = SqliteSchema.Current + 1
    Using.resource(jdbc(db)) { c =>
      SqliteSchema.migrate(c, target = next, steps = SqliteSchema.steps + (SqliteSchema.Current -> addStep)) shouldBe
        Right(0)
      SqliteSchema.version(c) shouldBe next
      SqliteSchema.migrate(c, target = next, steps = Map.empty) shouldBe Right(next)
      SqliteSchema.migrate(c, target = next + 1, steps = Map.empty).left.value should include(
        s"from checkpoint schema version $next"
      )
      SqliteSchema.migrate(c, target = SqliteSchema.Current).left.value should include("newer")
      SqliteSchema.version(c) shouldBe next
    }
  }

  // ---- atomicity and data ----

  "A commit" should "apply nothing when the database fails part-way through writing it" in {
    val db     = SqliteFiles.fresh()
    val store  = SqliteFiles.opened(db, ManualClock(start))
    val thread = ThreadId("atomic")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    store.commit(thread, Commit(token, Some(checkpoint(thread, "c1", None, token)), events = Vector(event("ok")))).value
    // a trigger stands in for a failure in the middle of the transaction: the second event cannot be stored
    exec(
      db,
      """CREATE TRIGGER fail_boom BEFORE INSERT ON llm4s_checkpoint_events
        |WHEN instr(NEW.record_json, 'boom') > 0 BEGIN SELECT RAISE(ABORT, 'boom refused'); END""".stripMargin
    )
    val failed = store.commit(
      thread,
      Commit(
        token,
        Some(checkpoint(thread, "c2", Some("c1"), token)),
        Vector(PendingWrite("c2", "1.0", "n", Vector.empty, Vector.empty)),
        Vector(event("fine"), event("boom"))
      )
    )
    failed.left.value shouldBe a[ProcessingError]
    failed.left.value.message should include("boom refused")
    val stored = store.latest(thread).value.value
    stored.checkpoint.id shouldBe "c1"
    stored.pendingWrites shouldBe empty
    store.eventsAfter(thread, 0L, 10).value.map(_.seq) shouldBe Vector(1L)
    exec(db, "DROP TRIGGER fail_boom")
    store.commit(thread, Commit(token, events = Vector(event("next")))).value.map(_.seq) shouldBe Vector(2L)
    store.close()
  }

  "The stored data" should "be versioned JSON, and a row that does not decode a Left, not an exception" in {
    val db     = SqliteFiles.fresh()
    val store  = SqliteFiles.opened(db, ManualClock(start))
    val thread = ThreadId("data")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    store
      .commit(
        thread,
        Commit(
          token,
          Some(checkpoint(thread, "c1", None, token)),
          Vector(PendingWrite("c1", "0.0", "n", Vector.empty, Vector.empty)),
          Vector(event("a"))
        )
      )
      .value
    val json = ujson.read(scalar(db, "SELECT checkpoint_json FROM llm4s_checkpoint_threads")(_.getString(1)))
    json("formatVersion").num.toInt shouldBe Checkpoint.CurrentFormat
    json("fencingToken").num.toLong shouldBe token.value
    ujson
      .read(scalar(db, "SELECT write_json FROM llm4s_checkpoint_pending_writes")(_.getString(1)))("taskId")
      .str shouldBe
      "0.0"
    store.eventsAfter(thread, 0L, 0).value shouldBe empty

    def undecodable(result: Either[org.llm4s.error.LLMError, ?], operation: String, what: String): Unit =
      result.left.value match {
        case e: GraphError.StoreCorrupt =>
          e.operation shouldBe s"sqlite-checkpointer.$operation"
          e.what shouldBe what
          e.message should include(db.toString)
        case other => fail(s"not a StoreCorrupt: $other")
      }
    exec(db, "UPDATE llm4s_checkpoint_events SET record_json = '{not json'")
    undecodable(store.eventsAfter(thread, 0L, 10), "eventsAfter", "event")
    exec(db, "UPDATE llm4s_checkpoint_pending_writes SET write_json = '[]'")
    undecodable(store.latest(thread), "latest", "pending write")
    exec(
      db,
      s"""UPDATE llm4s_checkpoint_threads SET checkpoint_json = '{"formatVersion": ${Checkpoint.CurrentFormat}, "id": 7}'"""
    )
    undecodable(store.latest(thread), "latest", "checkpoint")
    exec(db, "UPDATE llm4s_checkpoint_threads SET checkpoint_json = 'not json at all'")
    undecodable(store.latest(thread), "latest", "checkpoint")
    // the owner is read from the registry's columns, without the checkpoint; a row schema 8 could not fill (#2642)
    // is read through latest, which says why
    store.owner(thread).value shouldBe Some(ThreadOwner(None, None))
    exec(db, "UPDATE llm4s_checkpoint_threads SET thread_status = NULL")
    undecodable(store.owner(thread), "latest", "checkpoint")
    exec(db, "UPDATE llm4s_checkpoint_threads SET checkpoint_json = '{\"formatVersion\": 999}'")
    store.latest(thread).left.value shouldBe GraphError.UnsupportedCheckpointFormat(999, Checkpoint.CurrentFormat)
    store.close()
  }

  // ---- connections ----

  "A closed store" should "refuse every call with StoreClosed, and close only once" in {
    val store  = SqliteFiles.opened(SqliteFiles.fresh(), ManualClock(start))
    val thread = ThreadId("closed")
    store.isClosed shouldBe false
    store.close()
    store.close()
    store.isClosed shouldBe true
    val token = FencingToken(1L)
    val calls = Vector(
      store.claim(thread, ClaimRequest(RunId("run"), None, ttl)),
      store.renew(thread, token, ttl),
      store.release(thread, token),
      store.commit(thread, Commit(token)),
      store.latest(thread),
      store.eventsAfter(thread, 0L, 10),
      store.compactEvents(thread, 1L),
      store.deleteThread(thread, token, None)
    )
    calls.foreach { result =>
      result.left.value shouldBe a[GraphError.StoreClosed]
      result.left.value.message should include("closed")
    }
  }

  "A write" should "wait up to the busy timeout for another connection's write, then fail changing nothing" in {
    val db = SqliteFiles.fresh()
    val store =
      SqliteCheckpointer.open(db, ManualClock(start), SqliteCheckpointerConfig(busyTimeout = 200.millis)).value
    val thread = ThreadId("busy")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    store.commit(thread, Commit(token, Some(checkpoint(thread, "c1", None, token)))).value
    Using.resource(jdbc(db)) { other =>
      Using.resource(other.createStatement())(_.execute("BEGIN IMMEDIATE"): Unit)
      val began  = System.nanoTime()
      val failed = store.commit(thread, Commit(token, events = Vector(event("blocked"))))
      (System.nanoTime() - began).nanos should be >= 150.millis // SQLite waits the whole timeout; a margin for timer granularity
      // busy for the whole timeout: unavailable, retryable, nothing changed (#3264)
      failed.left.value shouldBe a[GraphError.StoreUnavailable]
      failed.left.value.isRetryable shouldBe true
      // WAL: reads go on while another connection writes
      store.latest(thread).value.value.checkpoint.id shouldBe "c1"
      Using.resource(other.createStatement())(_.execute("ROLLBACK"): Unit)
    }
    store.eventsAfter(thread, 0L, 10).value shouldBe empty
    store.commit(thread, Commit(token, events = Vector(event("after")))).value.map(_.seq) shouldBe Vector(1L)
    store.close()
  }

  "Two runtimes, each with a store of its own over one file" should
    "exclude each other, then let one take over the other's expired run and fence the other off" in {
      val db      = SqliteFiles.fresh()
      val clock   = ManualClock(start)
      val one     = SqliteFiles.opened(db, clock)
      val two     = SqliteFiles.opened(db, clock)
      val thread  = ThreadId("two-connections")
      val entered = new CountDownLatch(1)
      val gate    = new CountDownLatch(1)
      val workers = Workers { item =>
        if item == "b" && entered.getCount > 0 then
          entered.countDown()
          gate.await(30, TimeUnit.SECONDS): Unit
        Right(())
      }
      val claims  = ClaimPolicy(ttl = 2.hours, renewEvery = 1.hour)
      val first   = GraphRuntime(one, claims = claims)
      val second  = GraphRuntime(two, claims = claims)
      val running = first.start(thread, workers.graph, Vector("a", "b"), RunConfig().withRunId(RunId("first"))).value
      entered.await(30, TimeUnit.SECONDS) shouldBe true
      val deadline = System.nanoTime() + 30.seconds.toNanos
      while (
        !two.latest(thread).value.exists(_.pendingWrites.exists(_.nodeId == "worker")) &&
        System.nanoTime() < deadline
      ) Thread.sleep(5)

      second.recover(thread, workers.graph).left.value match {
        case busy: GraphError.ThreadBusy => busy.holder shouldBe GraphError.BusyHolder.Run(RunId("first"))
        case other                       => fail(s"not ThreadBusy: $other")
      }
      clock.advance(claims.ttl)
      second.recover(thread, workers.graph, RunConfig().withRunId(RunId("second"))).value.await().value match {
        case RunResult.Completed(_, output, _) => output shouldBe Vector("A", "B")
        case other                             => fail(s"recovery did not complete: $other")
      }
      gate.countDown()
      running.await().value match {
        case RunResult.Failed(_, _: GraphError.ClaimLost) => succeed
        case other                                        => fail(s"the stale run was not fenced off: $other")
      }
      one.latest(thread).value.value.checkpoint.runId shouldBe "second"
      workers.callsOf("a") shouldBe 1
      one.close()
      two.close()
    }

  // ---- configuration ----

  // ---- history (#1702) ----

  /** Claims `thread` on `store` and commits `n` checkpoints in a chain, returning their ids, oldest first. */
  private def chain(store: SqliteCheckpointer, thread: ThreadId, n: Int, prefix: String = "c"): Vector[String] = {
    val token = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    val ids   = (1 to n).map(i => s"$prefix$i").toVector
    ids.foldLeft(store.latest(thread).value.map(_.checkpoint.id)) { (parent, id) =>
      store.commit(thread, Commit(token, Some(checkpoint(thread, id, parent, token)))).value
      Some(id)
    }
    store.release(thread, token).value
    ids
  }

  private def plan(path: Path, sql: String): Vector[String] =
    Using.resource(jdbc(path)) { c =>
      Using.resource(c.createStatement()) { s =>
        Using.resource(s.executeQuery(s"EXPLAIN QUERY PLAN $sql")) { rows =>
          Iterator.continually(rows).takeWhile(_.next()).map(_.getString("detail")).toVector
        }
      }
    }

  "The checkpoint history" should "page newest first through the primary key, and read by id through an index" in {
    val db = SqliteFiles.fresh()
    SqliteCheckpointer.open(db).value.close()
    // no full scan of the table, and no sort: the page is a backwards range of (thread_id, position)
    val page = plan(
      db,
      SqliteCheckpointer.HistoryPageSql.replaceFirst("\\?", "'t'").replaceFirst("\\?", "9").replaceFirst("\\?", "2")
    )
    page.exists(_.contains("USING PRIMARY KEY (thread_id=? AND position<?)")) shouldBe true
    page.exists(_.contains("TEMP B-TREE")) shouldBe false
    Vector(SqliteCheckpointer.CheckpointByIdSql, SqliteCheckpointer.PositionByIdSql).foreach { sql =>
      val byId = plan(db, sql.replaceFirst("\\?", "'t'").replaceFirst("\\?", "'c1'"))
      byId.exists(d => d.startsWith("SEARCH") && d.contains("INDEX") && d.contains("checkpoint_id=?")) shouldBe true
    }
  }

  it should "survive a restart, and go with the thread in deleteThread's own transaction" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("kept")
    val first  = SqliteCheckpointer.open(db).value
    val ids    = chain(first, thread, 3)
    first.close()
    val reopened = SqliteCheckpointer.open(db).value
    reopened.history(thread, None, 10).value.map(_.id) shouldBe ids.reverse
    reopened.checkpoint(thread, "c1").value.map(_.id) shouldBe Some("c1")
    val deleting = reopened.claim(thread, ClaimRequest(RunId("deleter"), None, ttl)).value.token
    reopened.deleteThread(thread, deleting, None).value
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_history WHERE thread_id = 'kept'")(_.getInt(1)) shouldBe 0
    reopened.history(thread, None, 10).value shouldBe empty
    // a new thread of the same id starts a history of its own, and reuses the old ids freely
    chain(reopened, thread, 1) shouldBe Vector("c1")
    reopened.history(thread, None, 10).value.map(_.id) shouldBe Vector("c1")
    reopened.close()
  }

  it should "be created, seeded with the latest checkpoints, on a version-1 file a pre-release build wrote without it" in {
    val db    = SqliteFiles.fresh()
    val kept  = ThreadId("pre-release")
    val first = SqliteCheckpointer.open(db).value
    chain(first, kept, 3)
    first.close()
    // a version-1 file as a build before the history table wrote it
    asVersionOne(db)
    exec(db, "DROP TABLE llm4s_checkpoint_history")
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe 1

    val reopened = SqliteCheckpointer.open(db).value
    reopened.history(kept, None, 10).value.map(_.id) shouldBe Vector("c3")
    reopened.checkpoint(kept, "c3").value.map(_.id) shouldBe Some("c3")
    reopened.latest(kept).value.map(_.checkpoint.id) shouldBe Some("c3")
    // and the thread goes on: a commit lands in the history after the seeded latest
    val token = reopened.claim(kept, ClaimRequest(RunId("next"), None, ttl)).value.token
    reopened.commit(kept, Commit(token, Some(checkpoint(kept, "c4", Some("c3"), token)))).value
    reopened.commit(kept, Commit(token, Some(checkpoint(kept, "c3", Some("c4"), token)))).left.value shouldBe
      a[GraphError.InvalidCommit]
    reopened.history(kept, None, 10).value.map(_.id) shouldBe Vector("c4", "c3")
    reopened.close()
    // opening again finds the table and changes nothing
    SqliteCheckpointer.open(db).value.close()
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_history")(_.getInt(1)) shouldBe 2
  }

  it should "seed no row for a latest checkpoint it cannot read, and still open the file (#1849)" in {
    val db       = SqliteFiles.fresh()
    val kept     = ThreadId("readable")
    val garbled  = ThreadId("not-json")
    val stranger = ThreadId("not-a-checkpoint")
    val first    = SqliteCheckpointer.open(db).value
    Vector(kept, garbled, stranger).foreach(chain(first, _, 2))
    first.close()
    asVersionOne(db)
    exec(
      db,
      "DROP TABLE llm4s_checkpoint_history",
      "UPDATE llm4s_checkpoint_threads SET checkpoint_json = '{\"id\": \"c2\", ' WHERE thread_id = 'not-json'",
      "UPDATE llm4s_checkpoint_threads SET checkpoint_json = '[1, 2]' WHERE thread_id = 'not-a-checkpoint'"
    )

    val reopened = SqliteCheckpointer.open(db).value
    reopened.history(kept, None, 10).value.map(_.id) shouldBe Vector("c2")
    reopened.history(garbled, None, 10).value shouldBe empty
    reopened.history(stranger, None, 10).value shouldBe empty
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_history")(_.getInt(1)) shouldBe 1
    // `latest` reports the unreadable checkpoints as it did before the history table existed
    reopened.latest(garbled).isLeft shouldBe true
    reopened.latest(stranger).isLeft shouldBe true
    reopened.latest(kept).value.map(_.checkpoint.id) shouldBe Some("c2")
    reopened.close()
  }

  it should "be pruned in one transaction while another store writes the same file" in {
    val db      = SqliteFiles.fresh()
    val thread  = ThreadId("busy")
    val writer  = SqliteCheckpointer.open(db).value
    val pruner  = SqliteCheckpointer.open(db).value
    val rounds  = 60
    val failure = new LinkedBlockingQueue[String]()
    val pruning = Thread.ofPlatform().start { () =>
      (1 to rounds).foreach { _ =>
        pruner.prune(thread, RetentionPolicy().withMaxCheckpoints(2)).left.foreach(e => failure.add(e.message): Unit)
        // the latest is never pruned: whatever the writer has committed, the thread still has it
        pruner.latest(thread) match
          case Right(_) => ()
          case Left(e)  => failure.add(e.message): Unit
      }
    }
    val token = writer.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    val ids   = (1 to rounds).map(i => s"c$i").toVector
    ids.foldLeft(Option.empty[String]) { (parent, id) =>
      writer.commit(
        thread,
        Commit(
          token,
          Some(checkpoint(thread, id, parent, token)),
          events = Vector(event(id).withCheckpointId(Some(id)))
        )
      ) match
        case Left(e)  => failure.add(e.message): Unit
        case Right(_) => ()
      Some(id)
    }
    pruning.join(TimeUnit.SECONDS.toMillis(60))
    failure.asScala.toVector shouldBe empty
    pruner.prune(thread, RetentionPolicy().withMaxCheckpoints(2)).value
    writer.history(thread, None, 10).value.map(_.id) shouldBe Vector(s"c$rounds", s"c${rounds - 1}")
    writer.latest(thread).value.map(_.checkpoint.id) shouldBe Some(s"c$rounds")
    // the events of the pruned checkpoints went with them, and replay below them is refused
    writer.eventsAfter(thread, 0L, 100).left.value shouldBe a[GraphError.ReplayUnavailable]
    writer.close()
    pruner.close()
  }

  // ---- turn-taking between the stores of one process (#1951) ----

  /** A connection on which the trigger function `test_hold()` runs `hold`, standing in for a slow disk. */
  private def holding(hold: () => Unit)(url: String): Connection =
    val c = DriverManager.getConnection(url)
    org.sqlite.Function.create(
      c,
      "test_hold",
      new org.sqlite.Function {
        protected def xFunc(): Unit =
          hold()
          result(0)
      }
    )
    c

  "A write beside a store committing back to back" should "take its turn, not wait out its busy timeout" in {
    // SQLite's busy handler sleeps and tries again, and wins only if it wakes between two of the other store's
    // transactions. With each commit held open by a slow disk - Windows' FlushFileBuffers on CI, here a trigger -
    // those gaps are microseconds wide, and the prune timed out although each commit took milliseconds (#1951).
    val db        = SqliteFiles.fresh()
    val committed = new CountDownLatch(1)
    val pruned    = new CountDownLatch(1)
    // the hold is the slow disk, not a synchronisation: the prune is admitted after at most one commit, however long
    val slowDisk = holding { () =>
      committed.countDown()
      Thread.sleep(20)
    }
    val writer = SqliteCheckpointer.openWith(db, ManualClock(start), SqliteCheckpointerConfig.default, slowDisk).value
    val pruner =
      SqliteCheckpointer.openWith(db, ManualClock(start), SqliteCheckpointerConfig(2.seconds), slowDisk).value
    exec(db, "CREATE TRIGGER slow_disk AFTER INSERT ON llm4s_checkpoint_events BEGIN SELECT test_hold(); END")
    val thread  = ThreadId("steady")
    val token   = writer.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    val written = new LinkedBlockingQueue[Either[LLMError, Int]]()
    Thread.ofPlatform().start { () =>
      // back to back until the prune is done - and for long past the prune's busy timeout if it never is
      val failed = Iterator
        .from(1)
        .takeWhile(i => i <= 500 && pruned.getCount > 0)
        .map(i => writer.commit(thread, Commit(token, events = Vector(event(s"e$i")))).map(_ => i))
        .find(_.isLeft)
      written.add(failed.getOrElse(Right(0))): Unit
    }
    committed.await(10, TimeUnit.SECONDS) shouldBe true
    val prune = pruner.prune(thread, RetentionPolicy().withMaxEvents(1))
    pruned.countDown()
    prune shouldBe Right(())
    Option(written.poll(30, TimeUnit.SECONDS)).value shouldBe Right(0)
    writer.close()
    pruner.close()
  }

  "The stores of one process" should "share one write gate per file, however its path is spelled, until the last closes" in {
    val db       = SqliteFiles.fresh()
    val absolute = SqliteFiles.opened(db, ManualClock(start))
    // the same file through `.` and through `..`, spellings that stay on the file's own root on every OS
    val dir = db.getParent
    Files.createDirectories(dir.resolve("sub"))
    val relative = SqliteFiles.opened(dir.resolve(".").resolve(db.getFileName), ManualClock(start))
    val dotted   = SqliteFiles.opened(dir.resolve("sub").resolve("..").resolve(db.getFileName), ManualClock(start))
    val gate     = WriteGate.of(db).value
    WriteGate.of(relative.path).value shouldBe theSameInstanceAs(gate)
    WriteGate.of(dotted.path).value shouldBe theSameInstanceAs(gate)
    WriteGate.of(SqliteFiles.fresh()) shouldBe None
    absolute.close()
    relative.close()
    relative.close() // closing again gives back nothing
    WriteGate.of(db).value shouldBe theSameInstanceAs(gate)
    dotted.close()
    WriteGate.of(db) shouldBe None
    // a refused open gives its gate back too
    exec(db, "UPDATE llm4s_checkpoint_schema SET version = 99")
    SqliteCheckpointer.open(db).left.value shouldBe a[GraphError.UnsupportedStoreSchema]
    WriteGate.of(db) shouldBe None
  }

  it should "share the gate of a file reached through a symbolic link" in {
    val db   = SqliteFiles.fresh()
    val link = db.getParent.resolve("link.db")
    // a link needs a privilege on Windows: skip where it cannot be made
    assume(Try(Files.createSymbolicLink(link, db)).isSuccess)
    val direct = SqliteFiles.opened(db, ManualClock(start))
    val linked = SqliteFiles.opened(link, ManualClock(start))
    WriteGate.of(link).value shouldBe theSameInstanceAs(WriteGate.of(db).value)
    direct.close()
    linked.close()
    WriteGate.of(db) shouldBe None
  }

  "A write" should "fail changing nothing when the process's other stores hold the file past its busy timeout" in {
    val db     = SqliteFiles.fresh()
    val store  = SqliteCheckpointer.open(db, ManualClock(start), SqliteCheckpointerConfig(100.millis)).value
    val thread = ThreadId("gated")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    // the gate held, as another store's write holds it
    val failed = WriteGate.of(db).value.holding(1.minute) {
      val result = new LinkedBlockingQueue[Either[LLMError, Vector[EventRecord]]]()
      Thread.ofPlatform().start { () =>
        result.add(store.commit(thread, Commit(token, events = Vector(event("x"))))): Unit
      }
      Option(result.poll(30, TimeUnit.SECONDS)).value
    }
    val error = failed.value.left.value
    error shouldBe a[GraphError.StoreUnavailable]
    error.message should (include("busy").and(include(db.toString)))
    store.eventsAfter(thread, 0L, 10).value shouldBe empty
    store.commit(thread, Commit(token, events = Vector(event("after")))).value.map(_.seq) shouldBe Vector(1L)
    store.close()
  }

  // #3264: one interrupt rule for every store - a flag set before the call decides nothing; one that arrives while
  // the call waits for its turn cancels it, writing nothing
  it should "write with the caller's interrupt flag set, and return CancelledError when interrupted waiting for its turn" in {
    val db     = SqliteFiles.fresh()
    val store  = SqliteFiles.opened(db, ManualClock(start))
    val thread = ThreadId("interrupted")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    val result = new LinkedBlockingQueue[(Either[LLMError, Vector[EventRecord]], Boolean)]()
    Thread.ofPlatform().start { () =>
      Thread.currentThread().interrupt()
      val committed = store.commit(thread, Commit(token, events = Vector(event("x"))))
      result.add(committed -> Thread.currentThread().isInterrupted): Unit
    }
    val (committed, flagged) = Option(result.poll(30, TimeUnit.SECONDS)).value
    committed.value.map(_.seq) shouldBe Vector(1L)
    flagged shouldBe true
    // the gate held, as another store's write holds it: the waiting commit is interrupted
    val waiting = new java.util.concurrent.atomic.AtomicReference[Thread]()
    val cancelled = WriteGate
      .of(db)
      .value
      .holding(1.minute) {
        val outcome = new LinkedBlockingQueue[(Either[LLMError, Vector[EventRecord]], Boolean)]()
        val t = Thread.ofPlatform().start { () =>
          val r = store.commit(thread, Commit(token, events = Vector(event("y"))))
          outcome.add(r -> Thread.currentThread().isInterrupted): Unit
        }
        waiting.set(t)
        Thread.sleep(100)
        t.interrupt()
        Option(outcome.poll(30, TimeUnit.SECONDS)).value
      }
      .value
    cancelled._1.left.value shouldBe a[CancelledError]
    cancelled._1.left.value.context("operation") shouldBe "sqlite-checkpointer.commit"
    cancelled._2 shouldBe true
    store.eventsAfter(thread, 0L, 10).value.map(_.seq) shouldBe Vector(1L)
    store.close()
  }

  // Codex on #3264: a write an interrupt ends while it waits out another process's lock is the caller's cancel, never
  // a store failure, nor a busy store to retry
  it should "return CancelledError, with the flag set, when interrupted waiting out another connection's write" in {
    val db     = SqliteFiles.fresh()
    val store  = SqliteFiles.opened(db, ManualClock(start))
    val thread = ThreadId("interrupted-busy")
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    Using.resource(jdbc(db)) { other =>
      Using.resource(other.createStatement())(_.execute("BEGIN IMMEDIATE"): Unit)
      val outcome = new LinkedBlockingQueue[(Either[LLMError, Vector[EventRecord]], Boolean)]()
      val t = Thread.ofPlatform().start { () =>
        val r = store.commit(thread, Commit(token, events = Vector(event("blocked"))))
        outcome.add(r -> Thread.currentThread().isInterrupted): Unit
      }
      Thread.sleep(50)
      t.interrupt()
      val (committed, flagged) = Option(outcome.poll(30, TimeUnit.SECONDS)).value
      committed.left.value shouldBe a[CancelledError]
      flagged shouldBe true
      Using.resource(other.createStatement())(_.execute("ROLLBACK"): Unit)
    }
    store.eventsAfter(thread, 0L, 10).value shouldBe empty
    store.close()
  }

  "SqliteCheckpointerConfig" should "default to a 5 second busy timeout and refuse a non-positive or oversized one" in {
    SqliteCheckpointerConfig.default.busyTimeout shouldBe 5.seconds
    SqliteCheckpointerConfig().withBusyTimeout(1.second).busyTimeout shouldBe 1.second
    SqliteCheckpointerConfig.of(250.millis).value.busyTimeout shouldBe 250.millis
    SqliteCheckpointerConfig.of(Duration.Zero).left.value shouldBe a[ValidationError]
    SqliteCheckpointerConfig.of(-1.second).left.value shouldBe a[ValidationError]
    SqliteCheckpointerConfig.of((Int.MaxValue.toLong + 1).millis).left.value shouldBe a[ValidationError]
    an[IllegalArgumentException] should be thrownBy SqliteCheckpointerConfig(Duration.Zero)
    an[IllegalArgumentException] should be thrownBy SqliteCheckpointerConfig.default.withBusyTimeout(-1.milli)
  }

  /** SQLite's plan for `statement` on `db`, one line per step. */
  private def plan(db: Path, statement: (String, Vector[Any])): Vector[String] =
    Using.resource(jdbc(db)) { c =>
      Using.resource(c.prepareStatement(s"EXPLAIN QUERY PLAN ${statement._1}")) { query =>
        statement._2.zipWithIndex.foreach((param, i) => query.setObject(i + 1, param))
        Using.resource(query.executeQuery()) { rows =>
          Iterator.continually(rows).takeWhile(_.next()).map(_.getString(4)).toVector
        }
      }
    }

  "The thread registry" should "answer every query through a registry index, in its order, never scanning the threads" in {
    val db = SqliteFiles.fresh()
    SqliteCheckpointer.open(db).value.close()
    val tenant = Some(TenantId("acme"))
    val cursor = Some(ThreadCursor(start, ThreadId("t")))
    val statements = Vector(
      SqliteCheckpointer.threadsStatement(ThreadQuery(tenant), start),
      SqliteCheckpointer.threadsStatement(ThreadQuery(None).withAfter(cursor), start),
      SqliteCheckpointer.threadsStatement(ThreadQuery(tenant).withUpdatedSince(start), start),
      SqliteCheckpointer.threadsStatement(ThreadQuery(tenant).withAgent("assistant").withAfter(cursor), start),
      SqliteCheckpointer.threadsStatement(ThreadQuery(tenant).withMetadata(ThreadMetadata("team" -> "red")), start)
    ) ++ ThreadStatus.values.toVector.map(status =>
      SqliteCheckpointer.threadsStatement(ThreadQuery(tenant, status = Some(status)).withAfter(cursor), start)
    ) :+ SqliteCheckpointer.incompleteStatement(tenant, cursor, 10, start)
    statements.foreach { statement =>
      val steps = plan(db, statement)
      withClue(steps.mkString("\n")) {
        steps.exists(
          _.matches(".*llm4s_checkpoint_threads USING (COVERING )?INDEX llm4s_checkpoint_threads_registry.*")
        ) shouldBe true
        steps.exists(_.contains("TEMP B-TREE")) shouldBe false
      }
    }
  }

  "A version-9 file" should "open at the current version, its history rows' run ids backfilled for the run-id lookup" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v9-thread")
    val first  = SqliteCheckpointer.open(db).value
    val token  = first.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    first.commit(thread, Commit(token, Some(checkpoint(thread, "c1", None, token).withRunId("run-a")))).value
    first.commit(thread, Commit(token, Some(checkpoint(thread, "c2", Some("c1"), token).withRunId("run-b")))).value
    first.commit(thread, Commit(token, Some(checkpoint(thread, "c3", Some("c2"), token).withRunId("run-c")))).value
    first.release(thread, token).value
    first.close()
    asVersionNine(db)
    // one damaged row must not stop the file opening: it keeps no run id
    exec(db, "UPDATE llm4s_checkpoint_history SET checkpoint_json = 'not json' WHERE checkpoint_id = 'c3'")

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_history WHERE run_id IS NULL")(_.getInt(1)) shouldBe 1
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    reopened.latestOfRuns(thread, Set(RunId("run-a"))).value.map(_.id) shouldBe Some("c1")
    reopened.latestOfRuns(thread, Set(RunId("run-a"), RunId("run-b"))).value.map(_.id) shouldBe Some("c2")
    reopened.runQueue.openEntries(None, thread).value shouldBe empty
    // the queue's tables are there, with every column W1 reads
    val queued = reopened.runQueue
      .submit(
        org.llm4s.agent.service.Submission(
          thread,
          org.llm4s.agent.AgentId.unsafe("upgraded"),
          org.llm4s.agent.service.QueuedInput.query("q")
        )
      )
      .value
    reopened.runQueue.entry(None, queued.entryId).value.admitted shouldBe false
    reopened.close()
    val steps = plan(db, (SqliteCheckpointer.LatestOfRunSql, Vector[Any]("v9-thread", "run-a")))
    withClue(steps.mkString("\n")) {
      steps.exists(_.contains("USING INDEX llm4s_checkpoint_history_run")) shouldBe true
      steps.exists(_.contains("TEMP B-TREE")) shouldBe false
    }
  }

  "A version-18 file" should "open at the current version, its queue untouched and schedules kept from then on (#2446)" in {
    import org.llm4s.agent.service.*
    val db     = SqliteFiles.fresh()
    val agent  = org.llm4s.agent.AgentId.unsafe("upgraded-v18")
    val first  = SqliteCheckpointer.open(db).value
    val queued = first.runQueue.submit(Submission(ThreadId("v18-thread"), agent, QueuedInput.query("q"))).value
    first.close()
    SqliteWebhookOutboxSpec.asVersionEighteen(db)
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe 18
    scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE name LIKE 'llm4s_checkpoint_schedule%'")(
      _.getInt(1)
    ) shouldBe 0

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    // the version-18 file's queue is as it was
    reopened.runQueue.entry(None, queued.entryId).value.isOpen shouldBe true
    // and its schedules are kept from now on, claimed and read back through a restart
    val schedules = reopened.scheduleStore
    val hourly    = CronExpression.parse("0 * * * *").value
    val id        = ScheduleId.of("nightly").value
    val created   = schedules.create(Schedule(id, agent, hourly, QueuedInput.query("report")), start, 10).value
    created.revision shouldBe 1L
    val claimed = schedules.claim(created, start, start.plusSeconds(3600), ThreadId("fresh"), 0).value.value
    claimed.schedule.nextFireAt shouldBe Some(start.plusSeconds(3600))
    reopened.close()
    val again = SqliteCheckpointer.open(db).value
    again.scheduleStore.firings(None, id, 10).value shouldBe Vector(claimed.firing)
    again.scheduleStore.schedule(None, id).value shouldBe claimed.schedule
    again.close()
  }

  "A version-16 file" should "open at the current version, its entries at priority 0 and a leased one served (#3370)" in {
    val db    = SqliteFiles.fresh()
    val agent = org.llm4s.agent.AgentId.unsafe("upgraded-v16")
    val busy  = TenantId("busy")
    val idle  = TenantId("idle")
    val first = SqliteCheckpointer.open(db).value
    def submit(thread: String, tenant: TenantId) =
      first.runQueue
        .submit(
          org.llm4s.agent.service
            .Submission(ThreadId(thread), agent, org.llm4s.agent.service.QueuedInput.query("q"), Some(tenant))
        )
        .value
        .entryId
    val leased = submit("v16-a", busy)
    val next   = submit("v16-b", busy)
    val theirs = submit("v16-c", idle)
    first.runQueue.take(org.llm4s.agent.service.TakeRequest("w", Set(agent), 30.seconds)).value.value.entry.id shouldBe
      leased
    first.close()
    asVersionSixteen(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    reopened.runQueue.entry(Some(busy), next).value.priority shouldBe 0
    // the lease the version-16 file held counts as `busy`'s turn: `idle`'s head, submitted later, goes first
    reopened.runQueue
      .take(org.llm4s.agent.service.TakeRequest("w", Set(agent), 30.seconds))
      .value
      .value
      .entry
      .id shouldBe theirs
    reopened.close()
  }

  "A version-15 file" should "open at the current version, a claim it held not answered as one sent again (#3338)" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v15-thread")
    val first  = SqliteCheckpointer.open(db).value
    val sent   = ClaimRequest(RunId("r"), None, 30.seconds, Some(ClaimRequestId("sent")))
    val held   = first.claim(thread, sent).value
    first.close()
    asVersionFifteen(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    // the version-15 file kept no request id: the claim it holds is live, and the request sent again is refused
    reopened.claim(thread, sent).left.value shouldBe a[GraphError.ThreadBusy]
    reopened.release(thread, held.token).value shouldBe (())
    // a claim granted after the upgrade is recognised
    val granted = reopened.claim(thread, sent).value
    reopened.claim(thread, sent).value.token shouldBe granted.token
    reopened.close()
  }

  "A version-13 file" should "open at the current version, a commit sent again after the upgrade a new one (#3262)" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v13-thread")
    val first  = SqliteCheckpointer.open(db).value
    val token  = first.claim(thread, ClaimRequest(RunId("r"), None, 30.seconds)).value.token
    val sent   = Commit(token, events = Vector(event("a")), id = Some(CommitId("sent")))
    first.commit(thread, sent).value.map(_.seq) shouldBe Vector(1L)
    first.close()
    asVersionThirteen(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    // the version-13 file kept no last commit: the commit is applied again, and recognised from then on
    reopened.commit(thread, sent).value.map(_.seq) shouldBe Vector(2L)
    reopened.commit(thread, sent).value.map(_.seq) shouldBe Vector(2L)
    reopened.close()
  }

  "A version-12 file" should "open at the current version, its open entry takeable with no retry time (#3257)" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v12-thread")
    val agent  = org.llm4s.agent.AgentId.unsafe("upgraded")
    val first  = SqliteCheckpointer.open(db).value
    val queued = first.runQueue
      .submit(org.llm4s.agent.service.Submission(thread, agent, org.llm4s.agent.service.QueuedInput.query("q")))
      .value
    first.close()
    asVersionTwelve(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    reopened.runQueue.entry(None, queued.entryId).value.retryAt shouldBe None
    reopened.runQueue
      .take(org.llm4s.agent.service.TakeRequest("w", Set(agent), 30.seconds))
      .value
      .value
      .entry
      .id shouldBe queued.entryId
    reopened.close()
  }

  "A version-10 file" should "open at the current version, its open entries with no stop request, and take one" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("v10-thread")
    val agent  = org.llm4s.agent.AgentId.unsafe("upgraded")
    val first  = SqliteCheckpointer.open(db).value
    val queued = first.runQueue
      .submit(
        org.llm4s.agent.service.Submission(thread, agent, org.llm4s.agent.service.QueuedInput.query("q"))
      )
      .value
    first.close()
    asVersionTen(db)

    val reopened = SqliteCheckpointer.open(db).value
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    reopened.runQueue.entry(None, queued.entryId).value.stopRequest shouldBe None
    val leased = reopened.runQueue
      .take(org.llm4s.agent.service.TakeRequest("w", Set(agent), ttl))
      .value
      .value
    reopened.runQueue.recordAttempt(leased.lease, RunId.random()).value
    val reason = org.llm4s.agent.service.CancelReason.Requested(Some("upgraded"))
    reopened.runQueue
      .cancel(None, org.llm4s.agent.service.CancelTarget.Entry(queued.entryId), reason)
      .value
      .entries
      .map(_.stopRequest) shouldBe Vector(Some(org.llm4s.agent.service.StopRequest.Cancel(reason)))
    reopened.close()
  }

  "SqliteCheckpointer.prune (#3088)" should "prune a thread whose log holds an event that does not decode" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("garbled-event")
    val store  = SqliteCheckpointer.open(db).value
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    (1 to 4).foreach { i =>
      val parent = Option.when(i > 1)(s"c${i - 1}")
      store
        .commit(
          thread,
          Commit(
            token,
            Some(checkpoint(thread, s"c$i", parent, token)),
            events = Vector(event(s"e$i").withCheckpointId(s"c$i"))
          )
        )
        .value: Unit
    }
    exec(
      db,
      "UPDATE llm4s_checkpoint_events SET record_json = '{not json' WHERE thread_id = 'garbled-event' AND seq = 1"
    )
    store.prune(thread, RetentionPolicy().withMaxCheckpoints(1)).value
    store.history(thread, None, 10).value.map(_.id) shouldBe Vector("c4")
    scalar(db, "SELECT COUNT(*) FROM llm4s_checkpoint_events WHERE thread_id = 'garbled-event'")(_.getInt(1)) shouldBe 1
    store.close()
  }

  it should "backfill the events' checkpoint ids when it upgrades a version-14 file" in {
    val db     = SqliteFiles.fresh()
    val thread = ThreadId("backfill")
    val store  = SqliteCheckpointer.open(db).value
    val token  = store.claim(thread, ClaimRequest(RunId("run"), None, ttl)).value.token
    store
      .commit(
        thread,
        Commit(token, Some(checkpoint(thread, "c1", None, token)), events = Vector(event("e1").withCheckpointId("c1")))
      )
      .value: Unit
    store.close()
    asVersionFourteen(db)
    SqliteCheckpointer.open(db).value.close()
    scalar(db, "SELECT version FROM llm4s_checkpoint_schema")(_.getInt(1)) shouldBe SqliteSchema.Current
    scalar(db, "SELECT checkpoint_id FROM llm4s_checkpoint_events WHERE thread_id = 'backfill'")(
      _.getString(1)
    ) shouldBe
      "c1"
  }

  // A timeout as long as a FiniteDuration holds is "no timeout": the System.nanoTime deadline it gives wraps past
  // Long.MaxValue, so it must be compared by subtraction, never as `now < deadline`.
  private def forever: FiniteDuration = FiniteDuration(Long.MaxValue, NANOSECONDS)

  "A busy retry" should "keep retrying under a timeout as long as a FiniteDuration holds" in {
    var calls = 0
    val busy  = new java.sql.SQLException("[SQLITE_BUSY] The database file is locked", "", 5)
    SqliteCheckpointer.retryingBusy(System.nanoTime() + forever.toNanos, () => ()) {
      calls += 1
      if calls < 3 then throw busy else "done"
    } shouldBe "done"
    calls shouldBe 3
  }

  "The SQLite run queue" should "wait for an open entry under a timeout as long as a FiniteDuration holds" in {
    import org.llm4s.agent.service.*
    val store = SqliteCheckpointer.open(SqliteFiles.fresh()).value
    try {
      val agent  = org.llm4s.agent.AgentId.unsafe("forever")
      val id     = store.runQueue.submit(Submission(ThreadId("forever"), agent, QueuedInput.query("q"))).value.entryId
      val ended  = new LinkedBlockingQueue[org.llm4s.types.Result[QueueEntry]]()
      val waiter = Thread.ofVirtual().start(() => ended.offer(store.runQueue.awaitClosed(None, id, forever)): Unit)
      ended.poll(500, TimeUnit.MILLISECONDS) shouldBe null // the entry is still open, so the wait goes on
      waiter.interrupt()
      ended.poll(10, TimeUnit.SECONDS).left.value shouldBe a[CancelledError]
    } finally store.close()
  }
}
