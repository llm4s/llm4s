package org.llm4s.agent.testkit

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.agent.encryption.*
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolOutcome, ToolSet }
import org.llm4s.annotation.Experimental
import org.llm4s.error.ProcessingError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * Key rotation over a store (#3242), as a ScalaTest suite: retention never makes a retired key droppable, and a
 * rewrap does. After a rewrap, and a scan that counts no value under the retired key and none in plain, the key - and
 * `plaintextReads` - can go, and every thread still reads, recovers and resumes exactly as before: the same values,
 * ids and sequence numbers.
 *
 * Mix it into a spec and give it a fresh, empty, unencrypted store per case - a scan and a rewrap visit the whole
 * store - which the suite wraps in [[org.llm4s.agent.encryption.EncryptingCheckpointer EncryptingCheckpointer]]
 * itself, with keys of its own:
 * {{{
 * class MyStoreKeyRotationContractSpec extends AnyFlatSpec with KeyRotationContract:
 *   protected def newStore(): Checkpointer = MyStore.open(...)
 * }}}
 */
@Experimental
trait KeyRotationContract extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues:
  import KeyRotationContract.*

  /** A fresh, empty store for one case, unencrypted: the suite encrypts above it. */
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
    scanned(rotated).keyIds should contain(old.id)

    val dropped = EncryptingCheckpointer(raw, StaticKeySource(next))
    dropped.latest(on).left.value shouldBe EncryptionError.UnknownKey(old.id)
    dropped.history(on, None, 10).left.value shouldBe EncryptionError.UnknownKey(old.id)
    dropped.effect(on, effectKey(on)).left.value shouldBe EncryptionError.UnknownKey(old.id)
  }

  "KeyRotationContract: a rewrap" should "re-seal every row under the new key, so the old one can be dropped, changing nothing read" in {
    val raw         = newStore()
    val (old, next) = (newKey("old"), newKey("new"))
    val threads     = Vector(thread("a"), thread("b"))
    threads.foreach(fill(EncryptingCheckpointer(raw, StaticKeySource(old)), _))

    val rotated   = EncryptingCheckpointer(raw, StaticKeySource(next).withRetiredKey(old))
    val before    = threads.map(read(rotated, _))
    val inventory = scanned(rotated)
    inventory.keyIds shouldBe Set(old.id)
    inventory.plaintext shouldBe 0L

    val pages = rewrapped(rotated)
    pages.map(_.rewrapped).sum shouldBe threads.size
    pages.flatMap(_.failed) shouldBe empty
    pages.flatMap(_.busy) shouldBe empty
    onlyUnder(scanned(rotated), next)

    val dropped = EncryptingCheckpointer(raw, StaticKeySource(next))
    threads.map(read(dropped, _)) shouldBe before
    // a second pass finds nothing left to do
    rewrapped(dropped).map(_.rows).sum shouldBe 0L
  }

  it should "let a retired key go after which an agent's threads still read, recover and resume" in {
    val raw                         = newStore()
    val (old, next)                 = (newKey("old"), newKey("new"))
    val (failing, suspending, done) = (thread("recover"), thread("resume"), thread("done"))

    def agent(keys: EncryptionKeySource, client: LLMClient) =
      Agent
        .builder("rotation", client)
        .withRuntime(new GraphRuntime(EncryptingCheckpointer(raw, keys)))
        .withToolSet(ToolSet.of(lookup).value)
        .withMiddleware(new ApprovalMiddleware(_ => Some("every lookup is reviewed")))
        .build()
        .value

    val first = agent(StaticKeySource(old), Scripted(text("first answer")))
    first.run(done, "a question").value.answer.value shouldBe "first answer"
    val down = agent(StaticKeySource(old), Scripted(Left(ProcessingError("provider", "the provider is down"))))
    down.run(failing, "a question").isLeft shouldBe true
    val asking    = agent(StaticKeySource(old), Scripted(calling("lookup")))
    val suspended = asking.run(suspending, "look it up").value
    val pending = suspended.status match
      case AgentStatus.Suspended(suspension) if suspension.approvals.size == 1 => suspension.approvals.head._1
      case other => fail(s"expected one approval, got $other")

    val rotated = EncryptingCheckpointer(raw, StaticKeySource(next).withRetiredKey(old))
    val before  = Vector(failing, suspending, done).map(read(rotated, _))
    scanned(rotated).keyIds shouldBe Set(old.id)
    rewrapped(rotated).flatMap(_.failed) shouldBe empty
    onlyUnder(scanned(rotated), next)

    val dropped = StaticKeySource(next)
    Vector(failing, suspending, done).map(read(EncryptingCheckpointer(raw, dropped), _)) shouldBe before
    agent(dropped, Scripted(text("recovered"))).recover(failing).value.answer.value shouldBe "recovered"
    agent(dropped, Scripted(text("resumed")))
      .resume(suspending, Map(suspended.approve(pending)))
      .value
      .answer
      .value shouldBe "resumed"
    agent(dropped, Scripted(text("second answer"))).run(done, "again").value.answer.value shouldBe "second answer"
  }

  it should "re-seal a thread that has no checkpoint, only effect records and events, so its key can go too" in {
    val raw         = newStore()
    val (old, next) = (newKey("old"), newKey("new"))
    val on          = thread("bare")
    val first       = EncryptingCheckpointer(raw, StaticKeySource(old))
    val token       = claimed(first, on, None)
    first.commit(on, Commit(token, None, events = Vector(custom("none")), effects = Vector(effect(on)))).value
    first.release(on, token).value
    raw.latest(on).value shouldBe None

    val rotated = EncryptingCheckpointer(raw, StaticKeySource(next).withRetiredKey(old))
    val events  = rotated.eventsAfter(on, 0L, 10).value
    val record  = rotated.effect(on, effectKey(on)).value
    scanned(rotated).keyIds shouldBe Set(old.id)
    rewrapped(rotated).map(_.rewrapped).sum shouldBe 1
    onlyUnder(scanned(rotated), next)

    val dropped = EncryptingCheckpointer(raw, StaticKeySource(next))
    dropped.eventsAfter(on, 0L, 10).value shouldBe events
    dropped.effect(on, effectKey(on)).value shouldBe record
  }

  it should "leave a thread a live run holds as it is, and finish it on a later call" in {
    val raw         = newStore()
    val (old, next) = (newKey("old"), newKey("new"))
    val on          = thread("busy")
    fill(EncryptingCheckpointer(raw, StaticKeySource(old)), on)
    val rotated = EncryptingCheckpointer(raw, StaticKeySource(next).withRetiredKey(old))
    val before  = read(rotated, on)
    val run     = claimed(raw, on, None)

    val held = rewrapped(rotated)
    held.flatMap(_.busy) shouldBe Vector(on)
    held.map(_.rewrapped).sum shouldBe 0
    scanned(rotated).keyIds should contain(old.id)
    // the run's claim is untouched: it still commits
    rotated.commit(on, Commit(run, None, events = Vector(custom("c2")))).value
    raw.release(on, run).value

    rewrapped(rotated).map(_.rewrapped).sum shouldBe 1
    onlyUnder(scanned(rotated), next)
    val after = read(EncryptingCheckpointer(raw, StaticKeySource(next)), on)
    after.copy(events = after.events.dropRight(1)) shouldBe before
  }

  it should "page through the store a bounded step at a time, and pick up from any cursor" in {
    val raw         = newStore()
    val (old, next) = (newKey("old"), newKey("new"))
    val threads     = Vector.fill(3)(thread("paged"))
    threads.foreach(fill(EncryptingCheckpointer(raw, StaticKeySource(old)), _))
    val rotated = EncryptingCheckpointer(raw, StaticKeySource(next).withRetiredKey(old))

    // a spent budget still finishes one thread a call
    val tight = RewrapPolicy(batchSize = 2, budget = 1.nanosecond)
    val first = rotated.rewrap(None, tight).value
    first.examined shouldBe 1
    first.next shouldBe defined
    // stopped there, and started again from the beginning: the done thread is only read
    val pages = rewrapped(rotated, tight)
    pages.map(_.rewrapped).sum shouldBe threads.size - 1
    pages.foreach(_.examined should be <= 1)
    onlyUnder(scanned(rotated, batchSize = 1), next)
  }

  it should "seal what was stored in plain only with plaintext reads on, after which they can be turned off" in {
    val raw = newStore()
    val key = newKey("first")
    val on  = thread("plain")
    fill(raw, on)
    val strict  = EncryptingCheckpointer(raw, StaticKeySource(key))
    val before  = read(raw, on)
    val counted = scanned(strict)
    counted.plaintext should be > 0L
    counted.keyIds shouldBe empty

    rewrapped(strict).flatMap(_.failed).map(_._2) should matchPattern { case Seq(_: EncryptionError.NotEncrypted) => }
    val migrating = EncryptingCheckpointer(raw, StaticKeySource(key), EncryptionSettings().withPlaintextReads(true))
    rewrapped(migrating).map(_.rewrapped).sum shouldBe 1
    onlyUnder(scanned(strict), key)
    read(strict, on) shouldBe before
  }

  it should "re-seal a tenant's thread with that tenant's current key" in {
    val raw                = newStore()
    val (old, next, other) = (newKey("acme-old"), newKey("acme-new"), newKey("default"))
    val on                 = thread("tenant")
    fill(EncryptingCheckpointer(raw, StaticKeySource(other).withTenantKey(TenantId("acme"), old)), on, Some("acme"))
    val rotated =
      EncryptingCheckpointer(raw, StaticKeySource(other).withTenantKey(TenantId("acme"), next).withRetiredKey(old))
    rewrapped(rotated).map(_.rewrapped).sum shouldBe 1
    scanned(rotated).keyIds shouldBe Set(next.id)
  }

  // ---- helpers ----

  /** Every value is sealed under `key`: some are, none is under another key, and none is in plain. */
  private def onlyUnder(inventory: KeyInventory, key: EncryptionKey) =
    inventory.keyIds shouldBe Set(key.id)
    inventory.plaintext shouldBe 0L

  private def claimed(store: Checkpointer, on: ThreadId, tenant: Option[String]): FencingToken =
    store.claim(on, ClaimRequest(RunId("r1"), tenant.map(TenantId(_)), 30.seconds)).value.token

  /**
   * A thread holding every kind of sealed value: two checkpoints, so a history, the latest with a pending write, a
   * custom event against each, and an effect record.
   */
  private def fill(store: Checkpointer, on: ThreadId, tenant: Option[String] = None): Unit =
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

  /** Everything a reader sees of `on`, as text: values, ids and sequence numbers. */
  private def read(store: Checkpointer, on: ThreadId): Seen =
    val latest = store.latest(on).value.value
    Seen(
      ujson.write(Checkpoint.toJson(latest.checkpoint)),
      latest.pendingWrites.map(upickle.default.write(_)),
      store.history(on, None, 1000).value.map(c => ujson.write(Checkpoint.toJson(c))),
      store.eventsAfter(on, 0L, 1000).value.map(upickle.default.write(_)),
      store.effect(on, effectKey(on)).value.map(r => ujson.write(EffectRecord.toJson(r)))
    )

  /** The whole store's inventory, every page added up; fails the case if a thread could not be read. */
  private def scanned(store: EncryptingCheckpointer, batchSize: Int = 2): KeyInventory =
    @scala.annotation.tailrec
    def loop(after: Option[ThreadId], found: KeyInventory): KeyInventory =
      val page = store.scanKeys(after, batchSize).value
      withClue("a thread the scan could not read: ")(page.failed shouldBe empty)
      page.next match
        case None       => found ++ page.inventory
        case Some(next) => loop(Some(next), found ++ page.inventory)
    loop(None, KeyInventory.empty)

  /** Every page of a rewrap of the whole store. */
  private def rewrapped(
    store: EncryptingCheckpointer,
    policy: RewrapPolicy = RewrapPolicy(batchSize = 2)
  ): Vector[RewrapPage] =
    @scala.annotation.tailrec
    def loop(after: Option[ThreadId], done: Vector[RewrapPage]): Vector[RewrapPage] =
      val page = store.rewrap(after, policy).value
      page.next match
        case None       => done :+ page
        case Some(next) => loop(Some(next), done :+ page)
    loop(None, Vector.empty)

@Experimental
object KeyRotationContract:
  private val at      = Instant.parse("2026-11-28T12:00:00Z")
  private val counter = new AtomicInteger(0)

  /** What a reader sees of a thread, as text, so two reads compare by value. */
  final private case class Seen(
    latest: String,
    writes: Vector[String],
    history: Vector[String],
    events: Vector[String],
    effect: Option[String]
  )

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

  // ---- an agent's threads ----

  final private case class Lookup(text: String) derives ReadWriter

  private val lookup = AgentTool(
    AgentToolSpec[Lookup](
      "lookup",
      "looks it up",
      Schema.`object`[Lookup]("args").withRequiredField("text", Schema.string("t"))
    )
  )((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("found"))))

  private def calling(tool: String): Result[Completion] =
    Right(completion(AssistantMessage(None, Seq(ToolCall(ToolCallId("c1"), tool, ujson.Obj("text" -> "x"))))))

  private def text(content: String): Result[Completion] = Right(completion(AssistantMessage(content, Seq.empty)))

  private def completion(message: AssistantMessage): Completion =
    Completion(
      id = "key-rotation-contract",
      created = Instant.EPOCH,
      model = ModelName("contract-model"),
      message = message,
      usage = Some(TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)),
      finishReason = if message.toolCalls.nonEmpty then FinishReason.ToolCalls else FinishReason.Stop
    )

  /** Answers call N with `responses(N)`, and the last one from then on. */
  final private class Scripted(responses: Result[Completion]*) extends LLMClient:
    private val calls = new AtomicInteger(0)

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      responses(math.min(calls.getAndIncrement(), responses.size - 1))

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)

    override def contextWindow: Int     = 128000
    override def reserveCompletion: Int = 4096
