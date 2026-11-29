package org.llm4s.agent.memory

import com.zaxxer.hikari.HikariDataSource
import org.llm4s.security.{ KnownSecrets, Secret }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.sql.{ Connection, PreparedStatement, ResultSet, Statement, Timestamp }
import java.time.Instant
import scala.collection.mutable

/**
 * `PostgresMemoryStore`'s `TransactionalMemoryStore` methods (design §4.31) without a database: a fake JDBC connection
 * that understands exactly the statements those methods issue, with rollback. The same contract against a real
 * Postgres is `PostgresTransactionalMemoryStoreSpec` (`modules/it`, `@Docker`).
 */
class PostgresTransactionalUnitSpec extends AnyFlatSpec with Matchers with EitherValues {

  /** One stored row: what the eviction query reads back. */
  final private case class Row(id: String, content: String, metadata: String, at: Instant, importance: Option[Double])

  /** The fake database's state; snapshotted when a transaction begins, restored by a rollback. */
  final private case class State(
    memories: Map[String, Row] = Map.empty,
    applied: Map[String, String] = Map.empty,
    fences: Map[String, Long] = Map.empty
  )

  final private class FakePostgres(table: String) {
    var state: State            = State()
    private var snapshot: State = state
    val statements              = mutable.ArrayBuffer.empty[String]
    val locks                   = mutable.ArrayBuffer.empty[String]
    def proxy[A](cls: Class[A])(f: (String, Array[AnyRef]) => AnyRef): A =
      Proxy
        .newProxyInstance(
          getClass.getClassLoader,
          Array(cls),
          new InvocationHandler {
            def invoke(p: Any, m: Method, args: Array[AnyRef]): AnyRef = f(m.getName, args)
          }
        )
        .asInstanceOf[A]

    private def rows(values: Seq[Seq[Any]]): ResultSet = {
      var at       = -1
      var lastNull = false
      def cell(args: Array[AnyRef]): Any = {
        val v = values(at)(args(0).asInstanceOf[Integer] - 1)
        lastNull = v == null
        v
      }
      proxy(classOf[ResultSet]) {
        case ("next", _)         => at += 1; java.lang.Boolean.valueOf(at < values.size)
        case ("getString", a)    => cell(a).asInstanceOf[String]
        case ("getLong", a)      => java.lang.Long.valueOf(cell(a).asInstanceOf[Long])
        case ("getInt", a)       => Integer.valueOf(cell(a).asInstanceOf[Int])
        case ("getDouble", a)    => java.lang.Double.valueOf(Option(cell(a)).fold(0.0)(_.asInstanceOf[Double]))
        case ("getTimestamp", a) => Timestamp.from(cell(a).asInstanceOf[Instant])
        case ("wasNull", _)      => java.lang.Boolean.valueOf(lastNull)
        case ("close", _)        => null
        case (other, _)          => throw new UnsupportedOperationException(other)
      }
    }

    private def query(sql: String, params: mutable.Map[Int, Any]): ResultSet = {
      statements += sql
      val s = state
      if (sql.startsWith("SELECT pg_advisory_xact_lock")) { locks += params(1).toString; rows(Seq(Seq(true))) }
      else if (sql == s"SELECT token FROM ${table}_fences WHERE scope = ? AND tenant = ?")
        rows(s.fences.get(params(1).toString).map(Seq(_)).toSeq)
      else if (sql == s"SELECT outcome FROM ${table}_applied WHERE key = ? AND tenant = ?")
        rows(s.applied.get(params(1).toString).map(Seq(_)).toSeq)
      else if (sql == s"SELECT 1 FROM ${table}_applied WHERE key = ? AND tenant = ?")
        rows(s.applied.get(params(1).toString).map(_ => Seq(1)).toSeq)
      else if (sql == s"SELECT COUNT(*) FROM ${table}_applied WHERE tenant = ?") rows(Seq(Seq(s.applied.size)))
      else if (sql == s"SELECT 1 FROM $table WHERE id = ? AND tenant = ?")
        rows(s.memories.get(params(1).toString).map(_ => Seq(1)).toSeq)
      else if (sql.startsWith("WITH ranked AS (SELECT id, version")) {
        // the ranked delete (#3328): the size the SQL computes, and the owner it filters by, if any (#3040)
        val withOwner = params.size == 6
        val owner     = Option.when(withOwner)(params(2).toString -> params(3).toString)
        val first     = if (withOwner) 4 else 2
        val bounds = MemoryBounds(params(first).asInstanceOf[Long].toInt, params(first + 1).asInstanceOf[Long])
          .withOwner(owner.map { case (k, v) => MemoryBounds.Owner(k, v) })
        val counted = s.memories.values.toSeq.flatMap { r =>
          val metadata = PostgresMemoryStore.jsonToMetadata(r.metadata)
          Option.when(bounds.counts(metadata))(
            MemoryBounds.Entry(MemoryId(r.id), r.importance, r.at, MemoryBounds.sizeOf(r.content, metadata))
          )
        }
        val evicted = bounds.overflow(counted).map(_.value)
        state = s.copy(memories = s.memories -- evicted)
        rows(Seq(Seq(evicted.size.toLong, evicted.size.toLong)))
      } else throw new UnsupportedOperationException(sql)
    }

    private def update(sql: String, params: mutable.Map[Int, Any]): Int = {
      statements += sql
      val s = state
      if (sql.startsWith(s"INSERT INTO ${table}_fences")) {
        state = s.copy(fences = s.fences + (params(1).toString -> params(2).asInstanceOf[Long])); 1
      } else if (sql.startsWith(s"INSERT INTO ${table}_applied")) {
        state = s.copy(applied = s.applied + (params(1).toString -> params(3).toString)); 1
      } else if (sql == s"DELETE FROM ${table}_applied WHERE key = ? AND tenant = ?") {
        state = s.copy(applied = s.applied - params(1).toString); 1
      } else if (sql == s"DELETE FROM $table WHERE id = ? AND tenant = ?") {
        val id = params(1).toString
        state = s.copy(memories = s.memories - id)
        if (s.memories.contains(id)) 1 else 0
      } else if (sql.trim.startsWith(s"INSERT INTO $table")) {
        val row = Row(
          params(1).toString,
          params(2).toString,
          params(4).toString,
          params(5).asInstanceOf[Timestamp].toInstant,
          params.get(6).map(_.asInstanceOf[Double])
        )
        state = s.copy(memories = s.memories + (row.id -> row)); 1
      } else throw new UnsupportedOperationException(sql)
    }

    private def prepared(sql: String): PreparedStatement = {
      val params  = mutable.Map.empty[Int, Any]
      val batched = mutable.ArrayBuffer.empty[mutable.Map[Int, Any]]
      proxy(classOf[PreparedStatement]) {
        case ("setString", a) => params(a(0).asInstanceOf[Integer]) = a(1); null
        case ("setLong", a)   => params(a(0).asInstanceOf[Integer]) = a(1).asInstanceOf[java.lang.Long].longValue; null
        case ("setDouble", a) =>
          params(a(0).asInstanceOf[Integer]) = a(1).asInstanceOf[java.lang.Double].doubleValue; null
        case ("setTimestamp", a)  => params(a(0).asInstanceOf[Integer]) = a(1); null
        case ("setNull", a)       => params.remove(a(0).asInstanceOf[Integer]); null
        case ("executeQuery", _)  => query(sql, params)
        case ("executeUpdate", _) => Integer.valueOf(update(sql, params))
        case ("addBatch", _)      => batched += params.clone(); null
        case ("executeBatch", _) =>
          val counts = batched.map(update(sql, _)).toArray
          batched.clear()
          counts
        case ("close", _) => null
        case (other, _)   => throw new UnsupportedOperationException(other)
      }
    }

    private def plain: Statement = proxy(classOf[Statement]) {
      case ("executeQuery", a) => query(a(0).toString, mutable.Map.empty)
      case ("close", _)        => null
      case (other, _)          => throw new UnsupportedOperationException(other)
    }

    val connection: Connection = proxy(classOf[Connection]) {
      case ("prepareStatement", a) => prepared(a(0).toString)
      case ("createStatement", _)  => plain
      case ("setAutoCommit", a) =>
        if (!a(0).asInstanceOf[java.lang.Boolean].booleanValue) snapshot = state
        null
      case ("commit", _)   => null
      case ("rollback", _) => state = snapshot; null
      case ("close", _)    => null
      case ("isClosed", _) => java.lang.Boolean.FALSE
      case (other, _)      => throw new UnsupportedOperationException(other)
    }
  }

  final private class FakeDataSource(db: FakePostgres) extends HikariDataSource {
    override def getConnection: Connection = db.connection
  }

  private def fresh(): (FakePostgres, PostgresMemoryStore) = {
    val db = new FakePostgres("mem")
    (db, new PostgresMemoryStore(new FakeDataSource(db), "mem", None))
  }

  private val k   = AppliedWriteKey("scope", "key")
  private val big = MemoryBounds()
  private def m(c: String, at: Long = 0L, importance: Option[Double] = None) =
    Memory(
      MemoryId(c),
      c,
      MemoryType.Conversation,
      timestamp = Instant.ofEpochSecond(1_700_000_000L + at),
      importance = importance
    )

  "PostgresMemoryStore.applyAtomically" should "write, record the outcome, and replay it without writing" in {
    val (db, store) = fresh()
    val (_, first)  = store.applyAtomically(k, 1, Seq(m("a")), Nil, big).value
    first shouldBe AppliedWrite(Vector(MemoryId("a")), Vector.empty, 0)
    db.state.memories.keySet shouldBe Set("a")
    val (_, again) = store.applyAtomically(k, 1, Seq(m("b")), Nil, big).value
    again shouldBe first
    db.state.memories.keySet shouldBe Set("a")
    // A peek at the applied record (to skip embedding a replay), then the locked transaction
    db.statements.take(2) shouldBe Seq(
      "SELECT 1 FROM mem_applied WHERE key = ? AND tenant = ?",
      "SELECT pg_advisory_xact_lock(hashtext(?))"
    )
  }

  it should "delete what is there, evict beyond the bounds, and not resurrect a deleted memory on replay" in {
    val (db, store) = fresh()
    store.applyAtomically(AppliedWriteKey("s", "seed"), 1, Seq(m("low", 1, Some(0.1)), m("x", 2)), Nil, big).value
    val (_, out) =
      store
        .applyAtomically(k, 1, Seq(m("y", 3), m("z", 4)), Seq(MemoryId("x")), MemoryBounds(2))
        .value
    out shouldBe AppliedWrite(Vector(MemoryId("y"), MemoryId("z")), Vector(MemoryId("x")), 1)
    db.state.memories.keySet shouldBe Set("y", "z")
    store.replace(Nil, Seq(MemoryId("y"))).value
    store.applyAtomically(k, 1, Seq(m("y", 3), m("z", 4)), Nil, big).value._2 shouldBe out
    db.state.memories.keySet shouldBe Set("z")
    // a replacement whose sources are partly gone writes nothing
    val late = AppliedWriteKey("s", "late")
    store.applyAtomically(late, 1, Seq(m("w")), Seq(MemoryId("z"), MemoryId("y")), big).value._2 shouldBe
      AppliedWrite(Vector.empty, Vector.empty, 0)
    db.state.memories.keySet shouldBe Set("z")
  }

  it should "refuse an older token for every operation, changing nothing" in {
    val (db, store) = fresh()
    store.applyAtomically(k, 5, Seq(m("a")), Nil, big).value
    val before = db.state
    store.applyAtomically(AppliedWriteKey("scope", "other"), 4, Seq(m("b")), Nil, big).isLeft shouldBe true
    store.appliedWrite(k, 4).isLeft shouldBe true
    store.forgetApplied(k, 4).isLeft shouldBe true
    db.state shouldBe before
  }

  it should "forget an applied key, and count what it holds" in {
    val (db, store) = fresh()
    store.applyAtomically(k, 1, Seq(m("a")), Nil, big).value
    store.appliedWriteCount.value shouldBe 1
    store.appliedWrite(k, 2).value._2.map(_.added) shouldBe Some(Vector(MemoryId("a")))
    store.forgetApplied(k, 2).value
    store.appliedWriteCount.value shouldBe 0
    store.appliedWrite(k, 2).value._2 shouldBe None
    db.state.fences shouldBe Map("scope" -> 2L)
  }

  "PostgresMemoryStore's advisory lock" should "be keyed as PostgreSQL folds the table name, so one table has one lock" in {
    val db    = new FakePostgres("Mem")
    val store = new PostgresMemoryStore(new FakeDataSource(db), "Mem", None)
    store.appliedWrite(k, 1).value
    db.locks.toVector shouldBe Vector("mem/") // and one per tenant: the table, then the tenant ('' for none)
  }

  "PostgresMemoryStore.Config" should "accept a table name of up to 63 characters, PostgreSQL's limit (#3382)" in {
    (PostgresMemoryStore.Config(tableName = "t" * 63).tableName should have).length(63)
    an[IllegalArgumentException] should be thrownBy PostgresMemoryStore.Config(tableName = "t" * 64)
    // every name derived from it is fitted: `<table>_applied` keeps its suffix and fits
    val store = new PostgresMemoryStore(new FakeDataSource(new FakePostgres("t" * 63)), "t" * 63, None)
    store.close()
    org.llm4s.vectorstore.PgIdentifiers
      .derived("", "t" * 63, "_applied") should (endWith("_applied").and(have).length(63))
    // a name that fitted before is unchanged
    org.llm4s.vectorstore.PgIdentifiers.derived("", "t" * 55, "_applied") shouldBe ("t" * 55) + "_applied"
  }

  it should "hold the password as a Secret that its toString masks" in KnownSecrets.isolated {
    val config = PostgresMemoryStore.Config(password = Secret("pg-store-password-1"))
    config.password.reveal shouldBe "pg-store-password-1"
    (config.toString should not).include("pg-store-password-1")
  }

  "PostgresMemoryStore.applyAtomically" should "fail, writing nothing, when the connection fails" in {
    val (db, _) = fresh()
    val failing: Connection = db.proxy(classOf[Connection]) {
      case ("prepareStatement" | "createStatement", _) => throw new java.sql.SQLException("connection lost")
      case _                                           => null
    }
    val store = new PostgresMemoryStore(
      new HikariDataSource { override def getConnection: Connection = failing },
      "mem",
      None
    )
    store.applyAtomically(k, 1, Seq(m("a")), Nil, big).isLeft shouldBe true
    store.replace(Seq(m("a")), Nil).isLeft shouldBe true
    store.appliedWriteCount.isLeft shouldBe true
    db.state shouldBe State()
  }
}
