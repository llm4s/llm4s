package org.llm4s.samples.durable

import org.llm4s.agent.Agent
import org.llm4s.agent.encryption.{ EncryptingCheckpointer, EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.{ Checkpoint, Checkpointer, GraphRuntime, InMemoryCheckpointer, ThreadId }
import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.llmconnect.model.AssistantMessage
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * Checkpoint encryption with keys held in memory: an `EncryptingCheckpointer` over an `InMemoryCheckpointer` seals
 * what the user said before the store sees it, a key rotation writes the next turn with a new key while the old turn
 * still reads, and a key source without the retired key cannot open the old turn at all.
 *
 * The agent runs on `new GraphRuntime(encrypting)`, so every checkpoint goes through the encrypting checkpointer. The
 * sample reads the same thread twice: from the raw store, which holds only ciphertext, and through the encrypting
 * checkpointer, which gives the conversation back. A scripted model answers, so it needs no API key, no network and
 * no database.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.durable.EncryptedCheckpointsExample"`
 */
object EncryptedCheckpointsExample {

  /** What the user tells the agent on the first turn; the store must never hold it in plain. */
  val Secret: String = "My locker code is 4417"

  /** The id of the first key, and of the key that replaces it. */
  val FirstKeyId: String  = "2026-11"
  val SecondKeyId: String = "2026-12"

  private val Thread    = ThreadId("locker-42")
  private val AgentName = "encrypted-checkpoints-example"

  /**
   * One checkpoint as the raw store holds it and as the encrypting checkpointer reads it.
   *
   * @param id   the checkpoint's id
   * @param raw  its JSON in the raw store: the payloads are sealed values
   * @param read its JSON read through an encrypting checkpointer that holds its key
   */
  final case class StoredTurn(id: String, raw: String, read: String)

  /**
   * What the sample did, for `main` to print and for the spec to check.
   *
   * @param rawStore       every checkpoint and event of the thread as the raw store holds them, as text
   * @param first          the latest checkpoint after the first turn, written with the first key
   * @param second         the latest checkpoint after the rotation and the second turn, written with the second key
   * @param firstAfterRotation the first turn's checkpoint, read through the rotated checkpointer
   * @param withoutRetired what reading the first turn's checkpoint gives with only the second key
   */
  final case class EncryptedCheckpointsResult(
    rawStore: String,
    first: StoredTurn,
    second: StoredTurn,
    firstAfterRotation: String,
    withoutRetired: Result[Option[Checkpoint]]
  )

  private def script: ScriptedClient =
    new ScriptedClient((_, call) =>
      Right(AssistantMessage(if (call == 1) "Noted, I will keep that safe." else "You are welcome."))
    )

  private def agentOn(store: Checkpointer): Result[Agent] =
    Agent.builder(AgentName, script).withRuntime(new GraphRuntime(store)).build()

  private def json(checkpoint: Checkpoint): String = ujson.write(Checkpoint.toJson(checkpoint))

  /** The thread's latest checkpoint, read from `raw` and through `encrypting`. */
  private def latestTurn(raw: Checkpointer, encrypting: Checkpointer): Result[StoredTurn] =
    for {
      stored <- raw.latest(Thread).flatMap(missing("no checkpoint in the raw store"))
      read   <- encrypting.checkpoint(Thread, stored.checkpoint.id).flatMap(missing("the checkpoint does not read"))
    } yield StoredTurn(stored.checkpoint.id, json(stored.checkpoint), json(read))

  /** Every checkpoint and event of the thread, as the raw store holds them. */
  private def everythingStored(raw: Checkpointer): Result[String] =
    for {
      checkpoints <- raw.history(Thread, None, 1000)
      events      <- raw.eventsAfter(Thread, 0L, 1000)
    } yield (checkpoints.map(json) ++ events.map(_.toString)).mkString("\n")

  private def missing[A](what: String)(found: Option[A]): Result[A] =
    found.toRight(ProcessingError("encrypted-checkpoints-example", what))

  def run(): Result[EncryptedCheckpointsResult] = {
    val raw        = InMemoryCheckpointer()
    val k1         = EncryptionKey.generate(KeyId(FirstKeyId))
    val k2         = EncryptionKey.generate(KeyId(SecondKeyId))
    val encrypting = EncryptingCheckpointer(raw, StaticKeySource(k1))
    // k2 is current and writes; k1 is retired: still read, never written with
    val rotated = EncryptingCheckpointer(raw, StaticKeySource(k2).withRetiredKey(k1))
    // a key source that has forgotten k1
    val forgotten = EncryptingCheckpointer(raw, StaticKeySource(k2))

    for {
      agent  <- agentOn(encrypting)
      _      <- agent.run(Thread, Secret)
      first  <- latestTurn(raw, encrypting)
      next   <- agentOn(rotated)
      _      <- next.run(Thread, "Thanks.")
      second <- latestTurn(raw, rotated)
      old    <- rotated.checkpoint(Thread, first.id).flatMap(missing("the first turn does not read after rotation"))
      stored <- everythingStored(raw)
    } yield EncryptedCheckpointsResult(stored, first, second, json(old), forgotten.checkpoint(Thread, first.id))
  }

  /** How a sealed value is stored: `{"llm4s:enc":"1.<key id>.<ciphertext>"}`. */
  private val SealedValue = "\"llm4s:enc\":\"1\\.([A-Za-z0-9_-]+)\\.".r

  /** The sealed values in `json`, counted by the id of the key that sealed them, in order of key id. */
  def sealedByKey(json: String): Vector[(String, Int)] =
    SealedValue.findAllMatchIn(json).map(_.group(1)).toVector.groupBy(identity).view.mapValues(_.size).toVector.sorted

  private def sealedSummary(json: String): String =
    sealedByKey(json).map((keyId, count) => s"$count under key $keyId").mkString(", ")

  private def describe(read: Result[Option[Checkpoint]]): String = read match {
    case Left(error: LLMError) => s"Left(${error.getClass.getSimpleName}): ${error.message}"
    case Right(Some(_))        => "Right(checkpoint): it opened"
    case Right(None)           => "Right(None)"
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Left(error) => println(s"Failed: ${error.formatted}")
      case Right(r) =>
        println(s"""--- turn 1, key $FirstKeyId ---
                   |The user said:                          "$Secret"
                   |Raw store holds it in plain:            ${r.first.raw.contains(Secret)}
                   |Raw store's sealed values:              ${sealedSummary(r.first.raw)}
                   |Read through EncryptingCheckpointer:    ${r.first.read.contains(Secret)}
                   |
                   |--- rotation: $SecondKeyId current, $FirstKeyId retired; turn 2 ---
                   |Newest checkpoint's sealed values:      ${sealedSummary(r.second.raw)}
                   |First turn still reads after rotation:  ${r.firstAfterRotation.contains(Secret)}
                   |
                   |--- a key source without $FirstKeyId ---
                   |Reading the first turn gives:           ${describe(r.withoutRetired)}
                   |
                   |Anywhere in the raw store in plain:     ${r.rawStore.contains(Secret)}""".stripMargin)
    }
}
