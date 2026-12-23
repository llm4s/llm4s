package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.error.ValidationError
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result

import java.sql.{ Connection, ResultSet }
import java.time.Clock
import scala.concurrent.duration.{ Duration, FiniteDuration }

/**
 * The [[org.llm4s.agent.service.WebhookOutbox WebhookOutbox]] of a [[SqliteCheckpointer]]
 * (`SqliteCheckpointer.webhookOutbox`, #2447): deliveries in the store's file (schema version 18), which its run
 * queue writes in the transaction that closes an entry ([[SqliteWebhookOutbox.write]]), so a close never commits
 * without its delivery. Each call is one transaction over the store's connection, bounded as the store's calls are.
 * Leases expire, and settles are stamped, by the store's clock; a write transaction holds the file's lock, so two
 * outboxes over one file never lease one delivery twice.
 */
final private[sqlite] class SqliteWebhookOutbox(store: SqliteCheckpointer, clock: Clock) extends WebhookOutbox:

  import SqliteCheckpointer.*
  import SqliteWebhookOutbox.*

  private given SqliteCheckpointer.ErrorContext = store.errorContext

  def take(holder: String, ttl: FiniteDuration, limit: Int): Result[Vector[LeasedDelivery]] =
    if limit < 1 then Left(ValidationError("limit", s"limit must be at least 1, was $limit"))
    else if ttl <= Duration.Zero then Left(ValidationError("ttl", s"ttl must be positive, was $ttl"))
    else
      store.writing("webhook.take") { c =>
        val now     = epochNanos(clock.instant())
        val expires = epochNanos(fromEpochNanos(now).plusNanos(ttl.toNanos))
        // the earliest due first, by the pending index; an expired lease is taken over
        val due = query(
          c,
          s"""SELECT delivery_id FROM $Table
             |WHERE state = 'pending' AND next_attempt_nanos <= ? AND (lease_token IS NULL OR lease_expires_nanos <= ?)
             |ORDER BY next_attempt_nanos, delivery_id LIMIT ?""".stripMargin,
          now,
          now,
          limit
        )(_.getLong(1))
        sequence(due.map { id =>
          val token = bump(c, "last_lease")
          // the attempt is counted before the dispatcher sends anything
          update(
            c,
            s"""UPDATE $Table SET lease_holder = ?, lease_token = ?, lease_expires_nanos = ?,
               |  attempt_count = attempt_count + 1
               |WHERE delivery_id = ?""".stripMargin,
            holder,
            token,
            expires,
            id
          )
          read(c, id).map { d =>
            LeasedDelivery(d, DeliveryLease(d.id, LeaseToken(token), fromEpochNanos(expires)), fromEpochNanos(now))
          }
        })
      }

  def settle(lease: DeliveryLease, result: DeliveryResult): Result[WebhookDelivery] =
    store.writing("webhook.settle") { c =>
      val current = query(
        c,
        s"SELECT 1 FROM $Table WHERE delivery_id = ? AND lease_token = ?",
        lease.deliveryId.value,
        lease.token.value
      )(_ => ()).nonEmpty
      if !current then Left(QueueError.DeliveryLeaseLost(lease.deliveryId, lease.token))
      else
        val now = clock.instant()
        result match
          case DeliveryResult.Delivered =>
            update(
              c,
              s"""UPDATE $Table SET state = 'delivered', next_attempt_nanos = NULL, lease_holder = NULL,
                 |  lease_token = NULL, lease_expires_nanos = NULL, settled_nanos = ?
                 |WHERE delivery_id = ?""".stripMargin,
              epochNanos(now),
              lease.deliveryId.value
            )
          case DeliveryResult.Retry(after, failure) =>
            // due `after` from now, by the store's clock: the attempt's own length is not counted against it
            val wait = if after > Duration.Zero then after else Duration.Zero
            update(
              c,
              s"""UPDATE $Table SET next_attempt_nanos = ?, last_failure = ?, lease_holder = NULL, lease_token = NULL,
                 |  lease_expires_nanos = NULL
                 |WHERE delivery_id = ?""".stripMargin,
              epochNanos(now.plusNanos(wait.toNanos)),
              failure,
              lease.deliveryId.value
            )
          case DeliveryResult.Dead(reason) =>
            update(
              c,
              s"""UPDATE $Table SET state = 'dead', next_attempt_nanos = NULL, last_failure = ?, lease_holder = NULL,
                 |  lease_token = NULL, lease_expires_nanos = NULL, settled_nanos = ?
                 |WHERE delivery_id = ?""".stripMargin,
              reason,
              epochNanos(now),
              lease.deliveryId.value
            )
        read(c, lease.deliveryId.value)
    }

  def delivery(tenantId: Option[TenantId], entryId: EntryId): Result[Option[WebhookDelivery]] =
    store.reading("webhook.delivery") { c =>
      query(
        c,
        s"SELECT $Columns FROM $Table WHERE entry_id = ? AND tenant_id IS ?",
        entryId.value,
        tenantId.map(_.value)
      )(raw).headOption match
        case None      => Right(None)
        case Some(row) => decoded(row).map(Some(_))
    }

  def redeliver(tenantId: Option[TenantId], deliveryId: DeliveryId): Result[WebhookDelivery] =
    store.writing("webhook.redeliver") { c =>
      // another tenant's delivery is as unknown as a missing one (rule 9)
      query(
        c,
        s"SELECT state FROM $Table WHERE delivery_id = ? AND tenant_id IS ?",
        deliveryId.value,
        tenantId.map(_.value)
      )(_.getString(1)).headOption match
        case None => Left(QueueError.DeliveryNotFound(deliveryId))
        case Some("dead") =>
          update(
            c,
            s"""UPDATE $Table SET state = 'pending', next_attempt_nanos = ?, settled_nanos = NULL
               |WHERE delivery_id = ?""".stripMargin,
            epochNanos(clock.instant()),
            deliveryId.value
          )
          read(c, deliveryId.value)
        case Some(_) =>
          Left(ValidationError("deliveryId", s"delivery ${deliveryId.value} is not dead, so it is not redelivered"))
    }

  def depth: Result[QueueDepth] =
    store.reading("webhook.depth") { c =>
      val now  = clock.instant()
      val at   = epochNanos(now)
      val live = "lease_token IS NOT NULL AND lease_expires_nanos > ?"
      val (waiting, leased, oldest) = query(
        c,
        s"""SELECT COALESCE(SUM(CASE WHEN $live THEN 0 ELSE 1 END), 0),
           |  COALESCE(SUM(CASE WHEN $live THEN 1 ELSE 0 END), 0),
           |  MIN(CASE WHEN $live THEN NULL ELSE closed_nanos END)
           |FROM $Table WHERE state = 'pending'""".stripMargin,
        at,
        at,
        at
      )(r => (r.getLong(1), r.getLong(2), Option(r.getObject(3)).map(_ => r.getLong(3)))).head
      Right(QueueDepth(waiting, leased, oldest.map(n => QueueDepth.age(fromEpochNanos(n), now))))
    }

  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] =
    if limit <= 0 then Right(0)
    else
      store.writing("webhook.reclaim") { c =>
        val cutoff = clampedNanos(clock.instant().minusNanos(lifetime.toNanos))
        // settled only: a pending delivery is never reclaimed, however old
        val expired = query(
          c,
          s"""SELECT delivery_id FROM $Table WHERE state <> 'pending' AND settled_nanos <= ?
             |ORDER BY settled_nanos, delivery_id LIMIT ?""".stripMargin,
          cutoff,
          limit
        )(_.getLong(1))
        expired.foreach(id => update(c, s"DELETE FROM $Table WHERE delivery_id = ?", id))
        Right(expired.size)
      }

  private def read(c: Connection, id: Long): Result[WebhookDelivery] =
    decoded(query(c, s"SELECT $Columns FROM $Table WHERE delivery_id = ?", id)(raw).head)

  private def decoded(row: Raw): Result[WebhookDelivery] =
    decoding("webhook", "webhook delivery") {
      val state = row.state match
        case "pending"   => DeliveryState.Pending
        case "delivered" => DeliveryState.Delivered
        case "dead"      => DeliveryState.Dead(row.lastFailure.getOrElse(""))
        case other       => sys.error(s"its state '$other' is unknown")
      WebhookDelivery(
        DeliveryId.unsafe(row.id),
        EntryId.unsafe(row.entryId),
        ThreadId(row.threadId),
        AgentId.unsafe(row.agentId),
        row.tenantId.map(TenantId(_)),
        WebhookName.unsafe(row.webhook),
        ujson.read(row.payload),
        // a trace context is context only: one that cannot be read is dropped, never the delivery
        row.traceParent.flatMap(TraceContext.parse(_).toOption),
        fromEpochNanos(row.closed),
        state,
        row.attempts,
        row.nextAttempt.map(fromEpochNanos),
        row.lastFailure,
        row.settled.map(fromEpochNanos)
      )
    }

private[sqlite] object SqliteWebhookOutbox:

  import SqliteCheckpointer.*

  /** The deliveries' table (schema version 18). */
  val Table: String = "llm4s_checkpoint_webhook_deliveries"

  val Columns: String =
    """delivery_id, entry_id, thread_id, agent_id, tenant_id, webhook, payload_json, trace_parent, closed_nanos, state,
      |attempt_count, next_attempt_nanos, last_failure, settled_nanos""".stripMargin

  final case class Raw(
    id: Long,
    entryId: Long,
    threadId: String,
    agentId: String,
    tenantId: Option[String],
    webhook: String,
    payload: String,
    traceParent: Option[String],
    closed: Long,
    state: String,
    attempts: Int,
    nextAttempt: Option[Long],
    lastFailure: Option[String],
    settled: Option[Long]
  )

  def raw(r: ResultSet): Raw =
    def long(i: Int): Option[Long] = { val v = r.getLong(i); Option.when(!r.wasNull())(v) }
    Raw(
      r.getLong(1),
      r.getLong(2),
      r.getString(3),
      r.getString(4),
      Option(r.getString(5)),
      r.getString(6),
      r.getString(7),
      Option(r.getString(8)),
      r.getLong(9),
      r.getString(10),
      r.getInt(11),
      long(12),
      Option(r.getString(13)),
      long(14)
    )

  /**
   * Writes the delivery of `entry`, just closed in the caller's write transaction, if its submission named a webhook:
   * one per entry - the unique index on `entry_id` fails a second, and with it the close - due at its close, its
   * payload built now, once. A failed insert throws, so the transaction, and the close in it, roll back.
   */
  def write(c: Connection, entry: QueueEntry): Unit =
    for
      webhook  <- entry.webhook
      closedAt <- entry.closedAt
    do
      val id = bump(c, "last_delivery")
      val at = epochNanos(closedAt)
      update(
        c,
        s"""INSERT INTO $Table
           |(delivery_id, entry_id, thread_id, agent_id, tenant_id, webhook, payload_json, trace_parent, closed_nanos,
           | state, attempt_count, next_attempt_nanos)
           |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 0, ?)""".stripMargin,
        id,
        entry.id.value,
        entry.threadId.value,
        entry.agentId.value,
        entry.tenantId.map(_.value),
        webhook.value,
        ujson.write(WebhookPayload.of(DeliveryId.unsafe(id), entry), escapeUnicode = true),
        entry.trace.map(_.traceParent),
        at,
        at
      )

  /** The meta counter `key`, moved on by one, inside the caller's write transaction. */
  private def bump(c: Connection, key: String): Long =
    update(c, "UPDATE llm4s_checkpoint_meta SET value = value + 1 WHERE key = ?", key)
    query(c, "SELECT value FROM llm4s_checkpoint_meta WHERE key = ?", key)(_.getLong(1)).head

  private def sequence[A](results: Vector[Result[A]]): Result[Vector[A]] =
    results.foldLeft[Result[Vector[A]]](Right(Vector.empty))((acc, r) => acc.flatMap(as => r.map(as :+ _)))
