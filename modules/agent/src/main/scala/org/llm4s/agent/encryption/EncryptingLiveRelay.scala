package org.llm4s.agent.encryption

import org.llm4s.agent.graph.*
import org.llm4s.agent.metrics.RelayMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.metrics.MetricsCollector
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.util.concurrent.atomic.AtomicBoolean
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
 * and count, and who sent them when - under the key of the thread's tenant, bound to the thread. So nobody without the
 * key can read a frame, forge one, change any part of one, or have one pass for another thread's.
 *
 * '''What stays in plain''': the frame's route, a hash of the thread's id; the id of the key, so do not name keys after
 * tenants if their names are a secret; and each frame's size and time.
 *
 * A frame that cannot be opened is dropped before the runtime sees it, and counted in `llm4s.relay.rejected` as `seal`:
 * it was altered or forged, it is another thread's with the same route, or its key is missing. A frame that cannot be
 * sealed, because `keys` has no key for its tenant, is not sent, and its events are counted in `llm4s.relay.dropped` as
 * `seal_failed`. Neither fails a run or a subscription. The first of each is logged as a warning, the rest at DEBUG.
 *
 * '''Rotation''': a frame names the key it was sealed with, and nothing is stored, so nothing is rewrapped. A retired key
 * has to stay readable for [[org.llm4s.agent.graph.RelaySettings.maxAge RelaySettings.maxAge]] after the last runtime
 * stopped sealing with it.
 *
 * A key is asked for with each frame, sent or received, on the thread that carries it: a key source over a remote service
 * must answer from its cache, or it holds up the frames behind that one.
 */
@Experimental
final class EncryptingLiveRelay private (val inner: LiveRelay, keys: EncryptionKeySource, sealing: EncryptionSettings)
    extends LiveRelay:
  import EncryptingLiveRelay.*

  private val counts       = new RelayMetrics(inner.metrics)
  private val warnedSealed = new AtomicBoolean(false)
  private val warnedOpened = new AtomicBoolean(false)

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
        note(warnedSealed, s"A relayed frame was not sent, as it could not be encrypted: ${error.message}")

  /** Calls `onFrame` with each frame of `threadId` that opens, its envelope in plain. */
  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
    inner.subscribe(threadId) { frame =>
      guarded(cipher(threadId).open(Place, frame.envelope)) match
        case Right(envelope) => onFrame(frame.withEnvelope(envelope))
        case Left(error) =>
          counts.rejected("seal")
          note(warnedOpened, s"A relayed frame was refused, as it could not be decrypted: ${error.message}")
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

  /** `inner`, its frames' envelopes encrypted with `keys`. */
  def apply(
    inner: LiveRelay,
    keys: EncryptionKeySource,
    settings: EncryptionSettings = EncryptionSettings()
  ): EncryptingLiveRelay = new EncryptingLiveRelay(inner, keys, settings)

  /** `result`, a throw of the application's key source included: neither may reach a run or the inner relay. */
  private def guarded[A](result: => Result[A]): Result[A] =
    Try(result).fold(e => Left(ValidationError("encryption keys", s"${e.getClass.getSimpleName} was thrown")), identity)

  /** Logs `message` as a warning the first time, by `warned`, then at DEBUG: anyone who can write to the channel can cause one. */
  private def note(warned: AtomicBoolean, message: => String): Unit =
    if warned.compareAndSet(false, true) then logger.warn(s"$message. Further ones are logged at DEBUG")
    else logger.debug(message)
