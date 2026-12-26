package org.llm4s.agent.graph.postgres

import com.zaxxer.hikari.HikariDataSource
import org.llm4s.agent.graph.{ FencingToken, GraphError, TenantId, ThreadId, ThreadQuery, ThreadStatus }
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.security.{ KnownSecrets, Secret }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.PrintWriter
import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.sql.{ Connection, SQLException }
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import javax.sql.DataSource
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The parts of `PostgresCheckpointer` that need no server (design 4.50): its configuration, the schema's migration
 * plan and statements, the statements' confinement to the store's schema, the bounds it sets, and what it does with
 * a connection when a call fails. The store against a real server is `modules/it`'s (`@Docker`): the contract, the
 * concurrency, clock, schema and cross-process suites.
 */
class PostgresCheckpointerUnitSpec extends AnyFlatSpec with Matchers with EitherValues {

  // ---- configuration ----

  "PostgresCheckpointerConfig" should "default to schema llm4s, 5 second timeouts and a pool of 10" in {
    val c = PostgresCheckpointerConfig.default
    (c.schema, c.callTimeout, c.connectionTimeout, c.maxPoolSize) shouldBe ("llm4s", 5.seconds, 5.seconds, 10)
    c.bound shouldBe 10.seconds
    c.withSchema("agents").withCallTimeout(1.second).withConnectionTimeout(300.millis).withMaxPoolSize(3) shouldBe
      PostgresCheckpointerConfig("agents", 1.second, 300.millis, 3)
  }

  it should "refuse a schema that is not a plain lower-case identifier, and every bad bound" in {
    Vector("", "Agents", "1abc", "a-b", "a\"; DROP TABLE x; --", "a" * 64).foreach { bad =>
      withClue(bad)(PostgresCheckpointerConfig.of(schema = bad).left.value shouldBe a[ValidationError])
    }
    PostgresCheckpointerConfig.of(schema = "_ok_1").value.schema shouldBe "_ok_1"
    PostgresCheckpointerConfig.of(schema = "a" * 63).isRight shouldBe true
    val problems = PostgresCheckpointerConfig
      .of(callTimeout = 0.seconds, connectionTimeout = 100.millis, maxPoolSize = 0)
      .left
      .value
      .message
    problems should (include("callTimeout").and(include("connectionTimeout")).and(include("maxPoolSize")))
    PostgresCheckpointerConfig.of(callTimeout = (Int.MaxValue.toLong + 1).millis).isLeft shouldBe true
    PostgresCheckpointerConfig.of(connectionTimeout = (Int.MaxValue.toLong + 1).millis).isLeft shouldBe true
    an[IllegalArgumentException] should be thrownBy PostgresCheckpointerConfig(maxPoolSize = 0)
    an[IllegalArgumentException] should be thrownBy PostgresCheckpointerConfig.default.withSchema("No")
  }

  it should "accept each bound's edge and refuse the value past it, migrationTimeout included (#3881)" in {
    val max      = Int.MaxValue.toLong.millis
    val pastMax  = (Int.MaxValue.toLong + 1).millis
    val c        = PostgresCheckpointerConfig.default
    val migrated = c.withMigrationTimeout(20.minutes)
    migrated.migrationTimeout shouldBe 20.minutes
    migrated shouldBe PostgresCheckpointerConfig(migrationTimeout = 20.minutes)
    an[IllegalArgumentException] should be thrownBy c.withMigrationTimeout(Duration.Zero)

    PostgresCheckpointerConfig.of(migrationTimeout = max).value.migrationTimeout shouldBe max
    PostgresCheckpointerConfig.of(migrationTimeout = pastMax).left.value.message should
      include(s"migrationTimeout must be at most ${Int.MaxValue} milliseconds")
    PostgresCheckpointerConfig.of(callTimeout = max).value.callTimeout shouldBe max
    PostgresCheckpointerConfig.of(connectionTimeout = max).value.connectionTimeout shouldBe max

    PostgresCheckpointerConfig.of(connectionTimeout = 250.millis).value.connectionTimeout shouldBe 250.millis
    PostgresCheckpointerConfig.of(connectionTimeout = 249.millis).left.value.message should
      include("connectionTimeout must be at least 250 milliseconds")

    PostgresCheckpointerConfig.of(maxPoolSize = 1).value.maxPoolSize shouldBe 1
    val most = PostgresCheckpointerConfig.MaxPoolSize
    PostgresCheckpointerConfig.of(maxPoolSize = most).value.maxPoolSize shouldBe most
    PostgresCheckpointerConfig.of(maxPoolSize = most + 1).left.value.message should
      include(s"maxPoolSize must be at most $most, was ${most + 1}")
    an[IllegalArgumentException] should be thrownBy c.withMaxPoolSize(most + 1)
  }

  // ---- the schema ----

  "The migration plan" should "apply each missing step in turn, nothing at the current version, and refuse a newer one" in {
    PostgresSchema.plan("s", 0, PostgresSchema.Current, PostgresSchema.steps).value shouldBe
      (0 until PostgresSchema.Current).toVector
    PostgresSchema.plan("s", PostgresSchema.Current, PostgresSchema.Current, PostgresSchema.steps).value shouldBe empty
    PostgresSchema.plan("s", 3, 2, PostgresSchema.steps).left.value shouldBe
      GraphError.UnsupportedStoreSchema("PostgreSQL schema \"s\"", 3, 2)
    GraphError.UnsupportedStoreSchema("PostgreSQL schema \"s\"", 3, 2).message should
      (include("version 3").and(include("2 this build supports")))
    val missing = PostgresSchema.plan("s", 0, PostgresSchema.Current + 1, PostgresSchema.steps).left.value
    missing shouldBe a[ProcessingError]
    missing.message should include(
      s"from checkpoint schema version ${PostgresSchema.Current} to ${PostgresSchema.Current + 1}"
    )
  }

  it should "name every table and sequence inside the configured schema, quoted" in {
    val t = PostgresSchema.Tables("agents")
    Vector(
      t.version,
      t.tokens,
      t.childOrder,
      t.threads,
      t.history,
      t.pendingWrites,
      t.events,
      t.effects,
      t.queueEntryIds,
      t.queueLeaseTokens,
      t.queueEntries,
      t.queueAttempts
    ).foreach(_ should startWith("\"agents\".checkpoint_"))
    // the run queue's tables (version 4) are in the schema too
    PostgresSchema.steps(3)(t).filter(s => s.startsWith("CREATE") && !s.startsWith("CREATE FUNCTION pg_temp")).foreach {
      statement => withClue(statement)(statement should include("\"agents\".checkpoint_"))
    }
    val ddl = PostgresSchema.steps(0)(t)
    ddl.filter(_.startsWith("CREATE TABLE")) should have size 5
    ddl.filter(_.startsWith("CREATE SEQUENCE")) should have size 2
    ddl.foreach(statement => statement should include("\"agents\"."))
    // retention reads the database's commit time, never a producer's timestamp
    ddl.mkString should include("committed_at")
    (ddl.mkString should not).include("created_at")
    PostgresSchema.lockName("agents") shouldBe "llm4s.agent.checkpoint:agents"
    PostgresSchema.description("agents") shouldBe "PostgreSQL schema \"agents\""
  }

  it should "keep the schedules (version 14, #2446) in the schema, their ids ordered byte by byte" in {
    val t = PostgresSchema.Tables("agents")
    Vector(t.schedules, t.scheduleFirings, t.scheduleTombstones).foreach(_ should startWith("\"agents\".checkpoint_"))
    PostgresSchema.plan("s", 13, 14, PostgresSchema.steps).value shouldBe Vector(13)
    val ddl = PostgresSchema.steps(13)(t)
    ddl.filter(_.startsWith("CREATE TABLE")) should have size 3
    ddl.foreach(statement => withClue(statement)(statement should include("\"agents\".checkpoint_schedule")))
    // ids compare as bytes whatever the database's collation: the order ScheduleStore.schedules pages in
    ddl.filter(_.startsWith("CREATE TABLE")).foreach { table =>
      withClue(table)((table should include).regex("""schedule_id\s+text COLLATE "C" NOT NULL"""))
      // the tenant half of every key too: `due` orders by it
      withClue(table)((table should include).regex("""key_scope\s+text COLLATE "C" NOT NULL"""))
    }
    // the store's times are the database's
    (ddl.mkString should not).include("_nanos")
  }

  "Every statement the store runs" should "reach only tables of its own schema" in {
    val t          = PostgresSchema.Tables("agents")
    val statements = sqlStatements(t)
    statements.size should be > 30
    // the schedule store's statements are among them (#2446): none of its SQL is built outside `Sql`
    statements.count(_.contains("\"agents\".checkpoint_schedule")) should be >= 20
    // `FOR UPDATE SKIP LOCKED` / `FOR UPDATE OF e` is a row lock, not a table; a set-returning function in FROM (the
    // run-id lookup's `unnest` of its parameter) reads no table, nor does a lateral join: its subquery names its own
    val tableRef = """(?i)\b(?:FROM|INTO|UPDATE|JOIN)\s+(?!SET\b|SKIP\b|OF\b)(?!unnest\()(?!LATERAL\b)([^\s(]+)""".r
    statements.foreach { sql =>
      tableRef.findAllMatchIn(sql).map(_.group(1)).foreach { name =>
        withClue(sql)(name should startWith("\"agents\".checkpoint_"))
      }
    }
    // sequences are read through their qualified names too
    Sql.nextToken(t) shouldBe "SELECT nextval('\"agents\".checkpoint_fencing_tokens')"
    Sql.nextChildOrder(t) shouldBe "SELECT nextval('\"agents\".checkpoint_child_order')"
    Sql.lockedRow(t) should endWith("FOR UPDATE")
    (Sql.row(t) should not).include("FOR UPDATE")
  }

  "The registry's statements" should "reach only the schema's threads, keyed by tenant, with a bound page" in {
    val t      = PostgresSchema.Tables("agents")
    val now    = java.time.Instant.parse("2026-10-21T12:00:00Z")
    val tenant = Some(TenantId("acme"))
    val statements = ThreadStatus.values.toVector.map(s =>
      PostgresCheckpointer.threadsStatement(t, ThreadQuery(tenant, status = Some(s)).withLimit(7), now)
    ) :+ PostgresCheckpointer.incompleteStatement(t, None, None, 7, now)
    val tableRef = """(?i)\b(?:FROM|INTO|UPDATE|JOIN)\s+(?!SET\b)([^\s(]+)""".r
    statements.foreach { (sql, params) =>
      tableRef.findAllMatchIn(sql).map(_.group(1)).toVector.distinct shouldBe Vector("\"agents\".checkpoint_threads")
      sql should include("tenant_key = ?")
      sql should include(Sql.Registered)
      sql.count(_ == '?') shouldBe params.size
      // one row more than the page, to tell whether another follows
      params.last shouldBe 8
    }
    // no tenant is NULL in the indexes, and no tenant's key is another's
    PostgresCheckpointer.tenantKey(None) shouldBe ""
    PostgresCheckpointer.tenantKey(Some(TenantId(""))) shouldBe "="
    PostgresCheckpointer.tenantKey(tenant) shouldBe "=acme"
  }

  /** Every `Sql` statement built for `t`, by reflection, so a new one is checked without listing it here. */
  private def sqlStatements(t: PostgresSchema.Tables): Vector[String] =
    Sql.getClass.getDeclaredMethods.toVector
      .filter(m =>
        m.getReturnType == classOf[String] && m.getParameterTypes.toVector == Vector(classOf[PostgresSchema.Tables])
      )
      .map(_.invoke(Sql, t).asInstanceOf[String])

  // ---- bounds ----

  "The bounds" should "be set on the server for the transaction only, and on the driver past them" in {
    PostgresCheckpointer.settings(1500.millis) shouldBe
      "SET LOCAL statement_timeout = 1500; SET LOCAL lock_timeout = 1500; SET LOCAL idle_in_transaction_session_timeout = 1500"
    // rounded up, never to 0, which the server reads as no timeout
    PostgresCheckpointer.settings(1.micro) should include("statement_timeout = 1;")
    PostgresCheckpointer.socketTimeoutSeconds(5.seconds) shouldBe 11L
    PostgresCheckpointer.socketTimeoutSeconds(100.millis) shouldBe 1L
  }

  it should "bound the open's migration by migrationTimeout, not the call timeout, the driver's wait included (#3089)" in {
    val s      = ScriptedPostgres(java.time.OffsetDateTime.now(), PartialFunction.empty)
    val config = PostgresCheckpointerConfig(callTimeout = 2.seconds, migrationTimeout = 20.minutes)
    val opened = s.opening(config)
    // the open's transaction: the schema's advisory lock is waited for, and every step runs, under the migration bound
    opened.head shouldBe PostgresCheckpointer.settings(20.minutes)
    opened should not contain PostgresCheckpointer.settings(2.seconds)
    // the connection waits on the network as long as the bound, and is given back as it came
    s.networkTimeouts.asScala.toVector shouldBe Vector(40.minutes.toMillis.toInt, 0)
    PostgresCheckpointerConfig.default.migrationTimeout shouldBe 10.minutes
    PostgresCheckpointerConfig.of(migrationTimeout = Duration.Zero).isLeft shouldBe true
  }

  it should "name a timeout the server enforced as one" in {
    def failed(state: String) = new SQLException("boom", state)
    PostgresCheckpointer.describe(failed("57014")) should include("call timeout on the server")
    PostgresCheckpointer.describe(failed("55P03")) should include("lock another connection holds")
    PostgresCheckpointer.describe(failed("25P03")) should include("idle past its call timeout")
    PostgresCheckpointer.describe(new RuntimeException("wrapped", failed("57014"))) should include("call timeout")
    PostgresCheckpointer.describe(failed("23505")) shouldBe "boom"
    PostgresCheckpointer.describe(new RuntimeException()) shouldBe "java.lang.RuntimeException"
    PostgresCheckpointer.timedOut(2.seconds) should include("2 seconds")
  }

  it should "describe a failed batch with the server's error, without the events it was writing (#4367)" in {
    val batch = new java.sql.BatchUpdateException(
      "Batch entry 0 INSERT INTO events VALUES (('thread'), ('{\"text\":\"EVENTSECRET\"}')) was aborted: ERROR: canceling",
      "57014",
      Array.empty[Int]
    )
    batch.setNextException(new SQLException("ERROR: canceling statement due to statement timeout", "57014"))

    PostgresCheckpointer.describe(batch) shouldBe
      "the call reached its call timeout on the server: ERROR: canceling statement due to statement timeout"
  }

  // ---- connections ----

  "Opening a store" should "be StoreUnavailable when no connection can be had, and close a pool it owns" in {
    val pool    = FakePool(_ => throw new SQLException("connection refused", "08001"))
    val refused = PostgresCheckpointer.create(pool, ownsDataSource = true).left.value
    // the database could not be reached: retry later (#3264)
    refused shouldBe a[org.llm4s.agent.graph.GraphError.StoreUnavailable]
    refused.isRetryable shouldBe true
    refused.message should (include("connection refused").and(include("\"llm4s\"")))
    pool.closed shouldBe true
    val shared = FakePool(_ => throw new SQLException("connection refused", "08001"))
    PostgresCheckpointer.create(shared, ownsDataSource = false).isLeft shouldBe true
    shared.closed shouldBe false
  }

  // #3262: a write whose commit was in flight when it failed may have landed - its outcome is unknown - while a read
  // that fails the same way changed nothing, and is retryable
  "A write that fails while its commit is in flight" should "be CommitOutcomeUnknown; a read, StoreUnavailable" in {
    val script = ScriptedPostgres(java.time.OffsetDateTime.now(), PartialFunction.empty)
    val store  = script.store()
    script.failCommits = true
    val written = store.release(ThreadId("t"), FencingToken(1)).left.value
    written shouldBe a[org.llm4s.agent.graph.GraphError.CommitOutcomeUnknown]
    written.isRetryable shouldBe false
    written.message should include("connection reset")
    val read = store.latest(ThreadId("t")).left.value
    read shouldBe a[org.llm4s.agent.graph.GraphError.StoreUnavailable]
    read.isRetryable shouldBe true
    store.close()
    store.latest(ThreadId("t")).left.value shouldBe a[org.llm4s.agent.graph.GraphError.StoreClosed]
  }

  // Codex on #3264: a call an interrupt ended is the caller's cancel, whatever the broken socket's error looks like
  "A read an interrupt ends mid-query" should "be CancelledError with the flag set, never a retryable store error" in {
    val script = ScriptedPostgres(java.time.OffsetDateTime.now(), PartialFunction.empty)
    val store  = script.store()
    script.interruptOn = Some("SELECT")
    val outcome = new java.util.concurrent.LinkedBlockingQueue[(Either[org.llm4s.error.LLMError, ?], Boolean)]()
    Thread.ofVirtual().start { () =>
      val r = store.latest(ThreadId("t"))
      outcome.add(r -> Thread.currentThread().isInterrupted): Unit
    }
    val (read, flagged) = outcome.poll(10, java.util.concurrent.TimeUnit.SECONDS)
    read.left.value shouldBe a[org.llm4s.error.CancelledError]
    flagged shouldBe true
    store.close()
  }

  it should "roll back, and discard rather than pool, a connection whose call threw" in {
    val calls = new CopyOnWriteArrayList[String]()
    val pool  = FakePool(_ => FakeConnection(calls, failOn = "pg_advisory_xact_lock"))
    val error = PostgresCheckpointer.create(pool, ownsDataSource = true).left.value
    error.message should include("lock failed")
    val made = calls.asScala.toVector
    made should contain("setAutoCommit(false)")
    made should contain("rollback")
    made should not contain "commit"
    // a call that threw leaves its connection out of the pool: aborted and closed, never handed back as it was
    made should contain("abort")
    made.last shouldBe "close"
  }

  it should "discard, not leave checked out, a connection whose reset fails after a call that went well" in {
    val calls = new CopyOnWriteArrayList[String]()
    val pool  = FakePool(_ => FakeConnection(calls, failOn = "<nothing>", failReset = true))
    // the schema reads as current, so the open's one call commits and succeeds
    val store = PostgresCheckpointer.create(pool, ownsDataSource = false).value
    val made  = calls.asScala.toVector
    made should contain("commit")
    made should contain("setAutoCommit(true)")
    made should contain("abort")
    made.last shouldBe "close"
    store.close()
  }

  "The watchdog" should "abort a call's connection once its timeout passes, and leave nothing queued once disarmed" in {
    val calls  = new CopyOnWriteArrayList[String]()
    val before = PostgresCheckpointer.Watch.queued
    val watches =
      Vector.fill(100)(PostgresCheckpointer.Watch.arm(FakeConnection(calls, failOn = "<nothing>"), 1.hour))
    PostgresCheckpointer.Watch.queued should be >= before + 100
    watches.foreach(_.disarm() shouldBe true)
    PostgresCheckpointer.Watch.queued shouldBe before
    calls.asScala should not contain "abort"
    val late     = PostgresCheckpointer.Watch.arm(FakeConnection(calls, failOn = "<nothing>"), 10.millis)
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while (!calls.contains("abort") && System.nanoTime() < deadline) Thread.sleep(5)
    calls.asScala should contain("abort")
    late.disarm() shouldBe false
  }

  "An unreachable database" should "fail a store's own pool fast, as a ProcessingError" in {
    val unreachable = PostgresCheckpointer.open(
      "jdbc:postgresql://127.0.0.1:1/none",
      "nobody",
      Secret("nothing"),
      PostgresCheckpointerConfig(connectionTimeout = 300.millis, maxPoolSize = 1)
    )
    unreachable.left.value shouldBe a[ProcessingError]
  }

  // ---- change notification ----

  "The listening connection" should "be opened outside a HikariCP pool with the store's bounds and its own name" in {
    val hikari = new HikariDataSource()
    hikari.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/none")
    hikari.setUsername("agent")
    hikari.setPassword("secret")
    hikari.addDataSourceProperty("sslmode", "require")
    hikari.addDataSourceProperty("ApplicationName", "the-pool")
    val config     = PostgresCheckpointerConfig(callTimeout = 5.seconds, connectionTimeout = 1500.millis)
    val properties = PostgresCheckpointer.listenerProperties(hikari, config)
    properties.getProperty("sslmode") shouldBe "require"
    (properties.getProperty("user"), properties.getProperty("password")) shouldBe ("agent", "secret")
    // whole seconds, rounded up, never 0
    properties.getProperty("connectTimeout") shouldBe "2"
    properties.getProperty("loginTimeout") shouldBe "2"
    PostgresCheckpointer
      .listenerProperties(hikari, config.withConnectionTimeout(300.millis))
      .getProperty("connectTimeout") shouldBe "1"
    properties.getProperty("socketTimeout") shouldBe "11"
    properties.getProperty("tcpKeepAlive") shouldBe "true"
    properties.getProperty("ApplicationName") shouldBe PostgresCheckpointer.ListenerApplicationName
    // the pool is never asked: the connection goes straight to the URL, here refused
    an[SQLException] should be thrownBy PostgresCheckpointer.listenerConnection(hikari, config)()
    hikari.isClosed shouldBe false
    hikari.close()
  }

  it should "come from the pool when the pool does not say how to connect" in {
    val calls = new CopyOnWriteArrayList[String]()
    val conn  = FakeConnection(calls, failOn = "<nothing>")
    PostgresCheckpointer.listenerConnection(FakePool(_ => conn), PostgresCheckpointerConfig.default)() shouldBe conn
  }

  "awaitEventsAfter" should "return a failed read at once rather than wait out its timeout" in {
    val calls = new CopyOnWriteArrayList[String]()
    val store = PostgresCheckpointer.create(FakePool(_ => FakeConnection(calls, failOn = "<nothing>")), false).value
    val start = System.nanoTime()
    // the fake answers no row read, so the read fails
    store.awaitEventsAfter(ThreadId("t"), 0L, 10, 1.hour).left.value shouldBe a[ProcessingError]
    (System.nanoTime() - start).nanos should be < 10.seconds
    store.close()
  }

  it should "on a closed store, be refused without opening a listening connection" in {
    val calls = new CopyOnWriteArrayList[String]()
    val store = PostgresCheckpointer.create(FakePool(_ => FakeConnection(calls, failOn = "<nothing>")), false).value
    store.close()
    store.awaitEventsAfter(ThreadId("t"), 0L, 10, 1.hour).left.value.message should include("closed")
    Thread.sleep(100)
    store.listenerConnections shouldBe 0
    store.listening shouldBe false
  }

  // ---- fakes ----

  /** A `DataSource` whose connections come from `connect`; it records whether it was closed. */
  final private case class FakePool(connect: Unit => Connection) extends DataSource with AutoCloseable {
    @volatile var closed                                          = false
    def close(): Unit                                             = closed = true
    def getConnection: Connection                                 = connect(())
    def getConnection(user: String, password: String): Connection = connect(())
    def getLogWriter: PrintWriter                                 = null
    def setLogWriter(out: PrintWriter): Unit                      = ()
    def setLoginTimeout(seconds: Int): Unit                       = ()
    def getLoginTimeout: Int                                      = 0
    def getParentLogger: Logger                                   = Logger.getGlobal
    def unwrap[T](iface: Class[T]): T                             = throw new SQLException("not a wrapper")
    def isWrapperFor(iface: Class[?]): Boolean                    = false
  }

  /** A connection that records the calls made on it and fails any statement whose SQL contains `failOn`. */
  private def FakeConnection(
    calls: CopyOnWriteArrayList[String],
    failOn: String,
    failReset: Boolean = false
  ): Connection = {
    val handler: InvocationHandler = (_: Any, method: Method, args: Array[AnyRef]) =>
      method.getName match {
        case "setAutoCommit" =>
          calls.add(s"setAutoCommit(${args(0)})")
          if (failReset && args(0) == java.lang.Boolean.TRUE) throw new SQLException("connection reset", "08006")
          null
        case "rollback" => calls.add("rollback"); null
        case "commit"   => calls.add("commit"); null
        case "abort"    => calls.add("abort"); null
        case "close"    => calls.add("close"); null
        case "createStatement" =>
          calls.add("createStatement")
          statement(calls, failOn, "")
        case "prepareStatement" =>
          val sql = args(0).toString
          calls.add(s"prepare: $sql")
          if (sql.contains(failOn)) throw new SQLException("lock failed", "XX000")
          statement(calls, failOn, sql)
        case "isClosed" => java.lang.Boolean.FALSE
        case other      => throw new UnsupportedOperationException(other)
      }
    Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[Connection]), handler).asInstanceOf[Connection]
  }

  private def statement(
    calls: CopyOnWriteArrayList[String],
    failOn: String,
    sql: String
  ): java.sql.PreparedStatement = {
    val handler: InvocationHandler = (_: Any, method: Method, args: Array[AnyRef]) =>
      method.getName match {
        case "execute" =>
          calls.add(s"execute: ${Option(args).map(_.head).getOrElse(sql)}")
          java.lang.Boolean.FALSE
        case "executeQuery" => oneRow()
        case "setString"    => null
        case "close"        => null
        case other          => throw new SQLException(s"$other is not faked ($failOn)")
      }
    Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[java.sql.PreparedStatement]), handler)
      .asInstanceOf[java.sql.PreparedStatement]
  }

  /** One row whose every column reads as `true` and as the current schema version: a schema already migrated. */
  private def oneRow(): java.sql.ResultSet = {
    var left = 1
    val handler: InvocationHandler = (_: Any, method: Method, _: Array[AnyRef]) =>
      method.getName match {
        case "next" =>
          left -= 1
          java.lang.Boolean.valueOf(left >= 0)
        case "getBoolean" => java.lang.Boolean.TRUE
        case "getInt"     => Integer.valueOf(PostgresSchema.Current)
        case "close"      => null
        case other        => throw new SQLException(s"$other is not faked")
      }
    Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[java.sql.ResultSet]), handler)
      .asInstanceOf[java.sql.ResultSet]
  }

  it should "keep a registered credential out of the description of a failure (#1932)" in KnownSecrets.isolated {
    Secret("pg-checkpoint-password-0001")
    val described = PostgresCheckpointer.describe(
      new SQLException("FATAL: password authentication failed: pg-checkpoint-password-0001", "28P01")
    )
    described should include("password authentication failed")
    (described should not).include("pg-checkpoint-password-0001")
  }
}
