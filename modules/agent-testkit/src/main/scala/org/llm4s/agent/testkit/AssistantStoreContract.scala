package org.llm4s.agent.testkit

import org.llm4s.agent.AgentId
import org.llm4s.agent.service.*
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant }
import java.util.UUID
import java.util.concurrent.{ CyclicBarrier, Executors, TimeUnit }
import scala.annotation.unused
import scala.concurrent.duration.*

/**
 * The contract every [[org.llm4s.agent.service.AssistantStore]] must meet (#2448,
 * `docs/superpowers/specs/2026-12-05-versioned-assistants-design.md`), as a ScalaTest suite. Mix it into a spec and
 * implement [[newStore]]:
 *
 * {{{
 * class InMemoryAssistantStoreContractSpec extends AnyFlatSpec with AssistantStoreContract:
 *   protected def newStore(clock: java.time.Clock): org.llm4s.agent.service.AssistantStore =
 *     new org.llm4s.agent.service.InMemoryAssistantStore(clock)
 * }}}
 *
 * The cases are the ones the `AssistantStore` Scaladoc states: an assistant created at version 1, active, and kept
 * through a reopen; a second create of an id refused `Exists`, the first unchanged; versions numbered in the order
 * they are added, staged or activated, and each of the adds raced at once given a number of its own; any version
 * activated, a version the assistant does not have refused `NoSuchVersion`; versions kept as written; a missing
 * assistant `NotFound` or `None`; assistants listed by id; times stamped by the store's clock; and a version's
 * `activatedAt` set the first time it becomes the active one - created or added active, or activated - absent while
 * it is staged, and kept whichever version is activated afterwards, through a rollback and a reopen.
 *
 * By default the store must stamp by the `clock` it is given, which the suite moves; a store that stamps by a database
 * server's clock sets [[stampsByGivenClock]] to `false`. A durable store overrides [[reopen]]. Cases may share one
 * database: each uses assistant ids of its own.
 */
trait AssistantStoreContract extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues:

  /** An assistant store for one case, stamping times by `clock`. */
  protected def newStore(clock: Clock): AssistantStore

  /** Closes `store` and opens its storage again, as a restarted process would. The default hands it back. */
  protected def reopen(store: AssistantStore, @unused clock: ManualClock): AssistantStore = store

  /** Whether the store stamps times by the clock it is given; `false` for a store that uses its database's clock. */
  protected def stampsByGivenClock: Boolean = true

  private val agent = AgentId.unsafe("contract-agent")

  /** An assistant id no other case uses, so cases may share a database. */
  private def freshId(label: String): AssistantId =
    AssistantId.of(s"$label-${UUID.randomUUID().toString.take(8)}").value

  private def prompt(text: String): AssistantConfig = AssistantConfig().withSystemPrompt(text)

  private def fresh(): (ManualClock, AssistantStore) =
    val clock = ManualClock(Instant.parse("2026-12-05T10:00:00Z"))
    clock -> newStore(clock)

  "An assistant store" should "create an assistant at version 1, active, and keep it through a reopen" in {
    val (clock, store) = fresh()
    val id             = freshId("create")
    val config         = AssistantConfig(Some("p"), Some("m"), Some(Vector("a", "b")), Map("temperature" -> "0.2"))
    val created        = store.create(id, agent, config).value
    (created.id, created.agentId, created.activeVersion, created.latestVersion) shouldBe ((id, agent, 1, 1))
    if stampsByGivenClock then
      created.createdAt shouldBe clock.instant()
      created.updatedAt shouldBe clock.instant()
    val reopened = reopen(store, clock)
    reopened.assistant(id).value.value shouldBe created
    val version = reopened.version(id, 1).value.value
    (version.assistantId, version.version, version.config) shouldBe ((id, 1, config))
    reopened.versions(id).value shouldBe Vector(version)
  }

  it should "refuse a second create of an id, leaving the first as it was" in {
    val (_, store) = fresh()
    val id         = freshId("twice")
    val first      = store.create(id, agent, prompt("first")).value
    store.create(id, agent, prompt("second")).left.value shouldBe AssistantStoreError.Exists(id)
    store.assistant(id).value.value shouldBe first
    store.versions(id).value.map(_.config) shouldBe Vector(prompt("first"))
  }

  it should "number versions in the order they are added, activating each unless it is staged" in {
    val (clock, store) = fresh()
    val id             = freshId("versions")
    store.create(id, agent, prompt("one")).value
    clock.advance(1.minute)
    val second = store.addVersion(id, prompt("two"), activate = true).value
    (second.activeVersion, second.latestVersion) shouldBe ((2, 2))
    if stampsByGivenClock then second.updatedAt shouldBe clock.instant()
    val staged = store.addVersion(id, prompt("three"), activate = false).value
    (staged.activeVersion, staged.latestVersion) shouldBe ((2, 3))
    store.versions(id).value.map(v => v.version -> v.config.systemPrompt) shouldBe
      Vector(1 -> Some("one"), 2 -> Some("two"), 3 -> Some("three"))
    if stampsByGivenClock then store.version(id, 2).value.value.createdAt shouldBe clock.instant()
  }

  it should "give each of concurrent adds a version of its own" in {
    val (_, store) = fresh()
    val id         = freshId("raced")
    store.create(id, agent, prompt("0")).value
    val n       = 8
    val barrier = new CyclicBarrier(n)
    val pool    = Executors.newFixedThreadPool(n)
    val futures = (1 to n).map { i =>
      pool.submit(() =>
        barrier.await(10, TimeUnit.SECONDS)
        store.addVersion(id, prompt(i.toString), activate = true)
      )
    }
    val added = futures.map(_.get(30, TimeUnit.SECONDS).value)
    pool.shutdownNow()
    added.map(_.latestVersion).toSet shouldBe (2 to n + 1).toSet
    store.versions(id).value.map(_.version) shouldBe (1 to n + 1).toVector
    store.versions(id).value.drop(1).map(_.config.systemPrompt.value).toSet shouldBe (1 to n).map(_.toString).toSet
    store.assistant(id).value.value.latestVersion shouldBe n + 1
  }

  it should "activate any version it has, older or newer, and refuse one it has not" in {
    val (_, store) = fresh()
    val id         = freshId("activate")
    store.create(id, agent, prompt("one")).value
    store.addVersion(id, prompt("two"), activate = true).value
    store.activate(id, 1).value.activeVersion shouldBe 1
    store.activate(id, 2).value.activeVersion shouldBe 2
    store.activate(id, 3).left.value shouldBe AssistantStoreError.NoSuchVersion(id, 3, 2)
    store.activate(id, 0).left.value shouldBe AssistantStoreError.NoSuchVersion(id, 0, 2)
    store.assistant(id).value.value.activeVersion shouldBe 2
    store.versions(id).value.map(_.config) shouldBe Vector(prompt("one"), prompt("two"))
  }

  it should "answer a missing assistant NotFound or None" in {
    val (_, store) = fresh()
    val id         = freshId("missing")
    store.assistant(id).value shouldBe None
    store.version(id, 1).value shouldBe None
    store.versions(id).left.value shouldBe AssistantStoreError.NotFound(id)
    store.addVersion(id, prompt("x"), activate = true).left.value shouldBe AssistantStoreError.NotFound(id)
    store.activate(id, 1).left.value shouldBe AssistantStoreError.NotFound(id)
    store.create(id, agent, prompt("x")).value
    store.version(id, 2).value shouldBe None
  }

  it should "list assistants by id" in {
    val (_, store) = fresh()
    val ids        = Vector("list-c", "list-a", "list-b").map(freshId)
    ids.foreach(store.create(_, agent, AssistantConfig.empty).value)
    val listed = store.assistants().value.map(_.id).filter(ids.contains)
    listed shouldBe ids.sorted
  }

  it should "record when a version first became active, and keep it whichever version is activated next" in {
    val (clock, store)                             = fresh()
    val id                                         = freshId("activated")
    def activatedAt(version: Int): Option[Instant] = store.version(id, version).value.value.activatedAt

    // created active
    store.create(id, agent, prompt("one")).value
    val first = activatedAt(1)
    first shouldBe defined
    if stampsByGivenClock then first.value shouldBe clock.instant()

    // added active: its own time, and the version it replaced keeps the one it had
    clock.advance(1.minute)
    store.addVersion(id, prompt("two"), activate = true).value
    val second = activatedAt(2)
    second shouldBe defined
    if stampsByGivenClock then second.value shouldBe clock.instant()
    activatedAt(1) shouldBe first

    // staged: none until it is activated
    clock.advance(1.minute)
    store.addVersion(id, prompt("three"), activate = false).value
    activatedAt(3) shouldBe None
    store.versions(id).value.map(_.activatedAt) shouldBe Vector(first, second, None)

    // a rollback to a version that has been active keeps its time, clears no other, and activates no staged one
    clock.advance(1.minute)
    store.activate(id, 1).value.activeVersion shouldBe 1
    store.versions(id).value.map(_.activatedAt) shouldBe Vector(first, second, None)

    // a refused activation records nothing
    store.activate(id, 4).left.value shouldBe AssistantStoreError.NoSuchVersion(id, 4, 3)
    store.versions(id).value.map(_.activatedAt) shouldBe Vector(first, second, None)

    // the staged version, activated: set then, and the others' kept
    clock.advance(1.minute)
    store.activate(id, 3).value.activeVersion shouldBe 3
    val third = activatedAt(3)
    third shouldBe defined
    if stampsByGivenClock then third.value shouldBe clock.instant()
    clock.advance(1.minute)
    store.activate(id, 2).value.activeVersion shouldBe 2
    store.activate(id, 3).value.activeVersion shouldBe 3
    store.versions(id).value.map(_.activatedAt) shouldBe Vector(first, second, third)

    reopen(store, clock).versions(id).value.map(_.activatedAt) shouldBe Vector(first, second, third)
  }
