package org.llm4s.knowledgegraph.postgres

import org.llm4s.agent.graph.postgres.PgCheckpointerDb
import org.llm4s.it.tags.Docker
import org.llm4s.knowledgegraph.storage.{ GraphStore, GraphStoreContract }
import org.scalatest.BeforeAndAfterAll

/**
 * [[GraphStoreContract]] against a live PostgreSQL (#2985): the same suite the in-memory, JSON and Neo4j stores pass.
 * Every case gets a fresh schema of its own (`llm4s_it_<random>`), dropped when it ends. Tier 2 (`@Docker`): see
 * `PgCheckpointerDb` for the connection; the tests cancel unless `POSTGRES_TEST_ENABLED=true`.
 */
@Docker
class PostgresGraphStoreContractSpec extends GraphStoreContract with BeforeAndAfterAll {
  import PostgresGraphStoreContractSpec._

  override def afterAll(): Unit = pool.getAndSet(None).foreach(_.close())

  override protected def storeName: String = "PostgresGraphStore"

  override protected def withStore(body: GraphStore => Unit): Unit = {
    PgCheckpointerDb.require()
    val dataSource = pool.updateAndGet(p => p.orElse(Some(PgCheckpointerDb.pool(maxSize = 4)))).get
    val schema     = PgCheckpointerDb.freshSchema()
    val store = PostgresGraphStore
      .create(dataSource, ownsDataSource = false, PostgresGraphStoreConfig(schema = schema))
      .fold(e => fail(s"Could not open the store: ${e.message}"), identity)
    val outcome = scala.util.Try(body(store))
    store.close()
    PgCheckpointerDb.dropSchema(schema)
    outcome.get
  }
}

/** The suite's state lives here, not in the class: the contract registers its tests while the class is initialised. */
object PostgresGraphStoreContractSpec {
  private val pool = new java.util.concurrent.atomic.AtomicReference[Option[com.zaxxer.hikari.HikariDataSource]](None)
}
