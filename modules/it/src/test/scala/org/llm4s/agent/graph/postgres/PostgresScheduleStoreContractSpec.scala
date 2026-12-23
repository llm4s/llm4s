package org.llm4s.agent.graph.postgres

import ch.qos.logback.classic.{ Level, Logger as LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.TenantId
import org.llm4s.agent.service.{ CronExpression, QueuedInput, Schedule, ScheduleId, ScheduleStore }
import org.llm4s.agent.testkit.{ ManualClock, ScheduleStoreContract }
import org.llm4s.it.tags.Docker
import org.scalatest.{ BeforeAndAfterAll, LoneElement, Outcome }
import org.scalatest.flatspec.AnyFlatSpec
import org.slf4j.LoggerFactory

import java.time.{ Clock, Instant }
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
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
class PostgresScheduleStoreContractSpec
    extends AnyFlatSpec
    with ScheduleStoreContract
    with BeforeAndAfterAll
    with LoneElement {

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

  /** The warnings the store logs on this thread while `body` runs. */
  private def warnings(body: => Unit): Vector[String] = {
    val logger   = LoggerFactory.getLogger(classOf[PostgresScheduleStore]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    try body
    finally {
      logger.detachAppender(appender)
      appender.stop()
    }
    appender
      .synchronized(appender.list.asScala.toVector)
      .filter(e => e.getLevel == Level.WARN && e.getThreadName == Thread.currentThread.getName)
      .map(_.getFormattedMessage)
  }

  // the bound's warning once for a condition, not on every tick (the review of #4028), as in SqliteScheduleWarningSpec
  "The PostgreSQL schedule store" should
    "warn once, an hour later, and when another tenant's join, while unreadable rows hold readable ones back" in {
      val clock  = new ManualClock(Instant.parse("2030-01-01T01:00:00Z"))
      val stores = open(clock)
      val tenant = Some(TenantId(s"warned-${java.util.UUID.randomUUID()}"))
      val cron   = CronExpression.parse("* * * * *").value
      // older than any other case's rows in the shared schema, so these fill the ten pages of one
      val oldest = Instant.parse("1990-01-01T00:00:00Z")
      val other  = Some(TenantId(s"joined-${java.util.UUID.randomUUID()}"))
      // the last is the other tenant's, the eleventh row: past the bound until one before it is deleted
      val broken = (1 to ScheduleStore.DuePages + 1).toVector.map { i =>
        stores.schedules
          .create(
            Schedule(
              ScheduleId.of(s"broken-$i").value,
              AgentId.of("assistant").value,
              cron,
              QueuedInput.query("report"),
              tenantId = if (i > ScheduleStore.DuePages) other else tenant
            ),
            oldest.plusMillis(i.toLong),
            1000
          )
          .value
      }
      try {
        broken.foreach(corruptSchedule(stores, _))
        def ticks(n: Int): Unit = (1 to n).foreach { _ =>
          stores.schedules.due(30.seconds, 1).value
          advanceStoreClock(stores, clock, 20.minutes)
        }
        // a tick every 20 minutes: three make the first hour, and the fourth is an hour after the first
        val first = warnings(ticks(3)).loneElement
        first should include(tenant.value.value)
        (first should not).include(other.value.value)
        warnings(ticks(1)) should have size 1
        warnings(ticks(1)) shouldBe empty
        // and at once when the other tenant's row joins them, though `unreadable` lists only the first row
        stores.schedules.delete(tenant, broken.head.id).value
        val changed = warnings(ticks(1)).loneElement
        changed should include(tenant.value.value)
        changed should include(other.value.value)
      } finally broken.foreach(s => stores.schedules.delete(s.tenantId, s.id))
    }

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
