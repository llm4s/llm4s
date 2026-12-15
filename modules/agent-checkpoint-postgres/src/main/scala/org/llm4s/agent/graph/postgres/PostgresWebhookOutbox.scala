package org.llm4s.agent.graph.postgres

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.*
import org.llm4s.error.ValidationError
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result

import java.sql.{ Connection, ResultSet }
import java.time.Instant
import scala.concurrent.duration.{ Duration, FiniteDuration }

/**
 * The [[org.llm4s.agent.service.WebhookOutbox WebhookOutbox]] of a [[PostgresCheckpointer]]
 * (`PostgresCheckpointer.webhookOutbox`, #2447): deliveries in the store's schema (version 13), which its run queue
 * writes in the transaction that closes an entry ([[PostgresWebhookOutbox.write]]), so a close never commits without
 * its delivery. Each call is one transaction on a pooled connection, bounded as the store's calls are. Leases expire,
 * and settles are stamped, by the database's clock (rule 1). A take leases its rows `FOR UPDATE SKIP LOCKED`, so
 * dispatchers on several machines skip each other's deliveries rather than wait, and never lease one twice; a call
 * under a lease locks the delivery's row first, so it is fenced by the lease token in its own transaction.
 */
final private[postgres] class PostgresWebhookOutbox(store: PostgresCheckpointer) extends WebhookOutbox:

  import PostgresCheckpointer.*
  import PostgresWebhookOutbox.*

  private val t                                   = store.t
  private given PostgresCheckpointer.ErrorContext = store.errorContext

  def take(holder: String, ttl: FiniteDuration, limit: Int): Result[Vector[LeasedDelivery]] =
    if limit < 1 then Left(ValidationError("limit", s"limit must be at least 1, was $limit"))
    else if ttl <= Duration.Zero then Left(ValidationError("ttl", s"ttl must be positive, was $ttl"))
    else
      store.writing("webhook.take") { c =>
        val now     = micros(store.clockNow(c))
        val expires = micros(now.plusNanos(ttl.toNanos))
        // each attempt is counted before the dispatcher sends anything
        val leased = query(c, Sql.takeDeliveries(t), holder, expires, now, now, limit)(r => raw(r) -> r.getLong(15))
        // the update answers its rows in no order: the earliest due first, as they were chosen
        val ordered = leased.sortBy { (row, _) =>
          val due = row.nextAttempt.getOrElse(Instant.EPOCH)
          (due.getEpochSecond, due.getNano, row.id)
        }
        sequence(ordered.map { (row, token) =>
          decoded(row).map(d => LeasedDelivery(d, DeliveryLease(d.id, LeaseToken(token), expires), now))
        })
      }

  def settle(lease: DeliveryLease, result: DeliveryResult): Result[WebhookDelivery] =
    store.writing("webhook.settle") { c =>
      val id = lease.deliveryId.value
      if query(c, Sql.currentDeliveryLease(t), id, lease.token.value)(_ => ()).isEmpty then
        Left(QueueError.DeliveryLeaseLost(lease.deliveryId, lease.token))
      else
        val now = store.clockNow(c)
        result match
          case DeliveryResult.Delivered             => update(c, Sql.settleDelivered(t), micros(now), id)
          case DeliveryResult.Retry(after, failure) =>
            // due `after` from now, by the database's clock: the attempt's own length is not counted against it
            val wait = if after > Duration.Zero then after else Duration.Zero
            update(c, Sql.settleRetry(t), micros(now.plusNanos(wait.toNanos)), failure, id)
          case DeliveryResult.Dead(reason) => update(c, Sql.settleDead(t), reason, micros(now), id)
        read(c, id)
    }

  def delivery(tenantId: Option[TenantId], entryId: EntryId): Result[Option[WebhookDelivery]] =
    store.reading("webhook.delivery") { c =>
      val tenant = tenantId.map(_.value)
      query(c, Sql.deliveryOfEntry(t), entryId.value, tenant, tenant)(raw).headOption match
        case None      => Right(None)
        case Some(row) => decoded(row).map(Some(_))
    }

  def redeliver(tenantId: Option[TenantId], deliveryId: DeliveryId): Result[WebhookDelivery] =
    store.writing("webhook.redeliver") { c =>
      val tenant = tenantId.map(_.value)
      // another tenant's delivery is as unknown as a missing one (rule 9)
      query(c, Sql.lockedDeliveryState(t), deliveryId.value, tenant, tenant)(_.getString(1)).headOption match
        case None => Left(QueueError.DeliveryNotFound(deliveryId))
        case Some("dead") =>
          update(c, Sql.redeliver(t), micros(store.clockNow(c)), deliveryId.value)
          read(c, deliveryId.value)
        case Some(_) =>
          Left(ValidationError("deliveryId", s"delivery ${deliveryId.value} is not dead, so it is not redelivered"))
    }

  def depth: Result[QueueDepth] =
    store.reading("webhook.depth") { c =>
      val now = store.clockNow(c)
      val (waiting, leased, oldest) = query(c, Sql.deliveryDepth(t), now, now, now)(r =>
        (r.getLong(1), r.getLong(2), Option(r.getObject(3)).map(_ => instant(r, 3)))
      ).head
      Right(QueueDepth(waiting, leased, oldest.map(QueueDepth.age(_, now))))
    }

  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] =
    if limit <= 0 then Right(0)
    else
      store.writing("webhook.reclaim") { c =>
        // settled only: a pending delivery is never reclaimed, however old
        Right(updated(c, Sql.reclaimDeliveries(t), store.clockNow(c).minusNanos(lifetime.toNanos), limit))
      }

  private def read(c: Connection, id: Long): Result[WebhookDelivery] =
    decoded(query(c, Sql.delivery(t), id)(raw).head)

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
        row.closed,
        state,
        row.attempts,
        row.nextAttempt,
        row.lastFailure,
        row.settled
      )
    }

private[postgres] object PostgresWebhookOutbox:

  import PostgresCheckpointer.*

  val Columns: String =
    """delivery_id, entry_id, thread_id, agent_id, tenant_id, webhook, payload_json, trace_parent, closed_at, state,
      |attempt_count, next_attempt_at, last_failure, settled_at""".stripMargin

  final case class Raw(
    id: Long,
    entryId: Long,
    threadId: String,
    agentId: String,
    tenantId: Option[String],
    webhook: String,
    payload: String,
    traceParent: Option[String],
    closed: Instant,
    state: String,
    attempts: Int,
    nextAttempt: Option[Instant],
    lastFailure: Option[String],
    settled: Option[Instant]
  )

  def raw(r: ResultSet): Raw =
    def at(i: Int): Option[Instant] = Option(r.getObject(i)).map(_ => instant(r, i))
    Raw(
      r.getLong(1),
      r.getLong(2),
      r.getString(3),
      r.getString(4),
      Option(r.getString(5)),
      r.getString(6),
      r.getString(7),
      Option(r.getString(8)),
      instant(r, 9),
      r.getString(10),
      r.getInt(11),
      at(12),
      Option(r.getString(13)),
      at(14)
    )

  /**
   * Writes the delivery of `entry`, just closed in the caller's write transaction, if its submission named a webhook:
   * one per entry - the unique index on `entry_id` fails a second, and with it the close - due at its close, its
   * payload built now, once. A failed insert fails the transaction, and the close in it rolls back.
   */
  def write(c: Connection, t: PostgresSchema.Tables, entry: QueueEntry): Unit =
    for
      webhook  <- entry.webhook
      closedAt <- entry.closedAt
    do
      val id = query(c, Sql.nextDeliveryId(t))(_.getLong(1)).head
      update(
        c,
        Sql.insertDelivery(t),
        id,
        entry.id.value,
        entry.threadId.value,
        entry.agentId.value,
        entry.tenantId.map(_.value),
        webhook.value,
        ujson.write(WebhookPayload.of(DeliveryId.unsafe(id), entry), escapeUnicode = true),
        entry.trace.map(_.traceParent),
        closedAt,
        closedAt
      )

  private def sequence[A](results: Vector[Result[A]]): Result[Vector[A]] =
    results.foldLeft[Result[Vector[A]]](Right(Vector.empty))((acc, r) => acc.flatMap(as => r.map(as :+ _)))
