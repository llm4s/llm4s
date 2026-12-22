package org.llm4s.agent.graph

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.concurrent.duration.*

/**
 * How the runtimes that share a [[LiveRelay]] batch, hold and bound its frames. They belong to the relay so that the
 * runtimes agree.
 *
 * `apply` and the `with*` setters throw `IllegalArgumentException` for a value out of range; [[RelaySettings.of]] returns a
 * `ValidationError`, for settings read from configuration.
 *
 * @param maxFrameBytes a frame is sent once its events' JSON takes this many bytes; one larger event has a frame alone
 * @param flushEvery the longest an event waits for others to join its frame
 * @param outboundFrames how many frames wait to be sent, and how many a subscription holds, before more are dropped
 * @param holdFor the longest a run's terminal event waits for the rest of its live events, and a frame for its parts
 * @param maxAge how far a frame's `sentAt` may be from the receiver's clock, so clocks must agree within it; and how
 *               long a frame waits for the durable event it follows, not counting the time the listener takes
 * @param maxEventBytes an event whose JSON is larger is not sent, and is counted in the next [[StreamEvent.LiveGap]]
 * @param queueGuard for the PostgreSQL relay: the share of the notification queue in use above which it sends nothing
 * @param silenceWarn for the PostgreSQL relay: how long it may hear none of its own frames before it warns
 */
@Experimental
final case class RelaySettings private (
  maxFrameBytes: Int,
  flushEvery: FiniteDuration,
  outboundFrames: Int,
  holdFor: FiniteDuration,
  maxAge: FiniteDuration,
  maxEventBytes: Int,
  queueGuard: Double,
  silenceWarn: FiniteDuration
):
  def withMaxFrameBytes(value: Int): RelaySettings          = RelaySettings.checked(copy(maxFrameBytes = value))
  def withFlushEvery(value: FiniteDuration): RelaySettings  = RelaySettings.checked(copy(flushEvery = value))
  def withOutboundFrames(value: Int): RelaySettings         = RelaySettings.checked(copy(outboundFrames = value))
  def withHoldFor(value: FiniteDuration): RelaySettings     = RelaySettings.checked(copy(holdFor = value))
  def withMaxAge(value: FiniteDuration): RelaySettings      = RelaySettings.checked(copy(maxAge = value))
  def withMaxEventBytes(value: Int): RelaySettings          = RelaySettings.checked(copy(maxEventBytes = value))
  def withQueueGuard(value: Double): RelaySettings          = RelaySettings.checked(copy(queueGuard = value))
  def withSilenceWarn(value: FiniteDuration): RelaySettings = RelaySettings.checked(copy(silenceWarn = value))

@Experimental
object RelaySettings:

  def apply(
    maxFrameBytes: Int = 4 * 1024,
    flushEvery: FiniteDuration = 50.millis,
    outboundFrames: Int = 1024,
    holdFor: FiniteDuration = 2.seconds,
    maxAge: FiniteDuration = 30.seconds,
    maxEventBytes: Int = 256 * 1024,
    queueGuard: Double = 0.25,
    silenceWarn: FiniteDuration = 60.seconds
  ): RelaySettings =
    checked(
      new RelaySettings(
        maxFrameBytes,
        flushEvery,
        outboundFrames,
        holdFor,
        maxAge,
        maxEventBytes,
        queueGuard,
        silenceWarn
      )
    )

  def of(
    maxFrameBytes: Int = 4 * 1024,
    flushEvery: FiniteDuration = 50.millis,
    outboundFrames: Int = 1024,
    holdFor: FiniteDuration = 2.seconds,
    maxAge: FiniteDuration = 30.seconds,
    maxEventBytes: Int = 256 * 1024,
    queueGuard: Double = 0.25,
    silenceWarn: FiniteDuration = 60.seconds
  ): Result[RelaySettings] =
    val settings = new RelaySettings(
      maxFrameBytes,
      flushEvery,
      outboundFrames,
      holdFor,
      maxAge,
      maxEventBytes,
      queueGuard,
      silenceWarn
    )
    problems(settings) match
      case Nil   => Right(settings)
      case found => Left(ValidationError("relay settings", found))

  private def checked(settings: RelaySettings): RelaySettings =
    val found = problems(settings)
    require(found.isEmpty, found.mkString("; "))
    settings

  private def problems(s: RelaySettings): List[String] =
    def atLeastOne(name: String, value: Int) = Option.when(value < 1)(s"$name must be at least 1, was $value")
    def atLeast(name: String, value: FiniteDuration, least: FiniteDuration) =
      Option.when(value < least)(s"$name must be at least $least, was $value")
    List(
      atLeastOne("maxFrameBytes", s.maxFrameBytes),
      atLeast("flushEvery", s.flushEvery, 1.millisecond),
      atLeastOne("outboundFrames", s.outboundFrames),
      atLeast("holdFor", s.holdFor, Duration.Zero),
      atLeast("maxAge", s.maxAge, 1.millisecond),
      atLeastOne("maxEventBytes", s.maxEventBytes),
      // NaN fails both comparisons
      Option.when(!(s.queueGuard > 0 && s.queueGuard <= 1))(s"queueGuard must be in (0, 1], was ${s.queueGuard}"),
      atLeast("silenceWarn", s.silenceWarn, 1.millisecond)
    ).flatten

  val default: RelaySettings = apply()
