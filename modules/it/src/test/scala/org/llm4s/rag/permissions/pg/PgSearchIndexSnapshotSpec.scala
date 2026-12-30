package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{ InvocationTargetException, Method, Proxy }
import java.sql.{ Connection, DriverManager }
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import scala.util.Using

/**
 * A search checks which collections the caller may read and then searches them. Both must see the same database state
 * (#4434): access is revoked, and a chunk added, between the two, and the search must not return that chunk.
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.rag.permissions.pg.PgSearchIndexSnapshotSpec"
 */
@Docker
class PgSearchIndexSnapshotSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))
  private val pgUrl      = sys.env.get("PGVECTOR_TEST_URL")

  private def chunk(text: String): Seq[ChunkWithEmbedding] = Seq(ChunkWithEmbedding(text, Array(1f, 0f, 0f), 0))

  private def proxy[A](interface: Class[A])(handler: (Method, Array[AnyRef]) => AnyRef): A =
    interface.cast(
      Proxy.newProxyInstance(
        getClass.getClassLoader,
        Array[Class[?]](interface),
        (_, method, args) => handler(method, Option(args).getOrElse(Array.empty[AnyRef]))
      )
    )

  /** Real connections, each telling `prepared` a statement before preparing it. */
  private def observed(url: String, prepared: String => Unit): DataSource =
    proxy(classOf[DataSource]) { (method, _) =>
      if (method.getName != "getConnection") throw new UnsupportedOperationException(method.getName)
      val conn = DriverManager.getConnection(url, pgUser, pgPassword.reveal)
      proxy(classOf[Connection]) { (called, args) =>
        if (called.getName == "prepareStatement") prepared(args(0).toString)
        try called.invoke(conn, args*)
        catch { case e: InvocationTargetException => throw e.getCause }
      }
    }

  /**
   * Runs `search` as a reader of one collection. Just before it first reads the vectors table, another connection
   * revokes the reader and adds the chunk `after`.
   */
  private def revokedMidSearch(label: String)(
    search: (PgSearchIndex, UserAuthorization, CollectionPattern) => Seq[String]
  ): Unit = {
    Tier.require(pgUrl.isDefined, "PostgreSQL with pgvector not available")
    val url   = pgUrl.get
    val table = s"test_permission_snapshot_$label"
    val root  = PgSuiteCleanup.runRoot(s"permission-snapshot-$label")
    val path  = CollectionPath.unsafe(s"${root.value}/docs")
    PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, Seq(table))
    val owner = PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, table).value
    Using.resource(new AutoCloseable {
      override def close(): Unit = {
        PgSuiteCleanup.removeOwn(owner, root, url, pgUser, pgPassword, Seq(table))
        owner.close()
      }
    }) { _ =>
      owner.initializeSchema().value
      val reader = owner.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-reader")).value
      val other  = owner.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-other")).value
      owner.collections.create(CollectionConfig.publicParent(root)).value
      val docs = owner.collections.create(CollectionConfig.restrictedLeaf(path, Set(reader))).value
      owner.ingest(path, "before", chunk("secret before")).value

      val armed = new AtomicBoolean(false)
      val index = PgSearchIndex
        .fromDataSource(
          observed(
            url,
            sql =>
              if (sql.contains(table) && armed.compareAndSet(true, false)) {
                owner.collections.updateVisibility(path, Visibility.restrictedTo(other)).value
                val _ = owner.ingest(path, "after", chunk("secret after")).value
              }
          ),
          table
        )
        .value
      val auth    = UserAuthorization(Set(reader))
      val pattern = CollectionPattern.AllDescendants(root)

      armed.set(true)
      search(index, auth, pattern) shouldBe Seq(PgSearchIndex.chunkId(docs.id, "before", 0))
      armed.get() shouldBe false
      // the revocation holds for the next search
      search(index, auth, pattern) shouldBe empty
    }
  }

  "A vector search" should "read the state its permission check saw" in
    revokedMidSearch("vector")((index, auth, pattern) =>
      index.query(auth, pattern, Array(1f, 0f, 0f), 10, None).value.map(_.record.id)
    )

  "A keyword search" should "read the state its permission check saw" in
    revokedMidSearch("keyword")((index, auth, pattern) =>
      index.keywordQuery(auth, pattern, "secret", 10, None).value.map(_.id)
    )
}
