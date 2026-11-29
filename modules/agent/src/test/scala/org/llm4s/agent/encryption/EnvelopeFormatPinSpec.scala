package org.llm4s.agent.encryption

import org.llm4s.agent.graph.*
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.*

/**
 * The stored envelope format, pinned (#3242): rows a build before key rotation's rewrap sealed - written here as that
 * build stored them, under a fixed key - still open to what was committed, and what this build seals has the same
 * shape. A rewrap changes which key a value is sealed under, never the format it is stored in.
 */
class EnvelopeFormatPinSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private val pinKey =
    EncryptionKey.fromBase64(KeyId("pin-2026"), "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=").value
  private val on      = ThreadId("pinned-thread")
  private val at      = Instant.parse("2026-11-22T12:00:00Z")
  private val pinned  = ujson.Obj("text" -> "pinned")
  private val Shape   = """\{"llm4s:enc":"1\.pin-2026\.[A-Za-z0-9_-]+"\}""".r
  private val Pattern = """1\.pin-2026\.[A-Za-z0-9_-]+""".r

  // as the build that introduced rotation's rewrap found them stored, byte for byte
  private val checkpointJson =
    """{"formatVersion":9,"id":"c1","parent":null,"threadId":"pinned-thread","runId":"r1","status":"Failed","createdAt":"2026-11-22T12:00:00Z","snapshot":{"graphId":"g","graphVersion":"v1","fingerprint":"f","superstep":0,"state":{"messages":{"version":1,"value":{"llm4s:enc":"1.pin-2026.sWJH0Y33JVSLRMtXar_PXHk3zIwCAaSJH3_eBvulomqmgB1CF45Dpd8gRDTm"}}},"frontier":[],"staticJoins":[],"dynamicJoins":[],"parked":[],"paused":false},"tenantId":"acme","outcome":{"$type":"Failed","kind":"provider","message":"{\"llm4s:enc\":\"1.pin-2026.GqlzdTcNO0FCDmK5MG93Wgld-qewK1pRgjRBLwcY6O5yUW35wBdMDzmy7Sv_kA\"}"}}"""
  private val writeJson =
    """{"checkpointId":"c1","taskId":"1.0","nodeId":"n","operations":[{"$type":"Update","keyId":"messages","update":{"version":1,"value":{"llm4s:enc":"1.pin-2026.olLRicjtx2QC-24zsGHR-3xguONkx8wj4Uodhc5RsAxbBlyVnqCZydnVl9kB"}}}],"routes":[]}"""
  private val eventPayload =
    """{"llm4s:enc":"1.pin-2026.fkl1cA76Px6IBX3wd0e5gbXhSMfSf1YG6a96qzBTDaM2j-AfEbtRGvd2xO_n"}"""
  private val effectJson =
    """{"format":1,"key":"pinned-key","operation":"op","scope":"scope","taskId":"1.0","lineage":"l","intent":{"support":"verifiable","before":"absent","after":"absent","presumed":{"llm4s:enc":"1.pin-2026.n3tDW7LWFes67dDF3mpgtU5wW4xHKPXjbO0UlDCnu5MzjhZA"}},"outcome":{"value":{"llm4s:enc":"1.pin-2026.w9Bq8qP2fAo0riOw8yERE443-P-ORAQlkwQyTeGy9Hfn9xpf6_WZ7RJulYUn"}}}"""

  /** A raw store holding the pinned rows, as the earlier build left them. */
  private def planted(): InMemoryCheckpointer = {
    val raw        = InMemoryCheckpointer()
    val checkpoint = Checkpoint.fromJson(ujson.read(checkpointJson)).value
    val write      = upickle.default.read[PendingWrite](writeJson)
    val effect     = EffectRecord.fromJson(ujson.read(effectJson)).value
    val event =
      EventDraft("r1", Some("c1"), Some("1.0"), Some("n"), at, RunEvent.Custom("app.note", 1, ujson.read(eventPayload)))
    val token = raw.claim(on, ClaimRequest(RunId("r1"), Some(TenantId("acme")), 30.seconds)).value.token
    raw.commit(on, Commit(token, Some(checkpoint), Vector(write), Vector(event), effects = Vector(effect))).value
    raw.release(on, token).value
    raw
  }

  "A stored envelope" should "open, from every kind of row, to what was committed" in {
    val store  = EncryptingCheckpointer(planted(), StaticKeySource(pinKey))
    val latest = store.latest(on).value.value
    latest.checkpoint.snapshot.state("messages") shouldBe VersionedJson(1, pinned)
    latest.checkpoint.outcome.value shouldBe RunOutcome.Failed("provider", "pinned failure")
    latest.pendingWrites.head.operations shouldBe Vector(EncodedOperation.Update("messages", VersionedJson(1, pinned)))
    store.eventsAfter(on, 0L, 10).value.head.event shouldBe RunEvent.Custom("app.note", 1, pinned)
    val effect =
      EffectRecord.toJson(store.effect(on, EffectRecord.fromJson(ujson.read(effectJson)).value.key).value.value)
    effect("intent")("presumed") shouldBe ujson.Str("pinned")
    effect("outcome")("value") shouldBe pinned
  }

  it should "keep its shape when this build seals: the marker, the format, the key id, then unpadded Base64url" in {
    val raw        = InMemoryCheckpointer()
    val store      = EncryptingCheckpointer(raw, StaticKeySource(pinKey))
    val token      = store.claim(on, ClaimRequest(RunId("r1"), Some(TenantId("acme")), 30.seconds)).value.token
    val checkpoint = Checkpoint.fromJson(ujson.read(checkpointJson)).value
    val plain = checkpoint
      .withSnapshot(checkpoint.snapshot.withState(Map("messages" -> VersionedJson(1, pinned))))
      .withOutcome(RunOutcome.Failed("provider", "pinned failure"))
    store.commit(on, Commit(token, Some(plain))).value
    val stored = raw.latest(on).value.value.checkpoint
    ujson.write(stored.snapshot.state("messages").value) should fullyMatch.regex(Shape.regex)
    stored.outcome.value match {
      case RunOutcome.Failed(kind, message) =>
        kind shouldBe "provider"
        message should fullyMatch.regex(Shape.regex)
      case other => fail(s"unexpected outcome $other")
    }
    PayloadCipher.envelope(stored.snapshot.state("messages").value).value should fullyMatch.regex(Pattern.regex)
  }
}
