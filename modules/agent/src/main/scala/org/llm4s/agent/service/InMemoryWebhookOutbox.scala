package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId, withLock }
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result

import java.time.{ Clock, Instant }
import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable
import scala.concurrent.duration.{ Duration, FiniteDuration }

/**
 * The [[WebhookOutbox]] of an `InMemoryCheckpointer` (`InMemoryCheckpointer.webhookOutbox`, #2447): deliveries in
 * memory, under the checkpointer's own lock, which its run queue writes as it closes an entry, so a close and its
 * delivery are one step. Leases and due times are judged, and settles stamped, by its clock. Its calls take only each
 * other's brief turn at the lock, so each returns at once.
 */
@Experimental
final class InMemoryWebhookOutbox private[agent] (clock: Clock, lock: ReentrantLock) extends WebhookOutbox:

  final private case class Held(token: Long, expiresAt: Instant)

  final private case class Row(
    id: Long,
    entryId: EntryId,
    threadId: ThreadId,
    agentId: AgentId,
    tenantId: Option[TenantId],
    webhook: WebhookName,
    /** The body as written once, at the close: every attempt sends these bytes. */
    payload: String,
    trace: Option[TraceContext],
    closedAt: Instant,
    state: DeliveryState,
    attempts: Int,
    nextAttemptAt: Option[Instant],
    lastFailure: Option[String],
    lease: Option[Held],
    settledAt: Option[Instant]
  )

  private val rows      = mutable.Map.empty[Long, Row]
  private val byEntry   = mutable.Map.empty[Long, Long]
  private var lastId    = 0L
  private var lastLease = 0L

  /** Pending deliveries by when they are due, then id: what `take` reads from the front of. */
  private val due = mutable.TreeSet.empty[(Instant, Long)]

  /** Settled deliveries by when they were settled, then id: what `reclaim` takes from the front of. */
  private val settledOrder = mutable.TreeSet.empty[(Instant, Long)]

  private def view(row: Row): WebhookDelivery =
    WebhookDelivery(
      DeliveryId.unsafe(row.id),
      row.entryId,
      row.threadId,
      row.agentId,
      row.tenantId,
      row.webhook,
      ujson.read(row.payload),
      row.trace,
      row.closedAt,
      row.state,
      row.attempts,
      row.nextAttemptAt,
      row.lastFailure,
      row.settledAt
    )

  /** Replaces `before` with `row`, keeping the due and settled indexes in step. */
  private def store(before: Option[Row], row: Row): Unit =
    before.foreach { b =>
      b.nextAttemptAt.foreach(at => due -= (at -> b.id))
      b.settledAt.foreach(at => settledOrder -= (at -> b.id))
    }
    rows.update(row.id, row)
    if row.state == DeliveryState.Pending then row.nextAttemptAt.foreach(at => due += (at -> row.id))
    row.settledAt.foreach(at => settledOrder += (at -> row.id))

  /**
   * Writes the delivery of `entry`, just closed by the run queue under the lock, if its submission named a webhook:
   * one per entry, due at its close, its payload built now.
   *
   * An entry that has a delivery already keeps it, and this call writes nothing. The SQL stores differ: their unique
   * index on the entry fails the second write, and with it the close. No caller sees the difference, as every run
   * queue refuses to close an entry twice (`WebhookOutboxContract`).
   */
  private[agent] def closed(entry: QueueEntry): Unit =
    for
      webhook  <- entry.webhook
      closedAt <- entry.closedAt
      if !byEntry.contains(entry.id.value)
    do
      lastId += 1
      val row = Row(
        lastId,
        entry.id,
        entry.threadId,
        entry.agentId,
        entry.tenantId,
        webhook,
        ujson.write(WebhookPayload.of(DeliveryId.unsafe(lastId), entry)),
        entry.trace,
        closedAt,
        DeliveryState.Pending,
        0,
        Some(closedAt),
        None,
        None,
        None
      )
      store(None, row)
      byEntry.update(entry.id.value, row.id)

  private def live(row: Row, now: Instant): Boolean = row.lease.exists(l => now.isBefore(l.expiresAt))

  def take(holder: String, ttl: FiniteDuration, limit: Int): Result[Vector[LeasedDelivery]] =
    if limit < 1 then Left(ValidationError("limit", s"limit must be at least 1, was $limit"))
    else if ttl <= Duration.Zero then Left(ValidationError("ttl", s"ttl must be positive, was $ttl"))
    else
      withLock(lock) {
        val now = clock.instant()
        val takeable = due.iterator
          .takeWhile((at, _) => !at.isAfter(now))
          .map((_, id) => rows(id))
          .filter(!live(_, now))
          .take(limit)
          .toVector
        Right(takeable.map { row =>
          lastLease += 1
          val held   = Held(lastLease, now.plusNanos(ttl.toNanos))
          val leased = row.copy(attempts = row.attempts + 1, lease = Some(held))
          store(Some(row), leased)
          val lease = DeliveryLease(DeliveryId.unsafe(row.id), LeaseToken(held.token), held.expiresAt)
          LeasedDelivery(view(leased), lease, now)
        })
      }

  def settle(lease: DeliveryLease, result: DeliveryResult): Result[WebhookDelivery] = withLock(lock) {
    rows.get(lease.deliveryId.value).filter(_.lease.exists(_.token == lease.token.value)) match
      case None => Left(QueueError.DeliveryLeaseLost(lease.deliveryId, lease.token))
      case Some(row) =>
        val now = clock.instant()
        val settled = result match
          case DeliveryResult.Delivered =>
            row.copy(state = DeliveryState.Delivered, nextAttemptAt = None, lease = None, settledAt = Some(now))
          case DeliveryResult.Retry(after, failure) =>
            val wait = if after > Duration.Zero then after else Duration.Zero
            row.copy(nextAttemptAt = Some(now.plusNanos(wait.toNanos)), lastFailure = Some(failure), lease = None)
          case DeliveryResult.Dead(reason) =>
            row.copy(
              state = DeliveryState.Dead(reason),
              nextAttemptAt = None,
              lastFailure = Some(reason),
              lease = None,
              settledAt = Some(now)
            )
        store(Some(row), settled)
        Right(view(settled))
  }

  def delivery(tenantId: Option[TenantId], entryId: EntryId): Result[Option[WebhookDelivery]] = withLock(lock) {
    Right(byEntry.get(entryId.value).flatMap(rows.get).filter(_.tenantId == tenantId).map(view))
  }

  def redeliver(tenantId: Option[TenantId], deliveryId: DeliveryId): Result[WebhookDelivery] = withLock(lock) {
    rows.get(deliveryId.value).filter(_.tenantId == tenantId) match
      case None => Left(QueueError.DeliveryNotFound(deliveryId))
      case Some(row) =>
        row.state match
          case DeliveryState.Dead(_) =>
            val again =
              row.copy(state = DeliveryState.Pending, nextAttemptAt = Some(clock.instant()), settledAt = None)
            store(Some(row), again)
            Right(view(again))
          case _ =>
            Left(ValidationError("deliveryId", s"delivery ${deliveryId.value} is not dead, so it is not redelivered"))
  }

  def depth: Result[QueueDepth] = withLock(lock) {
    val now               = clock.instant()
    val (leased, waiting) = due.iterator.map((_, id) => rows(id)).toVector.partition(live(_, now))
    Right(
      QueueDepth(
        waiting.size.toLong,
        leased.size.toLong,
        waiting.map(_.closedAt).minOption.map(QueueDepth.age(_, now))
      )
    )
  }

  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] = withLock(lock) {
    val cutoff  = clock.instant().minusNanos(lifetime.toNanos)
    val expired = settledOrder.iterator.takeWhile((at, _) => !at.isAfter(cutoff)).take(math.max(limit, 0)).toVector
    expired.foreach { (at, id) =>
      settledOrder -= (at -> id)
      rows.remove(id).foreach(row => byEntry.remove(row.entryId.value))
    }
    Right(expired.size)
  }
