package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{ InvocationTargetException, Proxy }
import java.sql.{ Connection, DriverManager }
import javax.sql.DataSource
import scala.util.Using

/**
 * A permission search gets `topK` rows when the HNSW index scan gives up before it reaches a row the user may read
 * (#4381): 2,000 vectors close to the query are in a collection the user may not search, and 400 far from it in one
 * they may. That is so for 3 dimensions, indexed as `vector`, and for 2,001, indexed as `halfvec`. The 400 differ by
 * less than half precision can tell, so only a search at full precision puts them in order. The connections stop an
 * iterative scan after 100 rows, so a small table is enough. They also make a comparison dear, so that the planner
 * reads the index as it would on a large table, and keep cached plans.
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.rag.permissions.pg.PgSearchIndexShortResultSpec"
 */
@Docker
class PgSearchIndexShortResultSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))
  private val pgUrl = sys.env.get("PGVECTOR_TEST_URL").map { url =>
    val options = Seq("hnsw.max_scan_tuples=100", "cpu_operator_cost=1", "plan_cache_mode=force_generic_plan")
    s"$url${if (url.contains('?')) "&" else "?"}options=${options.map("-c%20" + _).mkString("%20")}"
  }

  private val tableName = "test_permission_short_result_vectors"
  private val plainName = "test_permission_short_result_plain"
  private val root      = PgSuiteCleanup.runRoot("permission-short-result")
  private val indexed   = Seq(3 -> "vector", 2001 -> "halfvec")

  private case class Setup(index: PgSearchIndex, reader: UserAuthorization, fewReader: UserAuthorization, openId: Int)
  private var setup: Option[Setup] = None

  private def under(p: String): CollectionPath = CollectionPath.unsafe(s"${root.value}/$p")

  private def query(dim: Int): Array[Float] = Array(1f).padTo(dim, 0f)

  private def chunks(n: Int, dims: Seq[Int])(vector: Float => Array[Float]): Seq[ChunkWithEmbedding] =
    for {
      (dim, d) <- dims.zipWithIndex
      i        <- 0 until n
    } yield ChunkWithEmbedding(s"text $i", vector(i.toFloat / n).padTo(dim, 0f), d * n + i)

  override def beforeAll(): Unit = {
    super.beforeAll()
    pgUrl.foreach { url =>
      val dims = indexed.map(_._1)
      PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, tableName).foreach { index =>
        PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, Seq(tableName, plainName))
        val built: Result[Setup] = for {
          _      <- index.initializeSchema()
          reader <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-reader"))
          few    <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-few"))
          other  <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-other"))
          _      <- index.collections.create(CollectionConfig.publicParent(root))
          open   <- index.collections.create(CollectionConfig.restrictedLeaf(under("open"), Set(reader)))
          _      <- index.collections.create(CollectionConfig.restrictedLeaf(under("few"), Set(few)))
          _      <- index.collections.create(CollectionConfig.restrictedLeaf(under("closed"), Set(other)))
          _      <- index.ingest(under("closed"), "near", chunks(2000, dims)(x => Array(1f, x / 100f, x * x / 100f)))
          _      <- index.ingest(under("open"), "far", chunks(400, dims)(x => Array(0.1f, 1f + (1 - x) * 0.0004f, 0f)))
          _      <- index.ingest(under("few"), "three", chunks(3, dims)(x => Array(0.1f, x, 1f)))
          _      <- index.createHnswIndex(dimensions = 3, m = 16, efConstruction = 64)
          _      <- index.createHnswIndex(dimensions = 2001, m = 16, efConstruction = 64)
        } yield Setup(index, UserAuthorization(Set(reader)), UserAuthorization(Set(few)), open.id)
        built match {
          case Right(s) =>
            withDirectConnection(conn => Using.resource(conn.createStatement())(_.execute(s"ANALYZE $tableName")))
            setup = Some(s)
          case Left(e) => println(s"Failed to set up: ${e.message}")
        }
      }
    }
  }

  override def afterAll(): Unit = {
    for {
      s   <- setup
      url <- pgUrl
    } {
      PgSuiteCleanup.removeOwn(s.index, root, url, pgUser, pgPassword, Seq(tableName, plainName))
      s.index.close()
    }
    super.afterAll()
  }

  private def withDirectConnection[A](f: Connection => A): A =
    Using.resource(DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal))(f)

  /** The ids of the ten rows of `open` nearest to the query, compared as `vectorType`, with the settings `before` sets. */
  private def nearestTen(openId: Int, dim: Int, vectorType: String, before: String): Seq[String] =
    withDirectConnection { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        stmt.execute(before)
        val vector = query(dim).mkString("'[", ",", s"]'::$vectorType($dim)")
        Using.resource(
          stmt.executeQuery(
            s"SELECT id FROM $tableName WHERE embedding_dim = $dim AND collection_id = $openId " +
              s"ORDER BY (embedding::$vectorType($dim)) <=> $vector LIMIT 10"
          )
        )(rs => Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList)
      }
    }

  private def ids(index: PgSearchIndex, auth: UserAuthorization, dim: Int = 3): Seq[String] =
    index.query(auth, CollectionPattern.AllDescendants(root), query(dim), topK = 10) match {
      case Right(found) => found.map(_.record.id)
      case Left(e)      => fail(e.message)
    }

  /**
   * A pool that hands out `conn` and leaves it open, as one bound to the caller's transaction does. `prepared` is told
   * each statement.
   */
  private def sharing(conn: Connection, prepared: String => Unit = _ => ()): DataSource = {
    def proxy[A](interface: Class[A])(handler: (java.lang.reflect.Method, Array[AnyRef]) => AnyRef): A =
      interface.cast(
        Proxy.newProxyInstance(
          getClass.getClassLoader,
          Array[Class[?]](interface),
          (_, method, args) => handler(method, Option(args).getOrElse(Array.empty[AnyRef]))
        )
      )
    val open = proxy(classOf[Connection]) { (method, args) =>
      if (method.getName == "prepareStatement") prepared(args(0).toString)
      if (method.getName == "close") null
      else
        try method.invoke(conn, args*)
        catch { case e: InvocationTargetException => throw e.getCause }
    }
    proxy(classOf[DataSource]) { (method, _) =>
      if (method.getName == "getConnection") open else throw new UnsupportedOperationException(method.getName)
    }
  }

  private def setting(conn: Connection, name: String): String =
    Using.resource(conn.createStatement()) { stmt =>
      Using.resource(stmt.executeQuery(s"SELECT current_setting('$name', true)")) { rs =>
        rs.next()
        rs.getString(1)
      }
    }

  behavior.of("A permission search")

  indexed.foreach { case (dim, vectorType) =>
    it should s"find topK rows when the scan of a $vectorType index gives up before it reaches them" in {
      Tier.require(setup.isDefined, "PostgreSQL with pgvector not available")
      val s = setup.get
      // The premise: with the index alone, the same search comes back short.
      nearestTen(s.openId, dim, vectorType, "SET hnsw.iterative_scan = relaxed_order").size should be < 10

      val exact = nearestTen(s.openId, dim, "vector", "SET enable_indexscan = off")
      exact should have size 10
      // More often than the driver and the server need to start reusing a prepared plan (5 executions each).
      (1 to 15).foreach(n => withClue(s"search $n: ")(ids(s.index, s.reader, dim) shouldBe exact))
    }
  }

  it should "return what there is when the user may read fewer than topK rows" in {
    Tier.require(setup.isDefined, "PostgreSQL with pgvector not available")
    ids(setup.get.index, setup.get.fewReader) should have size 3
  }

  it should "run once on a table without an approximate index, and twice with one, HNSW or not" in {
    Tier.require(setup.isDefined, "PostgreSQL with pgvector not available")
    withDirectConnection { conn =>
      val searches = scala.collection.mutable.ListBuffer.empty[String]
      val shared   = sharing(conn, sql => if (sql.contains("<=>")) searches += sql)
      val index    = PgSearchIndex.fromDataSource(shared, plainName).fold(e => fail(e.message), identity)
      val path     = under("plain")
      val built = for {
        _      <- index.initializeSchema()
        reader <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-plain"))
        _      <- index.collections.create(CollectionConfig.restrictedLeaf(path, Set(reader)))
        _      <- index.ingest(path, "three", chunks(3, Seq(3))(x => Array(0.1f, x, 1f)))
      } yield UserAuthorization(Set(reader))
      val auth = built.fold(e => fail(e.message), identity)

      ids(index, auth) should have size 3
      searches should have size 1

      Using.resource(conn.createStatement())(
        _.execute(
          s"CREATE INDEX ON $plainName USING ivfflat ((embedding::vector(3)) vector_cosine_ops) WITH (lists = 1)"
        )
      )
      ids(index, auth) should have size 3
      searches should have size 3
      index.clearCollection(path)
    }
  }

  it should "leave the settings and the transaction of the connection as they were" in {
    Tier.require(setup.isDefined, "PostgreSQL with pgvector not available")
    val s     = setup.get
    val names = Seq("enable_indexscan", "plan_cache_mode")
    withDirectConnection { conn =>
      val index  = PgSearchIndex.fromDataSource(sharing(conn), tableName).fold(e => fail(e.message), identity)
      val before = names.map(setting(conn, _))
      before shouldBe Seq("on", "force_generic_plan")

      ids(index, s.reader) should have size 10
      conn.getAutoCommit shouldBe true
      names.map(setting(conn, _)) shouldBe before

      // The caller's own transaction goes on, with what it did before the search.
      conn.setAutoCommit(false)
      Using.resource(conn.createStatement())(_.execute("SET LOCAL application_name = 'before the search'"))
      ids(index, s.reader) should have size 10
      conn.getAutoCommit shouldBe false
      setting(conn, "application_name") shouldBe "before the search"
      names.map(setting(conn, _)) shouldBe before
      conn.rollback()
    }
  }
}
