package org.llm4s.agent.service

import org.llm4s.agent.metrics.WebhookMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, ConfigurationError, LLMError, NetworkError, ValidationError }
import org.llm4s.http.{
  HttpClientOptions,
  HttpFailures,
  HttpHeaders,
  HttpMethod,
  HttpRequest,
  Llm4sHttpClient,
  StreamingHttpResponse
}
import org.llm4s.metrics.MetricsCollector
import org.llm4s.security.NetworkSecurity
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.time.{ Clock, ZoneOffset }
import java.net.InetAddress
import java.util.concurrent.{ CompletableFuture, CountDownLatch, Semaphore, ThreadLocalRandom, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import scala.concurrent.duration.*
import scala.util.{ Failure, Success, Try }

/**
 * Sends the deliveries of a [[WebhookOutbox]] (#2447, run-completion webhooks design, Decisions 2 and 5): it takes due
 * deliveries under a lease, POSTs each to the endpoint its webhook name resolves to, and settles it, at most
 * `settings.concurrency` at once. Any number of dispatchers, on any machines, may share one outbox: a lease keeps two
 * from sending one delivery at once, and a dispatcher that dies mid-request leaves its delivery to be taken again when
 * the lease expires, so a delivery is sent at least once and its id (`webhook-id`, and the payload's `id`) is what a
 * receiver discards repeats by. A dispatcher may run beside an `AgentWorker` or alone.
 *
 * For each delivery it takes, it:
 *
 *  1. asks `endpoints` for the delivery's webhook name with its tenant; a name it does not know (or a failure to
 *     answer) is retried, as the configuration may be rolling out;
 *  1. unless the endpoint allows private addresses, checks its URL with `NetworkSecurity.validateUrl` (`https` only,
 *     every resolved address globally reachable): a refused address is dead, a host that does not resolve is retried;
 *  1. POSTs the delivery's stored payload, the same bytes every attempt, with `webhook-id`, `webhook-timestamp` (the
 *     store's time at the take, in seconds) and `webhook-signature` (Standard Webhooks, one `v1` signature per
 *     secret), and `traceparent` when the entry had a trace context; the attempt waits `settings.attemptTimeout` for the
 *     response's headers and never reads its body;
 *  1. settles it under its lease: `Delivered` on any 2xx; `Retry` on a transport failure, a timeout, 408, 429 and 5xx,
 *     after the backoff (`WebhookSettings`) or a longer `Retry-After`, up to `settings.maxBackoff`; `Dead` on any other
 *     status - a redirect is never followed - and on a retry that would fall past `settings.retryFor` from the entry's
 *     close, with the last failure. A delivery taken past that window, such as one made pending again by
 *     `WebhookOutbox.redeliver`, still gets its attempt.
 *
 * No secret, URL path or query reaches a log line, a stored failure or a metric: attempts are logged at DEBUG with the
 * delivery id, the endpoint's name and what happened. Every `settings.deliveryLifetime` is reclaimed on its own
 * schedule, and with a `MetricsCollector` the outbox's depth is sampled for its gauges.
 *
 * The rebinding gap `NetworkSecurity` documents (a host whose DNS answer changes between the check and the connection,
 * as the client resolves the name again to connect) is accepted only for hosts the operator chose, as
 * `WebhookEndpoints.from(config)`'s are. It is not closed for a resolver over URLs that tenants registered: a tenant
 * can point its host at a public address for the check and a private one for the connection, so such an application
 * must restrict the hosts it accepts itself, for example to an allowlist, until
 * [[https://github.com/llm4s/llm4s/issues/3712 #3712]] closes the gap. The address check's name lookup cannot be
 * interrupted, so the dispatcher stops waiting for it after the attempt timeout (at most 10 seconds) and retries the
 * delivery, leaving the lookup's thread to the system resolver's own timeout; the attempt then still fits its lease.
 *
 * Deliveries are sent with a client the dispatcher makes itself and closes on [[shutdown]]:
 * `Llm4sHttpClient.create(HttpClientOptions(settings.network))`, with the application's `llm4s.http` proxy and trust
 * store when the settings came from `WebhookConfigLoader`. That client, the JDK's, follows no redirect, so a 3xx is
 * settled dead and never bounces a delivery past the address check. No public constructor takes a caller's client: one
 * that follows redirects, such as an `SttpLlm4sHttpClient` over a client that follows them, would undo the check. A
 * client parameter comes back when [[https://github.com/llm4s/llm4s/issues/3712 #3712]] gives `Llm4sHttpClient` a
 * no-redirect option the dispatcher can set.
 *
 * @param http the client deliveries are sent with; `private[service]`, for tests' scripted clients. `OwnClient` means
 *             "make one of your own", which the dispatcher closes on [[shutdown]].
 */
@Experimental
final class WebhookDispatcher private[service] (
  outbox: WebhookOutbox,
  endpoints: WebhookEndpoints,
  http: Llm4sHttpClient,
  settings: WebhookSettings,
  metrics: MetricsCollector
):
  import WebhookDispatcher.*

  /**
   * A dispatcher that sends with a client of its own (see the class's `http` note), built from `settings.network`.
   */
  def this(
    outbox: WebhookOutbox,
    endpoints: WebhookEndpoints,
    settings: WebhookSettings = WebhookSettings.default,
    metrics: MetricsCollector = MetricsCollector.noop
  ) = this(outbox, endpoints, WebhookDispatcher.OwnClient, settings, metrics)

  /** The lease holder this dispatcher takes deliveries as. */
  val holder: String = s"webhooks-${java.util.UUID.randomUUID().toString.take(8)}"

  private val meter  = new WebhookMetrics(metrics)
  private val owned  = http eq OwnClient
  private val client = if owned then Llm4sHttpClient.create(HttpClientOptions(settings.network)) else http

  @volatile private var closedOwn = false

  /** Whether the dispatcher made its client itself, and has closed it: for tests. */
  private[service] def ownsClient: Boolean   = owned
  private[service] def clientClosed: Boolean = closedOwn
  private val state                          = new AtomicReference[State](State.NotStarted)
  private val stopping                       = new CountDownLatch(1)
  private val permits                        = new Semaphore(settings.concurrency)
  private val threads                        = new AtomicReference[Vector[Thread]](Vector.empty)

  /** The share of a backoff its jitter takes off, from 0 to 1 (of the 20% at most); random, a seam for tests. */
  @volatile private[service] var jitter: () => Double = () => ThreadLocalRandom.current().nextDouble()

  /** The address check of an endpoint's URL: `NetworkSecurity.validateUrl`, `https` only; a seam for tests. */
  @volatile private[service] var lookup: String => Result[Seq[InetAddress]] =
    url => NetworkSecurity.validateUrl(url, Set.empty, Set("https"))

  /** How often settled deliveries are reclaimed, and the longest a reclaim that threw waits; a seam for tests. */
  @volatile private[service] var reclaimEvery: FiniteDuration = ReclaimEvery

  // ---- life ----

  /** Starts taking and sending deliveries, and the reclaim and depth schedule. Once only. */
  def start(): Unit =
    if state.compareAndSet(State.NotStarted, State.Running) then
      val loop  = Thread.ofVirtual().name(s"llm4s-$holder").start(() => takeLoop())
      val house = Thread.ofVirtual().name(s"llm4s-$holder-housekeeping").start(() => housekeepingLoop())
      threads.set(Vector(loop, house))
      logger.info(s"Webhook dispatcher $holder started")

  /**
   * Stops taking deliveries and waits up to the attempt timeout (plus a second) for the attempts in flight. One that
   * has not finished by then keeps its lease, which expires, and its delivery is taken again. Returns at once on a
   * dispatcher never started or already stopped; a stopped dispatcher does not start again. The client the dispatcher
   * made itself is closed (a test's scripted client stays open). On JDK 21 and later, closing the JDK client waits for
   * its exchanges in flight, so a shutdown can run past the attempt timeout plus a second, by up to the attempt
   * timeout again. Called on an interrupted thread, it stops the same way and returns with the interrupt still set.
   */
  def shutdown(): Unit =
    if state.compareAndSet(State.NotStarted, State.Stopped) then closeOwned()
    else if state.compareAndSet(State.Running, State.Stopped) then
      // Taken off the thread and set again on return: left on it, a wait threw it out of the stop (Try does not catch
      // InterruptedException), and the client the dispatcher made was never closed.
      val interrupted = new AtomicBoolean(Thread.interrupted())
      def keeping[A](waiting: => A, instead: A): A =
        CancelledError.catchInterrupt(waiting).fold(_ => { interrupted.set(true); instead }, identity)
      stopping.countDown()
      threads.get.foreach(t =>
        keeping(t.join(java.time.Duration.ofNanos(settings.pollInterval.toNanos + OneSecond)), false)
      )
      val waited = keeping(
        permits.tryAcquire(settings.concurrency, settings.attemptTimeout.toNanos + OneSecond, TimeUnit.NANOSECONDS),
        false
      )
      if waited then permits.release(settings.concurrency)
      else logger.info(s"Webhook dispatcher $holder stopped with attempts in flight; their leases will expire")
      closeOwned()
      logger.info(s"Webhook dispatcher $holder stopped")
      if interrupted.get then Thread.currentThread().interrupt()

  private def closeOwned(): Unit =
    if owned then
      Try(client.close()): Unit
      closedOwn = true

  private def takeLoop(): Unit =
    while stopping.getCount > 0 do
      // a turn that throws - a third-party outbox's take - is logged, its permits given back, and the loop goes on
      Try(takeTurn()).failed.foreach { thrown =>
        logger.warn(s"Webhook dispatcher $holder: a turn of the take loop failed: $thrown", thrown)
        pause(settings.pollInterval)
      }

  /**
   * One turn of [[takeLoop]]: free slots, waiting at most a poll interval for one so a stop is seen while every slot is
   * busy, then a take of up to that many due deliveries, each sent on its own thread. The turn's permits are its own
   * until an attempt's thread takes one over; whatever it holds when it ends, by a throw too, it gives back. A delivery
   * taken but not sent - the dispatcher stopped during the take, or the store answered more than it was asked for -
   * keeps its lease, which expires, and is taken again.
   */
  private def takeTurn(): Unit =
    if Try(permits.tryAcquire(settings.pollInterval.toNanos, TimeUnit.NANOSECONDS)).getOrElse(false) then
      var held = 1 + permits.drainPermits()
      val sent = Try {
        if stopping.getCount == 0 then 0
        else
          outbox.take(holder, settings.leaseTtl, held) match
            case Right(_) if stopping.getCount == 0 => 0
            case Right(batch) =>
              batch.take(held).foreach { leased =>
                launch(leased)
                held -= 1
              }
              batch.size
            case Left(error) =>
              logger.warn(s"Webhook dispatcher $holder could not take deliveries: ${error.message}")
              0
      }
      permits.release(held)
      if sent.get == 0 then pause(settings.pollInterval)

  /** Sends `leased` on a thread of its own, which holds one permit and gives it back however the attempt ends. */
  private def launch(leased: LeasedDelivery): Unit =
    Thread
      .ofVirtual()
      .name(s"llm4s-$holder-${leased.delivery.id.value}")
      .start { () =>
        // scalafix:off DisableSyntax.NoKeywordFinally
        try Try(attempt(leased)).failed.foreach(unexpected(leased, _))
        finally permits.release()
        // scalafix:on DisableSyntax.NoKeywordFinally
      }: Unit

  private def unexpected(leased: LeasedDelivery, e: Throwable): Unit =
    logger.warn(
      s"Webhook delivery ${leased.delivery.id.value} to endpoint '${leased.delivery.webhook.value}' failed " +
        s"unexpectedly (${e.getClass.getSimpleName}); its lease will expire"
    )

  private def housekeepingLoop(): Unit =
    var nextReclaim = System.nanoTime()
    var failed      = 0 // reclaims in a row that threw
    while stopping.getCount > 0 do
      // a third-party outbox's reclaim or depth read that throws is logged, each on its own, so one that keeps
      // throwing never stops the other. A depth read that threw is tried again after a poll interval, a reclaim that
      // threw after a backoff (`reclaimBackoff`), so an outbox that is down is not called and logged each poll interval
      val now       = System.nanoTime()
      val reclaimed = Option.when(now - nextReclaim >= 0)(Try(reclaimOnce()))
      val sampled   = Try(if meter.enabled then sampleDepth())
      reclaimed.foreach {
        case Success(result) =>
          result.left.foreach(e => logger.warn(s"Webhook dispatcher $holder could not reclaim: ${e.message}"))
          failed = 0
          nextReclaim = now + reclaimEvery.toNanos
        case Failure(t) =>
          failed += 1
          nextReclaim = now + reclaimBackoff(settings.pollInterval, reclaimEvery, failed).toNanos
          logger.warn(s"Webhook dispatcher $holder: a reclaim failed ($failed in a row): $t", t)
      }
      sampled.failed.foreach(t => logger.warn(s"Webhook dispatcher $holder: a depth read failed: $t", t))
      val idle = if sampled.isFailure then settings.pollInterval else HousekeepingEvery
      pause(idle.min((nextReclaim - System.nanoTime()).max(0L).nanos))

  private def pause(d: FiniteDuration): Unit = Try(stopping.await(d.toNanos, TimeUnit.NANOSECONDS)): Unit

  // ---- one pass, for the loop's housekeeping and for tests ----

  /** Takes up to `settings.concurrency` due deliveries and attempts each in turn, here; how many it took. */
  private[service] def dispatchOnce(): Result[Int] =
    outbox.take(holder, settings.leaseTtl, settings.concurrency).map { batch =>
      batch.foreach(attempt)
      batch.size
    }

  /** Reclaims every delivery settled `settings.deliveryLifetime` or more ago, a page at a time; how many. */
  private[service] def reclaimOnce(): Result[Int] =
    def go(total: Int): Result[Int] =
      outbox.reclaim(settings.deliveryLifetime, ReclaimPage).flatMap { n =>
        if n < ReclaimPage || stopping.getCount == 0 then Right(total + n) else go(total + n)
      }
    go(0)

  /** Samples the outbox's depth into the pending and oldest gauges. */
  private[service] def sampleDepth(): Unit =
    outbox.depth.fold(
      e => logger.debug(s"Webhook dispatcher $holder could not read the depth: ${e.message}"),
      meter.depth
    )

  // ---- one attempt ----

  /** What one attempt came to, before the give-up rule: the result and the status class for the metric. */
  private case class Tried(result: DeliveryResult, status: String, what: String)

  private[service] def attempt(leased: LeasedDelivery): Unit =
    val delivery = leased.delivery
    val started  = System.nanoTime()
    val tried    = send(leased)
    val result = tried.result match
      case DeliveryResult.Retry(after, failure) if pastWindow(leased, after) =>
        DeliveryResult.Dead(s"not delivered within ${settings.retryFor} of the entry's close; last failure: $failure")
      case other => other
    val took = (System.nanoTime() - started).nanos
    val name = result match
      case DeliveryResult.Delivered => "delivered"
      case _: DeliveryResult.Retry  => "retry"
      case _: DeliveryResult.Dead   => "dead"
    outbox.settle(leased.lease, result) match
      case Right(settled) =>
        meter.attempted(delivery.agentId, name, tried.status, took)
        if result == DeliveryResult.Delivered then
          settled.settledAt.foreach(at => meter.delivered(delivery.agentId, QueueDepth.age(delivery.closedAt, at)))
        logger.debug(
          s"Webhook delivery ${delivery.id.value} to endpoint '${delivery.webhook.value}', attempt ${delivery.attempts}: " +
            s"${tried.what}; $name"
        )
      case Left(_: QueueError.DeliveryLeaseLost) =>
        meter.attempted(delivery.agentId, name, tried.status, took)
        logger.debug(
          s"Webhook delivery ${delivery.id.value} to endpoint '${delivery.webhook.value}': ${tried.what}; its lease was " +
            "taken over, so another dispatcher settles it"
        )
      case Left(error) =>
        meter.attempted(delivery.agentId, name, tried.status, took)
        logger.warn(
          s"Webhook delivery ${delivery.id.value} to endpoint '${delivery.webhook.value}': ${tried.what}; " +
            s"could not settle it: ${error.message}"
        )

  /** Whether a retry `after` the take would fall past `settings.retryFor` from the entry's close. */
  private def pastWindow(leased: LeasedDelivery, after: FiniteDuration): Boolean =
    leased.takenAt
      .plusNanos(after.toNanos)
      .isAfter(leased.delivery.closedAt.plusNanos(settings.retryFor.toNanos))

  private def retry(leased: LeasedDelivery, failure: String, status: String = NoStatus): Tried =
    retryAfter(leased, None, failure, status)

  private def retryAfter(
    leased: LeasedDelivery,
    asked: Option[FiniteDuration],
    failure: String,
    status: String
  ): Tried =
    val backoff = settings.backoff(leased.delivery.attempts, jitter())
    val after   = asked.map(_.min(settings.maxBackoff)).filter(_ > backoff).getOrElse(backoff)
    Tried(DeliveryResult.Retry(after, failure), status, failure)

  private def send(leased: LeasedDelivery): Tried =
    val delivery = leased.delivery
    val name     = delivery.webhook.value
    endpoints.endpoint(delivery.tenantId, delivery.webhook) match
      case Left(error) =>
        retry(leased, s"the endpoint resolver failed for '$name': ${error.getClass.getSimpleName}")
      case Right(None) =>
        retry(leased, s"no endpoint '$name' is configured for the delivery's tenant")
      case Right(Some(endpoint)) =>
        addressRefusal(endpoint) match
          case Some(Left(dead)) => Tried(DeliveryResult.Dead(dead), NoStatus, dead)
          case Some(Right(why)) => retry(leased, why)
          case None             => post(leased, endpoint)

  /** Why `endpoint`'s address may not be sent to now: `Left` for good, `Right` for now; `None` when it may. */
  private def addressRefusal(endpoint: WebhookEndpoint): Option[Either[String, String]] =
    if endpoint.allowPrivateAddresses then None
    else
      lookupWithin(endpoint.url.toString, settings.attemptTimeout.min(MaxLookupWait)) match
        case None           => Some(Right("the endpoint's host lookup did not answer within the attempt timeout"))
        case Some(Right(_)) => None
        // the message names the host and its address; the failure is stored, so it says only what kind of refusal
        case Some(Left(_: ValidationError)) =>
          Some(
            Left(
              "the endpoint's address is refused: not https, or it resolves to a private, loopback, link-local or " +
                "otherwise not globally reachable address (set allowPrivateAddresses on the endpoint to allow it)"
            )
          )
        case Some(Left(_: NetworkError)) => Some(Right("the endpoint's host could not be resolved"))
        case Some(Left(other)) =>
          Some(Right(s"the endpoint's address could not be checked: ${other.getClass.getSimpleName}"))

  /**
   * [[lookup]] of `url`, or `None` when it has not answered within `wait`: the lookup cannot be interrupted, so it runs
   * on a thread of its own, which is left to finish when the system resolver gives up.
   */
  private def lookupWithin(url: String, wait: FiniteDuration): Option[Result[Seq[InetAddress]]] =
    val answer = new CompletableFuture[Result[Seq[InetAddress]]]()
    Thread
      .ofVirtual()
      .name(s"llm4s-$holder-lookup")
      .start { () =>
        val checked = Try(lookup(url)).fold(e => Left(NetworkError(e.getClass.getSimpleName, Some(e), "")), identity)
        answer.complete(checked): Unit
      }: Unit
    Try(answer.get(wait.toNanos, TimeUnit.NANOSECONDS)).toOption

  private def post(leased: LeasedDelivery, endpoint: WebhookEndpoint): Tried =
    val delivery  = leased.delivery
    val id        = delivery.id.value.toString
    val timestamp = leased.takenAt.getEpochSecond
    val body      = ujson.write(delivery.payload)
    WebhookSigning.header(id, timestamp, body, endpoint.secrets) match
      case Left(_) =>
        // the endpoint's secrets were checked when it was built, so this is a resolver that built one another way
        Tried(DeliveryResult.Dead("the endpoint's secret cannot sign"), NoStatus, "the endpoint's secret cannot sign")
      case Right(signature) =>
        val headers = Map(
          "Content-Type"      -> "application/json",
          "webhook-id"        -> id,
          "webhook-timestamp" -> timestamp.toString,
          "webhook-signature" -> signature
        ) ++ delivery.trace.map(t => "traceparent" -> t.traceParent)
        val request = HttpRequest(HttpMethod.Post, endpoint.url.toString, headers)
          .withTextBody(body)
          .withTimeout(settings.attemptTimeout)
        client.send(request) match
          case Left(_: CancelledError) =>
            // interrupted: the dispatcher is going; the lease expires and the delivery is taken again
            retry(leased, "the attempt was interrupted")
          case Left(error) =>
            retry(leased, s"${error.getClass.getSimpleName}: ${withoutUrl(error, endpoint, delivery.webhook)}")
          case Right(response) =>
            Try(response.body.close()): Unit
            val code   = response.statusCode
            val status = s"${code / 100}xx"
            if code >= 200 && code < 300 then Tried(DeliveryResult.Delivered, status, s"HTTP $code")
            else if code == 408 || code == 429 || (code >= 500 && code < 600) then
              val asked = HttpHeaders.retryAfter(response.headers, Clock.fixed(leased.takenAt, ZoneOffset.UTC))
              retryAfter(leased, asked, s"HTTP $code", status)
            else
              val reason =
                if code >= 300 && code < 400 then s"HTTP $code: a redirect is not followed" else s"HTTP $code"
              Tried(DeliveryResult.Dead(reason), status, reason)

  /** `error`'s message with the endpoint's URL, and its path, replaced by its name: a URL can be a capability. */
  private def withoutUrl(error: LLMError, endpoint: WebhookEndpoint, name: WebhookName): String =
    val url   = endpoint.url.toString
    val named = s"endpoint '${name.value}'"
    val path  = Option(endpoint.url.getRawPath).filter(_.length >= MinScrubbedPath)
    val once  = error.message.replace(url, named).replace(HttpFailures.safeEndpoint(url), named)
    path.fold(once)(p => once.replace(p, "/..."))

@Experimental
object WebhookDispatcher:

  private val logger = LoggerFactory.getLogger(classOf[WebhookDispatcher])

  private enum State:
    case NotStarted, Running, Stopped

  /** The status class of an attempt that got no response. */
  private val NoStatus = "none"

  /** How often the dispatcher reclaims settled deliveries past their lifetime. */
  private val ReclaimEvery: FiniteDuration = 10.minutes

  /**
   * How long the housekeeping loop waits after its `failed`th reclaim in a row that threw (from 1) before trying again:
   * `pollInterval` doubled per failure after the first, capped at `cap`, the reclaim interval.
   */
  private[service] def reclaimBackoff(pollInterval: FiniteDuration, cap: FiniteDuration, failed: Int): FiniteDuration =
    val doublings = math.min(math.max(failed - 1, 0), 40)
    math.min(pollInterval.toNanos.toDouble * math.pow(2, doublings.toDouble), cap.toNanos.toDouble).toLong.nanos

  /** How many settled deliveries one reclaim call removes at most. */
  private val ReclaimPage: Int = 500

  /** How often the housekeeping loop wakes: the depth gauges' sampling interval. */
  private val HousekeepingEvery: FiniteDuration = 15.seconds

  private val OneSecond: Long = 1.second.toNanos

  /** The longest the address check's name lookup is waited for: half the lease's margin over the attempt timeout. */
  private val MaxLookupWait: FiniteDuration = 10.seconds

  /**
   * What the public constructor passes as the `private[service]` constructor's `http`, meaning "make a client of your
   * own", so the dispatcher knows the client is its to close. Never sent through.
   */
  private[service] object OwnClient extends Llm4sHttpClient:
    def send(request: HttpRequest): Result[StreamingHttpResponse] =
      Left(ConfigurationError("WebhookDispatcher.OwnClient marks a dispatcher's own client; it sends nothing"))
    override def close(): Unit = ()

  /** A URL path this long or longer is taken out of a stored failure; a shorter one is no capability. */
  private val MinScrubbedPath: Int = 8
