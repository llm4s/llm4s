package org.llm4s.agent.testkit

import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.agent.graph.*
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.types.Result
import org.scalatest.{ Assertion, EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant }
import scala.annotation.unused
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{
  ConcurrentHashMap,
  CopyOnWriteArrayList,
  CountDownLatch,
  CyclicBarrier,
  LinkedBlockingQueue,
  TimeUnit
}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The contract every [[org.llm4s.agent.graph.Checkpointer]] must meet, as a ScalaTest suite. Mix it
 * into a spec, implement [[newCheckpointer]], and every case below runs against your store:
 *
 * {{{
 * class SqliteCheckpointerContractSpec extends AnyFlatSpec with CheckpointerContract:
 *   protected def newCheckpointer(clock: java.time.Clock): Checkpointer =
 *     SqliteCheckpointer.open(freshDatabaseFile(), clock)
 * }}}
 *
 * The cases are the ones the `Checkpointer` Scaladoc states, in three groups:
 *
 *  - '''The store''', called directly: commits applied atomically or not at all; a new checkpoint
 *    accepted only over the latest ([[org.llm4s.agent.graph.GraphError.CheckpointConflict GraphError.CheckpointConflict]]) and pending writes only for
 *    it ([[org.llm4s.agent.graph.GraphError.InvalidCommit GraphError.InvalidCommit]]); events numbered contiguously in commit order and never
 *    reused, also after a refused commit, compaction or `deleteThread` - a new thread of a deleted
 *    thread's id is numbered on past the deleted thread's events, and a read from inside the deleted
 *    log is refused ([[org.llm4s.agent.graph.GraphError.ThreadDeleted GraphError.ThreadDeleted]]), also while waiting; compaction and
 *    [[org.llm4s.agent.graph.GraphError.ReplayUnavailable GraphError.ReplayUnavailable]]; `deleteThread`, fenced by the current claim's token like a
 *    commit ([[org.llm4s.agent.graph.GraphError.StaleClaim GraphError.StaleClaim]] otherwise, deleting nothing); checkpoints, pending writes and events read
 *    back as written; the checkpoint history - every superseded checkpoint kept, newest first, paged
 *    and read by id, ids never repeated, a blocked turn retracted (`Commit.retractTurn`), and pruning
 *    by age (by when the store committed, never a skewed producer's timestamps), by count and by event count, never the
 *    latest checkpoint; effect records (design §4.24) -
 *    upserted by key and fenced like any commit, released at a commit with a checkpoint exactly as
 *    `Commit.releasesEffect` says, kept by `prune` and across a reopen, removed by `deleteThread`; child threads (design
 *    4.41) - a checkpoint's `origin` (its trace context and a background child's starting agent included, designs 4.58
 *    and #2452) and `outcome` read back, a format-7
 *    checkpoint read with neither, and `children`
 *    listing a parent's children oldest first, paged, without a tenant, never one deleted or one whose latest
 *    checkpoint names another parent; the thread registry (design 4.52) - metadata kept and replaced only by a fenced
 *    commit, a tenant's root threads listed newest first by commit time, paged, filtered by status (judged by the latest
 *    checkpoint and a live claim, by the store's clock), agent, metadata and age, and its incomplete threads oldest
 *    first, never another tenant's, a child or a deleted thread; the retention sweep (design 4.53) - every thread,
 *    tombstones included, visited once in pages of at most `batchSize`, each pruned as `prune` prunes it, by commit
 *    time, a protected thread keeping the newest checkpoint of each protected run and its tombstone, a failing guard
 *    changing nothing, and a tombstone reclaimed only once older than `tombstoneAge` by the store's clock, its log's
 *    readers still refused with `ThreadDeleted` and a new thread of the id numbered past it, across a reopen (on
 *    storage of its own, [[isolatedCheckpointer]]); and claims and fencing - one
 *    live claim per thread, tokens strictly
 *    increasing, takeover once a claim has expired by the store's clock (naming the expired claim's
 *    holder as `takenOverFrom`), the tenant recorded on each claim - a holder named, in a refusal or as
 *    `takenOverFrom`, only to a claim of its own tenant, also across a reopen - renewal and release by the
 *    current token only, a refused claim leaving the live one as it was, a claim sent again with its request's id
 *    renewed and answered with the claim it was granted, also across a reopen (#3338), and every commit refused
 *    with [[org.llm4s.agent.graph.GraphError.StaleClaim GraphError.StaleClaim]] unless it carries the current token - checked before any other
 *    refusal, and including from many threads at once; one claim granted of many raced at once from
 *    as many stores over the storage ([[contenders]]); stored values kept apart from those callers
 *    pass in and are given back - and change notification:
 *    `awaitEventsAfter` returns what is there at once, returns a commit made meanwhile through
 *    this store or another over the same storage within about its `timeout` - and, for a store told
 *    of commits ([[wakeBound]]), within that bound of the commit however long its `timeout` - returns
 *    empty when nothing lands, and ends its wait when interrupted.
 *  - '''Two runtimes over one store''': a second [[org.llm4s.agent.graph.GraphRuntime GraphRuntime]] is refused a thread whose run is
 *    live in the first ([[org.llm4s.agent.graph.GraphError.ThreadBusy GraphError.ThreadBusy]] naming the holder); a run that keeps renewing is
 *    not taken over; once a claim expires, the second runtime recovers the thread without re-running
 *    the first run's completed tasks, and the first run's later commits are refused as stale, so it
 *    ends with [[org.llm4s.agent.graph.GraphError.ClaimLost GraphError.ClaimLost]] and leaves nothing in the thread; and of several
 *    runtimes recovering one thread at once, exactly one is admitted; `updateState` and `fork` from a
 *    second runtime are refused while a run is live in the first, and fenced by their own claim; and
 *    a run a node blocks leaves nothing of its turn in the history; and a claim of another tenant on a
 *    thread never reveals its run id to the thread's own tenant - not through `ThreadBusy`, also while it
 *    has claimed but not yet checkpointed, not as `RunRecovered.takenOverFrom` once it lapses, and not
 *    through `ClaimLost` when it takes over a run of the owner.
 *  - '''Subscriptions across runtimes''', each runtime over a store of its own on the same storage
 *    ([[sibling]]): a subscription in one runtime receives the durable events of runs another
 *    runtime commits - in order, without gap or duplicate, when it joined before or mid-run - while
 *    runs alternate between the runtimes; resumes from a sequence number after its runtime restarts;
 *    never receives another runtime's live progress; stops watching the store when cancelled; and
 *    ends with [[org.llm4s.agent.graph.DisconnectReason.TenantMismatch DisconnectReason.TenantMismatch]], delivering nothing of it, when another runtime
 *    creates the thread for another tenant.
 *
 * Claim expiry is judged by the store's clock. By default the store under test must use the `clock`
 * it is given for that (and may use it for nothing else), and the suite moves a [[ManualClock]]; it
 * never waits for real time to pass a claim's `ttl`. A store that judges expiry by a clock it cannot
 * be handed - a database server's `now()` - overrides [[advanceStoreClock]] to make claims expire
 * as if that clock had moved (for example by moving every stored expiry back), and sets
 * [[exactExpiry]] to `false`, so that the cases check expiry by its effect only.
 *
 * A durable store also overrides [[reopen]], so that the cases about claims and tokens surviving a
 * restart - a process that closes the store and opens the same storage again - run against storage
 * that was really closed. The default reopens nothing and hands the same instance back. It overrides
 * [[sibling]] too, so that the cases about subscriptions across runtimes put each runtime on a store
 * of its own - another connection, as another process would open - and change notification is
 * checked between stores, not within one; and the cases racing many claims at once spread them over
 * that many stores ([[contenders]], by default built with `sibling`), so that a store's own storage
 * decides the race - for `SqliteCheckpointer`, sixteen connections to one file.
 *
 * Each case gets a new store from [[newCheckpointer]] and uses its own thread ids; the store need
 * not be empty of other threads.
 */
trait CheckpointerContract extends AnyFlatSpecLike with Matchers with EitherValues with OptionValues:

  /**
   * A store for one test case, whose claims expire by `clock`. It may share a backing database with
   * other cases: each case uses thread ids of its own.
   */
  protected def newCheckpointer(clock: Clock): Checkpointer

  /** How long a case waits for a run or a background step before it fails rather than hangs. */
  protected def contractWait: FiniteDuration = 10.seconds

  /**
   * Closes `store` and opens the storage behind it again, as a restarted process would; the store
   * returned must judge claims by the same `clock`. The default hands `store` back unchanged, which
   * is right for a store that keeps nothing beyond its instance, such as `InMemoryCheckpointer`.
   */
  protected def reopen(store: Checkpointer, @unused clock: ManualClock): Checkpointer = store

  /**
   * Whether the store keeps what it holds beyond its instance, so a [[reopen]] or [[sibling]] must give back another
   * instance over the same storage. `true`, the default: a case that restarts the store or opens a second one over its
   * storage cancels, naming the hook, when the hook hands the same instance back - it would otherwise pass without
   * testing anything a durable store must do (#3278). A store that keeps nothing beyond its instance, such as
   * `InMemoryCheckpointer`, sets it to `false`, and those cases then run on the one instance.
   */
  protected def durable: Boolean = true

  /**
   * Another store over the same storage as `store`, as another runtime or process would open it,
   * judging claims by the same `clock`; `store` stays open. The default hands `store` back, which is
   * right for a store that keeps nothing beyond its instance, such as `InMemoryCheckpointer`: runtimes
   * share such a store by sharing the instance.
   */
  protected def sibling(store: Checkpointer, @unused clock: ManualClock): Checkpointer = store

  /**
   * `n` stores over the same storage as `store`, `store` first, that the cases racing many claims at once
   * spread their claimers over - one store each - so that the race is decided by the storage's own
   * exclusion, not by one instance's lock. The default is `store` and `n - 1` [[sibling]]s: another
   * connection each for a store that overrides `sibling`, the same instance for one that does not.
   */
  protected def contenders(store: Checkpointer, clock: ManualClock, n: Int): Vector[Checkpointer] =
    store +: Vector.fill(n - 1)(sibling(store, clock))

  /**
   * A store over storage of its own, which no other case shares, whose claims expire by `clock`: for the cases of the
   * retention sweep (design 4.53), which page through every thread the store holds and, by reclaiming tombstones, move
   * the store-wide mark new threads number their events from - which would change what the other cases see. The default
   * is [[newCheckpointer]], right for a store that gives each case new storage; a store whose cases share a database
   * overrides it with a new database or schema. [[reopen]] and [[sibling]] must open the same storage as the store they
   * are given.
   */
  protected def isolatedCheckpointer(clock: Clock): Checkpointer = newCheckpointer(clock)

  /**
   * Makes removing `threadId`'s rows in `store` - a store from [[isolatedCheckpointer]] - fail, as rows that cannot be
   * removed would, until the function returned is called: with `eventsFrom` `None`, removing any of its checkpoints;
   * with `Some(seq)`, removing any of its events numbered `seq` or later. For the cases that a sweep skips a thread it
   * cannot prune and still prunes the rest of its page, and that a prune cut short after its checkpoints went is
   * finished from what is stored (#3086). A SQL store can install a trigger. `None`, the default, skips the cases:
   * right for a store that has no way to fail one thread's prune, such as `InMemoryCheckpointer`.
   */
  protected def refuseDeletes(
    @unused store: Checkpointer,
    @unused threadId: ThreadId,
    @unused eventsFrom: Option[Long]
  ): Option[() => Unit] = None

  /**
   * Makes each of `store`'s sweep calls stop as soon as its budget allows - after the first thread of its page - and
   * says whether it could: for the case that a sweep cut short by its budget resumes where it stopped (#3086). `false`,
   * the default, skips the case: right for a store whose sweep has no budget to cut it short, such as
   * `InMemoryCheckpointer`, which prunes each thread in one step.
   */
  protected def shortenSweepBudget(@unused store: Checkpointer): Boolean = false

  /**
   * Closes a store a case opened besides its own - a [[contenders]] store - once the case is done with it.
   * The default closes an `AutoCloseable` store and leaves any other alone.
   */
  protected def closeExtra(store: Checkpointer): Unit = store match
    case closeable: AutoCloseable => closeable.close()
    case _                        => ()

  /**
   * Makes the store's claims expire as if its clock had moved forward by `by`. The default moves
   * `clock`, the clock [[newCheckpointer]] was given; a store that judges expiry by a clock of its
   * own, such as a database server's, overrides this.
   */
  protected def advanceStoreClock(@unused store: Checkpointer, clock: ManualClock, by: FiniteDuration): Unit =
    clock.advance(by)

  /**
   * Whether a claim's `expiresAt` is exactly the injected clock's time plus its `ttl`, as it is when
   * the store reads `clock`. A store that overrides [[advanceStoreClock]] because it reads a clock of
   * its own sets this to `false`, and the cases then check only that `expiresAt` moves forward.
   */
  protected def exactExpiry: Boolean = true

  /**
   * A store for the case that checks the contract's bound on every call (#1919), whose claims expire by `clock`:
   * the store, the bound its own documentation gives every call - [[CheckpointerContract.BoundedStore]] - and a way
   * to make its storage busy from outside, as another connection or process holding a write would. The case waits
   * out that bound more than once, so give it a store configured with a short one. `None`, the default, skips the
   * case: right for a store whose storage nothing outside the instance can hold, such as `InMemoryCheckpointer`,
   * whose calls never wait on anything but each other's brief turn at its lock.
   */
  protected def boundedStore(@unused clock: Clock): Option[CheckpointerContract.BoundedStore] = None

  /**
   * How far past its bound a call may return in [[boundedStore]]'s case before the case fails: scheduling, and a
   * driver that polls its lock - SQLite's busy handler sleeps up to 100 ms between tries - add a little to any bound.
   */
  protected def boundGrace: FiniteDuration = 500.millis

  /**
   * For a store that is told of commits rather than polling: how soon after a commit through a [[sibling]] returns a
   * waiting `awaitEventsAfter` on this store must return its events, however long the wait's own `timeout`. `None`,
   * the default, skips the case: right for a store that polls, such as the SQLite store, whose waiter sees a commit
   * only when its `timeout` has passed and its caller reads again.
   */
  protected def wakeBound: Option[FiniteDuration] = None

  private val start     = Instant.parse("2026-10-09T12:00:00Z")
  private val ttl       = 30.seconds
  private val threadIds = new AtomicInteger()
  private def newThread(): ThreadId = ThreadId(
    s"contract-${java.util.UUID.randomUUID()}-${threadIds.incrementAndGet()}"
  )

  final private class Store(isolated: Boolean = false):
    val clock: ManualClock = ManualClock(start)
    @volatile private var current: Checkpointer =
      if isolated then isolatedCheckpointer(clock) else newCheckpointer(clock)
    val thread: ThreadId = newThread()

    /** The store; another instance over the same storage after [[reopened]]. */
    def store: Checkpointer = current

    /** Closes the store and opens its storage again; see [[CheckpointerContract.reopen]]. */
    def reopened(): Checkpointer =
      val next = reopen(current, clock)
      sameInstance(next, "reopen")
      current = next
      current

    /** Another store over the same storage; see [[CheckpointerContract.sibling]]. */
    def other(): Checkpointer =
      val next = sibling(current, clock)
      sameInstance(next, "sibling")
      next

    // a durable store whose hook hands the instance back would pass the case vacuously (#3278)
    private def sameInstance(next: Checkpointer, hook: String): Unit =
      if durable && (next eq current) then
        cancel(
          s"$hook returned the same instance: override $hook to open the store's storage again, " +
            "or set durable = false for a store that keeps nothing beyond its instance"
        )

    /** `n` stores over the same storage, this one first; see [[CheckpointerContract.contenders]]. */
    def contending(n: Int): Vector[Checkpointer] = contenders(current, clock, n)

    /** Closes the stores [[contending]] opened besides this one; see [[CheckpointerContract.closeExtra]]. */
    def closeContenders(stores: Vector[Checkpointer]): Unit =
      stores.filterNot(_ eq current).distinct.foreach(closeExtra)

    /** Moves the store's clock; see [[CheckpointerContract.advanceStoreClock]]. */
    def advance(by: FiniteDuration): Unit = advanceStoreClock(current, clock, by)

    /** `actual` is `start` plus `offset`, checked as far as [[exactExpiry]] allows. */
    def expiresAt(actual: Instant, offset: FiniteDuration, previous: Option[Instant] = None): Assertion =
      if exactExpiry then actual shouldBe start.plusNanos(offset.toNanos)
      else previous.fold(succeed)(before => actual.isAfter(before) shouldBe true)

    def claim(
      holder: String,
      on: ThreadId = thread,
      tenant: Option[String] = None,
      id: Option[String] = None
    ): Result[RunClaim] =
      store.claim(on, ClaimRequest(RunId(holder), tenant.map(TenantId(_)), ttl, id.map(ClaimRequestId(_))))

    def commit(
      token: FencingToken,
      checkpoint: Option[Checkpoint] = None,
      writes: Vector[PendingWrite] = Vector.empty,
      events: Vector[EventDraft] = Vector.empty,
      on: ThreadId = thread
    ): Result[Vector[EventRecord]] = store.commit(on, Commit(token, checkpoint, writes, events))

    def checkpoint(
      id: String,
      parent: Option[String],
      token: Option[FencingToken] = None,
      on: ThreadId = thread,
      status: CheckpointStatus = CheckpointStatus.Running,
      createdAt: Instant = start,
      runId: String = "run"
    ): Checkpoint =
      Checkpoint(
        Checkpoint.CurrentFormat,
        id,
        parent,
        on.value,
        runId,
        status,
        createdAt,
        GraphSnapshot("g", "v1", "f", 0, Map.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, false),
        None,
        token
      )

    def event(name: String, checkpointId: Option[String] = None, at: Instant = start): EventDraft =
      EventDraft("run", checkpointId, None, None, at, RunEvent.Custom(name, 1, ujson.Obj("name" -> name)))

    /** Commits `ids` in order as a chain of new checkpoints, each with one event recorded against it. */
    def chain(
      token: FencingToken,
      ids: Vector[String],
      status: String => CheckpointStatus = _ => CheckpointStatus.Running
    ): Unit =
      ids.foldLeft(latestId()) { (parent, id) =>
        commit(token, Some(checkpoint(id, parent, status = status(id))), events = Vector(event(id, Some(id)))).value
        Some(id)
      }: Unit

    def historyIds(on: ThreadId = thread): Vector[String] = store.history(on, None, 1000).value.map(_.id)

    def write(checkpointId: String, taskId: String): PendingWrite =
      PendingWrite(checkpointId, taskId, "n", Vector.empty, Vector.empty)

    def seqs(on: ThreadId = thread): Vector[Long] = store.eventsAfter(on, 0L, 1000).value.map(_.seq)

    def latestId(on: ThreadId = thread): Option[String] = store.latest(on).value.map(_.checkpoint.id)

  extension [A](result: Result[A])
    /**
     * The error a refused call returned; fails the case if it succeeded. The failure carries only
     * text: a value holding `ujson` (which is not serializable) would break a forked test JVM.
     */
    private def refused: org.llm4s.error.LLMError = result match
      case Left(error)  => error
      case Right(value) => fail(s"expected a refusal, but the call succeeded with $value")

  /** `actual == expected`, failing with text only, for values that hold `ujson` (see [[refused]]). */
  private def same[A](actual: A, expected: A): Assertion =
    if actual == expected then succeed else fail(s"$actual was not equal to $expected")

  behavior.of("A Checkpointer")

  // ---- commits ----

  it should "apply a commit's checkpoint, pending writes and events together, numbering events from 1" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.store.latest(s.thread).value shouldBe None
    s.commit(token, Some(s.checkpoint("c1", None)), Vector(s.write("c1", "0.0")), Vector(s.event("a"), s.event("b")))
      .value
      .map(_.seq) shouldBe Vector(1L, 2L)
    s.commit(token, None, Vector(s.write("c1", "0.1")), Vector(s.event("c"))).value.map(_.seq) shouldBe Vector(3L)
    val stored = s.store.latest(s.thread).value.value
    stored.checkpoint.id shouldBe "c1"
    stored.pendingWrites.map(_.taskId) shouldBe Vector("0.0", "0.1")
    s.seqs() shouldBe Vector(1L, 2L, 3L)
  }

  it should "record on each event the token of the commit that stored it, so two claims under one run id differ" in {
    val s     = Store()
    val first = s.claim("run").value
    s.commit(first.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"), s.event("b")))
      .value
      .map(_.token) shouldBe Vector(first.token, first.token)
    // the same run id claims again, after a takeover: its events carry the new claim's token
    s.advance(ttl)
    val again = s.claim("run").value
    s.commit(again.token, events = Vector(s.event("c"))).value.map(_.token) shouldBe Vector(again.token)
    s.store.eventsAfter(s.thread, 0L, 10).value.map(r => r.runId -> r.token) shouldBe
      Vector("run" -> first.token, "run" -> first.token, "run" -> again.token)
  }

  it should "refuse a checkpoint whose parent is not the latest, applying nothing and numbering nothing" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"))).value
    s.commit(token, Some(s.checkpoint("c2", Some("other"))), Vector(s.write("c2", "0.0")), Vector(s.event("lost")))
      .refused shouldBe GraphError.CheckpointConflict(s.thread.value, Some("other"), Some("c1"))
    s.commit(token, Some(s.checkpoint("c2", None))).refused shouldBe
      GraphError.CheckpointConflict(s.thread.value, None, Some("c1"))
    s.latestId() shouldBe Some("c1")
    s.store.latest(s.thread).value.value.pendingWrites shouldBe empty
    s.commit(token, events = Vector(s.event("b"))).value.map(_.seq) shouldBe Vector(2L)
  }

  it should "refuse pending writes that do not name the resulting latest checkpoint, applying nothing" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, None, Vector(s.write("c1", "0.0"))).refused shouldBe a[GraphError.InvalidCommit]
    s.commit(token, Some(s.checkpoint("c1", None))).value
    s.commit(token, None, Vector(s.write("c0", "0.0")), Vector(s.event("x"))).refused shouldBe
      a[GraphError.InvalidCommit]
    // writes in a commit that brings a new checkpoint must name the new one, not its parent
    s.commit(token, Some(s.checkpoint("c2", Some("c1"))), Vector(s.write("c1", "0.0")), Vector(s.event("y")))
      .refused shouldBe a[GraphError.InvalidCommit]
    s.latestId() shouldBe Some("c1")
    s.seqs() shouldBe empty
  }

  it should "drop the old checkpoint's pending writes when a new checkpoint lands" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), Vector(s.write("c1", "0.0"))).value
    s.commit(token, Some(s.checkpoint("c2", Some("c1"))), Vector(s.write("c2", "1.0"))).value
    s.store.latest(s.thread).value.map(st => st.checkpoint.id -> st.pendingWrites.map(_.taskId)) shouldBe Some(
      "c2" -> Vector("1.0")
    )
  }

  // ---- commits sent again (#3262) ----

  it should "answer a commit sent again with its id with the records it stored, applying nothing again (#3262)" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, events = Vector(s.event("before"))).value
    // a checkpoint, a pending write, an effect record, metadata and two events: the first attempt lands
    val first = Commit(
      token,
      Some(s.checkpoint("c1", None)),
      Vector(s.write("c1", "1.0")),
      Vector(s.event("a", Some("c1")), s.event("b", Some("c1"))),
      effects = Vector(effectRecord("k", "1.0", "l")),
      metadata = Some(ThreadMetadata("title" -> "t")),
      id = Some(CommitId("commit-1"))
    )
    val landed = s.store.commit(s.thread, first).value
    landed.map(_.seq) shouldBe Vector(2L, 3L)
    // sent again, as a caller that never learned the outcome would: not a conflict with itself, nothing doubled
    same(s.store.commit(s.thread, first).value, landed)
    s.latestId() shouldBe Some("c1")
    s.historyIds() shouldBe Vector("c1")
    s.store.latest(s.thread).value.value.pendingWrites.map(_.taskId) shouldBe Vector("1.0")
    s.store.effect(s.thread, keyOf(effectRecord("k", "1.0", "l"))).value.map(_.taskId) shouldBe Some(TaskId("1.0"))
    s.seqs() shouldBe Vector(1L, 2L, 3L)
    // an events-only commit, sent three times, appends its events once
    val events = Commit(token, events = Vector(s.event("c")), id = Some(CommitId("commit-2")))
    val once   = s.store.commit(s.thread, events).value
    once.map(_.seq) shouldBe Vector(4L)
    same(s.store.commit(s.thread, events).value, once)
    same(s.store.commit(s.thread, events).value, once)
    // a commit of pending writes alone records them once
    val writes = Commit(token, pendingWrites = Vector(s.write("c1", "1.1")), id = Some(CommitId("commit-3")))
    s.store.commit(s.thread, writes).value shouldBe Vector.empty
    s.store.commit(s.thread, writes).value shouldBe Vector.empty
    s.store.latest(s.thread).value.value.pendingWrites.map(_.taskId) shouldBe Vector("1.0", "1.1")
    s.seqs() shouldBe Vector(1L, 2L, 3L, 4L)
    // the next commit numbers on
    s.commit(token, events = Vector(s.event("d"))).value.map(_.seq) shouldBe Vector(5L)
  }

  it should "apply as new a commit sent again with no id, or after another commit landed (#3262)" in {
    val s         = Store()
    val token     = s.claim("run").value.token
    val anonymous = Commit(token, events = Vector(s.event("a")))
    s.store.commit(s.thread, anonymous).value.map(_.seq) shouldBe Vector(1L)
    s.store.commit(s.thread, anonymous).value.map(_.seq) shouldBe Vector(2L)
    // only the thread's last applied commit is recognised
    val first = Commit(token, events = Vector(s.event("b")), id = Some(CommitId("first")))
    s.store.commit(s.thread, first).value.map(_.seq) shouldBe Vector(3L)
    s.store.commit(s.thread, Commit(token, events = Vector(s.event("c")), id = Some(CommitId("second")))).value
    s.store.commit(s.thread, first).value.map(_.seq) shouldBe Vector(5L)
    // a commit the store refused was not applied, so the last applied one is still recognised after it
    val third = Commit(token, Some(s.checkpoint("c1", None)), id = Some(CommitId("third")))
    s.store.commit(s.thread, third).value
    s.store
      .commit(s.thread, Commit(token, Some(s.checkpoint("c2", Some("other"))), id = Some(CommitId("refused"))))
      .refused shouldBe a[GraphError.CheckpointConflict]
    s.store.commit(s.thread, third).value shouldBe Vector.empty
    s.historyIds() shouldBe Vector("c1")
    s.seqs() shouldBe Vector(1L, 2L, 3L, 4L, 5L)
  }

  it should "refuse a commit sent again once its token is not the thread's claim, as StaleClaim (#3262)" in {
    val s     = Store()
    val first = s.claim("first").value
    val sent =
      Commit(first.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a")), id = Some(CommitId("x")))
    s.store.commit(s.thread, sent).value
    s.advance(ttl)
    val second = s.claim("second").value
    s.store.commit(s.thread, sent).refused shouldBe
      GraphError.StaleClaim(s.thread.value, first.token, Some(second.token))
    // the same id under the new claim is a new commit
    s.store
      .commit(s.thread, sent.withToken(second.token).withCheckpoint(s.checkpoint("c2", Some("c1"))))
      .value
      .map(_.seq) shouldBe Vector(2L)
  }

  it should "recognise a commit sent again across a close and reopen (#3262)" in {
    val s      = Store()
    val token  = s.claim("run").value.token
    val sent   = Commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a")), id = Some(CommitId("x")))
    val landed = s.store.commit(s.thread, sent).value
    s.reopened()
    same(s.store.commit(s.thread, sent).value, landed)
    s.seqs() shouldBe Vector(1L)
    s.historyIds() shouldBe Vector("c1")
  }

  it should "read back checkpoints, pending writes and events exactly as they were written" in {
    val s     = Store()
    val token = s.claim("run").value.token
    val checkpoint = Checkpoint(
      Checkpoint.CurrentFormat,
      "run-1/1",
      None,
      s.thread.value,
      "run-1",
      CheckpointStatus.Suspended,
      Instant.parse("2026-10-09T12:00:00.123456789Z"),
      GraphSnapshot(
        "g",
        "v1",
        "fingerprint",
        3,
        Map("log" -> VersionedJson(2, ujson.Arr("a", ujson.Obj("nested" -> 1.5)))),
        Vector(
          GraphSnapshot.PendingTask("3.0", "worker", VersionedJson(1, ujson.Str("in")), Some("j"), None, None, None)
        ),
        Vector.empty,
        Vector.empty,
        Vector.empty,
        true
      ),
      Some("tenant"),
      Some(token)
    )
    val write = PendingWrite(
      "run-1/1",
      "3.0",
      "worker",
      Vector(EncodedOperation.Update("log", VersionedJson(2, ujson.Str("x"))), EncodedOperation.Remove("count")),
      Vector(EncodedRoute.Goto("next"), EncodedRoute.FanOut("j", "worker", Vector(VersionedJson(1, ujson.Null)))),
      Some(EncodedSuspension("approve", VersionedJson(1, ujson.Obj("q" -> "ok?"))))
    )
    val draft = EventDraft(
      "run-1",
      Some("run-1/1"),
      Some("3.0"),
      Some("worker"),
      Instant.parse("2026-10-09T12:00:01.5Z"),
      RunEvent.Custom("contract.payload", 2, ujson.Obj("text" -> "ünïcode", "n" -> 42))
    )
    val records = s.commit(token, Some(checkpoint), Vector(write), Vector(draft)).value
    val expected = EventRecord(
      s.thread.value,
      1L,
      draft.runId,
      token,
      draft.checkpointId,
      draft.taskId,
      draft.nodeId,
      draft.timestamp,
      draft.event
    )
    same(records, Vector(expected))
    same(s.store.eventsAfter(s.thread, 0L, 10).value, Vector(expected))
    same(s.store.latest(s.thread).value.value, StoredCheckpoint(checkpoint, Vector(write)))
  }

  // surrogates built from their code units: a lone one is not a legal literal to every Scala tokenizer
  private val high    = 0xd83d.toChar.toString
  private val low     = 0xdc00.toChar.toString
  private val lowPair = 0xde00.toChar.toString

  it should "read back text holding an unpaired surrogate, a NUL and a control character exactly (#3097)" in {
    val s     = Store()
    val token = s.claim("run").value.token
    // a tool result cut in the middle of an emoji, and a NUL, inside the content: stored as escapes, never as `?`
    val text  = s"cut ${high}, lone ${low}, nul \u0000, bell \u0007, emoji $high$lowPair"
    val value = VersionedJson(1, ujson.Obj("text" -> text))
    val checkpoint = s
      .checkpoint("c1", None)
      .withSnapshot(
        GraphSnapshot(
          "g",
          "v1",
          "f",
          0,
          Map("log" -> value),
          Vector.empty,
          Vector.empty,
          Vector.empty,
          Vector.empty,
          false
        )
      )
    val write = PendingWrite("c1", "1.0", "n", Vector(EncodedOperation.Update("log", value)), Vector.empty)
    val draft = EventDraft("run", Some("c1"), None, None, start, RunEvent.Custom("text", 1, ujson.Obj("text" -> text)))
    s.commit(token, Some(checkpoint), Vector(write), Vector(draft)).value
    s.reopened()
    same(s.store.latest(s.thread).value.value, StoredCheckpoint(checkpoint, Vector(write)))
    s.store.eventsAfter(s.thread, 0L, 10).value.map(_.event) shouldBe Vector(draft.event)
  }

  it should "refuse an id holding a NUL or an unpaired surrogate, storing nothing (#3097)" in {
    val s = Store()
    for bad <- Vector("a\u0000b", s"a$high", s"${low}a") do
      s.claim("run", on = ThreadId(bad)).refused shouldBe a[ValidationError]
      s.claim(bad).refused shouldBe a[ValidationError]
      s.claim("run", on = newThread(), tenant = Some(bad)).refused shouldBe a[ValidationError]
    // a paired surrogate is ordinary text
    val emoji = ThreadId(s"${s.thread.value}-$high$lowPair")
    val token = s.claim("run", on = emoji).value.token
    s.commit(token, Some(s.checkpoint("c\u0000", None, on = emoji)), on = emoji).refused shouldBe a[ValidationError]
    s.commit(token, Some(s.checkpoint("c1", None, on = emoji, runId = s"r$high")), on = emoji).refused shouldBe
      a[ValidationError]
    // every text a store keeps in a column of its own: the checkpoint's tenant, and the thread's metadata
    s.commit(token, Some(s.checkpoint("c1", None, on = emoji).withTenantId(Some(s"t$high"))), on = emoji)
      .refused shouldBe
      a[ValidationError]
    // metadata that ThreadMetadata itself admits, holding a lone surrogate
    ThreadMetadata.of(Map("topic" -> s"cut $high")).foreach { metadata =>
      s.store
        .commit(
          emoji,
          Commit(token, Some(s.checkpoint("c1", None, on = emoji)), Vector.empty, Vector.empty).withMetadata(metadata)
        )
        .refused shouldBe a[ValidationError]
    }
    s.latestId(emoji) shouldBe None
    s.commit(token, Some(s.checkpoint("c1", None, on = emoji)), on = emoji).value
    s.latestId(emoji) shouldBe Some("c1")
  }

  // ---- the event log ----

  it should "page events after a sequence, ascending, at most `limit` at a time" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = (1 to 5).map(i => s.event(s"e$i")).toVector).value
    s.store.eventsAfter(s.thread, 0L, 2).value.map(_.seq) shouldBe Vector(1L, 2L)
    s.store.eventsAfter(s.thread, 2L, 2).value.map(_.seq) shouldBe Vector(3L, 4L)
    s.store.eventsAfter(s.thread, 4L, 2).value.map(_.seq) shouldBe Vector(5L)
    s.store.eventsAfter(s.thread, 5L, 2).value shouldBe empty
    s.store.eventsAfter(newThread(), 0L, 2).value shouldBe empty
  }

  // #3264: one interrupt rule for every store - a flag set before a call decides nothing, and is kept
  it should "behave, with the caller's interrupt flag set, as without it, and return with the flag still set" in {
    val s = Store()
    def flagged[A](call: => A): (A, Boolean) =
      @volatile var outcome: Option[(A, Boolean)] = None
      val runner = Thread.ofVirtual().start { () =>
        Thread.currentThread().interrupt()
        val result = call
        outcome = Some(result -> Thread.currentThread().isInterrupted)
      }
      runner.join(contractWait.toMillis)
      outcome.getOrElse(fail("the call did not return"))
    val (claimed, flag1) = flagged(s.claim("run"))
    flag1 shouldBe true
    val token              = claimed.value.token
    val (committed, flag2) = flagged(s.commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("e"))))
    flag2 shouldBe true
    committed.value should have size 1
    val (read, flag3) = flagged(s.store.latest(s.thread))
    flag3 shouldBe true
    read.value.map(_.checkpoint.id) shouldBe Some("c1")
    val (released, flag4) = flagged(s.store.release(s.thread, token))
    flag4 shouldBe true
    released.value shouldBe (())
    // released: another claim is granted at once
    s.claim("next").isRight shouldBe true
  }

  // #3263: a limit near Int.MaxValue once overflowed the in-memory store's slice and answered nothing
  it should "page events after a sequence with any limit, Int.MaxValue included, and answer none for a limit below 1" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = (1 to 5).map(i => s.event(s"e$i")).toVector).value
    s.store.eventsAfter(s.thread, 0L, Int.MaxValue).value.map(_.seq) shouldBe Vector(1L, 2L, 3L, 4L, 5L)
    s.store.eventsAfter(s.thread, 3L, Int.MaxValue).value.map(_.seq) shouldBe Vector(4L, 5L)
    s.store.eventsAfter(s.thread, 3L, Int.MaxValue - 1).value.map(_.seq) shouldBe Vector(4L, 5L)
    s.store.eventsAfter(s.thread, 2L, 0).value shouldBe empty
    s.store.eventsAfter(s.thread, 2L, -1).value shouldBe empty
    s.store.eventsAfter(s.thread, 2L, Int.MinValue).value shouldBe empty
  }

  it should "compact behind a floor that never moves back, reporting it to replay from before it" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = (1 to 5).map(i => s.event(s"e$i")).toVector).value
    s.store.compactEvents(s.thread, 4L).value shouldBe (())
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)
    s.store.eventsAfter(s.thread, 2L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)
    s.store.eventsAfter(s.thread, 3L, 10).value.map(_.seq) shouldBe Vector(4L, 5L)
    s.store.compactEvents(s.thread, 2L).value shouldBe (())
    s.store.eventsAfter(s.thread, 3L, 10).value.map(_.seq) shouldBe Vector(4L, 5L)
    s.store.compactEvents(s.thread, 100L).value shouldBe (())
    s.store.eventsAfter(s.thread, 5L, 10).value shouldBe empty
    s.commit(token, events = Vector(s.event("e6"))).value.map(_.seq) shouldBe Vector(6L)
    s.latestId() shouldBe Some("c1")
  }

  it should "number events contiguously and uniquely when one claim commits from many threads at once" in {
    val s     = Store()
    val token = s.claim("run").value.token
    // 8 writers racing is the contention; 10 commits each keeps the case within its wait on storage whose every
    // durable commit is slow (#3311: ~60 ms each on a Windows runner, so 200 commits outlasted the wait)
    val writers = 8
    val each    = 10
    s.commit(token, Some(s.checkpoint("c1", None))).value
    val barrier = new CyclicBarrier(writers)
    val results = new LinkedBlockingQueue[Result[Vector[EventRecord]]]()
    val threads = (1 to writers).map { w =>
      Thread.ofVirtual().start { () =>
        barrier.await(contractWait.toMillis, TimeUnit.MILLISECONDS): Unit
        (1 to each).foreach(i => results.put(s.commit(token, events = Vector(s.event(s"w$w-$i"), s.event(s"w$w-$i'")))))
      }
    }
    // every writer finished: a join that timed out returns quietly, and the results would be read mid-race (#3311)
    val deadline = System.nanoTime() + contractWait.toNanos
    threads.foreach(t => t.join(math.max(1L, (deadline - System.nanoTime()) / 1000000L)))
    withClue(s"writers still committing after $contractWait: ") {
      threads.count(_.isAlive) shouldBe 0
    }
    val committed = Iterator.continually(results.poll()).takeWhile(_ != null).toVector
    committed should have size (writers * each).toLong
    val seqs = committed.flatMap(_.value.map(_.seq))
    seqs.sorted shouldBe (1L to (writers * each * 2).toLong).toVector
    // one commit's events are numbered consecutively, never interleaved with another's
    committed.foreach { r =>
      val numbered = r.value.map(_.seq)
      numbered.last - numbered.head shouldBe 1L
    }
    s.seqs() shouldBe (1L to (writers * each * 2).toLong).toVector
  }

  // ---- deleting a thread ----

  it should "delete a thread's checkpoint, writes, events and claim with the current token, and leave others alone" in {
    val s     = Store()
    val other = newThread()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), Vector(s.write("c1", "0.0")), Vector(s.event("a"))).value
    val otherToken = s.claim("other", other).value.token
    s.commit(otherToken, Some(s.checkpoint("o1", None, on = other)), events = Vector(s.event("x")), on = other).value

    s.store.deleteThread(s.thread, token, None).value shouldBe (())

    s.store.latest(s.thread).value shouldBe None
    s.historyIds() shouldBe empty
    s.seqs() shouldBe empty
    s.latestId(other) shouldBe Some("o1")
    s.seqs(other) shouldBe Vector(1L)
    // the claim went with the thread: its token is stale, and the thread can be claimed at once
    s.commit(token, events = Vector(s.event("late"))).refused shouldBe a[GraphError.StaleClaim]
    s.store.renew(s.thread, token, ttl).refused shouldBe a[GraphError.StaleClaim]
    s.store.deleteThread(s.thread, token, None).refused shouldBe GraphError.StaleClaim(s.thread.value, token, None)
    val again = s.claim("again").value
    again.token.value should be > token.value
    // the id is a new thread: a first checkpoint is accepted, its events numbered on past the old ones,
    // the deleted thread's next number skipped
    s.commit(again.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("again"))).value.map(_.seq) shouldBe
      Vector(3L)
    s.store.latest(s.thread).value.value.pendingWrites shouldBe empty
  }

  it should "refuse a delete with a stale token, deleting nothing" in {
    val s     = Store()
    val first = s.claim("first").value
    s.commit(first.token, Some(s.checkpoint("c1", None)), Vector(s.write("c1", "0.0")), Vector(s.event("a"))).value
    // released: the token is no longer the thread's claim, and nobody holds it
    s.store.release(s.thread, first.token).value shouldBe (())
    s.store.deleteThread(s.thread, first.token, None).refused shouldBe
      GraphError.StaleClaim(s.thread.value, first.token, None)
    // taken over after expiry: the old holder's delete is refused, naming the current token
    val second = s.claim("second").value
    s.advance(ttl)
    val third = s.claim("third").value
    s.store.deleteThread(s.thread, second.token, None).refused shouldBe
      GraphError.StaleClaim(s.thread.value, second.token, Some(third.token))
    s.store
      .deleteThread(s.thread, FencingToken(third.token.value + 1000), None)
      .refused shouldBe a[GraphError.StaleClaim]
    // nothing was deleted, and the current holder is untouched
    s.latestId() shouldBe Some("c1")
    s.store.latest(s.thread).value.value.pendingWrites.map(_.taskId) shouldBe Vector("0.0")
    s.seqs() shouldBe Vector(1L)
    s.claim("fourth").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("c1"),
      GraphError.BusyHolder.Run(RunId("third"))
    )
    s.commit(third.token, events = Vector(s.event("b"))).value.map(_.seq) shouldBe Vector(2L)
    // an unknown thread has no claim to delete under
    val unknown = newThread()
    s.store.deleteThread(unknown, third.token, None).refused shouldBe
      GraphError.StaleClaim(unknown.value, third.token, None)
  }

  it should "refuse a delete over another holder's live claim, deleting nothing and leaving the claim live" in {
    val s      = Store()
    val holder = s.claim("holder").value
    s.commit(holder.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"))).value
    // a deleter holding a claim on another thread, or a token from before, cannot delete this one
    val elsewhere = s.claim("deleter", newThread()).value
    s.store.deleteThread(s.thread, elsewhere.token, None).refused shouldBe
      GraphError.StaleClaim(s.thread.value, elsewhere.token, Some(holder.token))
    s.store.deleteThread(s.thread, FencingToken(holder.token.value - 1), None).refused shouldBe
      GraphError.StaleClaim(s.thread.value, FencingToken(holder.token.value - 1), Some(holder.token))
    s.latestId() shouldBe Some("c1")
    s.seqs() shouldBe Vector(1L)
    s.claim("deleter").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("c1"),
      GraphError.BusyHolder.Run(RunId("holder"))
    )
    s.store.renew(s.thread, holder.token, ttl).value.token shouldBe holder.token
    s.commit(holder.token, events = Vector(s.event("b"))).value.map(_.seq) shouldBe Vector(2L)
  }

  it should "refuse a fenced delete once the fence thread's claim is taken over, deleting nothing (#2063)" in {
    val s     = Store()
    val above = newThread()
    // the thread above - a parent, or a cascade's root - and the thread to delete, each claimed
    val first = s.claim("parent", above).value
    // the claim above lapses and a successor takes the thread above over: the fence is stale
    s.advance(ttl)
    val successor = s.claim("successor", above).value
    val token     = s.claim("deleter").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), Vector(s.write("c1", "0.0")), Vector(s.event("a"))).value
    s.store.deleteThread(s.thread, token, Some(above -> first.token)).refused shouldBe
      GraphError.StaleClaim(above.value, first.token, Some(successor.token))
    // a fence on a thread with no claim at all, an unknown one included, is refused too
    s.store.deleteThread(s.thread, token, Some(newThread() -> first.token)).refused shouldBe a[GraphError.StaleClaim]
    // nothing was deleted: the thread's data and its own claim are untouched
    s.latestId() shouldBe Some("c1")
    s.store.latest(s.thread).value.value.pendingWrites.map(_.taskId) shouldBe Vector("0.0")
    s.seqs() shouldBe Vector(1L)
    s.commit(token, events = Vector(s.event("b"))).value.map(_.seq) shouldBe Vector(2L)
    // the thread's own claim is checked first: a stale own token names the thread, whatever the fence
    s.store.deleteThread(s.thread, FencingToken(token.value - 1), Some(above -> successor.token)).refused shouldBe
      GraphError.StaleClaim(s.thread.value, FencingToken(token.value - 1), Some(token))
  }

  it should "delete under a fence that is the fence thread's current claim, leaving the fence thread alone (#2063)" in {
    val s      = Store()
    val above  = newThread()
    val parent = s.claim("parent", above).value
    s.commit(parent.token, Some(s.checkpoint("p1", None, on = above)), events = Vector(s.event("x")), on = above).value
    val token = s.claim("deleter").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"))).value

    s.store.deleteThread(s.thread, token, Some(above -> parent.token)).value shouldBe (())

    s.store.latest(s.thread).value shouldBe None
    s.seqs() shouldBe empty
    // the fence thread keeps its data and its claim
    s.latestId(above) shouldBe Some("p1")
    s.store.renew(above, parent.token, ttl).value.token shouldBe parent.token
    s.commit(parent.token, events = Vector(s.event("y")), on = above).value.map(_.seq) shouldBe Vector(2L)
  }

  it should "refuse a fenced commit once the fence thread's claim is taken over, writing nothing (#2071)" in {
    val s      = Store()
    val parent = newThread()
    val child  = ThreadId(s"${parent.value}/~task/worker/1")
    // the parent's run admits a child: the parent claimed, then the child under a claim of its own
    val first = s.claim("parent", parent).value
    // the parent's claim lapses and a successor takes it over: the stale task's fence is stale
    s.advance(ttl)
    val successor = s.claim("successor", parent).value
    val token     = s.claim("child", child).value.token
    val firstCommit =
      Commit(token, Some(s.checkpoint("k1", None, on = child).withOrigin(Some(originOf(parent, 1)))))
        .withPendingWrites(Vector(s.write("k1", "0.0")))
        .withEvents(Vector(s.event("a")))
    s.store.commit(child, firstCommit.withFence(parent -> first.token)).refused shouldBe
      GraphError.StaleClaim(parent.value, first.token, Some(successor.token))
    // a fence on a thread with no claim at all, an unknown one included, is refused too
    s.store.commit(child, firstCommit.withFence(newThread() -> first.token)).refused shouldBe a[GraphError.StaleClaim]
    // nothing was written: no checkpoint, no event, and the parent lists no child
    s.store.latest(child).value shouldBe None
    s.seqs(child) shouldBe empty
    s.store.children(parent, None, 10).value shouldBe empty
    // the thread's own claim is checked first: a stale own token names the thread, whatever the fence
    s.store
      .commit(child, firstCommit.withToken(FencingToken(token.value - 1)).withFence(parent -> successor.token))
      .refused shouldBe GraphError.StaleClaim(child.value, FencingToken(token.value - 1), Some(token))
    // the child's own claim is untouched: the same commit unfenced still lands, numbered from 1
    s.store.commit(child, firstCommit).value.map(_.seq) shouldBe Vector(1L)
  }

  it should "commit under a fence that is the fence thread's current claim, leaving the fence thread alone (#2071)" in {
    val s      = Store()
    val parent = newThread()
    val child  = ThreadId(s"${parent.value}/~task/worker/1")
    val held   = s.claim("parent", parent).value
    s.commit(held.token, Some(s.checkpoint("p1", None, on = parent)), events = Vector(s.event("x")), on = parent).value
    val token = s.claim("child", child).value.token

    s.store
      .commit(
        child,
        Commit(token, Some(s.checkpoint("k1", None, on = child).withOrigin(Some(originOf(parent, 1)))))
          .withEvents(Vector(s.event("a")))
          .withFence(parent -> held.token)
      )
      .value
      .map(_.seq) shouldBe Vector(1L)

    s.latestId(child) shouldBe Some("k1")
    s.store.children(parent, None, 10).value.map(_.threadId) shouldBe Vector(child)
    // the fence thread keeps its data and its claim
    s.latestId(parent) shouldBe Some("p1")
    s.store.renew(parent, held.token, ttl).value.token shouldBe held.token
    s.commit(held.token, events = Vector(s.event("y")), on = parent).value.map(_.seq) shouldBe Vector(2L)
  }

  it should "number a new thread of a deleted thread's id past the deleted thread's events, across a reopen" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"), s.event("b"), s.event("c"))).value
    s.store.deleteThread(s.thread, token, None).value shouldBe (())
    s.seqs() shouldBe empty
    s.reopened()
    s.seqs() shouldBe empty
    val again = s.claim("again").value.token
    // 4, the deleted thread's next number, is skipped
    s.commit(again, Some(s.checkpoint("n1", None)), events = Vector(s.event("n1"), s.event("n2")))
      .value
      .map(_.seq) shouldBe
      Vector(5L, 6L)
    s.seqs() shouldBe Vector(5L, 6L)
    s.store.eventsAfter(s.thread, 5L, 10).value.map(_.seq) shouldBe Vector(6L)
    // and again: each new thread of the id is numbered on past every one before it
    s.store.deleteThread(s.thread, again, None).value shouldBe (())
    val third = s.claim("third").value.token
    s.commit(third, events = Vector(s.event("t1"))).value.map(_.seq) shouldBe Vector(8L)
    // deleting a tombstone that numbered no event since moves nothing on: forgetting twice is idempotent
    s.store.deleteThread(s.thread, third, None).value shouldBe (())
    val fourth = s.claim("fourth").value.token
    s.store.deleteThread(s.thread, fourth, None).value shouldBe (())
    s.store.eventsAfter(s.thread, 8L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 8L, 10L)
    val fifth = s.claim("fifth").value.token
    s.commit(fifth, events = Vector(s.event("f1"))).value.map(_.seq) shouldBe Vector(10L)
    // a thread that numbered no event leaves no gap
    val quiet = newThread()
    val q1    = s.claim("q1", quiet).value.token
    s.store.deleteThread(quiet, q1, None).value shouldBe (())
    val q2 = s.claim("q2", quiet).value.token
    s.commit(q2, events = Vector(s.event("q")), on = quiet).value.map(_.seq) shouldBe Vector(1L)
  }

  it should "refuse a read from inside a deleted thread's log, so no reader takes a new thread for its sequel" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"), s.event("b"), s.event("c"))).value
    s.store.deleteThread(s.thread, token, None).value shouldBe (())

    // deleted, not yet created again: a reader of the old log learns that it ended
    s.store.eventsAfter(s.thread, 3L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 3L, 5L)
    s.store.eventsAfter(s.thread, 1L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 1L, 5L)
    within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 3L, 10, 1.hour)).refused shouldBe
      GraphError.ThreadDeleted(s.thread.value, 3L, 5L)
    // a reader from the start, or from just before the new thread's first event, reads the new thread
    s.store.eventsAfter(s.thread, 0L, 10).value shouldBe empty
    s.store.eventsAfter(s.thread, 4L, 10).value shouldBe empty

    val again = s.claim("again").value.token
    s.commit(again, Some(s.checkpoint("n1", None)), events = Vector(s.event("n1"), s.event("n2"))).value
    // created again: the old log's readers are still refused, by every store over the storage
    s.store.eventsAfter(s.thread, 3L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 3L, 5L)
    within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 3L, 10, 1.hour)).refused shouldBe
      GraphError.ThreadDeleted(s.thread.value, 3L, 5L)
    s.other().eventsAfter(s.thread, 2L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 2L, 5L)
    s.store.eventsAfter(s.thread, 0L, 10).value.map(_.seq) shouldBe Vector(5L, 6L)
    s.store.eventsAfter(s.thread, 4L, 10).value.map(_.seq) shouldBe Vector(5L, 6L)
    s.store.eventsAfter(s.thread, 5L, 10).value.map(_.seq) shouldBe Vector(6L)
  }

  it should "end an awaitEventsAfter wait from inside a thread's log when the thread is deleted meanwhile" in {
    val s     = Store()
    val other = s.other()
    val token = s.claim("run").value.token
    s.commit(token, events = Vector(s.event("a"), s.event("b"))).value
    val found = new LinkedBlockingQueue[Result[Vector[EventRecord]]]()
    // waits as a subscription's watch does: one call after another, until one does not return empty
    Thread.ofVirtual().start { () =>
      val deadline = System.nanoTime() + contractWait.toNanos
      var result   = s.store.awaitEventsAfter(s.thread, 2L, 10, 100.millis)
      while result.exists(_.isEmpty) && System.nanoTime() < deadline do
        result = s.store.awaitEventsAfter(s.thread, 2L, 10, 100.millis)
      found.put(result)
    }: Unit
    Thread.sleep(50)
    other.deleteThread(s.thread, token, None).value shouldBe (())
    Option(found.poll(contractWait.toMillis + 1000, TimeUnit.MILLISECONDS))
      .getOrElse(fail("awaitEventsAfter never returned"))
      .refused shouldBe GraphError.ThreadDeleted(s.thread.value, 2L, 4L)
  }

  // ---- claims ----

  it should "grant a claim on a new thread, then refuse every other claim while it is live, naming its holder" in {
    val s       = Store()
    val granted = s.claim("first").value
    granted.threadId shouldBe s.thread
    granted.holder shouldBe RunId("first")
    s.expiresAt(granted.expiresAt, 30.seconds)
    s.claim("second").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      None,
      GraphError.BusyHolder.Run(RunId("first"))
    )
    // the same holder is refused too: a claim is not re-entrant
    s.claim("first").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      None,
      GraphError.BusyHolder.Run(RunId("first"))
    )
    s.advance(ttl - 1.milli)
    s.claim("second").refused shouldBe a[GraphError.ThreadBusy]
    s.commit(granted.token, Some(s.checkpoint("c1", None))).value
    s.claim("second").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("c1"),
      GraphError.BusyHolder.Run(RunId("first"))
    )
    s.claim("third", newThread()).value.holder shouldBe RunId("third")
  }

  it should "let an expired claim be taken over with a greater token, and fence off its old holder" in {
    val s     = Store()
    val first = s.claim("first").value
    s.commit(first.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"))).value
    s.advance(ttl)
    val taken = s.claim("second").value
    taken.holder shouldBe RunId("second")
    taken.token.value should be > first.token.value
    s.expiresAt(taken.expiresAt, 60.seconds, Some(first.expiresAt))
    // the takeover names the expired claim's holder, so a recovering run can record it
    taken.takenOverFrom shouldBe Some(RunId("first"))
    first.takenOverFrom shouldBe None

    s.commit(
      first.token,
      Some(s.checkpoint("stale", Some("c1"))),
      Vector(s.write("stale", "1.0")),
      Vector(s.event("x"))
    ).refused shouldBe GraphError.StaleClaim(s.thread.value, first.token, Some(taken.token))
    s.commit(first.token, None, Vector(s.write("c1", "1.0"))).refused shouldBe a[GraphError.StaleClaim]
    s.commit(first.token, events = Vector(s.event("y"))).refused shouldBe a[GraphError.StaleClaim]
    s.store.renew(s.thread, first.token, ttl).refused shouldBe a[GraphError.StaleClaim]
    s.store.release(s.thread, first.token).value shouldBe (())
    s.claim("third").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("c1"),
      GraphError.BusyHolder.Run(RunId("second"))
    )

    // nothing of the stale holder landed, and no sequence number was spent on it
    s.latestId() shouldBe Some("c1")
    s.store.latest(s.thread).value.value.pendingWrites shouldBe empty
    s.commit(taken.token, events = Vector(s.event("b"))).value.map(_.seq) shouldBe Vector(2L)
  }

  it should "check the token before the thread version, so a stale writer learns nothing from a conflict" in {
    val s     = Store()
    val first = s.claim("first").value
    s.commit(first.token, Some(s.checkpoint("c1", None))).value
    s.advance(ttl)
    val taken = s.claim("second").value
    s.commit(taken.token, Some(s.checkpoint("c2", Some("c1")))).value
    s.commit(first.token, Some(s.checkpoint("x", Some("c1")))).refused shouldBe a[GraphError.StaleClaim]
    s.commit(first.token, Some(s.checkpoint("x", Some("c2")))).refused shouldBe a[GraphError.StaleClaim]
  }

  it should "check the token before every other refusal: a duplicate id, misdirected writes, a retraction with nothing to close it" in {
    val s     = Store()
    val first = s.claim("first").value
    s.chain(first.token, Vector("c1", "c2"))
    s.advance(ttl)
    val taken = s.claim("second").value
    val seqs  = s.seqs()
    val stale = GraphError.StaleClaim(s.thread.value, first.token, Some(taken.token))
    // each of these is invalid as well as stale: the stale writer learns only that it lost its claim
    s.commit(first.token, Some(s.checkpoint("c1", Some("c2"))), events = Vector(s.event("dup"))).refused shouldBe stale
    s.commit(first.token, None, Vector(s.write("c1", "0.0"))).refused shouldBe stale
    s.commit(first.token, Some(s.checkpoint("c3", Some("c2"))), Vector(s.write("c2", "0.0"))).refused shouldBe stale
    s.store.commit(s.thread, Commit(first.token, None, retractTurn = true)).refused shouldBe stale
    // with the current token, each is refused for what it is
    s.commit(taken.token, Some(s.checkpoint("c1", Some("c2")))).refused shouldBe a[GraphError.InvalidCommit]
    s.commit(taken.token, None, Vector(s.write("c1", "0.0"))).refused shouldBe a[GraphError.InvalidCommit]
    s.store.commit(s.thread, Commit(taken.token, None, retractTurn = true)).refused shouldBe
      a[GraphError.InvalidCommit]
    s.historyIds() shouldBe Vector("c2", "c1")
    s.seqs() shouldBe seqs
  }

  it should "leave the live claim as it was when it refuses a claim, issuing nothing for the refusal" in {
    val s     = Store()
    val first = s.claim("first").value
    s.commit(first.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"))).value
    s.advance(ttl - 1.second)
    (1 to 3).foreach(i => s.claim(s"refused-$i").refused shouldBe a[GraphError.ThreadBusy])
    // the holder's claim is untouched: it renews and commits under its token, and nothing else does
    val renewed = s.store.renew(s.thread, first.token, ttl).value
    (renewed.holder, renewed.token, renewed.takenOverFrom) shouldBe ((RunId("first"), first.token, None))
    s.commit(first.token, events = Vector(s.event("b"))).value.map(_.seq) shouldBe Vector(2L)
    // no refusal left a claim behind: a token above the holder's is refused, naming the holder's
    s.commit(FencingToken(first.token.value + 1), events = Vector(s.event("x"))).refused shouldBe
      GraphError.StaleClaim(s.thread.value, FencingToken(first.token.value + 1), Some(first.token))
    // and once the renewed claim expires, the takeover replaces the holder's, not a refused request's
    s.advance(ttl + ttl)
    val taken = s.claim("second").value
    taken.takenOverFrom shouldBe Some(RunId("first"))
    taken.token.value should be > first.token.value
    s.seqs() shouldBe Vector(1L, 2L)
  }

  it should "answer a claim sent again with its request's id with the claim it granted, renewed from now (#3338)" in {
    val s     = Store()
    val first = s.claim("first", id = Some("req-1")).value
    s.commit(first.token, Some(s.checkpoint("c1", None))).value
    s.advance(ttl - 1.second)
    // the same request again - its first outcome unknown to the caller - is its own claim, not ThreadBusy
    val again = s.claim("first", id = Some("req-1")).value
    (again.holder, again.token, again.tenantId, again.takenOverFrom) shouldBe
      ((first.holder, first.token, None, None))
    // renewed to ttl from the request sent again, never left at the first grant's expiry
    s.expiresAt(again.expiresAt, ttl * 2 - 1.second, Some(first.expiresAt))
    s.advance(ttl - 1.second)
    // the renewal holds: the claim is still live where the first grant's expiry has passed
    s.claim("other").refused shouldBe a[GraphError.ThreadBusy]
    s.commit(first.token, Some(s.checkpoint("c2", Some("c1")))).value
    s.latestId() shouldBe Some("c2")
  }

  it should "keep the takeover a claim sent again was first granted, across a reopen (#3338)" in {
    val s = Store()
    s.claim("first").value
    s.advance(ttl)
    val taken = s.claim("second", id = Some("req-2")).value
    taken.takenOverFrom shouldBe Some(RunId("first"))
    s.reopened()
    val again = s.claim("second", id = Some("req-2")).value
    (again.token, again.takenOverFrom) shouldBe ((taken.token, Some(RunId("first"))))
  }

  it should "refuse a claim sent again with another id, holder or tenant, or once its claim is gone, as a new one (#3338)" in {
    val s     = Store()
    val first = s.claim("first", tenant = Some("t"), id = Some("req-1")).value
    // the id is the request's, not the holder's: another id, or none, is a new request, and refused
    s.claim("first", tenant = Some("t"), id = Some("req-other")).refused shouldBe a[GraphError.ThreadBusy]
    s.claim("first", tenant = Some("t")).refused shouldBe a[GraphError.ThreadBusy]
    // nor does the id stand for another holder or tenant
    s.claim("thief", tenant = Some("t"), id = Some("req-1")).refused shouldBe a[GraphError.ThreadBusy]
    s.claim("first", tenant = Some("u"), id = Some("req-1")).refused shouldBe
      GraphError.ThreadBusy(s.thread.value, None, GraphError.BusyHolder.Unnamed)
    s.claim("first", id = Some("req-1")).refused shouldBe a[GraphError.ThreadBusy]
    // released, the claim is gone: the same request is granted a new claim, with a new token
    s.store.release(s.thread, first.token).value shouldBe (())
    val fresh = s.claim("first", tenant = Some("t"), id = Some("req-1")).value
    fresh.token.value should be > first.token.value
    s.store.renew(s.thread, first.token, ttl).refused shouldBe a[GraphError.StaleClaim]
    // and once another run has taken the thread over, the old request is answered as any other
    s.advance(ttl)
    s.claim("second", tenant = Some("t")).value
    s.claim("first", tenant = Some("t"), id = Some("req-1")).refused shouldBe
      GraphError.ThreadBusy(s.thread.value, None, GraphError.BusyHolder.Run(RunId("second")))
  }

  it should "record a claim's tenant, and name a live claim's holder only to a claim of the same tenant" in {
    val s       = Store()
    val granted = s.claim("b-run", tenant = Some("b")).value
    granted.tenantId shouldBe Some(TenantId("b"))
    def refusals(latest: Option[String]): Assertion =
      // another tenant, and no tenant, which differs from every tenant, learn only that the thread is held
      s.claim("a-run", tenant = Some("a")).refused shouldBe
        GraphError.ThreadBusy(s.thread.value, latest, GraphError.BusyHolder.Unnamed)
      s.claim("none-run").refused shouldBe GraphError.ThreadBusy(s.thread.value, latest, GraphError.BusyHolder.Unnamed)
      s.claim("b-other", tenant = Some("b")).refused shouldBe
        GraphError.ThreadBusy(s.thread.value, latest, GraphError.BusyHolder.Run(RunId("b-run")))
    // before the holder's first checkpoint, the moment the thread has no tenant of its own to check
    refusals(None)
    s.commit(granted.token, Some(s.checkpoint("c1", None))).value
    refusals(Some("c1"))
    // the tenant is stored with the claim: it survives a reopen, as the claim does
    s.reopened()
    refusals(Some("c1"))
    s.store.renew(s.thread, granted.token, ttl).value.tenantId shouldBe Some(TenantId("b"))
    // and a claim of no tenant is named to a claim of no tenant only
    val other = newThread()
    s.claim("plain", other).value.tenantId shouldBe None
    s.claim("again", other).refused shouldBe
      GraphError.ThreadBusy(other.value, None, GraphError.BusyHolder.Run(RunId("plain")))
    s.claim("a-run", other, Some("a")).refused shouldBe
      GraphError.ThreadBusy(other.value, None, GraphError.BusyHolder.Unnamed)
  }

  it should "name the holder a takeover replaced only to a claim of the same tenant" in {
    val s = Store()
    s.claim("b-run", tenant = Some("b")).value
    s.advance(ttl)
    // another tenant's takeover learns nothing of the run it replaced
    val foreign = s.claim("a-run", tenant = Some("a")).value
    foreign.takenOverFrom shouldBe None
    foreign.tenantId shouldBe Some(TenantId("a"))
    s.advance(ttl)
    s.claim("plain").value.takenOverFrom shouldBe None
    s.advance(ttl)
    s.claim("plain-2").value.takenOverFrom shouldBe Some(RunId("plain"))
    s.advance(ttl)
    s.claim("a-run", tenant = Some("a")).value.takenOverFrom shouldBe None
    // across a reopen too, the replaced claim's tenant decides
    s.reopened()
    s.advance(ttl)
    s.claim("a-next", tenant = Some("a")).value.takenOverFrom shouldBe Some(RunId("a-run"))
    s.advance(ttl)
    s.claim("b-next", tenant = Some("b")).value.takenOverFrom shouldBe None
  }

  it should "keep what it stores apart from the values its callers pass in and are given back" in {
    val s     = Store()
    val token = s.claim("run").value.token
    // ujson values are mutable: each call below builds a fresh one with the same content
    def payload(): ujson.Obj = ujson.Obj("text" -> "kept", "list" -> ujson.Arr(1, 2))
    def checkpoint(p: ujson.Value): Checkpoint =
      val base = s.checkpoint("c1", None)
      base.withSnapshot(base.snapshot.withState(Map("log" -> VersionedJson(1, p))))
    def write(p: ujson.Value): PendingWrite =
      PendingWrite("c1", "0.0", "n", Vector(EncodedOperation.Update("log", VersionedJson(1, p))), Vector.empty)
    def event(p: ujson.Value): RunEvent = RunEvent.Custom("contract.alias", 1, p)
    def change(value: ujson.Value): Unit = value match
      case obj: ujson.Obj =>
        obj.value("text") = ujson.Str("changed")
        obj.value("list").arr += ujson.Num(3)
        obj.value("added") = ujson.True
      case _ => ()
    def changeCheckpoint(c: Checkpoint): Unit = c.snapshot.state.values.foreach(v => change(v.value))
    def changeWrites(writes: Vector[PendingWrite]): Unit =
      writes.flatMap(_.operations).foreach {
        case EncodedOperation.Update(_, update) => change(update.value)
        case _                                  => ()
      }
    def changeEvents(records: Vector[EventRecord]): Unit =
      records.map(_.event).foreach {
        case RunEvent.Custom(_, _, p) => change(p)
        case _                        => ()
      }

    val (inCheckpoint, inWrite, inEvent) = (payload(), payload(), payload())
    val records = s
      .commit(
        token,
        Some(checkpoint(inCheckpoint)),
        Vector(write(inWrite)),
        Vector(EventDraft("run", Some("c1"), None, None, start, event(inEvent)))
      )
      .value
    val stored = StoredCheckpoint(checkpoint(payload()), Vector(write(payload())))
    val logged = Vector(EventRecord(s.thread.value, 1L, "run", token, Some("c1"), None, None, start, event(payload())))
    def readsBack(): Assertion =
      same(s.store.latest(s.thread).value.value, stored)
      same(s.store.history(s.thread, None, 10).value, Vector(stored.checkpoint))
      same(s.store.checkpoint(s.thread, "c1").value.value, stored.checkpoint)
      same(s.store.eventsAfter(s.thread, 0L, 10).value, logged)

    // what the caller passed, and what the commit returned, changed afterwards
    Seq(inCheckpoint, inWrite, inEvent).foreach(change)
    changeEvents(records)
    readsBack()
    // what a read returned, changed afterwards
    val latest = s.store.latest(s.thread).value.value
    changeCheckpoint(latest.checkpoint)
    changeWrites(latest.pendingWrites)
    s.store.history(s.thread, None, 10).value.foreach(changeCheckpoint)
    s.store.checkpoint(s.thread, "c1").value.foreach(changeCheckpoint)
    changeEvents(s.store.eventsAfter(s.thread, 0L, 10).value)
    readsBack()
  }

  it should "refuse a commit with no claim, or with a token never issued, applying nothing" in {
    val s = Store()
    s.commit(FencingToken(1L), Some(s.checkpoint("c1", None)), events = Vector(s.event("a"))).refused shouldBe
      a[GraphError.StaleClaim]
    val granted = s.claim("run").value
    s.commit(FencingToken(granted.token.value + 1000), Some(s.checkpoint("c1", None))).refused shouldBe
      GraphError.StaleClaim(s.thread.value, FencingToken(granted.token.value + 1000), Some(granted.token))
    s.store.latest(s.thread).value shouldBe None
    s.seqs() shouldBe empty
  }

  it should "let the holder commit and renew after expiry for as long as nobody took the claim over" in {
    val s     = Store()
    val first = s.claim("first").value
    s.advance(ttl + 5.seconds)
    s.commit(first.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("late"))).value.map(_.seq) shouldBe
      Vector(1L)
    val renewed = s.store.renew(s.thread, first.token, ttl).value
    renewed.token shouldBe first.token
    renewed.holder shouldBe RunId("first")
    s.expiresAt(renewed.expiresAt, 65.seconds, Some(first.expiresAt))
    s.claim("second").refused shouldBe a[GraphError.ThreadBusy]
  }

  it should "extend a claim on renewal, by the store's clock" in {
    val s     = Store()
    val first = s.claim("first").value
    s.advance(20.seconds)
    s.expiresAt(s.store.renew(s.thread, first.token, ttl).value.expiresAt, 50.seconds, Some(first.expiresAt))
    s.advance(20.seconds) // 40s after the claim, 20s after the renewal
    s.claim("second").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      None,
      GraphError.BusyHolder.Run(RunId("first"))
    )
    s.advance(10.seconds)
    s.claim("second").value.token.value should be > first.token.value
  }

  it should "free a released thread at once, refuse the released token, and ignore a stale release" in {
    val s     = Store()
    val first = s.claim("first").value
    s.commit(first.token, Some(s.checkpoint("c1", None))).value
    s.store.release(s.thread, first.token).value shouldBe (())
    s.commit(first.token, events = Vector(s.event("late"))).refused shouldBe
      GraphError.StaleClaim(s.thread.value, first.token, None)
    s.store.renew(s.thread, first.token, ttl).refused shouldBe
      GraphError.StaleClaim(s.thread.value, first.token, None)
    s.store.release(s.thread, first.token).value shouldBe (())
    val second = s.claim("second").value
    second.token.value should be > first.token.value
    // a released claim was not taken over
    second.takenOverFrom shouldBe None
    // a release with the old token must not free the new holder's claim
    s.store.release(s.thread, first.token).value shouldBe (())
    s.claim("third").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("c1"),
      GraphError.BusyHolder.Run(RunId("second"))
    )
    s.latestId() shouldBe Some("c1")
    s.seqs() shouldBe empty
  }

  it should "issue strictly increasing tokens per thread across releases, takeovers and deletes" in {
    val s = Store()
    val tokens = (1 to 6).map { i =>
      val granted = s.claim(s"run-$i").value
      i % 3 match
        case 0 => s.store.deleteThread(s.thread, granted.token, None).value
        case 1 => s.store.release(s.thread, granted.token).value
        case _ => s.advance(ttl)
      granted.token.value
    }
    tokens shouldBe tokens.sorted
    tokens.distinct should have size tokens.size.toLong
  }

  it should "grant exactly one of many concurrent claims on a thread, from as many stores over the storage" in {
    val s        = Store()
    val claimers = 16
    val stores   = s.contending(claimers)
    val barrier  = new CyclicBarrier(claimers)
    val results  = new LinkedBlockingQueue[(Int, Result[RunClaim])]()
    val threads = (1 to claimers).map { i =>
      Thread.ofVirtual().start { () =>
        barrier.await(contractWait.toMillis, TimeUnit.MILLISECONDS): Unit
        results.put(i -> stores(i - 1).claim(s.thread, ClaimRequest(RunId(s"run-$i"), None, ttl)))
      }
    }
    threads.foreach(_.join(contractWait.toMillis))
    s.closeContenders(stores)
    val all     = Iterator.continually(results.poll()).takeWhile(_ != null).toVector
    val granted = all.collect { case (i, Right(claim)) => i -> claim }
    all should have size claimers.toLong
    granted should have size 1
    val (winner, claim) = granted.head
    claim.holder shouldBe RunId(s"run-$winner")
    all.collect { case (_, Left(error)) => error }.foreach {
      _ shouldBe GraphError.ThreadBusy(s.thread.value, None, GraphError.BusyHolder.Run(RunId(s"run-$winner")))
    }
  }

  it should "grant exactly one of many concurrent takeovers of an expired claim, from as many stores over the storage" in {
    val s        = Store()
    val first    = s.claim("first").value
    val claimers = 16
    val stores   = s.contending(claimers)
    s.commit(first.token, Some(s.checkpoint("c1", None))).value
    s.advance(ttl)
    val barrier = new CyclicBarrier(claimers)
    val results = new LinkedBlockingQueue[(Int, Result[RunClaim])]()
    val threads = (1 to claimers).map { i =>
      Thread.ofVirtual().start { () =>
        barrier.await(contractWait.toMillis, TimeUnit.MILLISECONDS): Unit
        results.put(i -> stores(i - 1).claim(s.thread, ClaimRequest(RunId(s"run-$i"), None, ttl)))
      }
    }
    threads.foreach(_.join(contractWait.toMillis))
    s.closeContenders(stores)
    val all     = Iterator.continually(results.poll()).takeWhile(_ != null).toVector
    val granted = all.collect { case (i, Right(claim)) => i -> claim }
    all should have size claimers.toLong
    granted should have size 1
    val (winner, claim) = granted.head
    claim.holder shouldBe RunId(s"run-$winner")
    claim.token.value should be > first.token.value
    all.collect { case (_, Left(error)) => error }.foreach {
      _ shouldBe GraphError.ThreadBusy(s.thread.value, Some("c1"), GraphError.BusyHolder.Run(RunId(s"run-$winner")))
    }
    // the old holder is fenced off, and the winner alone can commit
    s.commit(first.token, events = Vector(s.event("stale"))).refused shouldBe
      GraphError.StaleClaim(s.thread.value, first.token, Some(claim.token))
    s.commit(claim.token, events = Vector(s.event("won"))).value.map(_.seq) shouldBe Vector(1L)
  }

  // ---- reopening the store ----

  it should "keep a live claim, its holder and its token across a close and reopen" in {
    val s     = Store()
    val first = s.claim("first").value
    s.commit(first.token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"))).value
    s.reopened()
    s.claim("second").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("c1"),
      GraphError.BusyHolder.Run(RunId("first"))
    )
    s.commit(first.token, events = Vector(s.event("b"))).value.map(_.seq) shouldBe Vector(2L)
    s.store.renew(s.thread, first.token, ttl).value.token shouldBe first.token
    s.store.release(s.thread, first.token).value shouldBe (())
    s.reopened()
    val second = s.claim("second").value
    second.token.value should be > first.token.value
    s.seqs() shouldBe Vector(1L, 2L)
  }

  it should "keep fencing off a stale holder, and keep tokens increasing, across a close and reopen" in {
    val s     = Store()
    val first = s.claim("first").value
    s.commit(first.token, Some(s.checkpoint("c1", None))).value
    s.advance(ttl)
    val taken = s.claim("second").value
    s.reopened()
    s.commit(first.token, Some(s.checkpoint("stale", Some("c1"))), events = Vector(s.event("x"))).refused shouldBe
      GraphError.StaleClaim(s.thread.value, first.token, Some(taken.token))
    s.store.renew(s.thread, first.token, ttl).refused shouldBe a[GraphError.StaleClaim]
    s.store.release(s.thread, first.token).value shouldBe (())
    s.claim("third").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("c1"),
      GraphError.BusyHolder.Run(RunId("second"))
    )
    s.commit(taken.token, events = Vector(s.event("ok"))).value.map(_.seq) shouldBe Vector(1L)

    // a token issued after a reopen is greater than every token before it, on this thread and after a delete
    s.store.deleteThread(s.thread, taken.token, None).value shouldBe (())
    s.reopened()
    val again = s.claim("again").value
    again.token.value should be > taken.token.value
    s.claim("fresh", newThread()).value.token.value should be > again.token.value
  }

  // ---- compaction and deletion together ----

  it should "start a deleted thread's replay floor at the new thread's first event, so it replays from the start" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = (1 to 5).map(i => s.event(s"e$i")).toVector).value
    s.store.compactEvents(s.thread, 4L).value shouldBe (())
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)

    s.store.deleteThread(s.thread, token, None).value shouldBe (())
    s.store.eventsAfter(s.thread, 0L, 10).value shouldBe empty
    val again = s.claim("again").value.token
    s.commit(again, Some(s.checkpoint("n1", None)), events = Vector(s.event("n1"), s.event("n2")))
      .value
      .map(_.seq) shouldBe
      Vector(7L, 8L)
    s.store.eventsAfter(s.thread, 0L, 10).value.map(_.seq) shouldBe Vector(7L, 8L)
    // and compaction on the new thread starts from its own floor
    s.store.compactEvents(s.thread, 8L).value shouldBe (())
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 8L)
    s.store.eventsAfter(s.thread, 7L, 10).value.map(_.seq) shouldBe Vector(8L)
    // a reader of the deleted log is told it was deleted, not that it was compacted
    s.store.eventsAfter(s.thread, 3L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 3L, 7L)
  }

  // ---- change notification ----

  /** `body` on a thread of its own, failing the case unless it returns within [[contractWait]]. */
  private def within[A](what: String)(body: => A): A =
    val done = new LinkedBlockingQueue[Either[Throwable, A]]()
    Thread.ofVirtual().start(() => done.put(scala.util.Try(body).toEither)): Unit
    Option(done.poll(contractWait.toMillis, TimeUnit.MILLISECONDS)) match
      case Some(Right(value)) => value
      case Some(Left(thrown)) => fail(s"$what threw: $thrown")
      case None               => fail(s"$what did not return within $contractWait")

  it should "return the events after a sequence from awaitEventsAfter at once, as eventsAfter would" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, events = Vector(s.event("a"), s.event("b"), s.event("c"))).value
    // an hour's timeout: a store that waited although events were there would fail the case
    within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 1L, 10, 1.hour)).value.map(_.seq) shouldBe
      Vector(2L, 3L)
    within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 0L, 2, 1.hour)).value.map(_.seq) shouldBe
      Vector(1L, 2L)
    same(
      within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 0L, 10, 1.hour)).value,
      s.store.eventsAfter(s.thread, 0L, 10).value
    )
  }

  it should "return nothing from awaitEventsAfter once its timeout passes with nothing committed, and report a compacted floor" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, events = Vector(s.event("a"), s.event("b"))).value
    within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 2L, 10, 50.millis)).value shouldBe empty
    within("awaitEventsAfter")(s.store.awaitEventsAfter(newThread(), 0L, 10, 50.millis)).value shouldBe empty
    s.store.compactEvents(s.thread, 2L).value shouldBe (())
    within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 0L, 10, 50.millis)).refused shouldBe
      GraphError.ReplayUnavailable(s.thread.value, 2L)
  }

  it should "return from awaitEventsAfter a commit made while it waits, through this store or another over the same storage" in {
    val s     = Store()
    val other = s.other()
    val token = s.claim("run").value.token
    s.commit(token, events = Vector(s.event("a"))).value

    /** Waits as a subscription's watch does: one call after another, until one returns events. */
    def watching(after: Long): LinkedBlockingQueue[Result[Vector[EventRecord]]] =
      val found = new LinkedBlockingQueue[Result[Vector[EventRecord]]]()
      Thread.ofVirtual().start { () =>
        val deadline = System.nanoTime() + contractWait.toNanos
        var result   = s.store.awaitEventsAfter(s.thread, after, 10, 100.millis)
        while result.exists(_.isEmpty) && System.nanoTime() < deadline do
          result = s.store.awaitEventsAfter(s.thread, after, 10, 100.millis)
        found.put(result)
      }: Unit
      found

    def await(found: LinkedBlockingQueue[Result[Vector[EventRecord]]]): Vector[Long] =
      Option(found.poll(contractWait.toMillis + 1000, TimeUnit.MILLISECONDS))
        .getOrElse(fail("awaitEventsAfter never returned"))
        .value
        .map(_.seq)

    val first = watching(1L)
    Thread.sleep(50)
    other.commit(s.thread, Commit(token, None, Vector.empty, Vector(s.event("b"), s.event("c")))).value
    await(first) shouldBe Vector(2L, 3L)

    val second = watching(3L)
    Thread.sleep(50)
    s.commit(token, events = Vector(s.event("d"))).value
    await(second) shouldBe Vector(4L)
  }

  it should "wake a waiting awaitEventsAfter within the store's wake bound of a commit through another store over the same storage" in {
    assume(wakeBound.isDefined, "the store polls rather than being told of commits (wakeBound)")
    val bound = wakeBound.get
    val s     = Store()
    val other = s.other()
    val token = s.claim("run").value.token
    s.commit(token, events = Vector(s.event("a"))).value

    // one call, waiting far longer than the case: only being told of the commit returns it in time
    val returned = new LinkedBlockingQueue[(Result[Vector[EventRecord]], Long)]()
    val waiting = Thread.ofVirtual().start { () =>
      val result = s.store.awaitEventsAfter(s.thread, 1L, 10, 1.hour)
      returned.offer(result -> System.nanoTime()): Unit
    }
    // the waiter is ended whatever the case finds, so a failure leaves no hour-long wait behind
    scala.util.Using.resource((() => waiting.interrupt()): AutoCloseable) { _ =>
      Thread.sleep(200)
      returned.peek() shouldBe null
      other.commit(s.thread, Commit(token, None, Vector.empty, Vector(s.event("b")))).value
      val committed = System.nanoTime()
      val (result, at) = Option(returned.poll(bound.toMillis + contractWait.toMillis, TimeUnit.MILLISECONDS))
        .getOrElse(fail("awaitEventsAfter was not woken by the commit"))
      result.value.map(_.seq) shouldBe Vector(2L)
      (at - committed).nanos should be <= bound
    }
  }

  it should "end an awaitEventsAfter wait when its thread is interrupted, with CancelledError and the flag set" in {
    val s       = Store()
    val outcome = new LinkedBlockingQueue[(Result[Vector[EventRecord]], Boolean)]()
    val waiting = Thread.ofVirtual().start { () =>
      val result = s.store.awaitEventsAfter(s.thread, 0L, 10, 1.hour)
      // `offer`, not `put`, which an interrupted thread could not complete
      outcome.offer(result -> Thread.currentThread().isInterrupted): Unit
    }
    Thread.sleep(50)
    waiting.interrupt()
    val (result, flagged) =
      Option(outcome.poll(contractWait.toMillis, TimeUnit.MILLISECONDS)).getOrElse(fail("the wait did not end"))
    result.refused shouldBe a[CancelledError]
    flagged shouldBe true
  }

  // ---- every call returns within the store's bound (#1919) ----

  it should "return from every call within the bound it documents, also while another connection holds its storage" in {
    val bounded = boundedStore(ManualClock(start))
    assume(bounded.isDefined, "the store gives no bound, nor a way to make its storage busy (boundedStore)")
    val b      = bounded.get
    val store  = b.store
    val thread = newThread()
    val held   = store.claim(thread, ClaimRequest(RunId("holder"), None, ttl)).value
    def event(name: String): EventDraft =
      EventDraft("run", None, None, None, start, RunEvent.Custom(name, 1, ujson.Obj("name" -> name)))
    // writes and reads at once, so that each also waits behind the store's own earlier calls, not only the storage
    val calls: Vector[(String, () => Result[Any])] = Vector(
      "commit"        -> (() => store.commit(thread, Commit(held.token, events = Vector(event("a"))))),
      "commit"        -> (() => store.commit(thread, Commit(held.token, events = Vector(event("b"))))),
      "renew"         -> (() => store.renew(thread, held.token, ttl)),
      "claim"         -> (() => store.claim(newThread(), ClaimRequest(RunId("other"), None, ttl))),
      "claim"         -> (() => store.claim(newThread(), ClaimRequest(RunId("another"), None, ttl))),
      "compactEvents" -> (() => store.compactEvents(thread, 1L)),
      "prune"         -> (() => store.prune(thread, RetentionPolicy(maxCheckpoints = Some(1)))),
      "latest"        -> (() => store.latest(thread)),
      "eventsAfter"   -> (() => store.eventsAfter(thread, 0L, 10)),
      "history"       -> (() => store.history(thread, None, 10))
    )
    val took  = new LinkedBlockingQueue[(String, FiniteDuration)]()
    val busy  = b.busy()
    val ready = new CyclicBarrier(calls.size)
    val callers = calls.map { (name, call) =>
      Thread.ofVirtual().start { () =>
        ready.await(contractWait.toMillis, TimeUnit.MILLISECONDS): Unit
        val began = System.nanoTime()
        call(): Unit
        took.put(name -> (System.nanoTime() - began).nanos)
      }
    }
    callers.foreach(_.join(contractWait.toMillis))
    busy.close()
    val all = Iterator.continually(took.poll()).takeWhile(_ != null).toVector
    all should have size calls.size.toLong
    all.foreach { (name, waited) =>
      withClue(
        s"$name took ${waited.toMillis} ms; its bound is ${b.bound.toMillis} ms, with ${boundGrace.toMillis} ms of grace: "
      ) {
        waited should be <= (b.bound + boundGrace)
      }
    }
    // a call that gave up changed nothing it should not have, and the store is usable again at once
    store.commit(thread, Commit(held.token, events = Vector(event("after")))).value.map(_.event) shouldBe
      Vector(RunEvent.Custom("after", 1, ujson.Obj("name" -> "after")))
    closeExtra(store)
  }

  // ---- the checkpoint history ----

  it should "keep every checkpoint a commit superseded, newest first, read back exactly, with writes for the latest only" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.store.history(s.thread, None, 10).value shouldBe empty
    val c1 = s.checkpoint("c1", None, Some(token))
    val c2 = s.checkpoint("c2", Some("c1"), Some(token), status = CheckpointStatus.Suspended)
    val c3 = s.checkpoint("c3", Some("c2"), Some(token), status = CheckpointStatus.Completed)
    s.commit(token, Some(c1), Vector(s.write("c1", "0.0"))).value
    s.commit(token, Some(c2), Vector(s.write("c2", "1.0"))).value
    s.commit(token, Some(c3)).value
    same(s.store.history(s.thread, None, 10).value, Vector(c3, c2, c1))
    same(s.store.checkpoint(s.thread, "c2").value, Some(c2))
    same(s.store.checkpoint(s.thread, "c3").value, Some(c3))
    s.store.checkpoint(s.thread, "nope").value shouldBe None
    s.store.checkpoint(newThread(), "c1").value shouldBe None
    // the latest's pending writes only: superseded checkpoints keep none
    same(s.store.latest(s.thread).value.value, StoredCheckpoint(c3, Vector.empty))
  }

  it should "page the history after a checkpoint, at most `limit` at a time, and refuse one it does not hold" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.chain(token, (1 to 5).map(i => s"c$i").toVector)
    s.store.history(s.thread, None, 2).value.map(_.id) shouldBe Vector("c5", "c4")
    s.store.history(s.thread, Some("c4"), 2).value.map(_.id) shouldBe Vector("c3", "c2")
    s.store.history(s.thread, Some("c2"), 2).value.map(_.id) shouldBe Vector("c1")
    s.store.history(s.thread, Some("c1"), 2).value shouldBe empty
    s.store.history(s.thread, Some("nope"), 2).refused shouldBe GraphError.CheckpointNotFound(s.thread.value, "nope")
    s.store.history(newThread(), Some("c1"), 2).refused shouldBe a[GraphError.CheckpointNotFound]
    s.store.history(s.thread, None, 0).value shouldBe empty
  }

  it should "refuse a checkpoint whose id is already in the history, applying nothing" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.chain(token, Vector("c1", "c2"))
    val seqs = s.seqs()
    s.commit(token, Some(s.checkpoint("c1", Some("c2"))), events = Vector(s.event("dup"))).refused shouldBe
      a[GraphError.InvalidCommit]
    s.historyIds() shouldBe Vector("c2", "c1")
    s.seqs() shouldBe seqs
  }

  it should "retract a turn back to the newest settled checkpoint with the commit that closes it" in {
    val s       = Store()
    val token   = s.claim("run").value.token
    val settled = Set("done", "failed")
    s.chain(
      token,
      Vector("c1", "done", "c3", "c4"),
      id => if settled(id) then CheckpointStatus.Completed else CheckpointStatus.Running
    )
    val blocked = s.checkpoint("failed", Some("c4"), status = CheckpointStatus.Failed)
    // a retraction needs the checkpoint that closes the turn, and is fenced like any commit
    s.store.commit(s.thread, Commit(token, None, retractTurn = true)).refused shouldBe a[GraphError.InvalidCommit]
    s.store
      .commit(s.thread, Commit(FencingToken(token.value + 1000), Some(blocked), retractTurn = true))
      .refused shouldBe
      a[GraphError.StaleClaim]
    s.historyIds() shouldBe Vector("c4", "c3", "done", "c1")

    s.store.commit(s.thread, Commit(token, Some(blocked), Vector(s.write("failed", "9.0")), retractTurn = true)).value
    s.historyIds() shouldBe Vector("failed", "done", "c1")
    s.store.checkpoint(s.thread, "c3").value shouldBe None
    s.store.latest(s.thread).value.value.pendingWrites.map(_.taskId) shouldBe Vector("9.0")
    // with no settled checkpoint left before the turn, all of it goes
    s.chain(token, Vector("c6", "c7"))
    s.commit(token, Some(s.checkpoint("next", Some("c7"), status = CheckpointStatus.Failed))).value
    s.historyIds() shouldBe Vector("next", "c7", "c6", "failed", "done", "c1")
    val fresh = Store()
    val t2    = fresh.claim("run").value.token
    fresh.chain(t2, Vector("a", "b"))
    fresh.store
      .commit(
        fresh.thread,
        Commit(t2, Some(fresh.checkpoint("x", Some("b"), status = CheckpointStatus.Failed)), retractTurn = true)
      )
      .value
    fresh.historyIds() shouldBe Vector("x")
  }

  it should "prune by count: keep the latest and the newest, and the events from the oldest kept checkpoint's on" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.chain(token, (1 to 5).map(i => s"c$i").toVector)
    s.commit(token, None, Vector(s.write("c5", "4.0")), Vector(s.event("tail"))).value
    s.store.prune(s.thread, RetentionPolicy(maxCheckpoints = Some(2))).value shouldBe (())
    s.historyIds() shouldBe Vector("c5", "c4")
    s.store.checkpoint(s.thread, "c3").value shouldBe None
    // c4's event was the fourth
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)
    s.store.eventsAfter(s.thread, 3L, 10).value.map(_.seq) shouldBe Vector(4L, 5L, 6L)
    s.store.latest(s.thread).value.value.pendingWrites.map(_.taskId) shouldBe Vector("4.0")
    s.store.prune(s.thread, RetentionPolicy(maxCheckpoints = Some(1))).value shouldBe (())
    s.historyIds() shouldBe Vector("c5")
    s.store.latest(s.thread).value.value.pendingWrites.map(_.taskId) shouldBe Vector("4.0")
    s.commit(token, events = Vector(s.event("more"))).value.map(_.seq) shouldBe Vector(7L)
  }

  it should "prune by age by the store's clock, never the latest checkpoint" in {
    val s     = Store()
    val token = s.claim("run").value.token
    // committed 0, 30 and 50 minutes after the start by the store's clock, which stamps each with its commit time
    val ages = Vector("old" -> 0.minutes, "middle" -> 30.minutes, "young" -> 50.minutes)
    ages.foldLeft((Option.empty[String], 0.minutes)) { case ((parent, now), (id, offset)) =>
      s.advance(offset - now)
      val at = start.plusNanos(offset.toNanos)
      s.commit(token, Some(s.checkpoint(id, parent, createdAt = at)), events = Vector(s.event(id, Some(id), at))).value
      (Some(id), offset)
    }: Unit
    s.advance(10.minutes)
    s.store.prune(s.thread, RetentionPolicy(maxAge = Some(20.minutes))).value shouldBe (())
    s.historyIds() shouldBe Vector("young")
    s.store.eventsAfter(s.thread, 2L, 10).value.map(_.seq) shouldBe Vector(3L)
    s.advance(10.days)
    s.store.prune(s.thread, RetentionPolicy(maxAge = Some(1.minute))).value shouldBe (())
    s.historyIds() shouldBe Vector("young")
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)
    s.commit(token, events = Vector(s.event("after"))).value.map(_.seq) shouldBe Vector(4L)
  }

  it should "prune by age by when the store committed, never by a skewed producer's own timestamps" in {
    val s     = Store()
    val token = s.claim("run").value.token
    // the producer's clock is wrong both ways: the oldest commit says it is from next year, the younger ones from last
    // year; the store's commit times, not these, decide what is old (Stage 5, rule 1)
    val future = start.plus(java.time.Duration.ofDays(365))
    val past   = start.minus(java.time.Duration.ofDays(365))
    def commitAt(id: String, parent: Option[String], at: Instant) =
      s.commit(token, Some(s.checkpoint(id, parent, createdAt = at)), events = Vector(s.event(id, Some(id), at))).value
    commitAt("old", None, future)
    s.advance(40.minutes)
    commitAt("young", Some("old"), past)
    commitAt("latest", Some("young"), past)
    s.advance(10.minutes)
    s.store.prune(s.thread, RetentionPolicy(maxAge = Some(30.minutes))).value shouldBe (())
    s.historyIds() shouldBe Vector("latest", "young")
    s.store.eventsAfter(s.thread, 1L, 10).value.map(_.seq) shouldBe Vector(2L, 3L)
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 2L)
  }

  it should "prune by event count, never lowering the floor, and accept an unknown thread" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = (1 to 5).map(i => s.event(s"e$i")).toVector).value
    s.store.prune(s.thread, RetentionPolicy(maxEvents = Some(2))).value shouldBe (())
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)
    s.store.eventsAfter(s.thread, 3L, 10).value.map(_.seq) shouldBe Vector(4L, 5L)
    s.store.prune(s.thread, RetentionPolicy(maxEvents = Some(10))).value shouldBe (())
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)
    s.store.prune(s.thread, RetentionPolicy(maxEvents = Some(0))).value shouldBe (())
    s.store.eventsAfter(s.thread, 5L, 10).value shouldBe empty
    s.historyIds() shouldBe Vector("c1")
    s.store.prune(newThread(), RetentionPolicy(maxCheckpoints = Some(1), maxEvents = Some(0))).value shouldBe (())
  }

  // ---- the retention sweep (design 4.53) ----

  /** Sweeps the whole store, page by page, recording each page's threads as the guard is asked about them. */
  private def sweepAll(
    store: Checkpointer,
    policy: SweepPolicy,
    guard: SweepGuard = SweepGuard.none
  ): (Vector[SweepPage], Vector[Vector[ThreadId]]) =
    val pages = Vector.newBuilder[Vector[ThreadId]]
    val recording: SweepGuard = threads =>
      pages += threads
      guard.retained(threads)
    @scala.annotation.tailrec
    def loop(after: Option[ThreadId], done: Vector[SweepPage]): Vector[SweepPage] =
      if done.size > 1000 then fail("the sweep never reached the end of the store")
      val page = store.sweep(policy, after, recording).value
      page.next match
        case None       => done :+ page
        case Some(next) => loop(Some(next), done :+ page)
    val swept = loop(None, Vector.empty)
    (swept, pages.result())

  private def reclaimed(sweep: (Vector[SweepPage], Vector[Vector[ThreadId]])): Int = sweep._1.map(_.reclaimed).sum

  it should "sweep every thread the store holds in pages of at most batchSize, each once, pruning each as prune does" in {
    val s       = Store(isolated = true)
    val threads = Vector.fill(5)(newThread())
    threads.foreach { t =>
      val token = s.claim("run", t).value.token
      Vector("c1", "c2", "c3").foldLeft(Option.empty[String]) { (parent, id) =>
        s.commit(token, Some(s.checkpoint(id, parent, on = t)), events = Vector(s.event(id, Some(id))), on = t).value
        Some(id)
      }: Unit
    }
    val deleted = newThread()
    val gone    = s.claim("run", deleted).value.token
    s.commit(gone, Some(s.checkpoint("d1", None, on = deleted)), events = Vector(s.event("d")), on = deleted).value
    s.store.deleteThread(deleted, gone, None).value shouldBe (())
    val all = (threads :+ deleted).sortBy(_.value)

    // keepAll visits and changes nothing
    sweepAll(s.store, SweepPolicy(batchSize = 4))._1.map(_.examined).sum shouldBe 6
    threads.foreach(t => s.historyIds(t) shouldBe Vector("c3", "c2", "c1"))

    val (pages, visited) = sweepAll(s.store, SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1)), batchSize = 2))
    pages.map(_.examined) shouldBe Vector(2, 2, 2)
    pages.map(_.reclaimed).sum shouldBe 0
    pages.init.foreach(_.next shouldBe defined)
    // the tombstone is a thread the store holds, so it is visited too; every thread exactly once
    visited.foreach(_.size should be <= 2)
    visited.flatten.sortBy(_.value) shouldBe all
    threads.foreach { t =>
      s.historyIds(t) shouldBe Vector("c3")
      s.store.eventsAfter(t, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(t.value, 3L)
    }
    // a page after a thread the store does not hold starts from that thread's place in the store's order
    val first = visited.head.head
    s.store.sweep(SweepPolicy(batchSize = 10), Some(first), SweepGuard.none).value.examined shouldBe 5
    s.store.sweep(SweepPolicy(batchSize = 10), Some(newThread()), SweepGuard.none).value.next shouldBe None
  }

  // #3260: with a threadAge, a sweep removes the settled threads nothing has updated for that long, and only those
  it should "delete in a sweep the settled top-level threads not updated for threadAge, keeping the rest" in {
    val s      = Store(isolated = true)
    val tenant = newTenant()
    val old    = newThread()
    val failed = newThread()
    val idle   = newThread()
    val held   = newThread()
    val kept   = newThread()
    registered(s, old, tenant)
    registered(s, failed, tenant, status = CheckpointStatus.Failed)
    // a run that stopped mid-turn waits for recover: never removed
    registered(s, idle, tenant, status = CheckpointStatus.Running)
    // the guard protects it: a run queue's open entry names it
    registered(s, kept, tenant)
    registered(s, held, tenant)
    s.advance(10.days)
    // a live claim holds it when the sweep comes: a run on it has begun
    val token = s.claim("busy", on = held, tenant = tenant.map(_.value)).value.token
    s.advance(1.second)
    // recently updated
    val fresh = newThread()
    registered(s, fresh, tenant)
    s.advance(1.second)
    val guarded: SweepGuard = threads => Right(threads.filter(_ == kept).map(_ -> Set.empty[RunId]).toMap)
    sweepAll(s.store, SweepPolicy(threadAge = Some(5.days)), guarded)
    s.store.latest(old).value shouldBe None
    s.store.latest(failed).value shouldBe None
    s.store.latest(idle).value shouldBe defined
    s.store.latest(kept).value shouldBe defined
    s.store.latest(fresh).value shouldBe defined
    s.store.latest(held).value shouldBe defined
    listed(s, ThreadQuery(tenant, limit = ThreadQuery.MaxLimit)).toSet shouldBe Set(idle, kept, fresh, held)
    s.store.release(held, token).value
    // without a threadAge, no thread is ever removed
    sweepAll(s.store, SweepPolicy(retention = RetentionPolicy(maxAge = Some(1.day))))
    s.store.latest(kept).value shouldBe defined
    an[IllegalArgumentException] should be thrownBy SweepPolicy(threadAge = Some(0.seconds))
  }

  it should "visit every id in a sweep, the empty one included" in {
    val s     = Store(isolated = true)
    val empty = ThreadId("")
    val token = s.claim("run", empty).value.token
    Vector("c1", "c2").foldLeft(Option.empty[String]) { (parent, id) =>
      s.commit(token, Some(s.checkpoint(id, parent, on = empty)), on = empty).value
      Some(id)
    }: Unit
    val (pages, visited) = sweepAll(s.store, SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1)), batchSize = 1))
    visited.flatten shouldBe Vector(empty)
    pages.map(_.examined).sum shouldBe 1
    s.historyIds(empty) shouldBe Vector("c2")
  }

  it should "prune in a sweep by when the store committed, never by a skewed producer's own timestamps" in {
    val s      = Store(isolated = true)
    val token  = s.claim("run").value.token
    val future = start.plus(java.time.Duration.ofDays(365))
    val past   = start.minus(java.time.Duration.ofDays(365))
    def commitAt(id: String, parent: Option[String], at: Instant) =
      s.commit(token, Some(s.checkpoint(id, parent, createdAt = at)), events = Vector(s.event(id, Some(id), at))).value
    commitAt("old", None, future)
    s.advance(40.minutes)
    commitAt("young", Some("old"), past)
    commitAt("latest", Some("young"), past)
    s.advance(10.minutes)
    sweepAll(s.store, SweepPolicy(RetentionPolicy(maxAge = Some(30.minutes))))._1.map(_.examined).sum shouldBe 1
    s.historyIds() shouldBe Vector("latest", "young")
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 2L)
  }

  it should "keep, of a protected thread, the newest checkpoint each protected run committed, pruning the rest" in {
    val s     = Store(isolated = true)
    val token = s.claim("run").value.token
    // runs a, a, b, c: the newest of a's is a2, and c's is the latest
    Vector("a1" -> "a", "a2" -> "a", "b1" -> "b", "c1" -> "c").foldLeft(Option.empty[String]) {
      case (parent, (id, run)) =>
        s.commit(token, Some(s.checkpoint(id, parent, runId = run)), events = Vector(s.event(id, Some(id)))).value
        Some(id)
    }: Unit
    val policy = SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1)))
    sweepAll(s.store, policy, SweepGuard.of(Map(s.thread -> Set(RunId("a"), RunId("c")))))
    s.historyIds() shouldBe Vector("c1", "a2")
    s.store.checkpoint(s.thread, "a2").value.map(_.runId) shouldBe Some("a")
    // the events follow the policy alone
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 4L)
    // unprotected, the evidence goes as any old checkpoint does
    sweepAll(s.store, policy)
    s.historyIds() shouldBe Vector("c1")
  }

  it should "reclaim a tombstone deleted longer ago than tombstoneAge by the store's clock, and none younger or claimed since" in {
    val s     = Store(isolated = true)
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"), s.event("b"), s.event("c"))).value
    s.store.deleteThread(s.thread, token, None).value shouldBe (())
    val reused = newThread()
    val r1     = s.claim("r1", reused).value.token
    s.commit(r1, events = Vector(s.event("r")), on = reused).value
    s.store.deleteThread(reused, r1, None).value shouldBe (())
    // a thread with a checkpoint is never reclaimed, however old
    val kept = newThread()
    s.commit(s.claim("k", kept).value.token, Some(s.checkpoint("k1", None, on = kept)), on = kept).value

    val policy = SweepPolicy(tombstoneAge = Some(2.hours))
    s.advance(1.hour)
    reclaimed(sweepAll(s.store, policy)) shouldBe 0
    // claimed again an hour after its delete: its claim, live or lapsed, is newer than the cutoff for a while
    s.claim("r2", reused).value
    s.advance(2.hours)
    reclaimed(sweepAll(s.store, policy)) shouldBe 1
    s.store.eventsAfter(s.thread, 3L, 10).refused shouldBe a[GraphError.ThreadDeleted]
    s.store.eventsAfter(reused, 1L, 10).refused shouldBe GraphError.ThreadDeleted(reused.value, 1L, 3L)
    // once its claim lapsed longer than tombstoneAge ago, nobody can still write under the id
    s.advance(3.hours)
    reclaimed(sweepAll(s.store, policy)) shouldBe 1
    reclaimed(sweepAll(s.store, policy)) shouldBe 0
    s.historyIds(kept) shouldBe Vector("k1")
  }

  it should "refuse a reader of a reclaimed log, and number a new thread of the id past it, across a reopen" in {
    val s     = Store(isolated = true)
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("c1", None)), events = Vector(s.event("a"), s.event("b"), s.event("c"))).value
    s.store.deleteThread(s.thread, token, None).value shouldBe (())
    s.advance(2.days)
    reclaimed(sweepAll(s.store, SweepPolicy(tombstoneAge = Some(1.day)))) shouldBe 1

    // the tombstone is gone, yet the old log's readers are still told the thread was deleted, by every store
    s.store.eventsAfter(s.thread, 3L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 3L, 5L)
    s.store.eventsAfter(s.thread, 1L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 1L, 5L)
    within("awaitEventsAfter")(s.store.awaitEventsAfter(s.thread, 3L, 10, 1.hour)).refused shouldBe
      GraphError.ThreadDeleted(s.thread.value, 3L, 5L)
    s.other().eventsAfter(s.thread, 2L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 2L, 5L)
    s.store.eventsAfter(s.thread, 0L, 10).value shouldBe empty

    s.reopened()
    val again = s.claim("again").value.token
    s.commit(again, Some(s.checkpoint("n1", None)), events = Vector(s.event("n1"), s.event("n2")))
      .value
      .map(_.seq) shouldBe Vector(5L, 6L)
    s.store.eventsAfter(s.thread, 3L, 10).refused shouldBe GraphError.ThreadDeleted(s.thread.value, 3L, 5L)
    s.store.eventsAfter(s.thread, 0L, 10).value.map(_.seq) shouldBe Vector(5L, 6L)
    // an id that never had a tombstone numbers from the mark too
    val fresh = newThread()
    s.commit(s.claim("fresh", fresh).value.token, events = Vector(s.event("f")), on = fresh).value.map(_.seq) shouldBe
      Vector(5L)
    // and a claim that commits nothing leaves nothing behind, as before
    val idle = newThread()
    val held = s.claim("idle", idle).value.token
    s.store.release(idle, held).value shouldBe (())
    sweepAll(s.store, SweepPolicy.keepAll)._1.map(_.examined).sum shouldBe 2
  }

  it should "never reclaim a protected thread's tombstone, and change nothing when the guard fails" in {
    val s     = Store(isolated = true)
    val token = s.claim("run").value.token
    s.chain(token, Vector("c1", "c2"))
    val deleted = newThread()
    val gone    = s.claim("run", deleted).value.token
    s.commit(gone, events = Vector(s.event("d")), on = deleted).value
    s.store.deleteThread(deleted, gone, None).value shouldBe (())
    s.advance(2.days)
    val policy = SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1)), tombstoneAge = Some(1.day))

    val unreachable         = ValidationError("guard", "the queue is unreachable")
    val failing: SweepGuard = _ => Left(unreachable)
    s.store.sweep(policy, None, failing).refused shouldBe unreachable
    s.historyIds() shouldBe Vector("c2", "c1")

    reclaimed(sweepAll(s.store, policy, SweepGuard.of(Map(deleted -> Set.empty)))) shouldBe 0
    s.historyIds() shouldBe Vector("c2")
    s.store.eventsAfter(deleted, 1L, 10).refused shouldBe GraphError.ThreadDeleted(deleted.value, 1L, 3L)
    reclaimed(sweepAll(s.store, policy)) shouldBe 1
    s.store.eventsAfter(deleted, 1L, 10).refused shouldBe GraphError.ThreadDeleted(deleted.value, 1L, 3L)
  }

  it should "skip a thread whose prune fails in a sweep, pruning the rest of its page and handing back its cursor" in {
    // #3086: one thread that fails to prune every time must not stall the sweep of every thread after it
    val s       = Store(isolated = true)
    val threads = Vector.fill(4)(newThread())
    threads.foreach { t =>
      val token = s.claim("run", t).value.token
      Vector("c1", "c2", "c3").foldLeft(Option.empty[String]) { (parent, id) =>
        s.commit(token, Some(s.checkpoint(id, parent, on = t)), events = Vector(s.event(id, Some(id))), on = t).value
        Some(id)
      }: Unit
    }
    val failing = threads(1)
    assume(refuseDeletes(s.store, failing, None).isDefined, "the store cannot fail a thread's prune (refuseDeletes)")
    val policy = SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1)), batchSize = 10)

    val page = s.store.sweep(policy, None, SweepGuard.none).value
    page.examined shouldBe 4
    page.next shouldBe None
    threads.filterNot(_ == failing).foreach(t => s.historyIds(t) shouldBe Vector("c3"))
    // and in pages of one the sweep still reaches the end of the store, past the failing thread
    val (pages, visited) = sweepAll(s.store, policy.withBatchSize(1))
    pages.map(_.examined).sum shouldBe 4
    visited.flatten.sortBy(_.value) shouldBe threads.sortBy(_.value)
  }

  it should "prune a thread in a sweep however large its backlog, as prune does" in {
    // #3086: more checkpoints and events to remove than one bounded step of a store's sweep removes
    val s     = Store(isolated = true)
    val token = s.claim("run").value.token
    val ids   = Vector.tabulate(1050)(i => s"c${i + 1}")
    ids.foldLeft(Option.empty[String]) { (parent, id) =>
      s.commit(token, Some(s.checkpoint(id, parent)), events = Vector(s.event(id, Some(id)), s.event(id, Some(id))))
        .value
      Some(id)
    }: Unit
    val (pages, _) = sweepAll(s.store, SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1))))
    pages.map(_.examined).sum should be >= 1
    s.historyIds() shouldBe Vector("c1050")
    // the events of the kept checkpoint only: c1050's are 2099 and 2100
    s.store.eventsAfter(s.thread, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(s.thread.value, 2099L)
    s.store.eventsAfter(s.thread, 2098L, 10).value.map(_.seq) shouldBe Vector(2099L, 2100L)
  }

  /** Commits `n` checkpoints `c1` to `cn` on `on`, two events recorded against each: `ck`'s are `2k - 1` and `2k`. */
  private def backlog(s: Store, on: ThreadId, n: Int): Unit =
    val token = s.claim("run", on).value.token
    (1 to n).map(i => s"c$i").foldLeft(Option.empty[String]) { (parent, id) =>
      val events = Vector(s.event(id, Some(id)), s.event(id, Some(id)))
      s.commit(token, Some(s.checkpoint(id, parent, on = on)), events = events, on = on).value
      Some(id)
    }: Unit

  /** `on` is pruned to its newest checkpoint of `n` and that checkpoint's events, as `prune` with `maxCheckpoints = 1`. */
  private def prunedToLatest(s: Store, on: ThreadId, n: Int): Assertion =
    s.historyIds(on) shouldBe Vector(s"c$n")
    s.store.eventsAfter(on, 0L, 10).refused shouldBe GraphError.ReplayUnavailable(on.value, 2L * n - 1)
    s.store.eventsAfter(on, 2L * n - 2, 10).value.map(_.seq) shouldBe Vector(2L * n - 1, 2L * n)

  it should "finish, by a later sweep or prune, a thread whose prune was cut short in its events or its checkpoints" in {
    // #3086: what is left of a cut-off prune is worked out from what the store holds, never carried between calls
    val s         = Store(isolated = true)
    val inEvents  = newThread()
    val inHistory = newThread()
    Vector(inEvents, inHistory).foreach(backlog(s, _, 1050))
    // inEvents' events from 1500 on cannot be removed, nor any of inHistory's checkpoints: each prune stops part way
    val undo = refuseDeletes(s.store, inEvents, Some(1500L)).toVector ++ refuseDeletes(s.store, inHistory, None)
    assume(undo.size == 2, "the store cannot fail a thread's prune (refuseDeletes)")
    val policy = RetentionPolicy(maxCheckpoints = Some(1))
    sweepAll(s.store, SweepPolicy(policy))
    s.store.eventsAfter(inEvents, 1500L, 1).value.map(_.seq) shouldBe Vector(1501L)
    s.historyIds(inHistory).size should be > 1
    undo.foreach(_())
    s.store.prune(inEvents, policy).value shouldBe (())
    prunedToLatest(s, inEvents, 1050)
    sweepAll(s.store, SweepPolicy(policy))
    prunedToLatest(s, inHistory, 1050)
  }

  it should "leave a retracted turn's events and the floor alone when a prune or a sweep drops nothing" in {
    // a blocked turn's retraction removes its checkpoints but keeps their durable events: nothing to prune (#3086)
    val s     = Store(isolated = true)
    val token = s.claim("run").value.token
    s.chain(token, Vector("a", "b"))
    val blocked = s.checkpoint("x", Some("b"), status = CheckpointStatus.Failed)
    // the closing commit records its event against the checkpoint it keeps, as GraphRuntime's block does
    val closing = Vector(s.event("failed", Some("x")))
    s.store.commit(s.thread, Commit(token, Some(blocked), events = closing, retractTurn = true)).value
    s.historyIds() shouldBe Vector("x")
    def events = s.store.eventsAfter(s.thread, 0L, 10).value.map(_.seq)
    val before = events
    before shouldBe Vector(1L, 2L, 3L)
    val keepsAll = RetentionPolicy(maxCheckpoints = Some(10))
    s.store.prune(s.thread, RetentionPolicy.keepAll).value shouldBe (())
    s.store.prune(s.thread, keepsAll).value shouldBe (())
    events shouldBe before
    sweepAll(s.store, SweepPolicy(keepsAll))
    events shouldBe before
    s.historyIds() shouldBe Vector("x")
  }

  it should "resume, in its next call, a sweep its budget cut short, pruning every thread as prune does" in {
    val s       = Store(isolated = true)
    val threads = Vector.fill(3)(newThread())
    threads.foreach(backlog(s, _, 3))
    assume(shortenSweepBudget(s.store), "the store's sweep has no budget to cut it short (shortenSweepBudget)")
    val policy = SweepPolicy(RetentionPolicy(maxCheckpoints = Some(1)), batchSize = 10)
    val first  = s.store.sweep(policy, None, SweepGuard.none).value
    // the first thread of a page is always finished; the budget then stops the page, its cursor that thread
    first.examined shouldBe 1
    first.next shouldBe defined
    val (pages, visited) = sweepAll(s.store, policy)
    pages.map(_.examined).sum shouldBe 3
    visited.flatten.distinct.sortBy(_.value) shouldBe threads.sortBy(_.value)
    threads.foreach(prunedToLatest(s, _, 3))
  }

  it should "delete a thread's whole history, and keep it across a close and reopen" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.chain(token, Vector("c1", "c2", "c3"))
    s.reopened()
    s.historyIds() shouldBe Vector("c3", "c2", "c1")
    s.store.checkpoint(s.thread, "c1").value.map(_.id) shouldBe Some("c1")
    s.store.deleteThread(s.thread, token, None).value shouldBe (())
    s.historyIds() shouldBe empty
    s.store.checkpoint(s.thread, "c1").value shouldBe None
    // a new thread of the same id may use the ids again
    val again = s.claim("again").value.token
    s.chain(again, Vector("c1"))
    s.historyIds() shouldBe Vector("c1")
  }

  // ---- child threads (design 4.41) ----

  private def originOf(parent: ThreadId, n: Int, depth: Int = 1): RunOrigin =
    RunOrigin(parent, IdempotencyKey(s"call-$n"), org.llm4s.agent.AgentId.unsafe("worker"), start.plusSeconds(n), depth)

  /** Commits a first checkpoint with `origin` on `child`, under a claim of its own, with one event, and releases it. */
  private def childCommitted(
    s: Store,
    child: ThreadId,
    origin: Option[RunOrigin],
    status: CheckpointStatus = CheckpointStatus.Completed,
    tenant: Option[String] = None,
    id: String = "c1"
  ): Unit =
    val claim  = s.claim("child", on = child, tenant = tenant).value
    val parent = s.latestId(child)
    s.commit(
      claim.token,
      Some(s.checkpoint(id, parent, on = child, status = status).withOrigin(origin).withTenantId(tenant)),
      events = Vector(s.event(id, Some(id))),
      on = child
    ).value
    s.store.release(child, claim.token).value

  /**
   * A format-7 checkpoint as the last format-7 build wrote it (`Checkpoint.toJson`, 7623bd442): no `origin` and no
   * `outcome` field.
   */
  private val formatSeven: String =
    """{"formatVersion":7,"id":"c7","parent":null,"threadId":"format-7","runId":"run","status":"Completed","createdAt":"2026-10-09T12:00:00Z","snapshot":{"graphId":"g","graphVersion":"v1","fingerprint":"f","superstep":0,"state":{},"frontier":[],"staticJoins":[],"dynamicJoins":[],"parked":[],"paused":false},"tenantId":"tenant-a","fencingToken":3}"""

  it should "read back a checkpoint's origin and outcome, on the latest, in the history and by id, across a reopen" in {
    val s = Store()
    // with the trace context of the call that started the child (design 4.58), which reads back as written
    val origin = originOf(s.thread, 1).withTrace(
      org.llm4s.trace.TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", sampled = false)
    )
    val child = ThreadId(s"${s.thread.value}/~task/worker/1")
    val token = s.claim("run", on = child).value.token
    s.commit(token, Some(s.checkpoint("c1", None, on = child).withOrigin(origin)), on = child).value
    s.commit(
      token,
      Some(
        s.checkpoint("c2", Some("c1"), on = child, status = CheckpointStatus.Completed)
          .withOrigin(origin)
          .withOutcome(RunOutcome.Blocked("LengthCheck"))
          .withTrace(origin.trace)
      ),
      on = child
    ).value
    s.reopened()
    val latest = s.store.latest(child).value.value.checkpoint
    latest.origin shouldBe Some(origin)
    latest.outcome shouldBe Some(RunOutcome.Blocked("LengthCheck"))
    // and the trace the work belongs to (design 4.58)
    latest.trace shouldBe origin.trace
    s.store.checkpoint(child, "c1").value.value.trace shouldBe None
    s.store.history(child, None, 10).value.map(c => (c.id, c.origin, c.outcome)) shouldBe Vector(
      ("c2", Some(origin), Some(RunOutcome.Blocked("LengthCheck"))),
      ("c1", Some(origin), None)
    )
    s.store.checkpoint(child, "c1").value.value.origin shouldBe Some(origin)
    // a later checkpoint without an outcome clears it, and keeps the origin it carries
    s.commit(token, Some(s.checkpoint("c3", Some("c2"), on = child).withOrigin(origin)), on = child).value
    s.store.latest(child).value.value.checkpoint.outcome shouldBe None
    s.store.checkpoint(child, "c2").value.value.outcome shouldBe Some(RunOutcome.Blocked("LengthCheck"))
    val invalid = RunOutcome.OutputInvalid(Vector("a", "b", "c", "d", "e", "f"))
    s.commit(
      token,
      Some(s.checkpoint("c4", Some("c3"), on = child, status = CheckpointStatus.Failed).withOutcome(invalid)),
      on = child
    ).value
    s.store.latest(child).value.value.checkpoint.outcome shouldBe Some(invalid)
  }

  it should "read back a background child's origin, on the latest and in its parent's children, across a reopen (#2452)" in {
    val s          = Store()
    val lead       = org.llm4s.agent.AgentId.unsafe("lead")
    val background = originOf(s.thread, 1).withBackground(lead)
    val child      = ThreadId(s"${s.thread.value}/~task/worker/1")
    val waited     = ThreadId(s"${s.thread.value}/~task/worker/2")
    childCommitted(s, child, Some(background), status = CheckpointStatus.Running)
    childCommitted(s, waited, Some(originOf(s.thread, 2)))
    s.reopened()
    s.store.latest(child).value.value.checkpoint.origin shouldBe Some(background)
    s.store.children(s.thread, None, 10).value.map(c => (c.threadId, c.origin.background)) shouldBe Vector(
      child  -> Some(lead),
      waited -> None
    )
  }

  it should "list a thread's children oldest first, paged, without a tenant, and never one deleted" in {
    val s        = Store()
    val children = (1 to 4).map(n => ThreadId(s"${s.thread.value}/~task/worker/$n")).toVector
    children.zipWithIndex.foreach { (child, i) =>
      childCommitted(
        s,
        child,
        Some(originOf(s.thread, i + 1)),
        status = if i == 1 then CheckpointStatus.Suspended else CheckpointStatus.Completed,
        tenant = Some("tenant-a")
      )
    }
    // another parent's child and a top-level thread are not listed
    childCommitted(s, ThreadId(s"${s.thread.value}-other/~task/worker/1"), Some(originOf(ThreadId("other"), 1)))
    childCommitted(s, ThreadId(s"${s.thread.value}-top"), None)

    val listed = s.store.children(s.thread, None, 10).value
    listed.map(_.threadId) shouldBe children
    listed.map(_.status)(1) shouldBe CheckpointStatus.Suspended
    listed.head.origin shouldBe originOf(s.thread, 1)
    listed.head.latest shouldBe "c1"
    listed.head.updatedAt shouldBe start
    s.store.children(s.thread, None, 0).value shouldBe empty

    val first = s.store.children(s.thread, None, 3).value
    first.map(_.threadId) shouldBe children.take(3)
    s.store.children(s.thread, first.lastOption.map(_.threadId), 3).value.map(_.threadId) shouldBe children.drop(3)
    s.store.children(s.thread, Some(ThreadId("stranger")), 3).refused shouldBe a[ValidationError]
    s.store.children(s.thread, Some(children(0)), 10).value.map(_.threadId) shouldBe children.drop(1)

    // a child keeps its place as it moves on
    childCommitted(s, children(0), Some(originOf(s.thread, 1)), tenant = Some("tenant-a"), id = "c2")
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe children

    // a deleted child is not listed, and keeps its place as a page boundary
    val claim = s.claim("deleter", on = children(1), tenant = Some("tenant-a")).value
    s.store.deleteThread(children(1), claim.token, None).value
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe children.patch(1, Nil, 1)
    s.store.children(s.thread, Some(children(1)), 10).value.map(_.threadId) shouldBe children.drop(2)

    s.reopened()
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe children.patch(1, Nil, 1)

    // a new thread under the deleted child's id is the newest child, not in the old one's place
    childCommitted(s, children(1), Some(originOf(s.thread, 2)), tenant = Some("tenant-a"), id = "c3")
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe children.patch(1, Nil, 1) :+ children(1)
    s.reopened()
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe children.patch(1, Nil, 1) :+ children(1)
  }

  it should "keep a child's place when a blocked first turn retracts every checkpoint it had" in {
    val s       = Store()
    val blocked = ThreadId(s"${s.thread.value}/~task/worker/1")
    val sibling = ThreadId(s"${s.thread.value}/~task/worker/2")
    childCommitted(s, blocked, Some(originOf(s.thread, 1)), status = CheckpointStatus.Running)
    childCommitted(s, sibling, Some(originOf(s.thread, 2)))
    // the blocked turn retracts back to the newest settled checkpoint, of which there is none: the history is
    // emptied before the terminal checkpoint is written, but the thread is the same one and keeps its place
    val claim = s.claim("child", on = blocked).value
    val terminal = s
      .checkpoint("c2", s.latestId(blocked), on = blocked, status = CheckpointStatus.Failed)
      .withOrigin(Some(originOf(s.thread, 1)))
    s.store.commit(blocked, Commit(claim.token, Some(terminal), retractTurn = true)).value
    s.store.release(blocked, claim.token).value
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe Vector(blocked, sibling)
    s.reopened()
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe Vector(blocked, sibling)
  }

  it should "stop listing a child whose latest checkpoint names no parent, or another" in {
    val s     = Store()
    val child = ThreadId(s"${s.thread.value}/~task/worker/1")
    childCommitted(s, child, Some(originOf(s.thread, 1)))
    s.store.children(s.thread, None, 10).value.map(_.threadId) shouldBe Vector(child)
    childCommitted(s, child, None, id = "c2")
    s.store.children(s.thread, None, 10).value shouldBe empty
    childCommitted(s, child, Some(originOf(ThreadId("elsewhere"), 1)), id = "c3")
    s.store.children(s.thread, None, 10).value shouldBe empty
    s.store.children(ThreadId("elsewhere"), None, 10).value.map(_.threadId) shouldBe Vector(child)
  }

  it should "give a thread's owner - its latest checkpoint's tenant and parent - as latest would, across a reopen (#2642)" in {
    val s     = Store()
    val top   = ThreadId(s"${s.thread.value}-top")
    val child = ThreadId(s"${s.thread.value}/~task/worker/1")
    def agrees(threadId: ThreadId): Assertion =
      s.store.owner(threadId).value shouldBe s.store.latest(threadId).value.map(l => ThreadOwner.of(l.checkpoint))
    // no checkpoint: an unknown thread, and a claimed one that has committed none
    s.store.owner(ThreadId(s"${s.thread.value}-unknown")).value shouldBe None
    val claimed = ThreadId(s"${s.thread.value}-claimed")
    s.claim("run", on = claimed, tenant = Some("tenant-a")).value
    s.store.owner(claimed).value shouldBe None

    childCommitted(s, top, None, tenant = Some("tenant-a"))
    childCommitted(s, child, Some(originOf(s.thread, 1)))
    s.store.owner(top).value shouldBe Some(ThreadOwner(Some("tenant-a"), None))
    s.store.owner(child).value shouldBe Some(ThreadOwner(None, Some(s.thread)))
    agrees(top)
    agrees(child)

    // it follows the latest checkpoint: another tenant, no parent, then another parent
    childCommitted(s, top, None, tenant = Some("tenant-b"), id = "c2")
    childCommitted(s, child, None, tenant = Some("tenant-a"), id = "c2")
    s.store.owner(top).value shouldBe Some(ThreadOwner(Some("tenant-b"), None))
    s.store.owner(child).value shouldBe Some(ThreadOwner(Some("tenant-a"), None))
    childCommitted(s, child, Some(originOf(ThreadId("elsewhere"), 1)), tenant = Some("tenant-a"), id = "c3")
    s.store.owner(child).value shouldBe Some(ThreadOwner(Some("tenant-a"), Some(ThreadId("elsewhere"))))
    s.reopened()
    agrees(top)
    agrees(child)

    // a deleted thread has none, nor does a new thread of the id before its first checkpoint
    val claim = s.claim("deleter", on = child, tenant = Some("tenant-a")).value
    s.store.deleteThread(child, claim.token, None).value
    s.store.owner(child).value shouldBe None
    s.reopened()
    s.store.owner(child).value shouldBe None
    childCommitted(s, child, Some(originOf(s.thread, 2)), tenant = Some("tenant-c"), id = "c4")
    s.store.owner(child).value shouldBe Some(ThreadOwner(Some("tenant-c"), Some(s.thread)))
  }

  it should "read a format-7 checkpoint as a top-level thread with no outcome, listed as nobody's child" in {
    val s       = Store()
    val written = Checkpoint.fromJson(ujson.read(formatSeven)).value
    written.formatVersion shouldBe Checkpoint.CurrentFormat
    written.origin shouldBe None
    written.outcome shouldBe None
    val token = s.claim("seed", tenant = Some("tenant-a")).value.token
    s.commit(token, Some(written.withThreadId(s.thread.value))).value
    s.reopened()
    val read = s.store.latest(s.thread).value.value.checkpoint
    read.origin shouldBe None
    read.outcome shouldBe None
    s.store.children(s.thread, None, 10).value shouldBe empty
  }

  // ---- the thread registry (design 4.52) ----

  /** A tenant of the case's own: the registry is tenant-scoped, so cases sharing one database never see each other's. */
  private def newTenant(): Option[TenantId] = Some(TenantId(s"tenant-${java.util.UUID.randomUUID()}"))

  /**
   * Commits a new latest checkpoint on `on` for `tenant` under a claim of its own, with `metadata` when given, and
   * releases the claim unless `hold`; the claim's token.
   */
  private def registered(
    s: Store,
    on: ThreadId,
    tenant: Option[TenantId],
    status: CheckpointStatus = CheckpointStatus.Completed,
    graph: String = "g",
    metadata: Option[ThreadMetadata] = None,
    origin: Option[RunOrigin] = None,
    deleting: Boolean = false,
    hold: Boolean = false
  ): FencingToken =
    val claim = s.claim("registrar", on = on, tenant = tenant.map(_.value)).value
    val base  = s.checkpoint(s"c-${java.util.UUID.randomUUID()}", s.latestId(on), Some(claim.token), on, status)
    val checkpoint = base
      .withSnapshot(base.snapshot.withGraphId(graph))
      .withTenantId(tenant.map(_.value))
      .withOrigin(origin)
      .withDeleting(deleting)
    s.store.commit(on, Commit(claim.token, Some(checkpoint)).withMetadata(metadata)).value
    if !hold then s.store.release(on, claim.token).value
    claim.token

  private def listed(s: Store, query: ThreadQuery): Vector[ThreadId] =
    s.store.threads(query).value.threads.map(_.threadId)

  private def summary(s: Store, tenant: Option[TenantId], on: ThreadId): Option[ThreadSummary] =
    s.store.threads(ThreadQuery(tenant, limit = ThreadQuery.MaxLimit)).value.threads.find(_.threadId == on)

  it should "keep a thread's metadata, replaced only by a fenced commit carrying it, across a reopen, until the thread is deleted" in {
    val s      = Store()
    val tenant = newTenant()
    val token  = registered(s, s.thread, tenant, metadata = Some(ThreadMetadata("team" -> "red")), hold = true)
    // a commit without metadata leaves it as it is
    s.commit(token, Some(s.checkpoint("c2", s.latestId(), Some(token)).withTenantId(tenant.map(_.value)))).value
    summary(s, tenant, s.thread).value.metadata shouldBe ThreadMetadata("team" -> "red")
    // a stale writer's is refused, changing nothing
    s.store
      .commit(s.thread, Commit(FencingToken(token.value + 1000)).withMetadata(ThreadMetadata("x" -> "y")))
      .refused shouldBe a[GraphError.StaleClaim]
    // one carrying metadata replaces it whole, without a checkpoint
    s.store.commit(s.thread, Commit(token).withMetadata(ThreadMetadata("tier" -> "1"))).value
    summary(s, tenant, s.thread).value.metadata shouldBe ThreadMetadata("tier" -> "1")
    s.store.release(s.thread, token).value
    s.reopened()
    val read = summary(s, tenant, s.thread).value
    read.metadata shouldBe ThreadMetadata("tier" -> "1")
    read.checkpointId shouldBe "c2"
    read.agent shouldBe "g"
    read.tenantId shouldBe tenant

    // a thread with metadata and no checkpoint keeps it, but is not listed until it has one
    val bare  = newThread()
    val claim = s.claim("bare", on = bare, tenant = tenant.map(_.value)).value
    s.store.commit(bare, Commit(claim.token).withMetadata(ThreadMetadata("team" -> "blue"))).value
    s.store.release(bare, claim.token).value
    summary(s, tenant, bare) shouldBe None
    registered(s, bare, tenant)
    summary(s, tenant, bare).value.metadata shouldBe ThreadMetadata("team" -> "blue")

    // deleted with the thread: a new thread of the id has none
    val deleter = s.claim("deleter", tenant = tenant.map(_.value)).value
    s.store.deleteThread(s.thread, deleter.token, None).value
    summary(s, tenant, s.thread) shouldBe None
    registered(s, s.thread, tenant)
    summary(s, tenant, s.thread).value.metadata shouldBe ThreadMetadata.empty
  }

  it should "list a tenant's root threads newest first by when the store last changed them, paged, and never another tenant's, a child or a deleted one" in {
    val s       = Store()
    val tenant  = newTenant()
    val threads = (1 to 4).map(_ => newThread()).toVector
    val stamped = threads.map { t =>
      s.advance(1.second)
      registered(s, t, tenant)
      s.clock.instant()
    }
    val all = ThreadQuery(tenant)
    listed(s, all) shouldBe threads.reverse
    // when the store committed, by its clock - never the producer's createdAt, which every checkpoint here shares
    if exactExpiry then s.store.threads(all).value.threads.map(_.updatedAt) shouldBe stamped.reverse
    // another tenant's thread, a thread of no tenant and a child are not the tenant's root threads
    val mark = ThreadMetadata("case" -> s.thread.value.takeRight(36))
    registered(s, newThread(), newTenant())
    val untenanted = newThread()
    registered(s, untenanted, None, metadata = Some(mark))
    registered(s, ThreadId(s"${threads(0).value}/~task/worker/1"), tenant, origin = Some(originOf(threads(0), 1)))
    listed(s, all) shouldBe threads.reverse
    listed(s, ThreadQuery(None, metadata = mark)) shouldBe Vector(untenanted)

    // paged by position: each page starts after the last one's end, and the last page names no next one
    val first = s.store.threads(all.withLimit(3)).value
    first.threads.map(_.threadId) shouldBe threads.reverse.take(3)
    first.next shouldBe Some(first.threads.last.cursor)
    val second = s.store.threads(all.withLimit(3).withAfter(first.next)).value
    second.threads.map(_.threadId) shouldBe Vector(threads(0))
    second.next shouldBe None
    s.store.threads(all.withLimit(4)).value.next shouldBe None

    // a thread changed moves to the front; a deleted one is gone
    s.advance(1.second)
    registered(s, threads(1), tenant)
    listed(s, all) shouldBe Vector(threads(1), threads(3), threads(2), threads(0))
    val cursorAtDeleted = summary(s, tenant, threads(2)).value.cursor
    val deleter         = s.claim("deleter", on = threads(2), tenant = tenant.map(_.value)).value
    s.store.deleteThread(threads(2), deleter.token, None).value
    listed(s, all) shouldBe Vector(threads(1), threads(3), threads(0))
    // a cursor at a deleted thread still names a position
    listed(s, all.withAfter(cursorAtDeleted)) shouldBe Vector(threads(0))
  }

  it should "judge each thread's status by its latest checkpoint and a live claim, by the store's clock, and filter by it" in {
    val s         = Store()
    val tenant    = newTenant()
    val completed = newThread()
    val suspended = newThread()
    val failed    = newThread()
    val idle      = newThread()
    val running   = newThread()
    val reclaimed = newThread()
    val deleting  = newThread()
    registered(s, completed, tenant)
    registered(s, suspended, tenant, CheckpointStatus.Suspended)
    registered(s, failed, tenant, CheckpointStatus.Failed)
    registered(s, idle, tenant, CheckpointStatus.Running)
    registered(s, running, tenant, CheckpointStatus.Running, hold = true)
    registered(s, reclaimed, tenant)
    s.claim("again", on = reclaimed, tenant = tenant.map(_.value)).value
    registered(s, deleting, tenant, CheckpointStatus.Running, deleting = true, hold = true)
    def statuses: Map[ThreadId, ThreadStatus] =
      s.store.threads(ThreadQuery(tenant)).value.threads.map(t => t.threadId -> t.status).toMap
    statuses shouldBe Map(
      completed -> ThreadStatus.Completed,
      suspended -> ThreadStatus.Suspended,
      failed    -> ThreadStatus.Failed,
      idle      -> ThreadStatus.Idle,
      running   -> ThreadStatus.Running,
      reclaimed -> ThreadStatus.Running,
      deleting  -> ThreadStatus.Deleted
    )
    ThreadStatus.values.foreach { status =>
      listed(s, ThreadQuery(tenant, status = Some(status))).toSet shouldBe
        statuses.collect { case (t, `status`) => t }.toSet
    }
    // once their claims expire, by the store's clock, the held threads are at rest again
    s.advance(ttl + 1.second)
    statuses(running) shouldBe ThreadStatus.Idle
    statuses(reclaimed) shouldBe ThreadStatus.Completed
    statuses(deleting) shouldBe ThreadStatus.Deleted
    listed(s, ThreadQuery(tenant, status = Some(ThreadStatus.Running))) shouldBe empty
    listed(s, ThreadQuery(tenant, status = Some(ThreadStatus.Idle))).toSet shouldBe Set(idle, running)
  }

  it should "filter by agent, by every metadata entry given, and by when the store last changed the thread" in {
    val s      = Store()
    val tenant = newTenant()
    val a      = newThread()
    val b      = newThread()
    val c      = newThread()
    registered(s, a, tenant, graph = "x", metadata = Some(ThreadMetadata("team" -> "red", "tier" -> "1")))
    s.advance(1.second)
    registered(s, b, tenant, graph = "y", metadata = Some(ThreadMetadata("team" -> "red")))
    s.advance(1.second)
    registered(s, c, tenant, graph = "x", metadata = Some(ThreadMetadata("team" -> "blue")))
    val all = ThreadQuery(tenant)
    listed(s, all.withAgent("x")) shouldBe Vector(c, a)
    listed(s, all.withMetadata(ThreadMetadata("team" -> "red"))) shouldBe Vector(b, a)
    listed(s, all.withMetadata(ThreadMetadata("team" -> "red", "tier" -> "1"))) shouldBe Vector(a)
    listed(s, all.withMetadata(ThreadMetadata("team" -> "red", "tier" -> "2"))) shouldBe empty
    listed(s, all.withAgent("x").withMetadata(ThreadMetadata("team" -> "red"))) shouldBe Vector(a)
    listed(s, all.withAgent("z")) shouldBe empty
    val since = summary(s, tenant, b).value.updatedAt
    listed(s, all.withUpdatedSince(since)) shouldBe Vector(c, b)
    // filters and paging together
    val page = s.store.threads(all.withAgent("x").withLimit(1)).value
    page.threads.map(_.threadId) shouldBe Vector(c)
    listed(s, all.withAgent("x").withLimit(1).withAfter(page.next)) shouldBe Vector(a)
  }

  // #3260: an operator finds a tenant's old threads without paging the whole registry newest first
  it should "filter by when the store last changed a thread before an instant, and list oldest first, paged" in {
    val s      = Store()
    val tenant = newTenant()
    val a      = newThread()
    val b      = newThread()
    val c      = newThread()
    registered(s, a, tenant)
    s.advance(1.second)
    registered(s, b, tenant)
    s.advance(1.second)
    registered(s, c, tenant)
    val all    = ThreadQuery(tenant)
    val before = summary(s, tenant, c).value.updatedAt
    listed(s, all.withUpdatedBefore(before)) shouldBe Vector(b, a)
    listed(s, all.withOldestFirst(true)) shouldBe Vector(a, b, c)
    listed(s, all.withOldestFirst(true).withUpdatedBefore(before)) shouldBe Vector(a, b)
    val page = s.store.threads(all.withOldestFirst(true).withLimit(1)).value
    page.threads.map(_.threadId) shouldBe Vector(a)
    listed(s, all.withOldestFirst(true).withLimit(2).withAfter(page.next)) shouldBe Vector(b, c)
  }

  // #3264: the stores agree on ties and on extreme bounds
  it should "break a tie on updatedAt by thread id in code-point order, and accept any instant as a bound" in {
    val s      = Store()
    val tenant = newTenant()
    val bmp    = ThreadId(s"tie-${java.util.UUID.randomUUID()}-\uE000")
    val astral = ThreadId(bmp.value.dropRight(1) + "\uD83D\uDE00")
    // registered at the same instant: the store's clock does not move between them
    registered(s, bmp, tenant)
    registered(s, astral, tenant)
    val all = ThreadQuery(tenant)
    if summary(s, tenant, bmp).value.updatedAt == summary(s, tenant, astral).value.updatedAt then
      // newest first, ties by id descending: U+1F600 after U+E000 by code point (before it by UTF-16 unit)
      listed(s, all) shouldBe Vector(astral, bmp)
    listed(s, all.withUpdatedSince(java.time.Instant.MIN)).toSet shouldBe Set(bmp, astral)
    listed(s, all.withUpdatedSince(java.time.Instant.MAX)) shouldBe empty
    listed(s, all.withUpdatedBefore(java.time.Instant.MAX)).toSet shouldBe Set(bmp, astral)
    listed(s, all.withUpdatedBefore(java.time.Instant.MIN)) shouldBe empty
  }

  it should "list a tenant's incomplete root threads that no live claim holds, oldest first, an expired claim's included, paged" in {
    val s        = Store()
    val tenant   = newTenant()
    val crashed  = newThread()
    val held     = newThread()
    val stopped  = newThread()
    val complete = newThread()
    registered(s, crashed, tenant, CheckpointStatus.Running)
    s.advance(1.second)
    registered(s, held, tenant, CheckpointStatus.Running, hold = true)
    s.advance(1.second)
    registered(s, stopped, tenant, CheckpointStatus.Running)
    registered(s, complete, tenant)
    val child = ThreadId(s"${crashed.value}/~task/worker/1")
    registered(s, child, tenant, CheckpointStatus.Running, origin = Some(originOf(crashed, 1)))
    registered(s, newThread(), newTenant(), CheckpointStatus.Running)
    registered(s, newThread(), tenant, CheckpointStatus.Running, deleting = true)
    def incomplete(after: Option[ThreadCursor] = None, limit: Int = 10): ThreadPage =
      s.store.incompleteThreads(tenant, after, limit).value
    incomplete().threads.map(_.threadId) shouldBe Vector(crashed, stopped)
    incomplete().threads.map(_.status).distinct shouldBe Vector(ThreadStatus.Idle)
    // a claim that expired without a release holds nothing
    s.advance(ttl + 1.second)
    incomplete().threads.map(_.threadId) shouldBe Vector(crashed, held, stopped)
    val first = incomplete(limit = 2)
    first.threads.map(_.threadId) shouldBe Vector(crashed, held)
    first.next shouldBe Some(first.threads.last.cursor)
    incomplete(first.next, 2) shouldBe ThreadPage(Vector(summary(s, tenant, stopped).value), None)
    // a thread a run claims again is held again
    s.claim("recovering", on = crashed, tenant = tenant.map(_.value)).value
    incomplete().threads.map(_.threadId) shouldBe Vector(held, stopped)
    // the page is bounded
    s.store.incompleteThreads(tenant, None, 0).refused shouldBe a[ValidationError]
    s.store.incompleteThreads(tenant, None, ThreadQuery.MaxLimit + 1).refused shouldBe a[ValidationError]
  }

  // ---- the run-id lookup (design 4.55) ----

  it should "answer latestOfRuns with the newest checkpoint any of the runs committed, by place in the history" in {
    val s     = Store()
    val token = s.claim("h").value.token
    // createdAt runs backwards, so only the place in the history can say which is newest
    Vector("a1" -> "run-a", "b1" -> "run-b", "a2" -> "run-a", "c1" -> "run-c").zipWithIndex
      .foldLeft(Option.empty[String]) { case (parent, ((id, run), i)) =>
        val checkpoint = s.checkpoint(id, parent, Some(token), createdAt = start.minusSeconds(i.toLong)).withRunId(run)
        s.commit(token, Some(checkpoint)).value
        Some(id)
      }
    def lookup(runs: String*) = s.store.latestOfRuns(s.thread, runs.map(RunId(_)).toSet).value.map(_.id)
    lookup("run-a") shouldBe Some("a2")
    lookup("run-a", "run-b") shouldBe Some("a2")
    lookup("run-b") shouldBe Some("b1")
    lookup("run-b", "run-c") shouldBe Some("c1")
    lookup("run-x") shouldBe None
    lookup() shouldBe None
    s.store.latestOfRuns(newThread(), Set(RunId("run-a"))).value shouldBe None
    s.store.latestOfRuns(s.thread, Set(RunId("run-a"))).value.map(_.runId) shouldBe Some("run-a")
    s.reopened()
    lookup("run-b") shouldBe Some("b1")
  }

  it should "lose a run's checkpoints from latestOfRuns once prune or deleteThread removes them" in {
    val s     = Store()
    val token = s.claim("h").value.token
    s.commit(token, Some(s.checkpoint("old", None, Some(token)).withRunId("run-old"))).value
    s.commit(token, Some(s.checkpoint("new", Some("old"), Some(token)).withRunId("run-new"))).value
    s.store.prune(s.thread, RetentionPolicy(maxCheckpoints = Some(1))).value
    s.store.latestOfRuns(s.thread, Set(RunId("run-old"))).value shouldBe None
    s.store.latestOfRuns(s.thread, Set(RunId("run-new"))).value.map(_.id) shouldBe Some("new")
    s.store.deleteThread(s.thread, token, None).value
    s.store.latestOfRuns(s.thread, Set(RunId("run-new"))).value shouldBe None
  }

  // ---- effect records (design §4.24) ----

  /**
   * An effect record of the task `taskId` of lineage `lineage` under `key`, as a store reads it back; completed
   * with `outcome` when one is given.
   */
  private def effectRecord(
    key: String,
    taskId: String,
    lineage: String,
    outcome: Option[ujson.Value] = None
  ): EffectRecord =
    val json = ujson.Obj(
      "format"    -> EffectRecord.CurrentFormat,
      "key"       -> key,
      "operation" -> "contract.op",
      "scope"     -> "contract-scope",
      "taskId"    -> taskId,
      "lineage"   -> lineage,
      "intent"    -> ujson.Obj("support" -> "unverifiable")
    )
    outcome.foreach(value => json("outcome") = ujson.Obj("value" -> value))
    EffectRecord.fromJson(json).value

  private def keyOf(record: EffectRecord): EffectKey = record.key

  /**
   * A checkpoint at `superstep` whose frontier holds the tasks `frontier` and whose parked continuations stand in
   * for the tasks `parked`, each an id and its lineage.
   */
  private def liveCheckpoint(
    s: Store,
    id: String,
    parent: Option[String],
    superstep: Int,
    frontier: Seq[(String, String)] = Seq.empty,
    parked: Seq[(String, String)] = Seq.empty,
    token: Option[FencingToken] = None
  ): Checkpoint =
    val task = (id: String, lineage: String) =>
      GraphSnapshot.PendingTask(id, "n", VersionedJson(1, ujson.Null), None, None, None, None, lineage = lineage)
    val park = (origin: String, lineage: String) =>
      GraphSnapshot.ParkedContinuation(
        s"i-$origin",
        "n",
        VersionedJson(1, ujson.Null),
        origin,
        "n",
        None,
        None,
        originLineage = lineage
      )
    s.checkpoint(id, parent, token)
      .withSnapshot(
        GraphSnapshot(
          "g",
          "v1",
          "f",
          superstep,
          Map.empty,
          frontier.map(task.tupled).toVector,
          Vector.empty,
          Vector.empty,
          parked.map(park.tupled).toVector,
          false
        )
      )

  private def effects(s: Store, records: EffectRecord*): Vector[Option[EffectRecord]] =
    records.toVector.map(r => s.store.effect(s.thread, keyOf(r)).value)

  it should "keep a commit's effect records, upserted by key and readable by key, and refuse a stale writer's" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "a")))).value
    val begun = effectRecord("k1", "0.0", "a")
    s.store.commit(s.thread, Commit(token, effects = Vector(begun))).value shouldBe empty
    same(effects(s, begun), Vector(Some(begun)))
    val done = effectRecord("k1", "0.0", "a", Some(ujson.Num(7)))
    s.store.commit(s.thread, Commit(token, effects = Vector(done))).value
    same(effects(s, begun), Vector(Some(done)))
    s.store.effect(s.thread, keyOf(effectRecord("other", "0.0", "a"))).value shouldBe None
    s.store.effect(newThread(), keyOf(begun)).value shouldBe None

    // fenced like any commit: nothing of a stale writer's lands
    s.advance(ttl * 2)
    s.claim("taker").value
    s.store.commit(s.thread, Commit(token, effects = Vector(effectRecord("k2", "0.0", "a")))).refused shouldBe
      a[GraphError.StaleClaim]
    s.store.effect(s.thread, keyOf(effectRecord("k2", "0.0", "a"))).value shouldBe None
    same(effects(s, begun), Vector(Some(done)))
  }

  it should "release, at a commit with a checkpoint, the records of finished tasks only, judged before its own" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "a", "0.1" -> "b")))).value
    val finished = effectRecord("finished", "0.0", "a")
    val parked   = effectRecord("parked", "0.1", "b")
    val ahead    = effectRecord("ahead", "2.0", "c")
    s.store.commit(s.thread, Commit(token, effects = Vector(finished, parked, ahead))).value
    // a commit with no checkpoint releases nothing
    s.commit(token, writes = Vector(s.write("c1", "0.0"))).value
    same(effects(s, finished, parked, ahead), Vector(Some(finished), Some(parked), Some(ahead)))

    // superstep 1: 0.0 finished; 0.1 parked, so it is live; 2.0 runs ahead of this commit (Async) and is kept
    val next = effectRecord("next", "1.0", "d")
    s.store
      .commit(
        s.thread,
        Commit(
          token,
          Some(liveCheckpoint(s, "c2", Some("c1"), 1, Seq("1.0" -> "d"), parked = Seq("0.1" -> "b"))),
          effects = Vector(next)
        )
      )
      .value
    same(effects(s, finished, parked, ahead, next), Vector(None, Some(parked), Some(ahead), Some(next)))

    // superstep 3: everything before it has finished
    s.commit(token, Some(liveCheckpoint(s, "c3", Some("c2"), 3))).value
    same(effects(s, parked, ahead, next), Vector(None, None, None))
  }

  it should "keep, through a takeover, the records of work after the last durable checkpoint, until it is planned" in {
    // the first run went on past its last durable checkpoint (Async or OnExit) and was taken over: its task 5.0
    // recorded an intent and may still be running. The second run plans that work again; from the same results
    // it is the same task, and the record must answer for it
    val s     = Store()
    val first = s.claim("first").value.token
    s.commit(first, Some(liveCheckpoint(s, "c1", None, 4, Seq("4.0" -> "a")))).value
    val recovered = effectRecord("recovered", "4.0", "a")
    val same5     = effectRecord("same", "5.0", "b")
    val other5    = effectRecord("other", "5.1", "c")
    s.store.commit(s.thread, Commit(first, effects = Vector(recovered, same5, other5))).value
    s.advance(ttl * 2)
    val second = s.claim("second").value.token
    s.commit(second, Some(liveCheckpoint(s, "c2", Some("c1"), 4, Seq("4.0" -> "a")))).value
    same(effects(s, recovered, same5, other5), Vector(Some(recovered), Some(same5), Some(other5)))
    // the first run's late writes are refused: nothing of it lands after the takeover
    s.store.commit(s.thread, Commit(first, effects = Vector(same5))).refused shouldBe a[GraphError.StaleClaim]
    // the second run's plan is durable: 5.0 is the same task, 5.1 was planned as other work, which the record
    // can never answer for, since the superstep that scheduled 5.1 never runs again
    s.commit(second, Some(liveCheckpoint(s, "c3", Some("c2"), 5, Seq("5.0" -> "b", "5.1" -> "z")))).value
    same(effects(s, recovered, same5, other5), Vector(None, Some(same5), None))
  }

  it should "release at a takeover's settled checkpoint the records a stale claimant made at later supersteps" in {
    // the first run went past its last durable checkpoint to superstep 7 (Async or OnExit) and was taken over;
    // the second run took a shorter path and settled at superstep 5. A settled thread is never recovered or
    // resumed, so no task can look up those records again, whatever superstep scheduled them
    for status <- Seq(CheckpointStatus.Completed, CheckpointStatus.Failed) do
      val s     = Store()
      val first = s.claim("first").value.token
      s.commit(first, Some(liveCheckpoint(s, "c1", None, 4, Seq("4.0" -> "a")))).value
      val ahead = Seq(
        effectRecord("five", "5.0", "b"),
        effectRecord("six", "6.0", "c", Some(ujson.Str("out"))),
        effectRecord("seven", "7.0", "d")
      )
      s.store.commit(s.thread, Commit(first, effects = ahead.toVector)).value
      s.advance(ttl * 2)
      val second = s.claim("second").value.token
      s.commit(second, Some(liveCheckpoint(s, "c2", Some("c1"), 4, Seq("4.0" -> "a")))).value
      same(effects(s, ahead*), ahead.toVector.map(Some(_)))
      s.commit(second, Some(liveCheckpoint(s, "c3", Some("c2"), 5).withStatus(status))).value
      withClue(s"at a $status checkpoint: ")(same(effects(s, ahead*), Vector(None, None, None)))
  }

  it should "release at a run's single exit commit what its tasks recorded, keeping a parked one's (OnExit)" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "a")))).value
    val zero  = effectRecord("zero", "0.0", "a")
    val one   = effectRecord("one", "1.0", "b")
    val asked = effectRecord("asked", "2.0", "c")
    s.store.commit(s.thread, Commit(token, effects = Vector(zero, one, asked))).value
    // the run's intermediate checkpoints were never written: its exit commit suspends at superstep 3
    val exit = liveCheckpoint(s, "c4", Some("c1"), 3, parked = Seq("2.0" -> "c"))
      .withStatus(CheckpointStatus.Suspended)
    s.commit(token, Some(exit)).value
    same(effects(s, zero, one, asked), Vector(None, None, Some(asked)))
  }

  it should "keep effect records through prune, whatever the policy, and across a close and reopen" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "a")))).value
    val record = effectRecord("k", "0.0", "a", Some(ujson.Str("out")))
    s.store.commit(s.thread, Commit(token, effects = Vector(record))).value
    s.advance(400.days)
    s.store.prune(s.thread, RetentionPolicy().withMaxAge(1.second).withMaxCheckpoints(1).withMaxEvents(0)).value
    same(effects(s, record), Vector(Some(record)))
    s.reopened()
    same(effects(s, record), Vector(Some(record)))
    same(s.other().effect(s.thread, keyOf(record)).value, Some(record))
  }

  it should "release every record at a settled checkpoint, the record of a task it lists as parked included" in {
    // a Block closes the run Failed while a sibling of its superstep parked: nothing can run that sibling again
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "a", "0.1" -> "b")))).value
    val parked = effectRecord("parked", "0.1", "b")
    s.store.commit(s.thread, Commit(token, effects = Vector(parked))).value
    val closing =
      liveCheckpoint(s, "c2", Some("c1"), 1, parked = Seq("0.1" -> "b")).withStatus(CheckpointStatus.Failed)
    s.store.commit(s.thread, Commit(token, Some(closing), retractTurn = true)).value
    same(effects(s, parked), Vector(None))
  }

  it should "keep an effect record of a thread that has nothing else, until a later claim's commit releases it" in {
    // an effect-only commit on a fresh claim, then the claim released: the thread holds only the record
    val s      = Store()
    val first  = s.claim("first").value.token
    val record = effectRecord("orphan", "0.0", "a")
    s.store.commit(s.thread, Commit(first, effects = Vector(record))).value
    s.store.release(s.thread, first).value
    same(effects(s, record), Vector(Some(record)))
    s.reopened()
    same(effects(s, record), Vector(Some(record)))
    // the next claim's first checkpoint schedules 0.0 as a task of its own lineage: the record answers for none
    val next = s.claim("next").value.token
    s.commit(next, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "b")))).value
    same(effects(s, record), Vector(None))
  }

  it should "remove a thread's effect records with the thread, so a new thread of its id has none" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "a"))), events = Vector(s.event("e"))).value
    val record = effectRecord("k", "0.0", "a")
    s.store.commit(s.thread, Commit(token, effects = Vector(record))).value
    s.store.deleteThread(s.thread, token, None).value
    s.store.effect(s.thread, keyOf(record)).value shouldBe None
    // and a thread that numbered no event, which leaves no tombstone
    val bare      = newThread()
    val bareToken = s.claim("bare", bare).value.token
    s.commit(bareToken, Some(liveCheckpoint(s, "c1", None, 0, Seq("0.0" -> "a"))), on = bare).value
    s.store.commit(bare, Commit(bareToken, effects = Vector(record))).value
    s.store.deleteThread(bare, bareToken, None).value
    s.store.effect(bare, keyOf(record)).value shouldBe None
  }

  // ---- the store SPI (#3324): deleteIdle and pruneKeeping ----

  it should "keep the newest checkpoint of each run pruneKeeping is told to keep (#3324)" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.commit(token, Some(s.checkpoint("a1", None, runId = "a")), events = Vector(s.event("a1", Some("a1")))).value
    s.commit(token, Some(s.checkpoint("b1", Some("a1"), runId = "b")), events = Vector(s.event("b1", Some("b1")))).value
    s.commit(token, Some(s.checkpoint("b2", Some("b1"), runId = "b")), events = Vector(s.event("b2", Some("b2")))).value
    s.store.pruneKeeping(s.thread, RetentionPolicy(maxCheckpoints = Some(1)), Set(RunId("a")), token).value shouldBe (
      ()
    )
    val kept = s.historyIds()
    if kept.size == 3 then cancel("the store keeps Checkpointer's default pruneKeeping, which prunes nothing")
    kept shouldBe Vector("b2", "a1")
    s.store.pruneKeeping(s.thread, RetentionPolicy(maxCheckpoints = Some(1)), Set.empty, token).value shouldBe (())
    s.historyIds() shouldBe Vector("b2")
  }

  it should "prune nothing for a pruneKeeping fenced by a claim that is no longer the thread's (#3322)" in {
    val s     = Store()
    val stale = s.claim("run").value.token
    s.chain(stale, Vector("c1", "c2", "c3"))
    s.store.release(s.thread, stale).value
    val current = s.claim("other").value.token
    current should not be stale
    val before = s.historyIds()
    s.store.pruneKeeping(s.thread, RetentionPolicy(maxCheckpoints = Some(1)), Set.empty, stale) match
      case Right(()) if s.historyIds() == before =>
        cancel("the store keeps Checkpointer's default pruneKeeping, which prunes nothing")
      case other => other.left.value shouldBe a[GraphError.StaleClaim]
    s.historyIds() shouldBe before
  }

  it should "delete an idle thread no open queue entry names with deleteIdle, fenced by its token (#3324)" in {
    val s     = Store()
    val token = s.claim("run").value.token
    s.chain(token, Vector("c1"))
    s.store.deleteIdle(s.thread, token).value match
      case false => cancel("the store keeps Checkpointer's default deleteIdle, which deletes nothing")
      case true  => s.store.latest(s.thread).value shouldBe None
  }

  // ---- rewriting in place, for a key rotation's rewrap (#3242) ----

  /**
   * A thread of `s` with a history of two checkpoints, a pending write on the latest, two events and an effect. A
   * store that keeps `Checkpointer`'s refusing defaults for a rewrap's members - one outside llm4s cannot override
   * them - cancels the case: it cannot be rewrapped, which a key scan reports, and is otherwise unaffected.
   */
  private def rewritable(s: Store): (FencingToken, EffectRecord) =
    s.store.effectRecords(newThread()) match
      case Left(refusal) if Checkpointer.isUnsupported(refusal) =>
        cancel(s"the store does not rewrite: ${refusal.message}")
      case _ => ()
    val token = s.claim("run").value.token
    val valued = (id: String, parent: Option[String], v: String) =>
      val c = liveCheckpoint(s, id, parent, 0, Seq("0.0" -> "a"))
      c.withSnapshot(c.snapshot.withState(Map("k" -> VersionedJson(1, ujson.Str(v)))))
    s.commit(token, Some(valued("c1", None, "one")), events = Vector(s.event("e1", Some("c1")))).value
    s.commit(
      token,
      Some(valued("c2", Some("c1"), "two")),
      Vector(
        s.write("c2", "0.0").withOperations(Vector(EncodedOperation.Update("k", VersionedJson(1, ujson.Str("w")))))
      ),
      Vector(s.event("e2", Some("c2")))
    ).value
    val record = effectRecord("rk", "0.0", "a", Some(ujson.Str("out")))
    s.store.commit(s.thread, Commit(token, effects = Vector(record))).value
    (token, record)

  it should "list a thread's effect records, and rewrite its rows in place, keeping every id, number and place" in {
    val s               = Store()
    val (token, record) = rewritable(s)
    same(s.store.effectRecords(s.thread).value, Vector(record))
    s.store.effectRecords(newThread()).value shouldBe empty

    val history = s.store.history(s.thread, None, 10).value
    val latest  = s.store.latest(s.thread).value.value
    val events  = s.store.eventsAfter(s.thread, 0L, 10).value
    val owner   = s.store.owner(s.thread).value
    def restated(c: Checkpoint) =
      c.withSnapshot(c.snapshot.withState(Map("k" -> VersionedJson(1, ujson.Str(s"new ${c.id}")))))
    val write =
      latest.pendingWrites.head.withOperations(Vector(EncodedOperation.Update("k", VersionedJson(1, ujson.Str("w2")))))
    val outcome = effectRecord("rk", "0.0", "a", Some(ujson.Str("out2")))
    val renamed = events.map(e => e.withEvent(RunEvent.Custom("renamed", 1, ujson.Obj("n" -> e.seq.toInt))))
    s.store
      .rewrite(s.thread, token, StoredRewrite(history.map(restated), Some(Vector(write)), Vector(outcome), renamed))
      .value

    def check(store: Checkpointer) =
      same(store.history(s.thread, None, 10).value, history.map(restated))
      same(store.latest(s.thread).value.value, StoredCheckpoint(restated(latest.checkpoint), Vector(write)))
      same(store.checkpoint(s.thread, "c1").value.value, restated(history.last))
      same(store.eventsAfter(s.thread, 0L, 10).value.take(renamed.size), renamed)
      same(store.effect(s.thread, keyOf(record)).value, Some(outcome))
      same(store.owner(s.thread).value, owner)
      same(store.latestOfRuns(s.thread, Set(RunId("run"))).value, Some(restated(latest.checkpoint)))
    check(s.store)
    // the claim is the rewriter's still
    s.commit(token, events = Vector(s.event("after"))).value.map(_.seq) shouldBe Vector(events.last.seq + 1)
    if durable then check(s.reopened())
  }

  it should "refuse a rewrite without the thread's current claim, or with pending writes that are not those stored, changing nothing" in {
    val s               = Store()
    val (token, record) = rewritable(s)
    val latest          = s.store.latest(s.thread).value.value
    val changed         = StoredRewrite(effects = Vector(effectRecord("rk", "0.0", "a", Some(ujson.Str("x")))))
    s.store.release(s.thread, token).value
    s.store.rewrite(s.thread, token, changed).left.value shouldBe a[GraphError.StaleClaim]
    val next = s.claim("next").value.token
    s.store.rewrite(s.thread, token, changed).left.value shouldBe a[GraphError.StaleClaim]
    val foreign = latest.pendingWrites.map(_.withTaskId("9.9"))
    s.store
      .rewrite(s.thread, next, changed.withPendingWrites(foreign))
      .left
      .value shouldBe a[GraphError.InvalidCommit]
    s.store
      .rewrite(s.thread, next, StoredRewrite(pendingWrites = Some(Vector.empty)))
      .left
      .value shouldBe a[GraphError.InvalidCommit]
    same(s.store.effect(s.thread, keyOf(record)).value, Some(record))
    same(s.store.latest(s.thread).value.value, latest)
  }

  it should "skip, in a rewrite, a checkpoint pruned and an event compacted since they were read" in {
    val s          = Store()
    val (token, _) = rewritable(s)
    val history    = s.store.history(s.thread, None, 10).value
    val events     = s.store.eventsAfter(s.thread, 0L, 10).value
    s.store.prune(s.thread, RetentionPolicy(maxCheckpoints = Some(1))).value
    s.store.compactEvents(s.thread, events.last.seq).value
    val restated = history.map(c => c.withSnapshot(c.snapshot.withState(Map.empty)))
    val renamed  = events.map(_.withEvent(RunEvent.Custom("renamed", 1, ujson.Null)))
    s.store.rewrite(s.thread, token, StoredRewrite(restated, events = renamed)).value
    same(s.store.history(s.thread, None, 10).value, restated.take(1))
    s.store.checkpoint(s.thread, "c1").value shouldBe None
    same(s.store.eventsAfter(s.thread, events.last.seq - 1, 10).value, renamed.takeRight(1))
  }

  // ---- two runtimes over one store ----

  /**
   * A graph that fans its items out to one worker task each, behind a dynamic join, and collects
   * their results. A worker counts its calls, and the first call for an item with a gate waits for
   * the gate to open; later calls do not.
   */
  final private class Workers:
    val calls   = new ConcurrentHashMap[String, AtomicInteger]()
    val entered = new ConcurrentHashMap[String, CountDownLatch]()
    val gates   = new ConcurrentHashMap[String, CountDownLatch]()
    val results = StateKey.appending[String]("results")

    def gate(item: String): CountDownLatch =
      val latch = new CountDownLatch(1)
      gates.put(item, latch)
      entered.put(item, new CountDownLatch(1))
      latch

    def callsOf(item: String): Int = Option(calls.get(item)).fold(0)(_.get)

    def awaitEntered(item: String): Assertion =
      entered.get(item).await(contractWait.toMillis, TimeUnit.MILLISECONDS) shouldBe true

    val graph: CompiledGraph[Vector[String], Vector[String]] =
      val b = GraphBuilder("contract-workers", "v1")
      val worker = b.node[String]("worker", writes = Set(results)) { (item, _, _) =>
        calls.computeIfAbsent(item, _ => new AtomicInteger()).incrementAndGet()
        // the gate is taken before the call is announced, so a later call - another runtime's recovery, which a case
        // starts once it has seen this one enter - never finds it still there and waits on it in this call's place
        val gate = Option(gates.remove(item))
        Option(entered.get(item)).foreach(_.countDown())
        gate.foreach(_.await(contractWait.toMillis, TimeUnit.MILLISECONDS))
        NodeResult.Continue(Command.empty.update(results, item.toUpperCase))
      }
      val collect = b.node[Unit]("collect")((_, _, _) => NodeResult.Continue(Command.empty))
      val join    = b.dynamicJoin("workers", collect)
      val plan = b.node[Vector[String]]("plan") { (items, _, _) =>
        NodeResult.Continue(Command.empty.fanOut(join, worker, items))
      }
      b.compile(plan)(_.get(results)).value

  /** A run's result, waiting at most [[contractWait]], so a hung run fails the case. */
  private def outcome[O](handle: RunHandle[O]): Result[RunResult[O]] =
    val done = new LinkedBlockingQueue[Result[RunResult[O]]]()
    Thread.ofVirtual().start(() => done.put(handle.await())): Unit
    Option(done.poll(contractWait.toMillis, TimeUnit.MILLISECONDS))
      .getOrElse(fail(s"run did not end within $contractWait"))

  private def completed[O](handle: RunHandle[O]): O =
    outcome(handle).value match
      case RunResult.Completed(_, output, _) => output
      case other                             => fail(s"run did not complete: $other")

  /** Polls `condition` until it holds or [[contractWait]] passes. */
  private def eventually(condition: => Boolean): Assertion =
    val deadline = System.nanoTime() + contractWait.toNanos
    while !condition && System.nanoTime() < deadline do Thread.sleep(5)
    condition shouldBe true

  /** A run that renews its claim far less often than any case lasts, so the case decides when it lapses. */
  private val neverRenewed = ClaimPolicy(ttl = 2.hours, renewEvery = 1.hour)

  private def config(run: String) = RunConfig().withRunId(RunId(run))

  it should "refuse a second runtime a thread whose run is live in the first, naming the holder" in {
    val s       = Store()
    val w       = Workers()
    val first   = GraphRuntime(s.store, claims = neverRenewed)
    val second  = GraphRuntime(s.store, claims = neverRenewed)
    val gate    = w.gate("a")
    val running = first.start(s.thread, w.graph, Vector("a"), config("first")).value
    w.awaitEntered("a")
    val latest = s.latestId()
    val seqs   = s.seqs()

    second.recover(s.thread, w.graph, config("second")).refused shouldBe
      GraphError.ThreadBusy(s.thread.value, latest, GraphError.BusyHolder.Run(RunId("first")))
    second.deleteThread(s.thread, config("second")).refused shouldBe
      GraphError.ThreadBusy(s.thread.value, latest, GraphError.BusyHolder.Run(RunId("first")))
    second.start(s.thread, w.graph, Vector("b"), config("second")).refused shouldBe a[GraphError.IncompleteRun]
    s.latestId() shouldBe latest
    s.seqs() shouldBe seqs

    gate.countDown()
    completed(running) shouldBe Vector("A")
    // the run released its claim as it ended, so the thread is free at once
    completed(second.start(s.thread, w.graph, Vector("b"), config("second")).value) shouldBe Vector("A", "B")
    w.callsOf("a") shouldBe 1
  }

  it should "keep renewing a live run's claim, so it is not taken over while it runs" in {
    val s = Store()
    val w = Workers()
    // Renewals are counted by when their store call began, not when it returned: one already in flight at
    // the advance read the clock before it, so it extended the claim only from the old time.
    val entered      = new AtomicInteger()
    val advancedAt   = new AtomicInteger(Int.MaxValue)
    val renewedAfter = new AtomicInteger()
    val counted = new Checkpointer:
      def claim(threadId: ThreadId, request: ClaimRequest) = s.store.claim(threadId, request)
      def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration) =
        val ordinal = entered.incrementAndGet()
        val result  = s.store.renew(threadId, token, ttl)
        if result.isRight && ordinal > advancedAt.get then renewedAfter.incrementAndGet(): Unit
        result
      def release(threadId: ThreadId, token: FencingToken)                 = s.store.release(threadId, token)
      def commit(threadId: ThreadId, commit: Commit)                       = s.store.commit(threadId, commit)
      def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey) = s.store.effect(threadId, key)
      def latest(threadId: ThreadId)                                       = s.store.latest(threadId)
      def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int) = s.store.eventsAfter(threadId, afterSeq, limit)
      def compactEvents(threadId: ThreadId, beforeSeq: Long)          = s.store.compactEvents(threadId, beforeSeq)
      def deleteThread(threadId: ThreadId, token: FencingToken, fence: Option[(ThreadId, FencingToken)]) =
        s.store.deleteThread(threadId, token, fence)
      def history(threadId: ThreadId, before: Option[String], limit: Int) = s.store.history(threadId, before, limit)
      def children(parent: ThreadId, after: Option[ThreadId], limit: Int) = s.store.children(parent, after, limit)
      def threads(query: org.llm4s.agent.graph.ThreadQuery)               = s.store.threads(query)
      def incompleteThreads(
        tenantId: Option[org.llm4s.agent.graph.TenantId],
        after: Option[org.llm4s.agent.graph.ThreadCursor],
        limit: Int
      ) = s.store.incompleteThreads(tenantId, after, limit)
      def latestOfRuns(threadId: org.llm4s.agent.graph.ThreadId, runIds: Set[org.llm4s.agent.graph.RunId]) =
        s.store.latestOfRuns(threadId, runIds)
      def sweep(policy: SweepPolicy, after: Option[ThreadId], guard: SweepGuard) = s.store.sweep(policy, after, guard)
      def checkpoint(threadId: ThreadId, checkpointId: String) = s.store.checkpoint(threadId, checkpointId)
      def prune(threadId: ThreadId, policy: RetentionPolicy)   = s.store.prune(threadId, policy)
    val first   = GraphRuntime(counted, claims = ClaimPolicy(ttl = ttl, renewEvery = 20.millis))
    val second  = GraphRuntime(s.store, claims = neverRenewed)
    val gate    = w.gate("a")
    val running = first.start(s.thread, w.graph, Vector("a"), config("first")).value
    w.awaitEntered("a")

    s.advance(20.seconds)
    // every renewal numbered above this began after the advance, so read the advanced clock
    advancedAt.set(entered.get)
    eventually(renewedAfter.get > 0)
    s.advance(20.seconds) // past the first claim's expiry, not the renewed one's
    second.recover(s.thread, w.graph, config("second")).refused shouldBe a[GraphError.ThreadBusy]

    gate.countDown()
    completed(running) shouldBe Vector("A")
  }

  it should "let a second runtime recover a run whose claim expired, without re-running its completed tasks" in {
    val s       = Store()
    val w       = Workers()
    val first   = GraphRuntime(s.store, claims = neverRenewed)
    val second  = GraphRuntime(s.store, claims = neverRenewed)
    val gate    = w.gate("b")
    val running = first.start(s.thread, w.graph, Vector("a", "b"), config("first")).value
    w.awaitEntered("b")
    // `a` finished and its result is durable; `b` is still running when its process stops renewing
    eventually(s.store.latest(s.thread).value.exists(_.pendingWrites.exists(_.nodeId == "worker")))

    second.recover(s.thread, w.graph, config("second")).refused shouldBe a[GraphError.ThreadBusy]
    s.advance(neverRenewed.ttl)
    completed(second.recover(s.thread, w.graph, config("second")).value) shouldBe Vector("A", "B")
    w.callsOf("a") shouldBe 1
    w.callsOf("b") shouldBe 2
    val recovered = s.store.latest(s.thread).value.value.checkpoint
    recovered.status shouldBe CheckpointStatus.Completed
    recovered.runId shouldBe "second"

    // the first run wakes up: its commits are refused as stale, so it ends ClaimLost and records nothing more
    val seqs = s.seqs()
    gate.countDown()
    outcome(running).value match
      case RunResult.Failed(_, _: GraphError.ClaimLost) => succeed
      case other                                        => fail(s"the stale run was not refused: $other")
    s.seqs() shouldBe seqs
    same(s.store.latest(s.thread).value.value.checkpoint, recovered)
    val events         = s.store.eventsAfter(s.thread, 0L, 1000).value
    val firstRecovered = events.indexWhere(_.event.isInstanceOf[RunEvent.RunRecovered])
    events.drop(firstRecovered).map(_.runId).distinct shouldBe Vector("second")
    // and the thread is free: its claim was the second run's, released when that run ended
    completed(first.start(s.thread, w.graph, Vector("c"), config("third")).value) shouldBe Vector("A", "B", "C")
  }

  it should "admit exactly one of several runtimes recovering a thread at once" in {
    val s        = Store()
    val runtimes = 4
    // a failed run leaves its thread Running with nothing holding it
    val failing = new java.util.concurrent.atomic.AtomicBoolean(true)
    val b       = GraphBuilder("contract-recover", "v1")
    val gate    = new CountDownLatch(1)
    val log     = StateKey.appending[String]("log")
    val step = b.node[String]("step", writes = Set(log)) { (input, _, _) =>
      if failing.get then NodeResult.Fail(ValidationError("step", "failed once"))
      else
        gate.await(contractWait.toMillis, TimeUnit.MILLISECONDS)
        NodeResult.Continue(Command.empty.update(log, input))
    }
    val graph = b.compile(step)(_.get(log)).value
    GraphRuntime(s.store).start(s.thread, graph, "x", config("failed")).value.await().value shouldBe
      a[RunResult.Failed]
    failing.set(false)

    val barrier = new CyclicBarrier(runtimes)
    val results = new LinkedBlockingQueue[Result[RunHandle[Vector[String]]]]()
    val threads = (1 to runtimes).map { i =>
      Thread.ofVirtual().start { () =>
        val runtime = GraphRuntime(s.store, claims = neverRenewed)
        barrier.await(contractWait.toMillis, TimeUnit.MILLISECONDS): Unit
        results.put(runtime.recover(s.thread, graph, config(s"recover-$i")))
      }
    }
    threads.foreach(_.join(contractWait.toMillis))
    val admitted = Iterator.continually(results.poll()).takeWhile(_ != null).toVector
    admitted should have size runtimes.toLong
    admitted.count(_.isRight) shouldBe 1
    admitted.collect { case Left(error) => error }.foreach(_ shouldBe a[GraphError.ThreadBusy])
    gate.countDown()
    completed(admitted.collectFirst { case Right(handle) => handle }.value) shouldBe Vector("x")
  }

  /**
   * Graph `contract-evolving`: `plan` logs its input and suspends at `approve` for `ask`; `approve` logs the answer.
   * `gained` adds key `tally`, which `plan` and `approve` read, and a node nothing reaches; `dropped` removes `log`.
   */
  private def evolving(gained: Boolean = false, dropped: Boolean = false) =
    val log     = StateKey.appending[String]("log")
    val tally   = StateKey.replace[Int]("tally", 41)
    val b       = GraphBuilder("contract-evolving", "v1")
    val logs    = if dropped then Set.empty[StateKey[?, ?]] else Set[StateKey[?, ?]](log)
    val approve = b.declareResume[String, String]("approve")
    def logged(state: ThreadState, line: String): StateUpdate =
      if dropped then StateUpdate.empty
      else StateUpdate.update(log, if gained then s"$line/${state.get(tally).getOrElse(-1)}" else line)
    if gained then
      b.stateKey(tally)
      b.node[Unit]("unreached")((_, _, _) => NodeResult.Continue(Command.empty))
    b.implement(approve.node, writes = logs)((resumed, state, _) =>
      NodeResult.Continue(Command(logged(state, s"approved:${resumed.answer}"), Nil))
    )
    val plan = b.node[String]("plan", writes = logs) { (input, state, _) =>
      if input == "ask" then NodeResult.Suspend(logged(state, input), input, approve)
      else NodeResult.Continue(Command(logged(state, input), Nil))
    }
    b.compile(plan)(state => if dropped then Right(Vector.empty[String]) else state.get(log)).value -> approve

  it should "restore its threads, across a reopen, into a graph that gained a key and a node it cannot reach" in {
    val s            = Store()
    val (before, _)  = evolving()
    val (after, ask) = evolving(gained = true)
    val waiting      = newThread()
    completed(GraphRuntime(s.store).start(s.thread, before, "hello", config("first")).value) shouldBe Vector("hello")
    outcome(GraphRuntime(s.store).start(waiting, before, "ask", config("ask")).value).value shouldBe
      a[RunResult.Suspended]
    s.store.latest(s.thread).value.value.checkpoint.snapshot.shape shouldBe Some(before.shape)

    val reopened = GraphRuntime(s.reopened())
    completed(reopened.start(s.thread, after, "again", config("second")).value) shouldBe Vector("hello", "again/41")
    completed(
      reopened.resume(waiting, after, Map(InterruptId("0.0") -> ask.answer("yes")), config("resumed")).value
    ) shouldBe
      Vector("ask", "approved:yes/41")
    s.store.latest(s.thread).value.value.checkpoint.snapshot.shape shouldBe Some(after.shape)
  }

  it should "refuse a thread to a graph that removed a key the thread holds a value for, leaving it unchanged" in {
    val s           = Store()
    val (before, _) = evolving()
    completed(GraphRuntime(s.store).start(s.thread, before, "hello", config("first")).value)
    val latest = s.latestId()
    GraphRuntime(s.reopened()).start(s.thread, evolving(dropped = true)._1, "again", config("second")).refused shouldBe
      a[GraphError.RestoreRejected]
    s.latestId() shouldBe latest
  }

  it should "delete nothing through a runtime whose claim another runtime took over before the delete" in {
    val s     = Store()
    val w     = Workers()
    val reads = new AtomicInteger()
    val taken = new LinkedBlockingQueue[RunClaim]()
    // the deleting runtime stalls past its claim's ttl after re-reading the thread under its claim
    // (its second `latest`), and meanwhile another runtime takes the thread over and commits
    val stalling = new Checkpointer:
      def claim(threadId: ThreadId, request: ClaimRequest)                    = s.store.claim(threadId, request)
      def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration) = s.store.renew(threadId, token, ttl)
      def release(threadId: ThreadId, token: FencingToken)                    = s.store.release(threadId, token)
      def commit(threadId: ThreadId, commit: Commit)                          = s.store.commit(threadId, commit)
      def effect(threadId: ThreadId, key: org.llm4s.agent.graph.EffectKey)    = s.store.effect(threadId, key)
      def latest(threadId: ThreadId) =
        if reads.incrementAndGet() == 2 then
          s.advance(neverRenewed.ttl)
          val other = s.claim("other").value
          s.commit(other.token, Some(s.checkpoint("b1", s.latestId())), events = Vector(s.event("b"))).value
          taken.put(other)
        s.store.latest(threadId)
      def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int) = s.store.eventsAfter(threadId, afterSeq, limit)
      def compactEvents(threadId: ThreadId, beforeSeq: Long)          = s.store.compactEvents(threadId, beforeSeq)
      def deleteThread(threadId: ThreadId, token: FencingToken, fence: Option[(ThreadId, FencingToken)]) =
        s.store.deleteThread(threadId, token, fence)
      def history(threadId: ThreadId, before: Option[String], limit: Int) = s.store.history(threadId, before, limit)
      def children(parent: ThreadId, after: Option[ThreadId], limit: Int) = s.store.children(parent, after, limit)
      def threads(query: org.llm4s.agent.graph.ThreadQuery)               = s.store.threads(query)
      def incompleteThreads(
        tenantId: Option[org.llm4s.agent.graph.TenantId],
        after: Option[org.llm4s.agent.graph.ThreadCursor],
        limit: Int
      ) = s.store.incompleteThreads(tenantId, after, limit)
      def latestOfRuns(threadId: org.llm4s.agent.graph.ThreadId, runIds: Set[org.llm4s.agent.graph.RunId]) =
        s.store.latestOfRuns(threadId, runIds)
      def sweep(policy: SweepPolicy, after: Option[ThreadId], guard: SweepGuard) = s.store.sweep(policy, after, guard)
      def checkpoint(threadId: ThreadId, checkpointId: String) = s.store.checkpoint(threadId, checkpointId)
      def prune(threadId: ThreadId, policy: RetentionPolicy)   = s.store.prune(threadId, policy)
    completed(GraphRuntime(s.store, claims = neverRenewed).start(s.thread, w.graph, Vector("a"), config("a")).value)
    val seqs = s.seqs()

    GraphRuntime(stalling, claims = neverRenewed).deleteThread(s.thread, config("deleter")).refused shouldBe
      GraphError.ThreadBusy(s.thread.value, Some("b1"))

    val other = Option(taken.poll(contractWait.toMillis, TimeUnit.MILLISECONDS)).getOrElse(fail("no takeover"))
    s.latestId() shouldBe Some("b1")
    s.seqs() shouldBe seqs :+ (seqs.last + 1)
    s.claim("third").refused shouldBe GraphError.ThreadBusy(
      s.thread.value,
      Some("b1"),
      GraphError.BusyHolder.Run(RunId("other"))
    )
    s.commit(other.token, events = Vector(s.event("b2"))).value.map(_.seq) shouldBe Vector(seqs.last + 2)
  }

  it should "never reveal another tenant's claim on a thread: not through ThreadBusy, RunRecovered.takenOverFrom or ClaimLost" in {
    val s                 = Store()
    val w                 = Workers()
    val owner             = GraphRuntime(s.store, claims = neverRenewed)
    def mine(run: String) = config(run).withTenantId(TenantId("a"))
    // the run id of tenant b, which nothing tenant a is given may contain
    val secret = "b-secret-run"
    def hidden(error: org.llm4s.error.LLMError): Assertion =
      withClue(error.toString)(error.toString.contains(secret) || error.message.contains(secret) shouldBe false)

    // ThreadBusy: tenant b's run has claimed the owner's thread - its admission read the thread before the owner's
    // run released it - and has not checkpointed yet, so the thread's latest checkpoint is still the owner's
    completed(owner.start(s.thread, w.graph, Vector("a"), mine("a1")).value) shouldBe Vector("A")
    val latest  = s.latestId()
    val foreign = s.claim(secret, tenant = Some("b")).value
    val busy    = GraphError.ThreadBusy(s.thread.value, latest, GraphError.BusyHolder.Unnamed)
    owner.start(s.thread, w.graph, Vector("b"), mine("a2")).refused shouldBe busy
    owner.deleteThread(s.thread, mine("a3")).refused shouldBe busy
    s.store.release(s.thread, foreign.token).value
    // a thread with no checkpoint yet: unnamed for another tenant, named for the claim's own
    val fresh = newThread()
    s.claim(secret, fresh, Some("b")).value
    owner.start(fresh, w.graph, Vector("b"), mine("a4")).refused shouldBe
      GraphError.ThreadBusy(fresh.value, None, GraphError.BusyHolder.Unnamed)
    val ours = newThread()
    s.claim("a-elsewhere", ours, Some("a")).value
    owner.start(ours, w.graph, Vector("b"), mine("a5")).refused shouldBe
      GraphError.ThreadBusy(ours.value, None, GraphError.BusyHolder.Run(RunId("a-elsewhere")))

    // RunRecovered.takenOverFrom: tenant b's claim on the owner's incomplete thread lapses unreleased, and the
    // owner's recovery replaces it. A failed run leaves its thread Running with nothing holding it
    val failing = new java.util.concurrent.atomic.AtomicBoolean(true)
    val b       = GraphBuilder("contract-tenant-takeover", "v1")
    val log     = StateKey.appending[String]("log")
    val step = b.node[String]("step", writes = Set(log)) { (input, _, _) =>
      if failing.get then NodeResult.Fail(ValidationError("step", "failed once"))
      else NodeResult.Continue(Command.empty.update(log, input))
    }
    val graph   = b.compile(step)(_.get(log)).value
    val stalled = newThread()
    owner.start(stalled, graph, "x", mine("a6")).value.await().value shouldBe a[RunResult.Failed]
    failing.set(false)
    s.claim(secret, stalled, Some("b")).value
    s.advance(ttl)
    completed(owner.recover(stalled, graph, mine("a7")).value) shouldBe Vector("x")
    val recovered =
      s.store.eventsAfter(stalled, 0L, 1000).value.map(_.event).collect { case RunEvent.RunRecovered(details) =>
        details.takenOverFrom
      }
    recovered shouldBe Vector(None)

    // ClaimLost: tenant b's claim takes over the owner's live run, whose next commit is then refused
    val taken   = newThread()
    val gate    = w.gate("t")
    val running = owner.start(taken, w.graph, Vector("t"), mine("a8")).value
    w.awaitEntered("t")
    s.advance(neverRenewed.ttl)
    val thief = s.claim(secret, taken, Some("b")).value
    thief.takenOverFrom shouldBe None
    gate.countDown()
    outcome(running).value match
      case RunResult.Failed(_, lost: GraphError.ClaimLost) =>
        lost.current shouldBe Some(thief.token)
        hidden(lost)
      case other => fail(s"the run did not lose its claim: $other")
    s.store.release(taken, thief.token).value

    // nothing of tenant b reached any of the owner's logs
    Vector(s.thread, stalled, taken).foreach { t =>
      s.store.eventsAfter(t, 0L, 1000).value.map(_.toString).filter(_.contains(secret)) shouldBe empty
    }
  }

  // ---- subscriptions across runtimes ----

  /**
   * A one-node graph: each run logs its input, emitting a durable custom event and a live progress
   * event on the way; a run whose input has a gate waits for the gate after both.
   */
  final private class Steps:
    val log     = StateKey.appending[String]("log")
    val gates   = new ConcurrentHashMap[String, CountDownLatch]()
    val entered = new ConcurrentHashMap[String, CountDownLatch]()

    def gate(input: String): CountDownLatch =
      val latch = new CountDownLatch(1)
      gates.put(input, latch)
      entered.put(input, new CountDownLatch(1))
      latch

    def awaitEntered(input: String): Assertion =
      entered.get(input).await(contractWait.toMillis, TimeUnit.MILLISECONDS) shouldBe true

    val graph: CompiledGraph[String, Vector[String]] =
      val b = GraphBuilder("contract-steps", "v1")
      val step = b.node[String]("step", writes = Set(log)) { (input, _, context) =>
        context.emit("contract.step", 1, ujson.Str(input))
        context.progress("contract.progress", 1, ujson.Str(input))
        Option(entered.get(input)).foreach(_.countDown())
        Option(gates.remove(input)).foreach(_.await(contractWait.toMillis, TimeUnit.MILLISECONDS))
        NodeResult.Continue(Command.empty.update(log, input))
      }
      b.compile(step)(_.get(log)).value

  /** What a subscription delivered, in order. */
  final private class Seen extends (StreamEvent => Unit):
    private val events                  = new CopyOnWriteArrayList[StreamEvent]()
    def apply(event: StreamEvent): Unit = events.add(event): Unit
    def all: Vector[StreamEvent]        = events.asScala.toVector
    def durable: Vector[EventRecord]    = all.collect { case StreamEvent.Durable(record) => record }
    def live: Vector[LiveEvent]         = all.collect { case StreamEvent.Live(live) => live }

    /** Waits until the subscription has delivered `log`'s last event, then checks it delivered exactly `log`. */
    def deliveredExactly(log: Vector[EventRecord]): Assertion =
      eventually(durable.lastOption.map(_.seq) == log.lastOption.map(_.seq) || durable.size > log.size)
      same(durable, log)

  /** A watch quick enough that the cases need not wait long for a store that is polled. */
  private val watching = WatchPolicy(pollInterval = 20.millis)

  private def log(s: Store, after: Long = 0L): Vector[EventRecord] = s.store.eventsAfter(s.thread, after, 1000).value

  private def runtime(store: Checkpointer): GraphRuntime =
    GraphRuntime(store, Clock.systemUTC(), neverRenewed, watching)

  behavior.of("A subscription to a Checkpointer shared by several runtimes")

  it should "receive the durable events another runtime commits, in order, without gap or duplicate" in {
    val s     = Store()
    val st    = Steps()
    val a     = runtime(s.store)
    val b     = runtime(s.other())
    val seenB = Seen()
    val seenA = Seen()
    val inB   = b.subscribe(s.thread)(seenB).value
    val inA   = a.subscribe(s.thread)(seenA).value
    // live, so the commits reach them as they land rather than through their replay
    eventually(a.storeWatches(s.thread) == 1 && b.storeWatches(s.thread) == 1)
    completed(a.start(s.thread, st.graph, "one", config("a1")).value) shouldBe Vector("one")
    completed(a.start(s.thread, st.graph, "two", config("a2")).value) shouldBe Vector("one", "two")
    val committed = log(s)
    committed.map(_.runId).distinct shouldBe Vector("a1", "a2")
    seenB.deliveredExactly(committed)
    seenA.deliveredExactly(committed)
    // live progress is never stored: it reaches the runtime whose run sent it, and no other
    seenA.live.map(_.payload.str) shouldBe Vector("one", "two")
    seenB.live shouldBe empty
    inA.cancel()
    inB.cancel()
  }

  it should "receive another runtime's run without gap or duplicate when it joins mid-run" in {
    val s  = Store()
    val st = Steps()
    val a  = runtime(s.store)
    val b  = runtime(s.other())
    completed(a.start(s.thread, st.graph, "zero", config("a0")).value)
    val gate    = st.gate("one")
    val running = a.start(s.thread, st.graph, "one", config("a1")).value
    st.awaitEntered("one")
    val seen = Seen()
    val sub  = b.subscribe(s.thread)(seen).value
    gate.countDown()
    completed(running)
    completed(a.start(s.thread, st.graph, "two", config("a2")).value)
    seen.deliveredExactly(log(s))
    sub.cancel()
  }

  it should "receive every run in order while runs alternate between the runtimes, in each runtime" in {
    val s     = Store()
    val st    = Steps()
    val a     = runtime(s.store)
    val b     = runtime(s.other())
    val seenA = Seen()
    val seenB = Seen()
    val inA   = a.subscribe(s.thread)(seenA).value
    val inB   = b.subscribe(s.thread)(seenB).value
    eventually(a.storeWatches(s.thread) == 1 && b.storeWatches(s.thread) == 1)
    (1 to 6).foreach { i =>
      val on = if i % 2 == 1 then a else b
      completed(on.start(s.thread, st.graph, s"run-$i", config(s"run-$i")).value)
    }
    val committed = log(s)
    committed.map(_.runId).distinct should have size 6
    seenA.deliveredExactly(committed)
    seenB.deliveredExactly(committed)
    inA.cancel()
    inB.cancel()
  }

  it should "resume from a sequence number after its runtime restarts, with what was committed meanwhile" in {
    val s     = Store()
    val st    = Steps()
    val a     = runtime(s.store)
    val first = Seen()
    val b     = runtime(s.other())
    val sub   = b.subscribe(s.thread)(first).value
    eventually(b.storeWatches(s.thread) == 1)
    completed(a.start(s.thread, st.graph, "one", config("a1")).value)
    first.deliveredExactly(log(s))
    sub.cancel()
    val lastSeq = first.durable.last.seq

    // committed while no subscriber's runtime is up
    completed(a.start(s.thread, st.graph, "two", config("a2")).value)
    // the restarted runtime: a new store over the same storage
    val again     = Seen()
    val restarted = runtime(s.other())
    val resumed   = restarted.subscribe(s.thread, afterSeq = lastSeq)(again).value
    eventually(restarted.storeWatches(s.thread) == 1)
    completed(a.start(s.thread, st.graph, "three", config("a3")).value)
    again.deliveredExactly(log(s, lastSeq))
    resumed.cancel()
  }

  it should "stop watching the store, and deliver nothing more, once cancelled" in {
    val s    = Store()
    val st   = Steps()
    val a    = runtime(s.store)
    val b    = runtime(s.other())
    val seen = Seen()
    val sub  = b.subscribe(s.thread)(seen).value
    eventually(b.storeWatches(s.thread) == 1)
    completed(a.start(s.thread, st.graph, "one", config("a1")).value)
    seen.deliveredExactly(log(s))
    sub.cancel()
    eventually(b.storeWatches(s.thread) == 0)
    b.liveSubscriptions(s.thread) shouldBe 0
    val delivered = seen.all
    completed(a.start(s.thread, st.graph, "two", config("a2")).value)
    Thread.sleep(watching.pollInterval.toMillis * 5)
    same(seen.all, delivered)
  }

  it should "end with ThreadDeleted when another runtime deletes its thread, delivering nothing of a new one" in {
    val s    = Store()
    val st   = Steps()
    val a    = runtime(s.store)
    val b    = runtime(s.other())
    val seen = Seen()
    completed(a.start(s.thread, st.graph, "old", config("a1")).value)
    val old = log(s)
    val sub = b.subscribe(s.thread)(seen).value
    seen.deliveredExactly(old)
    eventually(b.storeWatches(s.thread) == 1)

    a.deleteThread(s.thread, config("deleter")).value shouldBe (())
    completed(a.start(s.thread, st.graph, "new", config("a2")).value) shouldBe Vector("new")

    eventually(seen.all.lastOption.exists(_.isInstanceOf[StreamEvent.Disconnected]))
    seen.all.last shouldBe StreamEvent.Disconnected(old.last.seq, DisconnectReason.ThreadDeleted)
    same(seen.durable, old)
    eventually(b.storeWatches(s.thread) == 0)
    sub.cancel()
    // a subscription from the start follows the new thread, numbered on past the old one
    val again = Seen()
    val next  = b.subscribe(s.thread)(again).value
    again.deliveredExactly(log(s))
    log(s).head.seq shouldBe old.last.seq + 2
    next.cancel()
  }

  it should "end with TenantMismatch, delivering nothing, when another runtime creates the thread for another tenant" in {
    val s    = Store()
    val st   = Steps()
    val a    = runtime(s.store)
    val b    = runtime(s.other())
    val seen = Seen()
    // tenant "mine" watches a thread that does not exist yet, from the runtime over the other store
    val sub = b.subscribe(s.thread, config = config("watcher").withTenantId(TenantId("mine")))(seen).value
    eventually(b.storeWatches(s.thread) == 1)

    completed(a.start(s.thread, st.graph, "theirs", config("a1").withTenantId(TenantId("theirs"))).value)

    eventually(seen.all.lastOption.exists(_.isInstanceOf[StreamEvent.Disconnected]))
    seen.all shouldBe Vector(StreamEvent.Disconnected(0L, DisconnectReason.TenantMismatch))
    eventually(b.storeWatches(s.thread) == 0)
    sub.cancel()
  }

  it should "refuse updateState and fork into a thread whose run is live in another runtime, then fence them by their own claim" in {
    val s      = Store()
    val w      = Workers()
    val first  = GraphRuntime(s.store, claims = neverRenewed)
    val second = GraphRuntime(s.store, claims = neverRenewed)
    completed(first.start(s.thread, w.graph, Vector("a"), config("first")).value) shouldBe Vector("A")
    val done    = s.latestId().value
    val gate    = w.gate("b")
    val target  = newThread()
    val running = first.start(s.thread, w.graph, Vector("b"), config("second-turn")).value
    w.awaitEntered("b")
    val live = s.latestId()
    second
      .updateState(s.thread, w.graph, live.value, StateUpdate.update(w.results, "X"), config = config("edit"))
      .refused shouldBe
      GraphError.ThreadBusy(s.thread.value, live, GraphError.BusyHolder.Run(RunId("second-turn")))
    // a fork only reads its source, so it may fork a thread that is running
    val forked = second.fork(s.thread, done, target, config("fork")).value
    forked.threadId shouldBe target.value
    gate.countDown()
    completed(running) shouldBe Vector("A", "B")

    val latest = s.latestId().value
    val updated =
      second.updateState(s.thread, w.graph, latest, StateUpdate.update(w.results, "X"), config = config("edit")).value
    updated.fencingToken shouldBe defined
    s.store.history(s.thread, None, 1).value.map(_.id) shouldBe Vector(updated.id)
    // both gave their claims back: runs go on at once on either thread
    completed(first.start(s.thread, w.graph, Vector("c"), config("third")).value) shouldBe Vector("A", "B", "X", "C")
    completed(second.start(target, w.graph, Vector("d"), config("on-fork")).value) shouldBe Vector("A", "D")
  }

  it should "leave nothing of a turn a node blocked in the history, through a runtime" in {
    val s   = Store()
    val b   = GraphBuilder("contract-block", "v1")
    val log = StateKey.appending[String]("log")
    val guard = b.node[String]("guard", writes = Set(log)) { (input, _, _) =>
      if input.startsWith("bad") then
        NodeResult.Block(StateUpdate.update(log, "blocked"), ValidationError("guard", "no"))
      else NodeResult.Continue(Command.empty.update(log, input))
    }
    val draft = b.node[String]("draft", writes = Set(log)) { (input, _, _) =>
      NodeResult.Continue(Command.empty.update(log, s"draft:$input").send(guard, input))
    }
    val graph   = b.compile(draft)(_.get(log)).value
    val runtime = GraphRuntime(s.store)
    completed(runtime.start(s.thread, graph, "good", config("one")).value) shouldBe Vector("draft:good", "good")
    val settled = s.historyIds()
    outcome(runtime.start(s.thread, graph, "bad", config("two")).value).value shouldBe a[RunResult.Failed]
    val history = s.store.history(s.thread, None, 1000).value
    history.map(_.id).tail shouldBe settled
    history.head.status shouldBe CheckpointStatus.Failed
    // of the blocked run, only its closing checkpoint is left: its claim and its draft's checkpoint are gone
    history.map(_.runId).count(_ == "two") shouldBe 1
    history.tail.flatMap(c => graph.restore(c.snapshot).value.state.get(log).value) should not contain "draft:bad"
  }

object CheckpointerContract:

  /**
   * A store with the bound its documentation gives every call, as the `Checkpointer` contract requires (#1919), for
   * [[CheckpointerContract.boundedStore]]: `bound` is how long any call may take, waits for its storage included,
   * before it returns - with a failure, if it must. `busy` makes the storage busy for writers, as another connection
   * or process holding a write would, until the handle it returns is closed.
   */
  final case class BoundedStore(store: Checkpointer, bound: FiniteDuration, busy: () => AutoCloseable)
