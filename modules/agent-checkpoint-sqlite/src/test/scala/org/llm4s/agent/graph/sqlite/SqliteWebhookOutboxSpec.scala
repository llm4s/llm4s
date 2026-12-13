package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ RunId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.agent.testkit.ManualClock
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Path
import java.sql.{ Connection, DriverManager }
import java.time.Instant
import scala.concurrent.duration.*
import scala.util.Using

/**
 * What the SQLite store's webhook outbox adds beyond the contract (#2447, slice H2): a version-17 file upgraded in
 * place, a close rolled back with the delivery it could not write, and deliveries kept across a reopen.
 */
class SqliteWebhookOutboxSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private val start = Instant.parse("2026-12-01T09:00:00Z")
  private val hook  = WebhookName.of("orders.closed").value
  private val agent = AgentId.unsafe("outbox-spec")

  private def jdbc(path: Path): Connection = DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(path))

  private def exec(path: Path, sql: String*): Unit =
    Using.resource(jdbc(path))(c => Using.resource(c.createStatement())(s => sql.foreach(s.executeUpdate(_): Unit)))

  private def version(path: Path): Int =
    Using.resource(jdbc(path)) { c =>
      Using.resource(c.createStatement())(s =>
        Using.resource(s.executeQuery("SELECT MAX(version) FROM llm4s_checkpoint_schema")) { r =>
          r.next(); r.getInt(1)
        }
      )
    }

  private def submit(store: SqliteCheckpointer, thread: String, webhook: Option[WebhookName]): EntryId =
    store.runQueue
      .submit(Submission(ThreadId(thread), agent, QueuedInput.query("q")).withWebhook(webhook))
      .value
      .entryId

  /** Takes the entry `submit` queued last on its own thread, and records an attempt. */
  private def leased(store: SqliteCheckpointer): Lease =
    val l = store.runQueue.take(TakeRequest("worker", Set(agent), 30.seconds)).value.value
    store.runQueue.recordAttempt(l.lease, RunId(s"run-${java.util.UUID.randomUUID()}")).value
    l.lease

  "A version-17 file" should "open at the current version, its entries naming no webhook, and keep one named after" in {
    val db    = SqliteFiles.fresh()
    val clock = ManualClock(start)
    val first = SqliteFiles.opened(db, clock)
    val old   = submit(first, "v17-a", None)
    first.close()
    SqliteWebhookOutboxSpec.asVersionSeventeen(db)
    version(db) shouldBe 17

    val reopened = SqliteFiles.opened(db, clock)
    version(db) shouldBe SqliteSchema.Current
    reopened.runQueue.entry(None, old).value.webhook shouldBe None
    // the old entry closes with no delivery
    reopened.runQueue.close(leased(reopened), EntryOutcome.Done(None, None)).value
    reopened.webhookOutbox.delivery(None, old).value shouldBe None
    // a new one naming a webhook is kept, and its close writes the delivery
    val named = submit(reopened, "v17-b", Some(hook))
    reopened.runQueue.entry(None, named).value.webhook shouldBe Some(hook)
    reopened.runQueue.close(leased(reopened), EntryOutcome.Done(None, None)).value
    val d = reopened.webhookOutbox.delivery(None, named).value.value
    d.webhook shouldBe hook
    d.state shouldBe DeliveryState.Pending
    reopened.close()
  }

  "Closing an entry" should "roll back, with the entry still open under its lease, when its delivery cannot be written" in {
    val db    = SqliteFiles.fresh()
    val clock = ManualClock(start)
    val store = SqliteFiles.opened(db, clock)
    val id    = submit(store, "rollback", Some(hook))
    val lease = leased(store)
    // a row already holding the entry's delivery: the close's insert breaks the unique index on entry_id
    exec(
      db,
      s"""INSERT INTO ${SqliteWebhookOutbox.Table}
         |(delivery_id, entry_id, thread_id, agent_id, webhook, payload_json, closed_nanos, state, attempt_count)
         |VALUES (999999, ${id.value}, 'rollback', 'outbox-spec', 'x', '{}', 0, 'delivered', 0)""".stripMargin
    )
    store.runQueue.close(lease, EntryOutcome.Done(None, None)).isLeft shouldBe true
    val entry = store.runQueue.entry(None, id).value
    entry.isOpen shouldBe true
    entry.closedAt shouldBe None
    // the lease is still the entry's, so the worker may close it again once the delivery can be written
    exec(db, s"DELETE FROM ${SqliteWebhookOutbox.Table} WHERE delivery_id = 999999")
    store.runQueue.close(lease, EntryOutcome.Done(None, None)).value.isOpen shouldBe false
    val d = store.webhookOutbox.delivery(None, id).value.value
    d.payload("data")("entryId").num shouldBe id.value.toDouble
    store.close()
  }

  "A delivery" should "be kept across a reopen, as written, and be taken from the reopened store" in {
    val db    = SqliteFiles.fresh()
    val clock = ManualClock(start)
    val first = SqliteFiles.opened(db, clock)
    val id    = submit(first, "durable", Some(hook))
    first.runQueue.close(leased(first), EntryOutcome.Failed(FailureReason.RunFailed("boom"))).value
    val written = first.webhookOutbox.delivery(None, id).value.value
    first.close()
    val reopened = SqliteFiles.opened(db, clock)
    reopened.webhookOutbox.delivery(None, id).value.value shouldBe written
    val taken = reopened.webhookOutbox.take("dispatcher", 30.seconds, 10).value
    taken.map(_.delivery.id) shouldBe Vector(written.id)
    taken.head.delivery.payload shouldBe written.payload
    reopened.close()
  }
}

object SqliteWebhookOutboxSpec {

  /** Turns a closed file back into one a version-18 build wrote: no schedules of scheduled runs (#2446). */
  def asVersionEighteen(path: Path): Unit =
    Using.resource(DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(path))) { c =>
      Using.resource(c.createStatement()) { s =>
        Vector(
          "DROP TABLE llm4s_checkpoint_schedule_tombstones",
          "DROP TABLE llm4s_checkpoint_schedule_firings",
          "DROP TABLE llm4s_checkpoint_schedules",
          "UPDATE llm4s_checkpoint_schema SET version = 18"
        ).foreach(s.executeUpdate(_): Unit)
      }
    }

  /**
   * Turns a closed file back into one a version-17 build wrote: no webhook outbox, no webhook on queue entries, and
   * none of what later versions add ([[asVersionEighteen]]).
   */
  def asVersionSeventeen(path: Path): Unit =
    asVersionEighteen(path)
    Using.resource(DriverManager.getConnection(SqliteCheckpointer.jdbcUrl(path))) { c =>
      Using.resource(c.createStatement()) { s =>
        Vector(
          s"DROP TABLE ${SqliteWebhookOutbox.Table}",
          "ALTER TABLE llm4s_checkpoint_queue_entries DROP COLUMN webhook",
          "DELETE FROM llm4s_checkpoint_meta WHERE key = 'last_delivery'",
          "UPDATE llm4s_checkpoint_schema SET version = 17"
        ).foreach(s.executeUpdate(_): Unit)
      }
    }
}
