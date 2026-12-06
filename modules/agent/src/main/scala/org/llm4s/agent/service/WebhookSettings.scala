package org.llm4s.agent.service

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.http.HttpNetworkSettings
import org.llm4s.types.Result

import scala.concurrent.duration.*

/**
 * How a [[WebhookDispatcher]] runs (#2447, run-completion webhooks design, Decisions 2, 5 and 7), loaded from
 * `llm4s.agent.webhooks` by [[org.llm4s.config.WebhookConfigLoader WebhookConfigLoader]]:
 *
 *  - `concurrency`: the most deliveries the dispatcher sends at once (default 4).
 *  - `pollInterval`: how long it waits before asking the outbox again once it found nothing due (default 1 second).
 *  - `attemptTimeout`: the longest one attempt waits to connect, send and read the response's status line and headers
 *    (default 10 seconds). The response body is never read. Each attempt is leased for this plus 20 seconds, so a
 *    lease is never renewed.
 *  - `initialBackoff` and `maxBackoff`: a failed attempt is retried after `initialBackoff`, doubling with each attempt,
 *    never more than `maxBackoff`, less a random part of up to 20%, so deliveries that failed together do not come back
 *    together (defaults 10 seconds and 1 hour). A `Retry-After` longer than the backoff is honoured up to
 *    `maxBackoff`.
 *  - `retryFor`: a delivery whose next retry would fall more than this after its entry closed is settled dead with its
 *    last failure instead (default 24 hours): how long a receiver may be down.
 *  - `deliveryLifetime`: how long a delivered or dead delivery is kept before the dispatcher reclaims it (default 7
 *    days). A pending one is never reclaimed.
 *  - `network`: the proxy and TLS settings of the client a dispatcher makes when it is given none: the loader reads
 *    the application's `llm4s.http` block into it, as `Llm4sConfig.httpNetwork()` does, so deliveries take the route
 *    and trust store the application's provider calls do (default: none, the JDK's own).
 *
 * Every duration must be positive, `maxBackoff` at least `initialBackoff` and `concurrency` at least 1: `apply` and
 * the `with*` setters throw `IllegalArgumentException` otherwise, and [[WebhookSettings.of]] returns a
 * `ValidationError`.
 */
@Experimental
final case class WebhookSettings private (
  concurrency: Int,
  pollInterval: FiniteDuration,
  attemptTimeout: FiniteDuration,
  initialBackoff: FiniteDuration,
  maxBackoff: FiniteDuration,
  retryFor: FiniteDuration,
  deliveryLifetime: FiniteDuration,
  network: HttpNetworkSettings
):
  private def changed(
    concurrency: Int = concurrency,
    pollInterval: FiniteDuration = pollInterval,
    attemptTimeout: FiniteDuration = attemptTimeout,
    initialBackoff: FiniteDuration = initialBackoff,
    maxBackoff: FiniteDuration = maxBackoff,
    retryFor: FiniteDuration = retryFor,
    deliveryLifetime: FiniteDuration = deliveryLifetime,
    network: HttpNetworkSettings = network
  ): WebhookSettings =
    WebhookSettings(
      concurrency,
      pollInterval,
      attemptTimeout,
      initialBackoff,
      maxBackoff,
      retryFor,
      deliveryLifetime,
      network
    )

  def withConcurrency(n: Int): WebhookSettings                 = changed(concurrency = n)
  def withPollInterval(d: FiniteDuration): WebhookSettings     = changed(pollInterval = d)
  def withAttemptTimeout(d: FiniteDuration): WebhookSettings   = changed(attemptTimeout = d)
  def withInitialBackoff(d: FiniteDuration): WebhookSettings   = changed(initialBackoff = d)
  def withMaxBackoff(d: FiniteDuration): WebhookSettings       = changed(maxBackoff = d)
  def withRetryFor(d: FiniteDuration): WebhookSettings         = changed(retryFor = d)
  def withDeliveryLifetime(d: FiniteDuration): WebhookSettings = changed(deliveryLifetime = d)
  def withNetwork(n: HttpNetworkSettings): WebhookSettings     = changed(network = n)

  /** How long a take leases a delivery: the attempt timeout plus 20 seconds (Decision 5). */
  private[service] def leaseTtl: FiniteDuration = attemptTimeout + WebhookSettings.LeaseMargin

  /**
   * How long a delivery waits after its `attempt`th attempt failed (from 1): `initialBackoff` doubled per attempt after
   * the first, capped at `maxBackoff`, less up to 20% of it (`jitter`, in `[0, 1]`).
   */
  private[service] def backoff(attempt: Int, jitter: Double): FiniteDuration =
    val doublings = math.min(math.max(attempt - 1, 0), 40)
    val full =
      math.min(initialBackoff.toNanos.toDouble * math.pow(2, doublings.toDouble), maxBackoff.toNanos.toDouble)
    val cut = math.min(math.max(jitter, 0.0), 1.0) * WebhookSettings.MaxJitter
    math.max((full * (1 - cut)).toLong, 1L).nanos

@Experimental
object WebhookSettings:

  val DefaultConcurrency: Int                 = 4
  val DefaultPollInterval: FiniteDuration     = 1.second
  val DefaultAttemptTimeout: FiniteDuration   = 10.seconds
  val DefaultInitialBackoff: FiniteDuration   = 10.seconds
  val DefaultMaxBackoff: FiniteDuration       = 1.hour
  val DefaultRetryFor: FiniteDuration         = 24.hours
  val DefaultDeliveryLifetime: FiniteDuration = 7.days

  /** What a lease outlasts its attempt's timeout by. */
  private val LeaseMargin: FiniteDuration = 20.seconds

  /** The largest share of a backoff its jitter takes off. */
  private val MaxJitter: Double = 0.2

  private def problems(
    concurrency: Int,
    pollInterval: FiniteDuration,
    attemptTimeout: FiniteDuration,
    initialBackoff: FiniteDuration,
    maxBackoff: FiniteDuration,
    retryFor: FiniteDuration,
    deliveryLifetime: FiniteDuration
  ): List[String] =
    def positive(name: String, d: FiniteDuration) = Option.when(d.length <= 0)(s"$name must be positive, was $d")
    List(
      Option.when(concurrency < 1)(s"concurrency must be at least 1, was $concurrency"),
      positive("pollInterval", pollInterval),
      positive("attemptTimeout", attemptTimeout),
      positive("initialBackoff", initialBackoff),
      positive("retryFor", retryFor),
      positive("deliveryLifetime", deliveryLifetime),
      Option.when(maxBackoff < initialBackoff)(
        s"maxBackoff ($maxBackoff) must be at least initialBackoff ($initialBackoff)"
      )
    ).flatten

  /** Throws `IllegalArgumentException` for invalid settings; use [[of]] for untrusted input. */
  def apply(
    concurrency: Int = DefaultConcurrency,
    pollInterval: FiniteDuration = DefaultPollInterval,
    attemptTimeout: FiniteDuration = DefaultAttemptTimeout,
    initialBackoff: FiniteDuration = DefaultInitialBackoff,
    maxBackoff: FiniteDuration = DefaultMaxBackoff,
    retryFor: FiniteDuration = DefaultRetryFor,
    deliveryLifetime: FiniteDuration = DefaultDeliveryLifetime,
    network: HttpNetworkSettings = HttpNetworkSettings.default
  ): WebhookSettings =
    val found =
      problems(concurrency, pollInterval, attemptTimeout, initialBackoff, maxBackoff, retryFor, deliveryLifetime)
    require(found.isEmpty, found.mkString("; "))
    new WebhookSettings(
      concurrency,
      pollInterval,
      attemptTimeout,
      initialBackoff,
      maxBackoff,
      retryFor,
      deliveryLifetime,
      network
    )

  def of(
    concurrency: Int = DefaultConcurrency,
    pollInterval: FiniteDuration = DefaultPollInterval,
    attemptTimeout: FiniteDuration = DefaultAttemptTimeout,
    initialBackoff: FiniteDuration = DefaultInitialBackoff,
    maxBackoff: FiniteDuration = DefaultMaxBackoff,
    retryFor: FiniteDuration = DefaultRetryFor,
    deliveryLifetime: FiniteDuration = DefaultDeliveryLifetime,
    network: HttpNetworkSettings = HttpNetworkSettings.default
  ): Result[WebhookSettings] =
    problems(concurrency, pollInterval, attemptTimeout, initialBackoff, maxBackoff, retryFor, deliveryLifetime) match
      case Nil =>
        Right(
          new WebhookSettings(
            concurrency,
            pollInterval,
            attemptTimeout,
            initialBackoff,
            maxBackoff,
            retryFor,
            deliveryLifetime,
            network
          )
        )
      case found => Left(ValidationError("webhooks", found))

  /** The defaults. */
  val default: WebhookSettings = apply()
