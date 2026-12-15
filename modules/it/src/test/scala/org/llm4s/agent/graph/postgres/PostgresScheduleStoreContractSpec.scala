package org.llm4s.agent.graph.postgres

import org.llm4s.agent.service.{ Schedule, ScheduleStore }
import org.llm4s.agent.testkit.{ ManualClock, ScheduleStoreContract }
import org.llm4s.it.tags.Docker
import org.scalatest.{ BeforeAndAfterAll, Outcome }
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.util.Using

/**
 * `PostgresCheckpointer.scheduleStore` passes the contract every schedule store must pass (#2446), against a real
 * server. Every case shares one schema of this suite's own, with a tenant of its own; `reopen` closes the store's pool
 * and opens the schema again, and `sibling` opens another store over a pool of its own, so the races of many claims,
 * creates and settles are decided by the database's row locks and advisory locks, across connections, not by one
 * instance.
 *
 * As for `PostgresRunQueueContractSpec`, each case's `ManualClock` is mirrored into a row the store reads where it
 * would read `clock_timestamp()`, so every age is still judged in the database, and exactly.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]] for the connection.
 */
@Docker
class PostgresScheduleStoreContractSpec extends AnyFlatSpec with ScheduleStoreContract with BeforeAndAfterAll {

  import PostgresScheduleStoreContractSpec.*

  private def clockId(clock: Clock): String = clockIds.synchronized {
    Option(clockIds.get(clock)).getOrElse {
      val id = clocks.create(clock.instant())
      clockIds.put(clock, id)
      id
    }
  }

  private def open(clock: Clock): ScheduleStoreContract.Stores = {
    PgCheckpointerDb.require()
    val store = PgCheckpointerDb.store(config, clocks.sql(clockId(clock)))
    opened.add(store)
    ScheduleStoreContract.Stores(store.scheduleStore, Some(store))
  }

  protected def newStores(clock: Clock): ScheduleStoreContract.Stores = open(clock)

  override protected def dueReadBound: Option[Int] = Some(ScheduleStore.DuePages)

  override protected def reopen(
    stores: ScheduleStoreContract.Stores,
    clock: ManualClock
  ): ScheduleStoreContract.Stores = {
    closeExtra(stores)
    open(clock)
  }

  override protected def sibling(
    stores: ScheduleStoreContract.Stores,
    clock: ManualClock
  ): ScheduleStoreContract.Stores =
    open(clock)

  override protected def advanceStoreClock(
    stores: ScheduleStoreContract.Stores,
    clock: ManualClock,
    by: FiniteDuration
  ): Unit = {
    clock.advance(by)
    clocks.set(clockId(clock), clock.instant())
  }

  // an input that is not JSON, written past the store into the schedule's row, as a hand edit or a bad copy would
  override protected def corruptSchedule(stores: ScheduleStoreContract.Stores, schedule: Schedule): Unit =
    PgCheckpointerDb.withConnection { c =>
      Using.resource(
        c.prepareStatement(
          s"UPDATE ${PostgresSchema.Tables(schema).schedules} SET input_json = 'not json' " +
            "WHERE key_scope = ? AND schedule_id = ?"
        )
      ) { st =>
        st.setString(1, PostgresScheduleStore.keyScope(schedule.tenantId))
        st.setString(2, schedule.id.value)
        assert(st.executeUpdate() == 1, s"no row of schedule ${schedule.id.value}")
      }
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
private object PostgresScheduleStoreContractSpec {
  val schema: String                                      = PgCheckpointerDb.freshSchema()
  val config: PostgresCheckpointerConfig                  = PostgresCheckpointerConfig(schema = schema)
  lazy val clocks: PgCheckpointerDb.Clocks                = new PgCheckpointerDb.Clocks(schema)
  val clockIds: java.util.IdentityHashMap[Clock, String]  = new java.util.IdentityHashMap[Clock, String]()
  val opened: ConcurrentLinkedQueue[PostgresCheckpointer] = new ConcurrentLinkedQueue[PostgresCheckpointer]()
}
