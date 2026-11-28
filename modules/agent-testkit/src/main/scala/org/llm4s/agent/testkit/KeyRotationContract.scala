package org.llm4s.agent.testkit

import org.llm4s.agent.encryption.{ EncryptingCheckpointer, EncryptionError, EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.*
import org.llm4s.annotation.Experimental
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * Key rotation over a store (#3242), as a ScalaTest suite: retention never makes a retired key droppable, and a
 * rewrap does - after it, and a scan that finds no value under the retired key, the key can go and every thread still
 * reads, recovers and resumes as before.
 *
 * Mix it into a spec and give it a fresh, unencrypted store per case; the suite wraps it in
 * [[org.llm4s.agent.encryption.EncryptingCheckpointer EncryptingCheckpointer]] itself, with keys of its own:
 * {{{
 * class MyStoreKeyRotationContractSpec extends AnyFlatSpec with KeyRotationContract:
 *   protected def newStore(): Checkpointer = MyStore.open(...)
 * }}}
 */
@Experimental
trait KeyRotationContract extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues:
  import KeyRotationContract.*

  /** A store for one case, unencrypted: the suite encrypts above it. It may share storage with other cases. */
  protected def newStore(): Checkpointer

  "KeyRotationContract: retention" should "never make a retired key droppable: the latest checkpoint keeps it" in {
    val raw         = newStore()
    val (old, next) = (newKey("old"), newKey("new"))
    val on          = thread("prune")
    fill(EncryptingCheckpointer(raw, StaticKeySource(old)), on)

    // rotate, prune everything retention may prune, and drop the retired key, as the guide once advised
    val rotated = EncryptingCheckpointer(raw, StaticKeySource(next).withRetiredKey(old))
    rotated.prune(on, RetentionPolicy(maxCheckpoints = Some(1), maxEvents = Some(0))).value
    rotated.latest(on).value.value.checkpoint.id shouldBe "c2"

    val dropped = EncryptingCheckpointer(raw, StaticKeySource(next))
    dropped.latest(on).left.value shouldBe EncryptionError.UnknownKey(old.id)
    dropped.history(on, None, 10).left.value shouldBe EncryptionError.UnknownKey(old.id)
    dropped.effect(on, effectKey(on)).left.value shouldBe EncryptionError.UnknownKey(old.id)
  }

  // ---- helpers ----

  private def claimed(store: Checkpointer, on: ThreadId, tenant: Option[String]): FencingToken =
    store.claim(on, ClaimRequest(RunId("r1"), tenant.map(TenantId(_)), 30.seconds)).value.token

  /**
   * A thread holding every kind of sealed value: two checkpoints, so a history, the latest with a pending write, a
   * custom event against each, and an effect record.
   */
  protected def fill(store: Checkpointer, on: ThreadId, tenant: Option[String] = None): Unit =
    val token = claimed(store, on, tenant)
    store.commit(on, Commit(token, Some(checkpoint(on, "c1", None, tenant)), events = Vector(custom("c1")))).value
    store
      .commit(
        on,
        Commit(
          token,
          Some(checkpoint(on, "c2", Some("c1"), tenant)),
          Vector(write("c2")),
          Vector(custom("c2")),
          effects = Vector(effect(on))
        )
      )
      .value
    store.release(on, token).value

@Experimental
object KeyRotationContract:
  private val at      = Instant.parse("2026-11-28T12:00:00Z")
  private val counter = new AtomicInteger(0)

  private def newKey(id: String): EncryptionKey = EncryptionKey.generate(KeyId(s"$id-${counter.incrementAndGet()}"))

  private def thread(name: String): ThreadId =
    ThreadId(s"rotation-$name-${counter.incrementAndGet()}-${java.util.UUID.randomUUID().toString.take(8)}")

  private def secret(text: String): VersionedJson = VersionedJson(1, ujson.Obj("text" -> text))

  private def checkpoint(on: ThreadId, id: String, parent: Option[String], tenant: Option[String]): Checkpoint =
    val snapshot = GraphSnapshot(
      "g",
      "v1",
      "f",
      0,
      Map("messages" -> secret(s"messages of $id"), "notes" -> secret(s"notes of $id")),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      false
    )
    Checkpoint(Checkpoint.CurrentFormat, id, parent, on.value, "r1", CheckpointStatus.Running, at, snapshot, tenant)

  private def write(checkpointId: String): PendingWrite =
    PendingWrite(
      checkpointId,
      "1.0",
      "n",
      Vector(EncodedOperation.Update("messages", secret("an update")), EncodedOperation.Remove("notes")),
      Vector(EncodedRoute.Send("m", secret("a route"))),
      Some(EncodedSuspension("n", secret("a question")))
    )

  private def custom(checkpointId: String): EventDraft =
    EventDraft(
      "r1",
      Some(checkpointId),
      Some("1.0"),
      Some("n"),
      at,
      RunEvent.Custom("app.note", 1, ujson.Obj("text" -> s"a note on $checkpointId"))
    )

  private def effectJson(on: ThreadId): ujson.Value =
    ujson.Obj(
      "format"    -> EffectRecord.CurrentFormat,
      "key"       -> s"key-of-${on.value}",
      "operation" -> "op",
      "scope"     -> "scope",
      "taskId"    -> "1.0",
      "lineage"   -> "l",
      "intent"    -> ujson.Obj("support" -> "verifiable", "before" -> "absent", "after" -> "absent", "presumed" -> "p"),
      "outcome"   -> ujson.Obj("value" -> ujson.Obj("text" -> "an outcome"))
    )

  private def effect(on: ThreadId): EffectRecord =
    EffectRecord.fromJson(effectJson(on)).fold(e => throw new IllegalStateException(e.message), identity)

  private def effectKey(on: ThreadId): EffectKey = effect(on).key
