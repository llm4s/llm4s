package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.encryption.{ EncryptingRunQueue, EncryptingScheduleStore, EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.*
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant, ZoneOffset }
import scala.concurrent.duration.*

/**
 * [[RunScheduler]] over an [[EncryptingScheduleStore]] (#2446, decisions 5 and 7): an instance that cannot open a
 * schedule's input leaves it to the others and never submits it.
 */
class RunSchedulerEncryptionSpec
    extends AnyFlatSpec
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement {

  private val Secret = "the-patient-has-condition-x"
  private val agent  = AgentId.of("assistant").value
  private val cron   = CronExpression.parse("* * * * *").value
  private val next   = Instant.parse("2026-12-07T12:01:00Z")

  private def key(id: String): EncryptionKey = EncryptionKey.generate(KeyId(id))
  private val keys                           = StaticKeySource(key("k1"))
  private def id(value: String): ScheduleId  = ScheduleId.of(value).value

  private def schedule(name: String): Schedule =
    Schedule(id(name), agent, cron, QueuedInput.query(Secret))

  "A RunScheduler over it" should "never submit a firing whose input it cannot open, leaving it for a scheduler that can" in {
    val clockM    = Clock.fixed(next.plusSeconds(5), ZoneOffset.UTC)
    val store     = InMemoryCheckpointer(clockM)
    val writer    = EncryptingScheduleStore(store.scheduleStore, keys)
    val created   = writer.create(schedule("only-with-key"), next, 100).value
    val submitter = new RunSubmitter(EncryptingRunQueue(store.runQueue, StaticKeySource(key("q"))), store)
    // an instance without the schedule's key: it claims nothing it cannot open, as due answers the schedule unreadable
    val keyless = new RunScheduler(
      EncryptingScheduleStore(store.scheduleStore, StaticKeySource(key("other"))),
      submitter,
      new GraphRuntime(store, clockM)
    )
    keyless.tick().value
    store.scheduleStore.firings(None, created.id, 10).value shouldBe empty
    // an instance with it fires it
    val keyed = new RunScheduler(writer, submitter, new GraphRuntime(store, clockM))
    keyed.tick().value
    val firing = store.scheduleStore.firings(None, created.id, 10).value.loneElement
    firing.outcome.value shouldBe a[FiringOutcome.Submitted]
  }

  it should "leave a firing claimed for an input it cannot open unsettled, unsubmitted, for one that can to re-drive" in {
    val moving = new java.util.concurrent.atomic.AtomicReference[Instant](next.plusSeconds(5))
    val clockM = new Clock {
      def instant(): Instant                               = moving.get
      def getZone: java.time.ZoneId                        = ZoneOffset.UTC
      override def withZone(zone: java.time.ZoneId): Clock = this
    }
    val store     = InMemoryCheckpointer(clockM)
    val writer    = EncryptingScheduleStore(store.scheduleStore, keys)
    val keyless   = EncryptingScheduleStore(store.scheduleStore, StaticKeySource(key("other")))
    val created   = writer.create(schedule("claimed"), next, 100).value
    val submitter = new RunSubmitter(store.runQueue, store)
    // the key is lost between the tick's read of what is due and its claim: the claim answers the input unreadable
    val losing = new ForwardingScheduleStore(keyless) {
      override def due(redriveAfter: FiniteDuration, limit: Int) = writer.due(redriveAfter, limit)
    }
    new RunScheduler(losing, submitter, new GraphRuntime(store, clockM)).tick().value
    val firing = store.scheduleStore.firings(None, created.id, 10).value.loneElement
    firing.outcome shouldBe None
    store.runQueue.openEntries(None, firing.threadId).value shouldBe empty

    // a scheduler holding the key re-drives it once redriveAfter has passed
    moving.set(moving.get.plusSeconds(31))
    new RunScheduler(writer, submitter, new GraphRuntime(store, clockM)).tick().value
    store.scheduleStore.firings(None, created.id, 10).value.loneElement.outcome.value shouldBe
      a[FiringOutcome.Submitted]
    store.runQueue.openEntries(None, firing.threadId).value.loneElement.input shouldBe QueuedInput.query(Secret)
  }

  it should "fire a readable schedule behind a batch of due schedules whose key was destroyed" in {
    val clockM = Clock.fixed(next.plusSeconds(3600), ZoneOffset.UTC)
    val store  = InMemoryCheckpointer(clockM)
    val shred  = EncryptingScheduleStore(store.scheduleStore, StaticKeySource(key("destroyed")))
    val reader = EncryptingScheduleStore(store.scheduleStore, keys)
    (1 to 3).foreach(i => shred.create(schedule(s"shredded-$i"), next.plusSeconds(i.toLong), 100).value)
    val readable = reader.create(schedule("readable"), next.plusSeconds(60), 100).value
    val scheduler = new RunScheduler(
      reader,
      new RunSubmitter(store.runQueue, store),
      new GraphRuntime(store, clockM),
      SchedulerSettings(batchSize = 3)
    )
    scheduler.tick().value
    store.scheduleStore.firings(None, readable.id, 10).value.loneElement.outcome.value shouldBe
      a[FiringOutcome.Submitted]
    (1 to 3).foreach(i => store.scheduleStore.firings(None, id(s"shredded-$i"), 10).value shouldBe empty)
  }
}
