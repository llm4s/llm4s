package org.llm4s.agent.graph.sqlite

import ch.qos.logback.classic.{ Level, Logger as LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.TenantId
import org.llm4s.agent.service.*
import org.llm4s.agent.testkit.ManualClock
import org.scalatest.{ EitherValues, LoneElement }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.sql.DriverManager
import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * The warning `due` logs when its page bound ends a read inside rows it cannot read back (#3725): once for a condition,
 * as [[org.llm4s.agent.encryption.EncryptingScheduleStore EncryptingScheduleStore]]'s is, not on every scheduler tick
 * (the review of #4028). With a limit of 1 the bound is ten rows.
 */
class SqliteScheduleWarningSpec extends AnyFlatSpec with Matchers with EitherValues with LoneElement {

  private val agent  = AgentId.of("assistant").value
  private val cron   = CronExpression.parse("* * * * *").value
  private val next   = Instant.parse("2030-01-01T00:01:00Z")
  private val acme   = Some(TenantId("acme"))
  private val globex = Some(TenantId("globex"))

  private def id(value: String): ScheduleId = ScheduleId.of(value).value

  private def withStore[A](body: (SqliteCheckpointer, ManualClock) => A): A = {
    val clock = new ManualClock(next.plusSeconds(3600))
    val store = SqliteFiles.opened(SqliteFiles.fresh(), clock)
    try body(store, clock)
    finally store.close()
  }

  /** A due schedule `name` of `tenant`, `millis` after the first. */
  private def due(store: SqliteCheckpointer, name: String, millis: Long, tenant: Option[TenantId] = acme): Unit =
    store.scheduleStore
      .create(
        Schedule(id(name), agent, cron, QueuedInput.query("s3cret"), tenantId = tenant),
        next.plusMillis(millis),
        1000
      )
      .value: Unit

  /** [[due]], its stored input then made one that is not JSON, as a hand edit would. */
  private def broken(store: SqliteCheckpointer, name: String, millis: Long, tenant: Option[TenantId] = acme): Unit = {
    due(store, name, millis, tenant)
    Using.resource(DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(store.path))) { c =>
      Using.resource(
        c.prepareStatement(
          "UPDATE llm4s_checkpoint_schedules SET input_json = 'not json s3cret' WHERE key_scope = ? AND schedule_id = ?"
        )
      ) { st =>
        st.setString(1, SqliteScheduleStore.keyScope(tenant))
        st.setString(2, name)
        st.executeUpdate() shouldBe 1
      }
    }
  }

  /** The warnings the store logs on this thread while `body` runs. */
  private def warnings(body: => Unit): Vector[String] = {
    val logger   = LoggerFactory.getLogger(classOf[SqliteScheduleStore]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    val previous = logger.getLevel
    appender.start()
    logger.setLevel(Level.WARN)
    logger.addAppender(appender)
    try body
    finally {
      logger.detachAppender(appender)
      logger.setLevel(previous)
      appender.stop()
    }
    appender
      .synchronized(appender.list.asScala.toVector)
      .filter(e => e.getLevel == Level.WARN && e.getThreadName == Thread.currentThread.getName)
      .map(_.getFormattedMessage)
  }

  /** `n` scheduler ticks, 15 seconds apart, each reading one due schedule. */
  private def ticks(n: Int, store: SqliteCheckpointer, clock: ManualClock): Unit =
    (1 to n).foreach { _ =>
      store.scheduleStore.due(30.seconds, 1).value
      clock.advance(15.seconds)
    }

  "The SQLite schedule store" should
    "warn once, not on every tick, while the same tenant's unreadable rows hold a readable one back" in
    withStore { (store, clock) =>
      (1 to ScheduleStore.DuePages).foreach(i => broken(store, s"broken-$i", i.toLong))
      due(store, "behind", 60000, globex)
      val logged = warnings(ticks(40, store, clock)).loneElement
      logged should include("acme")
      // whose rows they are, never what they hold, nor the tenant behind them
      (logged should not).include("globex")
      (logged should not).include("s3cret")
    }

  it should "warn again an hour later while they still hold it back" in withStore { (store, clock) =>
    (1 to ScheduleStore.DuePages).foreach(i => broken(store, s"broken-$i", i.toLong))
    // a tick every 15 seconds: 240 make the first hour, and the 241st is an hour after the first
    warnings(ticks(240, store, clock)) should have size 1
    warnings(ticks(1, store, clock)) should have size 1
    warnings(ticks(239, store, clock)) shouldBe empty
  }

  it should "warn again at once when another tenant's unreadable rows join them, though `unreadable` does not list it" in
    withStore { (store, clock) =>
      (1 to ScheduleStore.DuePages).foreach(i => broken(store, s"broken-$i", i.toLong))
      broken(store, "broken-too", 30000, globex)
      (warnings(ticks(4, store, clock)).loneElement should not).include("globex")
      // one of acme's repaired away: globex's is the last row of the ten now, past the one `unreadable` lists
      store.scheduleStore.delete(acme, id("broken-1")).value
      val changed = warnings(ticks(4, store, clock)).loneElement
      changed should include("acme")
      changed should include("globex")
    }

  it should "not warn while the read ends before its bound" in withStore { (store, clock) =>
    (1 until ScheduleStore.DuePages).foreach(i => broken(store, s"broken-$i", i.toLong))
    due(store, "behind", 60000)
    warnings(ticks(4, store, clock)) shouldBe empty
  }
}
