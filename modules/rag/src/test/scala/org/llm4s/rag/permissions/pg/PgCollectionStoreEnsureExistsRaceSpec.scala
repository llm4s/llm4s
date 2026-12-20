package org.llm4s.rag.permissions.pg

import org.llm4s.error.ValidationError
import org.llm4s.rag.permissions.{ CollectionConfig, CollectionPath, PrincipalId }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.sql.{ Connection, PreparedStatement, ResultSet, SQLException }
import scala.collection.mutable

/**
 * #4169: `PgCollectionStore.ensureExists` checks `queryableBy` and `isLeaf` of a collection a concurrent caller created
 * between its first `get` and its `create`, as it does for one that was there from the start. Runs against stubbed JDBC
 * objects, so no PostgreSQL is needed.
 */
class PgCollectionStoreEnsureExistsRaceSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val path   = CollectionPath.create("secrets").toOption.get
  private val nested = CollectionPath.create("parent/secrets").toOption.get
  private val p42    = PrincipalId.stored(42)

  /** A row of `llm4s_collections` as the stub returns it. */
  private case class Row(path: String, queryableBy: Array[Integer], isLeaf: Boolean)

  private val publicLeaf       = Row("secrets", Array.empty, isLeaf = true)
  private val restrictedLeaf   = Row("secrets", Array[Integer](42), isLeaf = true)
  private val publicParent     = Row("secrets", Array.empty, isLeaf = false)
  private val nestedPublic     = Row("parent/secrets", Array.empty, isLeaf = true)
  private val nestedRestricted = Row("parent/secrets", Array[Integer](42), isLeaf = true)
  private val parentRow        = Row("parent", Array.empty, isLeaf = false)

  private def stub[A](iface: Class[A])(handler: PartialFunction[(String, Array[AnyRef]), AnyRef]): A =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array[Class[_]](iface),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            val a = Option(args).getOrElse(Array.empty[AnyRef])
            handler.applyOrElse(
              (method.getName, a),
              (call: (String, Array[AnyRef])) =>
                call._1 match {
                  case "close"    => null
                  case "toString" => "stub " + iface.getSimpleName
                  case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
                  case "equals"   => java.lang.Boolean.valueOf(proxy eq a(0))
                  case _          => null
                }
            )
          }
        }
      )
      .asInstanceOf[A]

  private def resultSet(row: Option[Row]): ResultSet = {
    var served = false
    stub(classOf[ResultSet]) {
      case ("next", _) =>
        val onRow = row.isDefined && !served
        served = true
        java.lang.Boolean.valueOf(onRow)
      case ("getInt", _)     => Integer.valueOf(1)
      case ("getString", a)  => if (a(0) == "path") row.map(_.path).orNull else null
      case ("getBoolean", _) => java.lang.Boolean.valueOf(row.get.isLeaf)
      case ("getArray", _) =>
        val values = row.get.queryableBy
        stub(classOf[java.sql.Array]) { case ("getArray", _) => values }
    }
  }

  /**
   * A store over a stubbed database. `rows` says, per path, what each `get` of that path finds, in order; once a path's
   * list runs out, its last answer repeats. Every `INSERT` fails with a unique violation (SQLState 23505), as when a
   * concurrent caller inserted the path first, unless `insertWins`. `statements` records the SQL run.
   */
  private def store(
    rows: Map[String, Seq[Option[Row]]],
    statements: mutable.Buffer[String],
    insertWins: Boolean = false
  ): PgCollectionStore = {
    val answers = mutable.Map.from(rows.view.mapValues(mutable.Queue.from(_)))
    def connection(): Connection = stub(classOf[Connection]) {
      case ("getAutoCommit", _) => java.lang.Boolean.TRUE
      case ("prepareStatement", a) =>
        val sql = a(0).asInstanceOf[String]
        statements += sql.trim.linesIterator.next().trim
        var queried: Option[String] = None
        var inserted: Option[Row]   = None
        stub(classOf[PreparedStatement]) {
          case ("setString", a) if a(0) == Integer.valueOf(1) && sql.trim.startsWith("SELECT") =>
            queried = Some(a(1).asInstanceOf[String])
            null
          case ("setString", a) if a(0) == Integer.valueOf(1) && sql.contains("INSERT") =>
            inserted = Some(Row(a(1).asInstanceOf[String], Array.empty, isLeaf = true))
            null
          case ("executeQuery", _) if sql.contains("INSERT") =>
            if (insertWins) resultSet(inserted) else throw new SQLException("duplicate key", "23505")
          case ("executeQuery", _) =>
            val queue = answers.getOrElse(queried.get, mutable.Queue.empty[Option[Row]])
            val row   = if (queue.size > 1) queue.dequeue() else queue.headOption.flatten
            resultSet(row)
        }
    }
    new PgCollectionStore(() => connection())
  }

  /** First `get` finds nothing, the `INSERT` loses the race, and the next `get` finds `raced`. */
  private def lostRace(raced: Row, statements: mutable.Buffer[String]): PgCollectionStore =
    store(Map(raced.path -> Seq(None, Some(raced))), statements)

  "ensureExists" should "refuse a collection a concurrent caller created with different queryableBy (#4169)" in {
    val statements = mutable.Buffer.empty[String]
    val refused    = lostRace(publicLeaf, statements).ensureExists(CollectionConfig.restrictedLeaf(path, Set(p42)))
    statements.exists(_.startsWith("INSERT")) shouldBe true
    refused.left.value shouldBe a[ValidationError]
    refused.left.value.message should include("exists with different settings")
  }

  it should "refuse a collection a concurrent caller created with a different isLeaf (#4169)" in {
    val refused = lostRace(publicParent, mutable.Buffer.empty).ensureExists(CollectionConfig.publicLeaf(path))
    refused.left.value shouldBe a[ValidationError]
    refused.left.value.message should include("exists with different settings")
  }

  it should "return a collection a concurrent caller created with the same settings (#4169)" in {
    val found = lostRace(restrictedLeaf, mutable.Buffer.empty)
      .ensureExists(CollectionConfig.restrictedLeaf(path, Set(p42)))
      .value
    found.path shouldBe path
    found.queryableBy shouldBe Set(p42)
    found.isLeaf shouldBe true
  }

  it should "refuse a nested collection a concurrent caller created with different settings (#4169)" in {
    val statements = mutable.Buffer.empty[String]
    val s = store(Map("parent/secrets" -> Seq(None, Some(nestedPublic)), "parent" -> Seq(Some(parentRow))), statements)
    val refused = s.ensureExists(CollectionConfig.restrictedLeaf(nested, Set(p42)))
    statements.exists(_.contains("FOR UPDATE")) shouldBe true
    refused.left.value shouldBe a[ValidationError]
    refused.left.value.message should include("parent/secrets exists with different settings")
  }

  it should "return a nested collection a concurrent caller created with the same settings (#4169)" in {
    val s = store(
      Map("parent/secrets" -> Seq(None, Some(nestedRestricted)), "parent" -> Seq(Some(parentRow))),
      mutable.Buffer.empty
    )
    val found = s.ensureExists(CollectionConfig.restrictedLeaf(nested, Set(p42))).value
    found.path shouldBe nested
    found.queryableBy shouldBe Set(p42)
  }

  it should "return a nested collection it creates itself under an existing parent (#4169)" in {
    val s = store(Map("parent/secrets" -> Seq(None), "parent" -> Seq(Some(parentRow))), mutable.Buffer.empty, true)
    s.ensureExists(CollectionConfig.publicLeaf(nested)).value.path.value shouldBe "parent/secrets"
  }

  it should "return a collection that already exists with the same settings, without inserting (#4169)" in {
    val statements = mutable.Buffer.empty[String]
    val s          = store(Map("secrets" -> Seq(Some(restrictedLeaf))), statements)
    val found      = s.ensureExists(CollectionConfig.restrictedLeaf(path, Set(p42))).value
    found.queryableBy shouldBe Set(p42)
    statements.exists(_.startsWith("INSERT")) shouldBe false
  }

  it should "refuse a collection that already exists with different settings (#4169)" in {
    val statements = mutable.Buffer.empty[String]
    val s          = store(Map("secrets" -> Seq(Some(publicLeaf))), statements)
    val refused    = s.ensureExists(CollectionConfig.restrictedLeaf(path, Set(p42)))
    refused.left.value shouldBe a[ValidationError]
    refused.left.value.message should include("exists with different settings")
    statements.exists(_.startsWith("INSERT")) shouldBe false
  }

}
