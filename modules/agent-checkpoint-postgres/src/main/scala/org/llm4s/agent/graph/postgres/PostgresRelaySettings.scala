package org.llm4s.agent.graph.postgres

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.concurrent.duration.*

/**
 * The bounds of a [[PostgresLiveRelay]] that other relays do not have (RFC 0015, section 8). `apply` and the `with*`
 * setters throw `IllegalArgumentException` for a value out of range; [[PostgresRelaySettings.of]] returns a
 * `ValidationError`, for settings read from configuration.
 *
 * @param queueGuard how full PostgreSQL's notification queue may be, from 0 to 1, for the relay to send: past it frames
 *                   are dropped and counted. The queue is one for the whole server, and a store's commit fails when it
 *                   is full
 * @param silenceWarn how long the relay may send without any of its own frames coming back before it logs a warning:
 *                    behind a pooler that hands out a connection per transaction, for one, nothing ever does
 */
@Experimental
final case class PostgresRelaySettings private (queueGuard: Double, silenceWarn: FiniteDuration):
  def withQueueGuard(value: Double): PostgresRelaySettings = PostgresRelaySettings.checked(copy(queueGuard = value))
  def withSilenceWarn(value: FiniteDuration): PostgresRelaySettings =
    PostgresRelaySettings.checked(copy(silenceWarn = value))

@Experimental
object PostgresRelaySettings:

  def apply(queueGuard: Double = 0.25, silenceWarn: FiniteDuration = 1.minute): PostgresRelaySettings =
    checked(new PostgresRelaySettings(queueGuard, silenceWarn))

  def of(queueGuard: Double = 0.25, silenceWarn: FiniteDuration = 1.minute): Result[PostgresRelaySettings] =
    val settings = new PostgresRelaySettings(queueGuard, silenceWarn)
    problems(settings) match
      case Nil   => Right(settings)
      case found => Left(ValidationError("postgres relay settings", found))

  private def checked(settings: PostgresRelaySettings): PostgresRelaySettings =
    val found = problems(settings)
    require(found.isEmpty, found.mkString("; "))
    settings

  private def problems(s: PostgresRelaySettings): List[String] =
    List(
      // written so that NaN is refused
      Option.unless(s.queueGuard > 0 && s.queueGuard <= 1)(
        s"queueGuard must be above 0 and at most 1, was ${s.queueGuard}"
      ),
      Option.when(s.silenceWarn < 1.second)(s"silenceWarn must be at least 1 second, was ${s.silenceWarn}")
    ).flatten

  val default: PostgresRelaySettings = apply()
