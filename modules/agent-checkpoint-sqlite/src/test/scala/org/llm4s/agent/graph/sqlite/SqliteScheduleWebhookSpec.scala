package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.TenantId
import org.llm4s.agent.service.*
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.DriverManager
import java.time.{ Clock, Instant }
import scala.util.Using

/**
 * The `webhook` column of the SQLite store's schedules (#2446, slice C5): the stored format pinned. The first case was
 * written and run against the store before schedules carried a webhook, when the column was always NULL: a row
 * without one must still be written NULL and read back unchanged.
 */
class SqliteScheduleWebhookSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val tenant = Some(TenantId("acme"))
  private val agent  = AgentId.of("assistant").value
  private val cron   = CronExpression.parse("* * * * *").value
  private val next   = Instant.parse("2030-01-01T00:01:00Z")

  private def withStore[A](body: SqliteCheckpointer => A): A = {
    val store = SqliteFiles.opened(SqliteFiles.fresh(), Clock.systemUTC())
    try body(store)
    finally store.close()
  }

  private def column(store: SqliteCheckpointer, id: ScheduleId): Option[String] =
    Using.resource(DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(store.path))) { c =>
      Using.resource(
        c.prepareStatement("SELECT webhook FROM llm4s_checkpoint_schedules WHERE key_scope = ? AND schedule_id = ?")
      ) { st =>
        st.setString(1, SqliteScheduleStore.keyScope(tenant))
        st.setString(2, id.value)
        Using.resource(st.executeQuery()) { rs =>
          rs.next() shouldBe true
          Option(rs.getString(1))
        }
      }
    }

  private def setColumn(store: SqliteCheckpointer, id: ScheduleId, value: String): Unit =
    Using.resource(DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(store.path))) { c =>
      Using.resource(
        c.prepareStatement("UPDATE llm4s_checkpoint_schedules SET webhook = ? WHERE key_scope = ? AND schedule_id = ?")
      ) { st =>
        st.setString(1, value)
        st.setString(2, SqliteScheduleStore.keyScope(tenant))
        st.setString(3, id.value)
        st.executeUpdate() shouldBe 1
      }
    }

  "The SQLite schedule store" should "write a schedule naming no webhook with a NULL webhook column, and read it back as it was" in
    withStore { store =>
      val id = ScheduleId.of("plain").value
      val created = store.scheduleStore
        .create(Schedule(id, agent, cron, QueuedInput.query("report"), tenantId = tenant), next, 100)
        .value
      column(store, id) shouldBe None
      store.scheduleStore.schedule(tenant, id).value shouldBe created
    }

  it should "write a schedule's webhook name into the column as its text, and keep it through an update" in
    withStore { store =>
      val id     = ScheduleId.of("hooked").value
      val orders = WebhookName.of("orders:v1").value
      val created = store.scheduleStore
        .create(
          Schedule(id, agent, cron, QueuedInput.query("report"), tenantId = tenant).withWebhook(orders),
          next,
          100
        )
        .value
      created.webhook shouldBe Some(orders)
      column(store, id) shouldBe Some("orders:v1")
      store.scheduleStore.schedule(tenant, id).value.webhook shouldBe Some(orders)

      val other   = WebhookName.of("billing").value
      val renamed = store.scheduleStore.update(created.withWebhook(other), None).value
      renamed.webhook shouldBe Some(other)
      column(store, id) shouldBe Some("billing")
      val cleared = store.scheduleStore.update(renamed.withWebhook(None), None).value
      cleared.webhook shouldBe None
      column(store, id) shouldBe None
    }

  it should "answer a due row whose webhook column is not a webhook name in unreadable, and refuse to read it" in {
    val store = SqliteFiles.opened(SqliteFiles.fresh(), Clock.fixed(next.plusSeconds(60), java.time.ZoneOffset.UTC))
    try {
      val id = ScheduleId.of("bad-hook").value
      store.scheduleStore
        .create(Schedule(id, agent, cron, QueuedInput.query("report"), tenantId = tenant), next, 100)
        .value
      setColumn(store, id, "not a name!")
      val due = store.scheduleStore.due(scala.concurrent.duration.Duration(1, "minute"), 10).value
      due.schedules shouldBe empty
      due.unreadable.map(_.id) shouldBe Vector(id)
      due.unreadable.head.problem should include("webhook")
      store.scheduleStore.schedule(tenant, id).isLeft shouldBe true
    } finally store.close()
  }
}
