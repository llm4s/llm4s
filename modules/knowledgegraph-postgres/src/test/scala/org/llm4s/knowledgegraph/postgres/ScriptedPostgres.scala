package org.llm4s.knowledgegraph.postgres

import java.io.PrintWriter
import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.sql.{ Connection, PreparedStatement, ResultSet, SQLException }
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import javax.sql.DataSource
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/**
 * Scripted JDBC connections for the unit specs, which need no server: each query is answered by `answer` from its SQL
 * and bound parameters (every other query reads no row), a statement whose SQL contains a key of `failing` throws that
 * key's exception, and every statement, execute, commit and rollback is recorded. A bound `text[]` is recorded as a
 * `Vector` of its elements. The store against a real server is `modules/it`'s `@Docker` suites.
 */
final class ScriptedPostgres(
  answer: PartialFunction[(String, Vector[Any]), Vector[Vector[Any]]] = PartialFunction.empty,
  failing: Map[String, SQLException] = Map.empty
) {
  private val log = new CopyOnWriteArrayList[(String, Vector[Any])]()

  /** Every prepared statement run, with its bound parameters; each row of a batch is one entry. */
  def made: Vector[(String, Vector[Any])] = log.asScala.toVector

  /** What `execute` ran, `commit` and `rollback` included, in order. */
  val events: CopyOnWriteArrayList[String] = new CopyOnWriteArrayList[String]()

  /** Whether the pool was closed. */
  @volatile var closed: Boolean = false

  /** When set, every commit fails with it. */
  @volatile var failCommit: Option[SQLException] = None

  /** The auto-commit mode of the pool's connections, as the store finds and leaves it. */
  @volatile var autoCommit: Boolean = true

  /** When set, `getConnection` fails as an unreachable server does. */
  @volatile var unreachable: Boolean = false

  def eventLog: Vector[String] = events.asScala.toVector

  def clear(): Unit = {
    log.clear()
    events.clear()
  }

  val dataSource: DataSource with AutoCloseable = new DataSource with AutoCloseable {
    def getConnection: Connection = {
      if (unreachable) throw new SQLException("Connection refused", "08001")
      connection()
    }
    def getConnection(user: String, password: String): Connection = getConnection
    def getLogWriter: PrintWriter                                 = null
    def setLogWriter(out: PrintWriter): Unit                      = ()
    def setLoginTimeout(seconds: Int): Unit                       = ()
    def getLoginTimeout: Int                                      = 0
    def getParentLogger: Logger                                   = Logger.getGlobal
    def unwrap[T](iface: Class[T]): T                             = throw new SQLException("not a wrapper")
    def isWrapperFor(iface: Class[_]): Boolean                    = false
    def close(): Unit                                             = closed = true
  }

  private def fail(sql: String): Unit =
    failing.collectFirst { case (k, e) if sql.contains(k) => e }.foreach(e => throw e)

  private def connection(): Connection = {
    lazy val self: Connection = Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[Connection]), handler)
      .asInstanceOf[Connection]
    lazy val handler: InvocationHandler = (_: Any, method: Method, args: Array[AnyRef]) =>
      method.getName match {
        case "prepareStatement" => statement(args(0).toString, self)
        case "createStatement"  => statement("", self)
        case "createArrayOf"    => textArray(args(1).asInstanceOf[Array[AnyRef]].toVector)
        case "commit" =>
          failCommit.foreach(e => throw e)
          events.add("COMMIT")
          null
        case "rollback" =>
          events.add("ROLLBACK")
          null
        case "getAutoCommit" => java.lang.Boolean.valueOf(autoCommit)
        case "setAutoCommit" =>
          autoCommit = args(0).asInstanceOf[Boolean]
          null
        case "close"    => null
        case "isClosed" => java.lang.Boolean.FALSE
        case other      => throw new UnsupportedOperationException(other)
      }
    self
  }

  private def textArray(elements: Vector[AnyRef]): java.sql.Array =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(classOf[java.sql.Array]),
        (_: Any, method: Method, _: Array[AnyRef]) =>
          method.getName match {
            case "getArray" => elements.toArray
            case other      => throw new SQLException(s"$other is not scripted")
          }
      )
      .asInstanceOf[java.sql.Array]

  private def statement(prepared: String, connection: Connection): PreparedStatement = {
    val params = mutable.TreeMap.empty[Int, Any]
    def bound  = params.values.toVector
    val handler: InvocationHandler = (_: Any, method: Method, args: Array[AnyRef]) =>
      method.getName match {
        case "setString" | "setLong" | "setInt" =>
          params(args(0).asInstanceOf[Int]) = args(1)
          null
        case "setArray" =>
          params(args(0).asInstanceOf[Int]) =
            args(1).asInstanceOf[java.sql.Array].getArray.asInstanceOf[Array[_]].toVector
          null
        case "getConnection" => connection
        case "execute" =>
          val sql = args.head.toString
          fail(sql)
          events.add(sql)
          java.lang.Boolean.FALSE
        case "addBatch" =>
          fail(prepared)
          log.add(prepared -> bound)
          null
        case "executeBatch" => Array.empty[Int]
        case "executeUpdate" =>
          fail(prepared)
          log.add(prepared -> bound)
          Integer.valueOf(1)
        case "executeQuery" =>
          fail(prepared)
          log.add(prepared -> bound)
          results(answer.applyOrElse((prepared, bound), (_: (String, Vector[Any])) => Vector.empty))
        case "close" => null
        case other   => throw new SQLException(s"$other is not scripted")
      }
    Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[PreparedStatement]), handler)
      .asInstanceOf[PreparedStatement]
  }

  private def results(rows: Vector[Vector[Any]]): ResultSet = {
    var index                      = -1
    def value(column: AnyRef): Any = rows(index)(column.asInstanceOf[Int] - 1)
    val handler: InvocationHandler = (_: Any, method: Method, args: Array[AnyRef]) =>
      method.getName match {
        case "next" =>
          index += 1
          java.lang.Boolean.valueOf(index < rows.size)
        case "getString"  => value(args(0)).asInstanceOf[String]
        case "getLong"    => java.lang.Long.valueOf(value(args(0)).asInstanceOf[Number].longValue)
        case "getInt"     => Integer.valueOf(value(args(0)).asInstanceOf[Number].intValue)
        case "getBoolean" => java.lang.Boolean.valueOf(value(args(0)).asInstanceOf[Boolean])
        case "close"      => null
        case other        => throw new SQLException(s"$other is not scripted")
      }
    Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[ResultSet]), handler)
      .asInstanceOf[ResultSet]
  }
}
