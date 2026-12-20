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

  private val path = CollectionPath.create("secrets").toOption.get

  /** A row of `llm4s_collections` as the stub returns it. */
  private case class Row(queryableBy: Array[Integer], isLeaf: Boolean)

  private val publicLeaf     = Row(Array.empty, isLeaf = true)
  private val restrictedLeaf = Row(Array[Integer](42), isLeaf = true)
  private val publicParent   = Row(Array.empty, isLeaf = false)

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
      case ("getString", a)  => if (a(0) == "path") path.value else null
      case ("getBoolean", _) => java.lang.Boolean.valueOf(row.get.isLeaf)
      case ("getArray", _) =>
        val values = row.get.queryableBy
        stub(classOf[java.sql.Array]) { case ("getArray", _) => values }
    }
  }

  /**
   * A store whose first `get` finds nothing, whose `INSERT` fails with a unique violation (SQLState 23505), as when a
   * concurrent caller inserted the path first, and whose next `get` finds `raced`. `statements` records the SQL run.
   */
  private def lostRace(raced: Row, statements: mutable.Buffer[String]): PgCollectionStore = {
    var gets = 0
    def connection(): Connection = stub(classOf[Connection]) {
      case ("getAutoCommit", _) => java.lang.Boolean.TRUE
      case ("prepareStatement", a) =>
        val sql = a(0).asInstanceOf[String]
        statements += sql.trim.linesIterator.next().trim
        stub(classOf[PreparedStatement]) {
          case ("executeQuery", _) if sql.contains("INSERT") =>
            throw new SQLException("duplicate key value violates unique constraint", "23505")
          case ("executeQuery", _) =>
            gets += 1
            resultSet(if (gets == 1) None else Some(raced))
        }
    }
    new PgCollectionStore(() => connection())
  }

  "ensureExists" should "refuse a collection a concurrent caller created with different queryableBy (#4169)" in {
    val statements = mutable.Buffer.empty[String]
    val store      = lostRace(publicLeaf, statements)
    val refused    = store.ensureExists(CollectionConfig.restrictedLeaf(path, Set(PrincipalId.stored(42))))
    statements.exists(_.startsWith("INSERT")) shouldBe true
    refused.left.value shouldBe a[ValidationError]
    refused.left.value.message should include("exists with different settings")
  }

  it should "refuse a collection a concurrent caller created with a different isLeaf (#4169)" in {
    val store   = lostRace(publicParent, mutable.Buffer.empty)
    val refused = store.ensureExists(CollectionConfig.publicLeaf(path))
    refused.left.value shouldBe a[ValidationError]
    refused.left.value.message should include("exists with different settings")
  }

  it should "return a collection a concurrent caller created with the same settings (#4169)" in {
    val store = lostRace(restrictedLeaf, mutable.Buffer.empty)
    val found = store.ensureExists(CollectionConfig.restrictedLeaf(path, Set(PrincipalId.stored(42)))).value
    found.path shouldBe path
    found.queryableBy shouldBe Set(PrincipalId.stored(42))
    found.isLeaf shouldBe true
  }
}
