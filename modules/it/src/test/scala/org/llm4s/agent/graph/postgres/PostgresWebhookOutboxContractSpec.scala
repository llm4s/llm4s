package org.llm4s.agent.graph.postgres

import org.llm4s.agent.testkit.{ ManualClock, WebhookOutboxContract }
import org.llm4s.it.tags.Docker
import org.scalatest.{ BeforeAndAfterAll, Outcome }
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*

/**
 * `PostgresCheckpointer.webhookOutbox` passes the contract every webhook outbox must pass (#2447), against a real
 * server. Every case shares one schema of this suite's own; `sibling` opens another store over a pool of its own, so
 * the race of two takes is decided by the database's row locks (`FOR UPDATE SKIP LOCKED`), not by one instance.
 *
 * As for `PostgresRunQueueContractSpec`, each case's `ManualClock` is mirrored into a row the store reads where it
 * would read `clock_timestamp()`, so lease expiry and retry times are judged in the database and exactly.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]] for the connection.
 */
@Docker
class PostgresWebhookOutboxContractSpec extends AnyFlatSpec with WebhookOutboxContract with BeforeAndAfterAll {

  import PostgresWebhookOutboxContractSpec.*

  private def clockId(clock: Clock): String = clockIds.synchronized {
    Option(clockIds.get(clock)).getOrElse {
      val id = clocks.create(clock.instant())
      clockIds.put(clock, id)
      id
    }
  }

  private def open(clock: Clock): WebhookOutboxContract.Stores = {
    PgCheckpointerDb.require()
    val store = PgCheckpointerDb.store(config, clocks.sql(clockId(clock)))
    opened.add(store)
    WebhookOutboxContract.Stores(store, store.runQueue, store.webhookOutbox)
  }

  protected def newStores(clock: Clock): WebhookOutboxContract.Stores = open(clock)

  override protected def sibling(
    stores: WebhookOutboxContract.Stores,
    clock: ManualClock
  ): WebhookOutboxContract.Stores = open(clock)

  override protected def advanceStoreClock(
    stores: WebhookOutboxContract.Stores,
    clock: ManualClock,
    by: FiniteDuration
  ): Unit = {
    clock.advance(by)
    clocks.set(clockId(clock), clock.instant())
  }

  // the database's clock is the case's clock, to the microsecond, so expiries are exact
  override protected def exactExpiry: Boolean = true

  override def withFixture(test: NoArgTest): Outcome = {
    val outcome = super.withFixture(test)
    Iterator.continually(opened.poll()).takeWhile(_ != null).foreach(_.close())
    outcome
  }

  override def afterAll(): Unit = {
    if (PgCheckpointerDb.enabled) PgCheckpointerDb.dropSchema(schema)
    super.afterAll()
  }
}

/** The suite's state, kept out of the class: the contract's cases call the hooks while the suite is constructed. */
private object PostgresWebhookOutboxContractSpec {
  val schema: String                                      = PgCheckpointerDb.freshSchema()
  val config: PostgresCheckpointerConfig                  = PostgresCheckpointerConfig(schema = schema)
  lazy val clocks: PgCheckpointerDb.Clocks                = new PgCheckpointerDb.Clocks(schema)
  val clockIds: java.util.IdentityHashMap[Clock, String]  = new java.util.IdentityHashMap[Clock, String]()
  val opened: ConcurrentLinkedQueue[PostgresCheckpointer] = new ConcurrentLinkedQueue[PostgresCheckpointer]()
}
