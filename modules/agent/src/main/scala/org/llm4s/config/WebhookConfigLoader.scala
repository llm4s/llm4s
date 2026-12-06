// scalafix:off DisableSyntax.NoPureConfigDefault
package org.llm4s.config

import com.typesafe.config.Config
import org.llm4s.agent.service.WebhookSettings
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ ConfigurationError, LLMError }
import org.llm4s.types.Result
import pureconfig.ConfigSource

import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.jdk.DurationConverters.*
import scala.util.Try

/**
 * Loads a webhook dispatcher's settings (#2447, run-completion webhooks design) from `llm4s.agent.webhooks`:
 * `concurrency`, `pollInterval`, `attemptTimeout`, the `backoff` block (`initial`, `max`), `retryFor` and
 * `deliveryLifetime`, with the defaults of `llm4s-agent`'s `reference.conf`, and the application's proxy and TLS
 * settings from `llm4s.http` (as `Llm4sConfig.httpNetwork()` reads them) for the client a dispatcher makes itself. The endpoints beside them
 * (`llm4s.agent.webhooks.endpoints`) are `WebhookEndpoints.from`'s.
 */
@Experimental
object WebhookConfigLoader:

  /** The configuration path of the dispatcher settings. */
  val Path: String = "llm4s.agent.webhooks"

  /** The settings from system properties, `application.conf` and every `reference.conf`. */
  def load(): Result[WebhookSettings] = load(ConfigSource.default)

  /** The settings from the application's `config`, which must include the `reference.conf` defaults. */
  def load(config: Config): Result[WebhookSettings] = load(ConfigSource.fromConfig(config))

  /** The settings from `source`'s `llm4s.agent.webhooks`. */
  private[llm4s] def load(source: ConfigSource): Result[WebhookSettings] =
    for
      c <- source
        .at(Path)
        .load[Config]
        .left
        .map(failures => ConfigurationError(s"Failed to read $Path: ${failures.prettyPrint()}", List(Path)))
      _                <- known(c)
      concurrency      <- field("concurrency")(c.getInt("concurrency"))
      pollInterval     <- duration(c, "pollInterval")
      attemptTimeout   <- duration(c, "attemptTimeout")
      initialBackoff   <- duration(c, "backoff.initial")
      maxBackoff       <- duration(c, "backoff.max")
      retryFor         <- duration(c, "retryFor")
      deliveryLifetime <- duration(c, "deliveryLifetime")
      network          <- Llm4sConfig.httpNetwork(source)
      settings <- WebhookSettings
        .of(concurrency, pollInterval, attemptTimeout, initialBackoff, maxBackoff, retryFor, deliveryLifetime, network)
        .left
        .map(e => ConfigurationError(s"Invalid $Path: ${e.message}", List(Path)))
    yield settings

  /** The keys the block takes; `endpoints` is `WebhookEndpoints.from`'s, which checks its own. */
  private val Keys: Set[String] =
    Set("concurrency", "pollInterval", "attemptTimeout", "backoff", "retryFor", "deliveryLifetime", "endpoints")

  private val BackoffKeys: Set[String] = Set("initial", "max")

  /** Refuses a key the block does not take, as the endpoints loader does: a misspelt setting would be ignored. */
  private def known(c: Config): Result[Unit] =
    val top = c.root.keySet.asScala.toVector.filterNot(Keys.contains)
    val backoff =
      Try(c.getObject("backoff").keySet.asScala.toVector).getOrElse(Vector.empty).filterNot(BackoffKeys.contains)
    (top ++ backoff.map(k => s"backoff.$k")).sorted match
      case Vector() => Right(())
      case unknown =>
        Left(
          ConfigurationError(
            s"Invalid $Path: unknown key(s) ${unknown.mkString(", ")}; it takes ${Keys.toVector.sorted.mkString(", ")}",
            unknown.map(k => s"$Path.$k")
          )
        )

  private def duration(c: Config, name: String): Result[FiniteDuration] = field(name)(c.getDuration(name).toScala)

  /** `read`, a missing or mistyped key becoming a `ConfigurationError` naming it. */
  private def field[A](name: String)(read: => A): Result[A] =
    Try(read).toEither.left.map[LLMError](e =>
      ConfigurationError(s"Invalid $Path.$name: ${e.getMessage}", List(s"$Path.$name"))
    )
