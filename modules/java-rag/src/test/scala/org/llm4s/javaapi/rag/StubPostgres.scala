package org.llm4s.javaapi.rag

import com.zaxxer.hikari.HikariDataSource

import java.lang.reflect.{ InvocationHandler, Proxy }
import java.sql.{
  Connection,
  Driver,
  DriverManager,
  DriverPropertyInfo,
  PreparedStatement,
  ResultSet,
  SQLException,
  Statement
}
import java.util.Properties
import java.util.concurrent.{ ConcurrentHashMap, ConcurrentLinkedQueue }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import java.util.logging.Logger
import scala.jdk.CollectionConverters.*

/**
 * A database at `url` that accepts every statement, records it and answers with no rows, so a pipeline can be built on
 * the PostgreSQL store with no server. `refuse` makes it fail each statement that contains that text, or, if empty,
 * each connection.
 */
final class StubPostgres(name: String, refuse: Option[String] = None) {

  val url: String                             = s"${StubPostgres.Prefix}$name"
  private val seen                            = new ConcurrentLinkedQueue[String]()
  private val (opened, closed)                = (new AtomicInteger, new AtomicInteger)
  @volatile var credentials: (String, String) = ("", "")
  def statements: List[String]                = seen.asScala.toList
  def tables: List[String] = statements.flatMap(StubPostgres.CreateTable.findFirstMatchIn(_).map(_.group(1)))
  def connections: Int     = opened.get
  def openConnections: Int = opened.get - closed.get

  StubPostgres.databases.put(url, this)

  /** `body` with a pool on this database that the application owns. */
  def withPool[A](body: HikariDataSource => A): A = {
    val pool = new HikariDataSource()
    pool.setJdbcUrl(url)
    pool.setMaximumPoolSize(2)
    try body(pool)
    finally pool.close()
  }

  private def run(sql: String): Unit = {
    seen.add(sql)
    refuse.filter(sql.contains).foreach(text => throw new SQLException(s"refused: $text"))
  }

  private[rag] def connect(info: Properties): Connection = {
    if (refuse.contains("")) throw new SQLException(s"connection to $url refused")
    credentials = (info.getProperty("user"), info.getProperty("password"))
    opened.incrementAndGet()
    // a pool may close a connection twice, which JDBC allows
    val open       = new AtomicBoolean(true)
    val autoCommit = new AtomicBoolean(true)
    proxy(classOf[Connection]) {
      case ("createStatement", _)  => statement(classOf[Statement], None)
      case ("prepareStatement", a) => statement(classOf[PreparedStatement], Some(a.head.toString))
      case ("isValid", _)          => java.lang.Boolean.TRUE
      case ("setAutoCommit", a)    => autoCommit.set(a.head == java.lang.Boolean.TRUE); null
      case ("getAutoCommit", _)    => java.lang.Boolean.valueOf(autoCommit.get)
      case ("close", _)            => if (open.getAndSet(false)) closed.incrementAndGet(); null
    }
  }

  private def statement[A <: Statement](cls: Class[A], prepared: Option[String]): A =
    proxy(cls) { case (call @ ("execute" | "executeQuery" | "executeUpdate"), args) =>
      val sql = prepared.getOrElse(args.head.toString)
      run(sql)
      // the one query whose answer a build needs: whether the text search configuration exists
      if (call == "executeQuery") rows(if (sql.contains("AS regconfig")) 1 else 0) else null
    }

  private def rows(count: Int): ResultSet = {
    val left = new AtomicInteger(count)
    proxy(classOf[ResultSet]) {
      case ("next", _)    => java.lang.Boolean.valueOf(left.getAndDecrement() > 0)
      case ("getLong", _) => java.lang.Long.valueOf(1L)
    }
  }

  /** `cls` answering what `f` answers, and every other call - or a `null` answer - with 0, `false` or `null`. */
  private def proxy[A](cls: Class[A])(f: PartialFunction[(String, List[AnyRef]), AnyRef]): A = {
    val handler: InvocationHandler = (_, method, args) =>
      f.lift((method.getName, Option(args).fold(List.empty[AnyRef])(_.toList))).flatMap(Option(_)).getOrElse {
        method.getReturnType match {
          case java.lang.Boolean.TYPE => java.lang.Boolean.FALSE
          case java.lang.Integer.TYPE => Integer.valueOf(0)
          case _                      => null
        }
      }
    cls.cast(Proxy.newProxyInstance(getClass.getClassLoader, Array(cls), handler))
  }
}

object StubPostgres {

  private val Prefix      = "jdbc:llm4s-stub:"
  private val CreateTable = "CREATE TABLE IF NOT EXISTS (\\w+)".r
  private val databases   = new ConcurrentHashMap[String, StubPostgres]()

  DriverManager.registerDriver(new Driver {
    override def connect(url: String, info: Properties): Connection =
      Option(databases.get(url)).map(_.connect(info)).orNull
    override def acceptsURL(url: String): Boolean                                          = url.startsWith(Prefix)
    override def getPropertyInfo(url: String, info: Properties): Array[DriverPropertyInfo] = Array.empty
    override def getMajorVersion: Int                                                      = 1
    override def getMinorVersion: Int                                                      = 0
    override def jdbcCompliant: Boolean                                                    = false
    override def getParentLogger: Logger                                                   = Logger.getGlobal
  })
}
