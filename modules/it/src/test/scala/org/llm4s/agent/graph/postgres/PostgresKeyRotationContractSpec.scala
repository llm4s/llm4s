package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.Checkpointer
import org.llm4s.agent.testkit.KeyRotationContract
import org.llm4s.it.tags.Docker
import org.scalatest.Outcome
import org.scalatest.flatspec.AnyFlatSpec

import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Key rotation over the PostgreSQL store (#3242), against a real server: a rewrap re-seals the rows in place, so a
 * retired key can go. A scan and a rewrap visit the whole store, so each case gets a schema of its own.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]] for the connection.
 */
@Docker
class PostgresKeyRotationContractSpec extends AnyFlatSpec with KeyRotationContract {
  import PostgresKeyRotationContractSpec.*

  protected def newStore(): Checkpointer = {
    PgCheckpointerDb.require()
    val schema = PgCheckpointerDb.freshSchema()
    schemas.add(schema)
    val store = PgCheckpointerDb.store(PostgresCheckpointerConfig(schema = schema))
    opened.add(store)
    store
  }

  override def withFixture(test: NoArgTest): Outcome = {
    val outcome = super.withFixture(test)
    Iterator.continually(opened.poll()).takeWhile(_ != null).foreach(_.close())
    Iterator.continually(schemas.poll()).takeWhile(_ != null).foreach(PgCheckpointerDb.dropSchema)
    outcome
  }
}

/** The suite's state, kept out of the class: the contract's cases are registered before its fields are set. */
private object PostgresKeyRotationContractSpec {
  val opened: ConcurrentLinkedQueue[PostgresCheckpointer] = new ConcurrentLinkedQueue[PostgresCheckpointer]()
  val schemas: ConcurrentLinkedQueue[String]              = new ConcurrentLinkedQueue[String]()
}
