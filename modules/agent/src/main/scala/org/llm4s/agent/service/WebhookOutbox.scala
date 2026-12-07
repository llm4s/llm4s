package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.annotation.Experimental
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/**
 * Where a webhook delivery stands (#2447): `Pending` until a dispatcher settles it `Delivered`, or `Dead` with why -
 * a response that will not change on a retry, or no success within the retry window. A dead delivery can be made
 * pending again ([[WebhookOutbox.redeliver]]).
 */
@Experimental
enum DeliveryState:
  case Pending
  case Delivered
  case Dead(reason: String)

/**
 * What a dispatcher reports of one attempt at a delivery ([[WebhookOutbox.settle]], #2447): `Delivered` on a 2xx;
 * `Retry` after `after` - computed by the store from its own clock - with the attempt's `failure`; `Dead` to give up,
 * with why.
 */
@Experimental
enum DeliveryResult:
  case Delivered
  case Retry(after: FiniteDuration, failure: String)
  case Dead(reason: String)

/**
 * One webhook delivery (#2447, run-completion webhooks design, Decision 2): written by the store in the transaction
 * (or under the lock) that closes queue entry `entryId`, when its submission named `webhook`, and self-contained, so it
 * outlives the entry. `payload` is the JSON body every attempt sends, built once when the delivery was written
 * (Decision 4); `trace` is the entry's trace context; `closedAt` the entry's close time by the store's clock.
 * `attempts` counts the takes that leased it, each counted before anything is sent; `nextAttemptAt` is when it is due,
 * by the store's clock, while it is pending; `lastFailure` the last failed attempt's failure; `settledAt` when it was
 * settled `Delivered` or `Dead`. Holds no URL, no secret and no message content.
 */
@Experimental
final case class WebhookDelivery private (
  id: DeliveryId,
  entryId: EntryId,
  threadId: ThreadId,
  agentId: AgentId,
  tenantId: Option[TenantId],
  webhook: WebhookName,
  payload: ujson.Value,
  trace: Option[TraceContext],
  closedAt: Instant,
  state: DeliveryState,
  attempts: Int,
  nextAttemptAt: Option[Instant],
  lastFailure: Option[String],
  settledAt: Option[Instant]
):
  def withId(i: DeliveryId): WebhookDelivery                  = copy(id = i)
  def withEntryId(e: EntryId): WebhookDelivery                = copy(entryId = e)
  def withThreadId(t: ThreadId): WebhookDelivery              = copy(threadId = t)
  def withAgentId(a: AgentId): WebhookDelivery                = copy(agentId = a)
  def withTenantId(t: TenantId): WebhookDelivery              = withTenantId(Some(t))
  def withTenantId(t: Option[TenantId]): WebhookDelivery      = copy(tenantId = t)
  def withWebhook(w: WebhookName): WebhookDelivery            = copy(webhook = w)
  def withPayload(p: ujson.Value): WebhookDelivery            = copy(payload = p)
  def withTrace(t: TraceContext): WebhookDelivery             = withTrace(Some(t))
  def withTrace(t: Option[TraceContext]): WebhookDelivery     = copy(trace = t)
  def withClosedAt(at: Instant): WebhookDelivery              = copy(closedAt = at)
  def withState(s: DeliveryState): WebhookDelivery            = copy(state = s)
  def withAttempts(n: Int): WebhookDelivery                   = copy(attempts = n)
  def withNextAttemptAt(at: Instant): WebhookDelivery         = withNextAttemptAt(Some(at))
  def withNextAttemptAt(at: Option[Instant]): WebhookDelivery = copy(nextAttemptAt = at)
  def withLastFailure(f: String): WebhookDelivery             = withLastFailure(Some(f))
  def withLastFailure(f: Option[String]): WebhookDelivery     = copy(lastFailure = f)
  def withSettledAt(at: Instant): WebhookDelivery             = withSettledAt(Some(at))
  def withSettledAt(at: Option[Instant]): WebhookDelivery     = copy(settledAt = at)

@Experimental
object WebhookDelivery:
  def apply(
    id: DeliveryId,
    entryId: EntryId,
    threadId: ThreadId,
    agentId: AgentId,
    tenantId: Option[TenantId],
    webhook: WebhookName,
    payload: ujson.Value,
    trace: Option[TraceContext],
    closedAt: Instant,
    state: DeliveryState = DeliveryState.Pending,
    attempts: Int = 0,
    nextAttemptAt: Option[Instant] = None,
    lastFailure: Option[String] = None,
    settledAt: Option[Instant] = None
  ): WebhookDelivery =
    new WebhookDelivery(
      id,
      entryId,
      threadId,
      agentId,
      tenantId,
      webhook,
      payload,
      trace,
      closedAt,
      state,
      attempts,
      nextAttemptAt,
      lastFailure,
      settledAt
    )

/**
 * A lease on a pending delivery, as [[WebhookOutbox.take]] grants it (#2447): its holder may settle the delivery for as
 * long as no other lease replaced it - expiry, by the store's clock, only lets another dispatcher take it over. `token`
 * is greater than every lease token the store issued for the delivery before.
 */
@Experimental
final case class DeliveryLease(deliveryId: DeliveryId, token: LeaseToken, expiresAt: Instant)

/**
 * A delivery [[WebhookOutbox.take]] leased, with its lease, and the store's time at the take (`takenAt`), which the
 * attempt's signature is dated by (Decision 5).
 */
@Experimental
final case class LeasedDelivery(delivery: WebhookDelivery, lease: DeliveryLease, takenAt: Instant)

/**
 * The webhook outbox (#2447, run-completion webhooks design, Decisions 2 and 7): the deliveries a store's run queue
 * writes as it closes entries, which dispatchers on any machine take, send and settle, at least once. A store's outbox
 * lives in the same database as its queue - `InMemoryCheckpointer.webhookOutbox` - and is written only by the queue's
 * closes: one delivery for each entry whose submission named a webhook, in the transaction (or under the lock) that
 * closes it, so an entry never closes without its delivery and no delivery exists for an entry that did not close.
 *
 * Implementations must be safe to call from several threads and processes, and must:
 *
 *  - '''take''' up to `limit` pending deliveries that are due by the store's clock and hold no lease or an expired one,
 *    the earliest due first, leasing each to `holder` for `ttl` with a token greater than every one issued for it, and
 *    counting the attempt (`attempts + 1`) before answering; skip-locked where the store can;
 *  - '''settle''' under a lease only while it is the delivery's current one, expired or not, refusing any other with
 *    [[QueueError.DeliveryLeaseLost]]: `Delivered` and `Dead` end it, stamped by the store's clock; `Retry` makes it due
 *    `after` from now, by the store's clock, keeping its failure;
 *  - '''scope by tenant''' (rule 9): [[delivery]] and [[redeliver]] answer for the caller's tenant only, another
 *    tenant's being as unknown as a missing one ([[QueueError.DeliveryNotFound]]); [[take]], [[depth]] and
 *    [[reclaim]] are the operator's, store-wide;
 *  - '''keep''' every delivery until it is settled and then `lifetime` more: [[reclaim]] never removes a pending one.
 *
 * `WebhookOutboxContract` in `llm4s-agent-testkit` is the executable form of this contract.
 */
@Experimental
trait WebhookOutbox:

  /** Leases up to `limit` due deliveries to `holder` for `ttl`; see the class doc. A `limit` below 1 is refused. */
  def take(holder: String, ttl: FiniteDuration, limit: Int): Result[Vector[LeasedDelivery]]

  /** Settles `lease`'s delivery with `result` and answers it; refused unless `lease` is current. */
  def settle(lease: DeliveryLease, result: DeliveryResult): Result[WebhookDelivery]

  /** The delivery of entry `entryId`, if it has one and it is `tenantId`'s. */
  def delivery(tenantId: Option[TenantId], entryId: EntryId): Result[Option[WebhookDelivery]]

  /**
   * Makes `tenantId`'s dead delivery `deliveryId` pending again, due now, under the same id; a pending or delivered one
   * is a `ValidationError`, and another tenant's or a missing one [[QueueError.DeliveryNotFound]].
   */
  def redeliver(tenantId: Option[TenantId], deliveryId: DeliveryId): Result[WebhookDelivery]

  /**
   * How many pending deliveries wait and how many are leased, by the store's clock, and how long the oldest waiting
   * one has been waiting since its entry closed. Store-wide.
   */
  def depth: Result[QueueDepth]

  /** Removes up to `limit` deliveries settled `lifetime` or more ago, oldest first; never a pending one. */
  def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int]

/**
 * The body of a webhook delivery, version 1 (#2447, run-completion webhooks design, Decision 4): ids and the outcome,
 * no message content. Built once, when the delivery is written.
 */
private[llm4s] object WebhookPayload:

  /** The payload's `type`. */
  val Type: String = "llm4s.run.closed"

  /** The payload's `version`. */
  val Version: Int = 1

  /** The most characters of a failure message or cancel note the payload carries. */
  val MaxText: Int = 2000

  /** The payload of delivery `id` for `entry`, which is closed. */
  def of(id: DeliveryId, entry: QueueEntry): ujson.Value =
    val data = ujson.Obj(
      "entryId"  -> ujson.Num(entry.id.value.toDouble),
      "threadId" -> entry.threadId.value,
      "agentId"  -> entry.agentId.value
    )
    entry.tenantId.foreach(t => data("tenantId") = t.value)
    entry.submissionKey.foreach(k => data("submissionKey") = k.value)
    data("submittedAt") = entry.submittedAt.toString
    data("runIds") = ujson.Arr.from(entry.attempts.map(a => ujson.Str(a.runId.value)))
    data("outcome") = entry.outcome.fold[ujson.Value](ujson.Null)(o => EntryOutcome.toJson(bounded(o)))
    data("closedAtSeq") = ujson.Num(entry.closedAtSeq.getOrElse(0L).toDouble)
    ujson.Obj(
      "type"      -> Type,
      "version"   -> ujson.Num(Version.toDouble),
      "id"        -> id.value.toString,
      "timestamp" -> entry.closedAt.fold("")(_.toString),
      "data"      -> data
    )

  /** `outcome` with each failure message and cancel note cut to [[MaxText]] characters. */
  private def bounded(outcome: EntryOutcome): EntryOutcome = outcome match
    case EntryOutcome.Failed(FailureReason.RunFailed(m))  => EntryOutcome.Failed(FailureReason.RunFailed(cut(m)))
    case EntryOutcome.Failed(FailureReason.Unrunnable(m)) => EntryOutcome.Failed(FailureReason.Unrunnable(cut(m)))
    case EntryOutcome.Failed(FailureReason.OutputInvalid(errors)) =>
      EntryOutcome.Failed(FailureReason.OutputInvalid(errors.map(cut)))
    case EntryOutcome.Cancelled(CancelReason.Requested(note)) =>
      EntryOutcome.Cancelled(CancelReason.Requested(note.map(cut)))
    case other => other

  /** `text`'s first [[MaxText]] characters, never ending inside a surrogate pair. */
  private def cut(text: String): String =
    if text.length <= MaxText then text
    else text.substring(0, if Character.isHighSurrogate(text.charAt(MaxText - 1)) then MaxText - 1 else MaxText)
