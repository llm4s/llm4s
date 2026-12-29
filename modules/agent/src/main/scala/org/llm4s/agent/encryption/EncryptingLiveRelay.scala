package org.llm4s.agent.encryption

import org.llm4s.agent.graph.*
import org.llm4s.agent.metrics.RelayMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.metrics.MetricsCollector
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.util.Try

/**
 * A [[org.llm4s.agent.graph.LiveRelay LiveRelay]] that encrypts what `inner` carries, with keys from `keys` (RFC 0015,
 * slice R2, #3458): the companion of [[EncryptingCheckpointer]] for a run's live events, which are never stored. Wrap a
 * relay whose channel others can read or write, and give the wrapped one to every runtime:
 *
 * {{{
 * val relay   = EncryptingLiveRelay(transport, keys) // the keys of the store's EncryptingCheckpointer
 * val runtime = GraphRuntime(EncryptingCheckpointer(store, keys), relay = relay)
 * }}}
 *
 * '''What is encrypted''': the whole envelope - the events, and with them the thread, tenant, run and claim, their place
 * and count, and who sent them when - under the key of the thread's tenant, bound to the thread. Nobody without a key can
 * read a frame, change any part of one, have one pass for another thread's, or forge one, unless `settings` takes frames
 * in plain ([[EncryptionSettings.plaintextReads]]). '''Any''' key that `keys` can read with will do to forge one, a
 * retired or another tenant's too: a frame names its key, and a key source does not say whose a key is. So once a key has
 * leaked, give the relay a source without it, also while the store still needs it.
 *
 * '''What stays in plain''': the frame's route, a hash of the thread's id, with which a guessed id can be confirmed; the
 * id of the key, so do not name keys after tenants if their names are a secret; and each frame's size and time.
 *
 * A frame that cannot be opened is dropped before the runtime sees it, and counted in `llm4s.relay.rejected` as `seal`:
 * it was altered or forged, it is another thread's with the same route, or its key is missing. A frame that cannot be
 * sealed, because `keys` has no key for its tenant or fails, is not sent, and its events are counted in
 * `llm4s.relay.dropped` as `seal_failed`. Neither fails a run or a subscription. Each of the two is logged as a warning
 * once an hour at most, whatever the cause, and otherwise at DEBUG. What `inner` drops it counts as one event a frame, as it cannot see how many a sealed one holds.
 *
 * '''Rotation''': a frame names the key it was sealed with, and nothing is stored, so nothing is rewrapped. A retired key
 * has to stay readable for [[org.llm4s.agent.graph.RelaySettings.maxAge RelaySettings.maxAge]] after the last runtime
 * stopped sealing with it.
 *
 * A key is asked for with each frame, sent or received, on the thread that carries it, and a received one names whatever
 * key its sender chose. So a key source over a remote service must answer from its cache, and refuse an id it does not
 * know without asking for it each time, or it holds up the frames behind that one.
 *
 * To relay nothing, give a runtime `LiveRelay.none` itself: wrapped, it is a relay like any other.
 */
@Experimental
final class EncryptingLiveRelay private[encryption] (
  val inner: LiveRelay,
  keys: EncryptionKeySource,
  sealing: EncryptionSettings,
  nanoTime: () => Long
) extends LiveRelay:
  import EncryptingLiveRelay.*

  private val counts   = new RelayMetrics(inner.metrics)
  private val unsealed = new Warning(nanoTime)
  private val unopened = new Warning(nanoTime)

  /** The inner relay's: every runtime that shares it applies them alike. */
  def settings: RelaySettings = inner.settings

  /** The inner relay's, where this one counts too. */
  override def metrics: MetricsCollector = inner.metrics

  /** Sends `frame` sealed; one that cannot be sealed is dropped and counted, never sent in plain. */
  def publish(frame: RelayFrame): Unit =
    guarded(seal(frame)) match
      case Right(envelope) => inner.publish(frame.withEnvelope(envelope))
      case Left(error) =>
        counts.dropped("seal_failed", RelayFrame.events(frame))
        unsealed.log(s"A relayed frame was not sent, as it could not be encrypted: ${error.message}")

  /** Calls `onFrame` with each frame of `threadId` that opens, its envelope in plain. */
  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
    inner.subscribe(threadId) { frame =>
      // before anything reads it: with plaintext reads on, a plain envelope is copied out as it is, recursively
      val opened =
        if RelayFrame.withinDepth(frame) then guarded(cipher(threadId).open(Place, frame.envelope)) else Left(TooDeep)
      opened match
        case Right(envelope) => onFrame(frame.withEnvelope(envelope))
        case Left(error) =>
          counts.rejected("seal")
          unopened.log(s"A relayed frame was refused, as it could not be decrypted: ${error.message}")
    }

  def close(): Unit = inner.close()

  private def seal(frame: RelayFrame): Result[ujson.Value] =
    RelayBody.addressee(frame).toRight(NotABody).flatMap { (threadId, tenantId) =>
      keys.current(tenantId).flatMap(cipher(threadId).seal(_, Place, frame.envelope))
    }

  // one for each frame: a cipher is for one call, and an inner relay may call on several threads
  private def cipher(threadId: ThreadId) = PayloadCipher.ofThread(threadId, keys, sealing)

@Experimental
object EncryptingLiveRelay:
  private val logger = LoggerFactory.getLogger(classOf[LiveRelay])

  /** What an envelope is, among what is sealed for its thread: the store seals nothing for this place. */
  private val Place = Vector("relay")

  private val NotABody = ValidationError("relay frame", "its envelope is not a RelayBody")
  private val TooDeep  = ValidationError("relay frame", "its envelope is nested deeper than any that was sent")

  /** `inner`, its frames' envelopes encrypted with `keys`. */
  def apply(
    inner: LiveRelay,
    keys: EncryptionKeySource,
    settings: EncryptionSettings = EncryptionSettings()
  ): EncryptingLiveRelay = new EncryptingLiveRelay(inner, keys, settings, () => System.nanoTime())

  /**
   * `result`, a throw of the application's key source included: neither may reach a run or the inner relay. One that was
   * interrupted while it waited for a key fails like any other, the thread's interrupt flag set again.
   */
  private def guarded[A](result: => Result[A]): Result[A] =
    def thrown(e: Throwable): Result[A] =
      Left(ValidationError("encryption keys", s"${e.getClass.getSimpleName} was thrown"))
    // `Try` alone lets an InterruptedException through
    CancelledError.catchInterrupt(Try(result)) match
      case Right(outcome) => outcome.fold(thrown, identity)
      case Left(e) =>
        Thread.currentThread().interrupt()
        thrown(e)

  private[encryption] val WarnAgainAfter: FiniteDuration = 1.hour

  /**
   * One kind of failure, logged as a warning at most once in [[WarnAgainAfter]] and otherwise at DEBUG: whoever can write
   * to the channel can cause one with every frame, and one of theirs must not silence for good what an operator is to see.
   */
  final private class Warning(nanoTime: () => Long):
    private val last = new AtomicReference[Option[Long]](None)

    def log(message: => String): Unit =
      val (now, before) = (nanoTime(), last.get)
      if before.forall(now - _ >= WarnAgainAfter.toNanos) && last.compareAndSet(before, Some(now)) then
        logger.warn(s"$message. Further ones, whatever the cause, are logged at DEBUG for $WarnAgainAfter")
      else logger.debug(message)
