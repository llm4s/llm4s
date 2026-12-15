package org.llm4s.agent.encryption

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.core.read.ListAppender
import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.*
import org.llm4s.agent.service.*
import org.llm4s.llmconnect.auth.MutableClock
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.time.{ Clock, Instant, ZoneOffset }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * [[EncryptingScheduleStore]] (#2446, decision 7: "An `EncryptingScheduleStore` seals it (associated data: key id,
 * tenant, schedule id) ... Ids, the expression, the zone, times, policies and the webhook name stay plain"): no input
 * reaches the inner store in plain, through any call that writes one; each is bound to its tenant and schedule id; and
 * a schedule whose input cannot be opened is never submitted, and never fails a listing.
 */
class EncryptingScheduleStoreSpec
    extends AnyFlatSpec
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement {

  private val Secret = "the-patient-has-condition-x"
  private val agent  = AgentId.of("assistant").value
  private val acme   = Some(TenantId("acme"))
  private val globex = Some(TenantId("globex"))
  private val now    = Instant.parse("2026-12-07T12:00:30Z")
  private val clock  = Clock.fixed(now, ZoneOffset.UTC)
  private val cron   = CronExpression.parse("* * * * *").value
  private val next   = Instant.parse("2026-12-07T12:01:00Z")

  private def key(id: String): EncryptionKey = EncryptionKey.generate(KeyId(id))
  private val keys                           = StaticKeySource(key("k1"))
  private def id(value: String): ScheduleId  = ScheduleId.of(value).value

  private def schedule(name: String, text: String = Secret, tenant: Option[TenantId] = acme): Schedule =
    Schedule(id(name), agent, cron, QueuedInput.query(text), tenantId = tenant)
      .withWebhook(WebhookName.of("orders").value)

  private def stored(raw: ScheduleStore, s: Schedule): String =
    ujson.write(QueuedInput.toJson(raw.schedule(s.tenantId, s.id).value.input))

  "EncryptingScheduleStore" should "store no input in plain on create or update, and answer the input it was given" in {
    val raw     = InMemoryCheckpointer(clock).scheduleStore
    val store   = EncryptingScheduleStore(raw, keys)
    val created = store.create(schedule("daily"), next, 100).value
    created.input shouldBe QueuedInput.query(Secret)
    stored(raw, created) should (not.include(Secret).and(include("1.k1.")))
    store.schedule(acme, id("daily")).value shouldBe created
    store.schedules(acme, None, None, 10).value shouldBe Vector(created)

    val edited = store.update(created.withInput(QueuedInput.query(s"$Secret-2")), None).value
    edited.input shouldBe QueuedInput.query(s"$Secret-2")
    stored(raw, edited) should not.include(Secret)
  }

  it should "keep in plain what the store orders and claims by: ids, cron, zone, target, policies, webhook" in {
    val raw     = InMemoryCheckpointer(clock).scheduleStore
    val created = EncryptingScheduleStore(raw, keys).create(schedule("plain-fields"), next, 100).value
    val inner   = raw.schedule(acme, created.id).value
    inner.withInput(created.input) shouldBe created
  }

  it should "seal two writes of one input differently" in {
    val raw = InMemoryCheckpointer(clock).scheduleStore
    val s   = EncryptingScheduleStore(raw, keys)
    s.create(schedule("one"), next, 100).value
    s.create(schedule("two"), next, 100).value
    stored(raw, schedule("one")) should not be stored(raw, schedule("two"))
  }

  it should "answer due schedules and claims with their inputs opened" in {
    val later = Clock.fixed(next.plusSeconds(5), ZoneOffset.UTC)
    val base  = InMemoryCheckpointer(later).scheduleStore
    val store = EncryptingScheduleStore(base, keys)
    store.create(schedule("due"), next, 100).value
    val due = store.due(30.seconds, 10).value
    val s   = due.schedules.loneElement
    s.input shouldBe QueuedInput.query(Secret)
    due.unreadable shouldBe empty
    val claimed = store.claim(s, next, next.plusSeconds(60), ThreadId("t-1"), 0).value.value
    claimed.schedule.input shouldBe QueuedInput.query(Secret)
    stored(base, s) should not.include(Secret)
  }

  it should "bind an input to its schedule id and tenant: moved to another, it does not open" in {
    val later = Clock.fixed(next.plusSeconds(5), ZoneOffset.UTC)
    val raw   = InMemoryCheckpointer(later).scheduleStore
    val store = EncryptingScheduleStore(raw, keys)
    store.create(schedule("source"), next, 100).value
    store.create(schedule("target", text = "harmless"), next, 100).value
    store.create(schedule("source", tenant = Some(TenantId("globex"))), next, 100).value
    val sealedSource = raw.schedule(acme, id("source")).value.input

    // the source's ciphertext copied into another schedule of its tenant, and into another tenant's of its id
    val target = raw.schedule(acme, id("target")).value
    raw.update(target.withInput(sealedSource), None).value
    val other = raw.schedule(Some(TenantId("globex")), id("source")).value
    raw.update(other.withInput(sealedSource), None).value

    store.schedule(acme, id("target")).value.input shouldBe a[QueuedInput.Unreadable]
    store.schedule(Some(TenantId("globex")), id("source")).value.input shouldBe a[QueuedInput.Unreadable]
    store.schedule(acme, id("source")).value.input shouldBe QueuedInput.query(Secret)

    val due = store.due(30.seconds, 10).value
    due.schedules.map(_.id) shouldBe Vector(id("source"))
    due.unreadable.map(u => (u.tenantId, u.id)).toSet shouldBe
      Set(acme -> id("target"), Some(TenantId("globex")) -> id("source"))
    due.unreadable.foreach(u => u.problem should not.include(Secret))
  }

  it should "read on past due schedules it cannot open, so they never use up limit and hide a readable one" in {
    val later  = Clock.fixed(next.plusSeconds(3600), ZoneOffset.UTC)
    val raw    = InMemoryCheckpointer(later).scheduleStore
    val shred  = EncryptingScheduleStore(raw, StaticKeySource(key("destroyed")))
    val reader = EncryptingScheduleStore(raw, keys)
    // three schedules sealed under a key this store no longer holds, all due before the readable one
    (1 to 3).foreach(i => shred.create(schedule(s"shredded-$i"), next.plusSeconds(i.toLong), 100).value)
    reader.create(schedule("readable"), next.plusSeconds(60), 100).value
    val due = reader.due(30.seconds, 3).value
    due.schedules.map(_.id) shouldBe Vector(id("readable"))
    due.schedules.head.input shouldBe QueuedInput.query(Secret)
    due.unreadable.map(_.id) shouldBe (1 to 3).map(i => id(s"shredded-$i")).toVector
    // unreadable stays within limit however many there are
    reader.due(30.seconds, 2).value.unreadable should have size 2
    reader.due(30.seconds, 2).value.schedules.map(_.id) shouldBe Vector(id("readable"))
  }

  /** `raw`, recording the limit of every `due` asked of it. */
  final private class Counting(raw: ScheduleStore) extends ForwardingScheduleStore(raw) {
    val asked                                                  = new java.util.concurrent.ConcurrentLinkedQueue[Int]()
    override def due(redriveAfter: FiniteDuration, limit: Int) = { asked.add(limit); super.due(redriveAfter, limit) }
    def asks: Vector[Int] = { import scala.jdk.CollectionConverters.*; asked.asScala.toVector }
  }

  private def shredded(raw: ScheduleStore, n: Int): Unit = {
    val shred = EncryptingScheduleStore(raw, StaticKeySource(key("destroyed")))
    (1 to n).foreach(i => shred.create(schedule(f"shredded-$i%04d"), next.plusMillis(i.toLong), 1000).value)
  }

  it should "double its ask past unopenable schedules: log2 of how many, not one ask per limit's worth" in {
    val later    = Clock.fixed(next.plusSeconds(3600), ZoneOffset.UTC)
    val raw      = InMemoryCheckpointer(later).scheduleStore
    val counting = new Counting(raw)
    val reader   = EncryptingScheduleStore(counting, keys)
    shredded(raw, 20)
    reader.create(schedule("readable"), next.plusSeconds(60), 1000).value
    reader.due(30.seconds, 2).value.schedules.map(_.id) shouldBe Vector(id("readable"))
    // 2, then twice as many each time, until a page holds the 21 due schedules
    counting.asks shouldBe Vector(2, 4, 8, 16, 32)
  }

  it should "stop at ReadPastFactor times its limit, answering what opened and holding back what lies past it" in {
    val later    = Clock.fixed(next.plusSeconds(3600), ZoneOffset.UTC)
    val raw      = InMemoryCheckpointer(later).scheduleStore
    val counting = new Counting(raw)
    val reader   = EncryptingScheduleStore(counting, keys)
    EncryptingScheduleStore.ReadPastFactor shouldBe 100
    // 100 unopenable due schedules fill the largest ask a limit of 1 makes; the readable one is the 101st
    shredded(raw, 100)
    reader.create(schedule("behind"), next.plusSeconds(60), 1000).value
    val due = reader.due(30.seconds, 1).value
    due.schedules shouldBe empty
    due.unreadable.map(_.id) shouldBe Vector(id("shredded-0001"))
    counting.asks shouldBe Vector(1, 2, 4, 8, 16, 32, 64, 100)
    // one fewer in front of it, and it is found within the cap
    raw.delete(acme, id("shredded-0100")).value
    reader.due(30.seconds, 1).value.schedules.map(_.id) shouldBe Vector(id("behind"))
  }

  // ---- the past-the-cap warning (#3730's review: "rate-limit the past-the-cap warning, which now logs on every tick") ----

  /** The warnings an [[EncryptingScheduleStore]] logs on this thread while `body` runs. */
  private def warnings(body: => Unit): Vector[String] = {
    val logger   = LoggerFactory.getLogger(classOf[EncryptingScheduleStore]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    val previous = logger.getLevel
    appender.start()
    logger.setLevel(Level.WARN)
    logger.addAppender(appender)
    try body
    finally {
      logger.detachAppender(appender)
      logger.setLevel(previous)
      appender.stop()
    }
    appender
      .synchronized(appender.list.asScala.toVector)
      .filter(e => e.getLevel == Level.WARN && e.getThreadName == Thread.currentThread.getName)
      .map(_.getFormattedMessage)
  }

  /** `n` scheduler ticks over `store`, 15 seconds apart, each reading `limit` due schedules. */
  private def ticks(n: Int, store: ScheduleStore, time: MutableClock, limit: Int = 1): Unit =
    (1 to n).foreach { _ =>
      store.due(30.seconds, limit).value
      time.advance(15.seconds)
    }

  it should "warn once, not on every tick, while the same tenant's schedules hold a readable one back" in {
    val time   = new MutableClock(next.plusSeconds(3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    shredded(raw, 100)
    reader.create(schedule("behind", tenant = globex), next.plusSeconds(60), 1000).value
    val logged = warnings(ticks(40, reader, time)).loneElement
    logged should include("acme")
    (logged should not).include("globex")
    // the condition is this store's: another instance over the same schedules warns for itself
    warnings(ticks(2, EncryptingScheduleStore(raw, keys), time)) should have size 1
  }

  it should "warn again at once when another tenant's schedules join those holding a readable one back" in {
    val time   = new MutableClock(next.plusSeconds(3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    val shred  = EncryptingScheduleStore(raw, StaticKeySource(key("destroyed")))
    shredded(raw, 100)
    shred.create(schedule("shredded-too", tenant = globex), next.plusSeconds(30), 1000).value
    reader.create(schedule("behind"), next.plusSeconds(60), 1000).value
    (warnings(ticks(4, reader, time)).loneElement should not).include("globex")
    // one of acme's gone, globex's is the 100th of the largest ask
    raw.delete(acme, id("shredded-0001")).value
    val changed = warnings(ticks(4, reader, time)).loneElement
    changed should include("acme")
    changed should include("globex")
  }

  it should "not warn again for a count that moves while the tenants stay the same" in {
    val time   = new MutableClock(next.plusSeconds(3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    // a limit of 2 asks for 200 at most: one readable schedule and 199 of these, then 200 of these
    shredded(raw, 200)
    reader.create(schedule("ahead"), next, 1000).value
    warnings(ticks(2, reader, time, limit = 2)).loneElement should include("199")
    raw.delete(acme, id("ahead")).value
    warnings(ticks(4, reader, time, limit = 2)) shouldBe empty
  }

  it should "warn again an hour later while a readable schedule is still held back" in {
    val time   = new MutableClock(next.plusSeconds(3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    shredded(raw, 100)
    // a tick every 15 seconds: 240 make the first hour, and the 241st is an hour after the first
    warnings(ticks(240, reader, time)) should have size 1
    warnings(ticks(1, reader, time)) should have size 1
    warnings(ticks(239, reader, time)) shouldBe empty
  }

  it should "not warn when nothing is held back, nor on each return of the same condition within the hour" in {
    val time   = new MutableClock(next.plusSeconds(3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    val shred  = EncryptingScheduleStore(raw, StaticKeySource(key("destroyed")))
    shredded(raw, 99)
    warnings(ticks(2, reader, time)) shouldBe empty
    // the 100th comes and goes: a read at the edge of the cap does not warn each time it crosses it
    val logged = warnings((1 to 5).foreach { _ =>
      shred.create(schedule("edge"), next.plusSeconds(30), 1000).value
      ticks(1, reader, time)
      raw.delete(acme, id("edge")).value
      ticks(1, reader, time)
    })
    logged should have size 1
  }

  it should "warn again, not fall silent, when the store's clock is set back by an hour or more" in {
    val time   = new MutableClock(next.plusSeconds(6 * 3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    shredded(raw, 100)
    warnings(ticks(1, reader, time)) should have size 1
    time.advance(-5.hours)
    warnings(ticks(4, reader, time)) should have size 1
  }

  it should "name at most ten of the tenants, and say how many more there are" in {
    val time   = new MutableClock(next.plusSeconds(3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    val shred  = EncryptingScheduleStore(raw, StaticKeySource(key("destroyed")))
    (1 to 100).foreach { i =>
      val tenant = Some(TenantId(f"tenant-${i % 12}%02d"))
      shred.create(schedule(s"shredded-$i", tenant = tenant), next.plusMillis(i.toLong), 1000).value
    }
    val logged = warnings(ticks(1, reader, time)).loneElement
    logged should include((0 to 9).map(i => f"tenant-$i%02d").mkString(", ") + " and 2 more")
    (logged should not).include("tenant-10")
  }

  it should "fire the readable schedule once a shredded tenant's are paused or deleted, which needs no key" in {
    val time   = new MutableClock(next.plusSeconds(3600))
    val raw    = InMemoryCheckpointer(time).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    shredded(raw, 120)
    reader.create(schedule("behind", tenant = globex), next.plusSeconds(60), 1000).value
    reader.due(30.seconds, 1).value.schedules shouldBe empty
    // the guide's advice to operators, through a store that does not hold the destroyed key
    val (paused, deleted) = reader.schedules(acme, None, None, 1000).value.splitAt(60)
    paused.foreach(s => reader.update(s.withPaused(true), None).value.paused shouldBe true)
    deleted.foreach(s => reader.delete(acme, s.id).value)
    warnings {
      val due = reader.due(30.seconds, 1).value
      due.schedules.map(_.id) shouldBe Vector(id("behind"))
      due.unreadable shouldBe empty
    } shouldBe empty
  }

  it should "answer the oldest limit of several readable schedules behind unopenable ones, in due order" in {
    val later  = Clock.fixed(next.plusSeconds(3600), ZoneOffset.UTC)
    val raw    = InMemoryCheckpointer(later).scheduleStore
    val reader = EncryptingScheduleStore(raw, keys)
    shredded(raw, 3)
    (1 to 4).foreach(i => reader.create(schedule(s"readable-$i"), next.plusSeconds(60L + i), 1000).value)
    reader.due(30.seconds, 3).value.schedules.map(_.id) shouldBe (1 to 3).map(i => id(s"readable-$i")).toVector
  }

  it should "answer the inner store's unreadable rows before its own, all within limit" in {
    val later  = Clock.fixed(next.plusSeconds(3600), ZoneOffset.UTC)
    val base   = InMemoryCheckpointer(later).scheduleStore
    val reader = EncryptingScheduleStore(base, keys)
    val broken = reader.create(schedule("corrupt"), next, 1000).value
    base.corrupt(broken.tenantId, broken.id, "unknown zone id 'Mars/Olympus'")
    shredded(base, 2)
    reader.create(schedule("readable"), next.plusSeconds(60), 1000).value
    val due = reader.due(30.seconds, 2).value
    due.schedules.map(_.id) shouldBe Vector(id("readable"))
    due.unreadable.map(_.id) shouldBe Vector(id("corrupt"), id("shredded-0001"))
    reader.due(30.seconds, 5).value.unreadable.map(_.id) shouldBe
      Vector(id("corrupt"), id("shredded-0001"), id("shredded-0002"))
  }

  it should "trim the unsettled firings of a larger ask to limit" in {
    val at = new java.util.concurrent.atomic.AtomicReference[Instant](next)
    val moving = new Clock {
      def instant(): Instant                               = at.get
      def getZone: java.time.ZoneId                        = ZoneOffset.UTC
      override def withZone(zone: java.time.ZoneId): Clock = this
    }
    val raw      = InMemoryCheckpointer(moving).scheduleStore
    val counting = new Counting(raw)
    val reader   = EncryptingScheduleStore(counting, keys)
    // three firings claimed and never settled
    (1 to 3).foreach { i =>
      val s = reader.create(schedule(s"claimed-$i"), next, 1000).value
      raw.claim(s, next, next.plusSeconds(86400), ThreadId(s"t-$i"), 0).value shouldBe defined
    }
    shredded(raw, 2)
    reader.create(schedule("readable"), next.plusSeconds(1), 1000).value
    at.set(next.plusSeconds(120))
    val due = reader.due(30.seconds, 2).value
    due.schedules.map(_.id) shouldBe Vector(id("readable"))
    counting.asks.last should be > 2
    due.unsettled should have size 2
  }

  it should "list, not fail, a schedule whose key is missing here, and answer it unreadable when due" in {
    val later   = Clock.fixed(next.plusSeconds(5), ZoneOffset.UTC)
    val raw     = InMemoryCheckpointer(later).scheduleStore
    val writer  = EncryptingScheduleStore(raw, StaticKeySource(key("old")))
    val reader  = EncryptingScheduleStore(raw, keys)
    val created = writer.create(schedule("rotated"), next, 100).value
    reader.schedules(acme, None, None, 10).value.loneElement.input shouldBe a[QueuedInput.Unreadable]
    reader.due(30.seconds, 10).value.unreadable.map(_.id) shouldBe Vector(created.id)
    reader.due(30.seconds, 10).value.schedules shouldBe empty
  }

  it should "let an instance without the key edit the other fields, keeping the stored ciphertext" in {
    val raw     = InMemoryCheckpointer(clock).scheduleStore
    val writer  = EncryptingScheduleStore(raw, keys)
    val keyless = EncryptingScheduleStore(raw, StaticKeySource(key("other")))
    writer.create(schedule("paused-elsewhere"), next, 100).value
    val before = stored(raw, schedule("paused-elsewhere"))
    val read   = keyless.schedule(acme, id("paused-elsewhere")).value
    read.input shouldBe a[QueuedInput.Unreadable]
    keyless.update(read.withPaused(true), None).value.paused shouldBe true
    stored(raw, schedule("paused-elsewhere")) shouldBe before
    writer.schedule(acme, id("paused-elsewhere")).value.input shouldBe QueuedInput.query(Secret)
    // read before someone changed the input: the revision no longer matches, so the old ciphertext is not written back
    val stale = keyless.schedule(acme, id("paused-elsewhere")).value
    writer.update(writer.schedule(acme, id("paused-elsewhere")).value.withInput(QueuedInput.query("new")), None).value
    keyless.update(stale.withPaused(false), None).left.value shouldBe a[ScheduleError.Conflict]
    writer.schedule(acme, id("paused-elsewhere")).value.input shouldBe QueuedInput.query("new")
  }

  it should "refuse to store an unreadable input, and a schedule when the tenant has no key, writing nothing" in {
    val raw   = InMemoryCheckpointer(clock).scheduleStore
    val store = EncryptingScheduleStore(raw, keys)
    val bad   = schedule("unreadable").withInput(QueuedInput.Unreadable("lost"))
    store.create(bad, next, 100).isLeft shouldBe true
    val keyless = EncryptingScheduleStore(raw, StaticKeySource.tenantsOnly)
    keyless.create(schedule("keyless"), next, 100).left.value shouldBe an[EncryptionError]
    raw.schedules(acme, None, None, 10).value shouldBe empty
  }

  it should "refuse a schedule stored in plain unless plaintext reads are on" in {
    val raw = InMemoryCheckpointer(clock).scheduleStore
    raw.create(schedule("legacy"), next, 100).value
    EncryptingScheduleStore(raw, keys).schedule(acme, id("legacy")).value.input shouldBe a[QueuedInput.Unreadable]
    EncryptingScheduleStore(raw, keys, EncryptionSettings(plaintextReads = true))
      .schedule(acme, id("legacy"))
      .value
      .input shouldBe QueuedInput.query(Secret)
  }
}
