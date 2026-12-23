package org.llm4s.agent.service

import org.llm4s.agent.{ AgentId, AgentRun }
import org.llm4s.agent.graph.*
import org.llm4s.agent.metrics.QueueMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.error.{
  AuthenticationError,
  CancelledError,
  CircuitOpenError,
  ConfigurationError,
  ContentFilteredError,
  ContextLengthError,
  InvalidInputError,
  LLMError,
  ModelNotFoundError,
  OptimisticLockFailure,
  ProcessingError,
  ValidationError
}
import org.llm4s.metrics.MetricsCollector
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, Semaphore, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference }
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{ Random, Try }

/**
 * Where an [[AgentWorker]] is in its life: built and not started, taking and running entries, draining on shutdown, or
 * stopped.
 */
@Experimental
enum WorkerState:
  case NotStarted, Running, Draining, Stopped

/**
 * A worker's readiness ([[AgentWorker.health]], for a service's probes): `ready` when it is running, its loop is alive
 * and taking, and its store answers; otherwise `problems` says why, with no input or other content in them. `running`
 * is how many runs it has now.
 */
@Experimental
final case class WorkerHealth(ready: Boolean, state: WorkerState, running: Int, problems: Vector[String])

/**
 * How a drain ended ([[AgentWorker.shutdown]]): the entries whose runs ended by themselves within the grace period
 * (`finished`), those the worker cancelled that then exited (`cancelled` - each given back to the queue, or closed from
 * how it ended, so another worker recovers it at once), and those that had not exited by the second bound
 * (`abandoned` - their claims and leases are kept, and expire after their ttl once the process exits).
 */
@Experimental
final case class DrainReport(finished: Vector[EntryId], cancelled: Vector[EntryId], abandoned: Vector[EntryId])

/**
 * One pass of the worker's retention sweep ([[AgentWorker.sweepOnce]]): how many threads it visited and tombstones it
 * reclaimed (`Checkpointer.sweep`), and how many closed queue entries past their ticket lifetime it reclaimed
 * (`RunQueue.reclaim`). `skipped` when another instance was sweeping the store, so this one did nothing.
 */
@Experimental
final case class SweepReport(examined: Int, tombstones: Int, entries: Int, skipped: Boolean)

/**
 * Runs queued entries (Stage 5 W2, design 4.56): it takes entries from a store's [[RunQueue]] and runs them on the
 * agents it was built with, whose runtimes are over the same store, at most `settings.concurrency` at once. Built with
 * [[AgentWorker.apply]], started with [[start]], stopped with [[shutdown]].
 *
 * For each entry it takes it:
 *
 *  1. holds the entry's lease, renewing it every `lease.renewEvery` beside the run's claim, which the run's runtime
 *     renews; a renewal the queue refuses (another worker took the entry over, or it closed) cancels the run, which
 *     then writes nothing more, rather than run on beside the entry's next attempt;
 *  1. defers to a live claim on the thread - a run there, queued or direct, on any machine - by giving the entry back
 *     (`RunQueue.release`) without recording an attempt, so deferring never spends `maxAttempts`;
 *  1. leaves an entry whose thread its agent's graph cannot take on - another graph version's run in flight, during a
 *     rolling upgrade - for a worker that can, passing over it for a while, and closes it `Failed(Unrunnable)` once it
 *     has waited `settings.unrunnableAfter` by the store's clock;
 *  1. records the attempt with a new `RunId.random()` before touching the thread (rule 4), then acts on
 *     [[AttemptPlan]]: starts the input, recovers the thread, or closes the entry from the thread's state; a start or
 *     recover the store failed to admit is left to come back when its lease expires, as a failed run is, and only one
 *     the runtime refused closes the entry `Failed(RunFailed)`;
 *  1. closes the entry from the thread's state once its run has ended at rest, or - for a run that failed - leaves it
 *     to come back when its lease expires, for an attempt that recovers it, until its attempts run out;
 *  1. on `AttemptStart.Exhausted`, settles the thread first if its input was admitted - each tool call left without a
 *     result gets a synthetic one and a `Failed` checkpoint is committed under the thread's claim - and closes the entry
 *     `Failed(AttemptsExhausted)`;
 *  1. stops the run when a stop is asked of the entry (W3, design 4.57), which it learns of from its lease renewals: a
 *     cancel ([[RunQueue.cancel]]) at once, as `AgentRun.cancel` does, an interrupt (a later `Interrupt` entry) at the
 *     run's next superstep boundary. It waits for the run to exit, and the run settles itself as it stops - a `Failed`
 *     checkpoint, every tool call left without a result given [[AgentWorker.CancelledResult]] or
 *     [[AgentWorker.InterruptedResult]], committed under the run's own claim - so the thread is at rest and the next
 *     entry starts normally. It then closes the entry from how the run ended: `Cancelled` or `Interrupted` if the stop
 *     ended it, the run's own outcome if it reached rest first. A stop asked of an entry no run is running - its worker
 *     died - is acted on by the worker that next takes it, recording no attempt: the thread is settled the same way,
 *     under a claim of its own, if the entry's run is its incomplete latest.
 *
 * A crashed worker's entries come back when their leases expire, by the store's clock, and the worker that takes one
 * recovers its thread, once the crashed run's claim - on the same clock - has expired too.
 *
 * With `settings.sweepEvery` set it also runs the store-wide retention sweep (`Checkpointer.sweep`, with a guard that
 * keeps every open entry's runs and its thread's tombstone) and reclaims closed entries past their ticket lifetime, one
 * instance of the fleet at a time: the sweep holds a store claim on a reserved thread id while it runs.
 *
 * Built with a `MetricsCollector`, it records the run queue's and its own metrics (`org.llm4s.agent.metrics.AgentMetrics`,
 * design 4.59): lease expiries, waits, attempts and what they did, deferrals, lease lapses and losses, closes by
 * outcome, sweep passes and drains, and every `settings.queueDepthEvery` its agents' queue depth. The runs, claims and
 * commits its agents make are a `MeteredCheckpointer`'s to record.
 */
@Experimental
final class AgentWorker private (
  val queue: RunQueue,
  val checkpointer: Checkpointer,
  agents: Map[AgentId, QueuedAgent],
  val settings: WorkerSettings,
  val queueSettings: RunQueueSettings,
  meter: QueueMetrics,
  probeTtl: FiniteDuration
):
  import AgentWorker.*

  /**
   * This worker, not yet started, with its busy-thread probe's claim lasting `ttl` rather than `ProbeTtl`
   * (5 seconds) when its release does not land: a seam for tests, which would otherwise wait the probe out.
   */
  private[service] def withProbeTtl(ttl: FiniteDuration): AgentWorker =
    new AgentWorker(queue, checkpointer, agents, settings, queueSettings, meter, ttl)

  /** The lease holder this worker takes entries as: its label, if any, and a random suffix. */
  val holder: String =
    s"${settings.label.getOrElse("worker")}-${java.util.UUID.randomUUID().toString.take(8)}"

  private val lease = queueSettings.lease

  private val state    = new AtomicReference[WorkerState](WorkerState.NotStarted)
  private val stopping = new CountDownLatch(1)
  private val permits  = new Semaphore(settings.concurrency)
  private val slots    = new ConcurrentHashMap[EntryId, Slot]()
  private val skipped  = new ConcurrentHashMap[EntryId, java.lang.Long]()
  private val threads  = new AtomicReference[Vector[Thread]](Vector.empty)

  /** Held by a launch and by the drain's start: a slot is launched before the drain reads the slots, or not at all. */
  private val launching = new java.util.concurrent.locks.ReentrantLock()

  @volatile private var loopBeat: Long              = System.nanoTime()
  @volatile private var takeProblem: Option[String] = None
  @volatile private var sweepThread: Option[Thread] = None

  /** A test hook run by an entry's slot just before it records its attempt; a no-op by default. */
  @volatile private[service] var beforeAttempt: QueueEntry => Unit = _ => ()

  /** A test hook run by an entry's slot before it decides what to do with its entry; a no-op by default. */
  @volatile private[service] var beforeDecide: QueueEntry => Unit = _ => ()

  /** A test hook run once a drain has marked an entry's slot drained, before it cancels the run; a no-op by default. */
  @volatile private[service] var onDrained: EntryId => Unit = _ => ()

  // ---- life ----

  /** Starts taking entries, and the retention sweep's schedule. Once only: a second call changes nothing. */
  def start(): Unit =
    if state.compareAndSet(WorkerState.NotStarted, WorkerState.Running) then
      loopBeat = System.nanoTime()
      val loop = Thread.ofVirtual().name(s"llm4s-worker-$holder").start(() => takeLoop())
      val sweep = settings.sweepEvery.map(every =>
        Thread.ofVirtual().name(s"llm4s-worker-sweep-$holder").start(() => sweepLoop(every))
      )
      val depth = Option.when(meter.enabled)(
        Thread.ofVirtual().name(s"llm4s-worker-depth-$holder").start(() => depthLoop())
      )
      // the take loop first: health reads it as the head
      threads.set(Vector(loop) ++ sweep ++ depth)
      sweepThread = sweep
      logger.info(s"Worker $holder started: agents ${agents.keys.map(_.value).toVector.sorted.mkString(", ")}")

  /**
   * Drains and stops the worker: it stops taking entries, lets its running runs reach a suspension or their end within
   * `settings.drainGrace`, then cancels the rest and waits up to `settings.exitTimeout` for them to exit. A cancelled
   * run's lease is given back (or its entry closed from how it ended) only once the run has exited, and its claim
   * is released by its runtime as it exits, so another worker recovers it at once without overlapping its side
   * effects. A run that has not exited by then keeps its claim and lease: renewing the lease stops here, the claim's
   * renewal stops when the process exits, and both expire after their ttl, as after a crash. Returns at once, with
   * an empty report, on a worker never started or already stopped. Called on an interrupted thread, or interrupted
   * while it waits, it still drains as above and returns with the interrupt set.
   */
  def shutdown(): DrainReport =
    if state.compareAndSet(WorkerState.NotStarted, WorkerState.Stopped) then
      DrainReport(Vector.empty, Vector.empty, Vector.empty)
    else if !state.compareAndSet(WorkerState.Running, WorkerState.Draining) then
      DrainReport(Vector.empty, Vector.empty, Vector.empty)
    else
      // Taken off the thread and set again on return: left on it, a wait threw it out of the drain (Try does
      // not catch InterruptedException), leaving the worker Draining with its runs running.
      val interrupted = new AtomicBoolean(Thread.interrupted())
      withLock(launching)(stopping.countDown())
      // the slots running as the drain began, read before a run that ends meanwhile removes its own
      val running = slots.values.asScala.toVector
      // the loop's take in flight lands before the slots are read again; the sweep's page is bounded by the store
      threads.get.foreach { t =>
        CancelledError
          .catchInterrupt(t.join(java.time.Duration.ofNanos((settings.pollInterval + lease.ttl).toNanos)))
          .left
          .foreach(_ => interrupted.set(true))
      }
      val graceEnd         = System.nanoTime() + settings.drainGrace.toNanos
      val draining         = (running ++ slots.values.asScala).distinctBy(_.entryId)
      val (finished, late) = draining.partition(s => awaitLatch(s.ended, graceEnd, interrupted))
      late.foreach(_.cancelForDrain())
      val exitEnd             = System.nanoTime() + settings.exitTimeout.toNanos
      val (exited, abandoned) = late.partition(s => awaitLatch(s.ended, exitEnd, interrupted))
      // renewal stops: the leases of runs that did not exit expire after their ttl, as after a crash
      abandoned.foreach { s =>
        s.renewing.set(false)
        logger.warn(
          s"Worker $holder: the run of entry ${s.entryId.value} did not exit within ${settings.exitTimeout} of " +
            "being cancelled; its claim and lease are left to expire"
        )
      }
      state.set(WorkerState.Stopped)
      val report = DrainReport(finished.map(_.entryId), exited.map(_.entryId), abandoned.map(_.entryId))
      meter.drained(report)
      if interrupted.get then Thread.currentThread().interrupt()
      report

  /** Where the worker is in its life. */
  def currentState: WorkerState = state.get

  /**
   * The worker's readiness, for a service's probes: it is running, its loop has beaten within a bound and its last
   * take succeeded, and the store answers a read of the checkpoints and of the queue, each within the store's bound.
   */
  def health(): WorkerHealth =
    val now = state.get
    val life = now match
      case WorkerState.Running    => Vector.empty
      case WorkerState.NotStarted => Vector("the worker has not started")
      case WorkerState.Draining   => Vector("the worker is draining")
      case WorkerState.Stopped    => Vector("the worker has stopped")
    val loopBound = (settings.pollInterval * 2 + lease.ttl).toNanos
    val loop =
      if now != WorkerState.Running then Vector.empty
      else if !threads.get.headOption.exists(_.isAlive) then Vector("the worker's loop is not running")
      else if System.nanoTime() - loopBeat > loopBound then Vector("the worker's loop has stalled")
      else takeProblem.map(p => s"the worker's last take failed: $p").toVector
    // the sweep's thread, when the worker sweeps (#3240): a dead one stops retention for this worker
    val sweep =
      if now != WorkerState.Running then Vector.empty
      else sweepThread.filterNot(_.isAlive).map(_ => "the worker's retention sweep is not running").toVector
    val store    = checkpointer.latest(HealthProbe).left.map(e => s"the checkpoint store failed: ${e.message}")
    val held     = queue.openEntries(None, HealthProbe).left.map(e => s"the run queue failed: ${e.message}")
    val problems = life ++ loop ++ sweep ++ store.left.toOption ++ held.left.toOption
    WorkerHealth(problems.isEmpty, now, slots.size, problems)

  // ---- taking ----

  private def stopRequested: Boolean = stopping.getCount == 0

  private def takeLoop(): Unit =
    while !stopRequested do
      loopBeat = System.nanoTime()
      // a turn that throws - a third-party queue's release, a launch - is logged and the loop goes on (#3240)
      Try(takeTurn()).failed.foreach { thrown =>
        takeProblem = Some(s"the take loop threw ${thrown.getClass.getName}: ${thrown.getMessage}")
        logger.warn(s"Worker $holder: a turn of the take loop failed: $thrown", thrown)
        pause(settings.pollInterval)
      }

  /**
   * One turn of [[takeLoop]]: a permit, then an entry to run, or a pause. The permit is the turn's until it gives it
   * back or a launched slot's run thread takes it over; a throw before either gives it back, so a turn that fails
   * never loses one (#3240). A leased entry a failed turn did not launch is renewed by nobody: its lease expires and it
   * is taken again.
   */
  private def takeTurn(): Unit =
    if Try(permits.tryAcquire(settings.pollInterval.toNanos, TimeUnit.NANOSECONDS)).getOrElse(false) then
      val owned            = new AtomicBoolean(true)
      def giveBack(): Unit = if owned.compareAndSet(true, false) then permits.release()
      Try(withPermit(owned, () => giveBack())).failed.foreach { thrown =>
        giveBack()
        throw thrown
      }

  private def withPermit(owned: AtomicBoolean, giveBack: () => Unit): Unit =
    if stopRequested then giveBack()
    else
      takeNext() match
        case Right(Some(leased)) =>
          takeProblem = None
          meter.taken(leased)
          // a take that outlived the drain's join gives its entry back rather than run it untracked; the check
          // and the launch are atomic with the drain's start, so a launched slot is always in the drain's read
          val launched = withLock(launching)(!stopRequested && launch(leased, owned))
          if !launched then
            queue.release(leased.lease).left.foreach { e =>
              logger.debug(
                s"Worker $holder: releasing entry ${leased.entry.id.value} taken during drain: ${e.message}"
              )
            }
            giveBack()
        case Right(None) =>
          takeProblem = None
          giveBack()
          pause(settings.pollInterval)
        case Left(problem) =>
          takeProblem = Some(problem)
          logger.warn(s"Worker $holder could not take an entry: $problem")
          giveBack()
          pause(settings.pollInterval)

  /**
   * The next entry to run: a take that passes over every entry the worker is passing over (#3096). While they fit in
   * one take (`TakeRequest.MaxSkip`), it skips them all and the queue chooses by priority and tenants in turn (#3370).
   * Past that, the takes page through the heads in id order (`TakeRequest.after`): each carries the oldest
   * `MaxSkip` of the rest, and a head it returns that is one of the others is given back at once and the next take
   * starts past it - every head before it was passed over too - so however many heads the worker passes over, none
   * hides a runnable one behind it. A take that throws is a problem, like a failed one (#3091), so the loop goes on.
   */
  private def takeNext(): Either[String, Option[LeasedEntry]] =
    val passing = passedOver()
    // paging needs `after` set from the first take, so it starts before every id
    val start = Option.when(passing.size > TakeRequest.MaxSkip)(EntryId.unsafe(0L))
    @tailrec def from(after: Option[EntryId], rounds: Int): Either[String, Option[LeasedEntry]] =
      val beyond = passing.filter(id => after.forall(id.value > _.value))
      val skip   = beyond.take(TakeRequest.MaxSkip).toSet
      Try(queue.take(TakeRequest(holder, agents.keySet, lease.ttl, skip, after))).toEither match
        case Left(thrown)       => Left(s"the queue threw ${thrown.getClass.getName}: ${thrown.getMessage}")
        case Right(Left(error)) => Left(error.message)
        case Right(Right(Some(leased))) if beyond.contains(leased.entry.id) =>
          queue.release(leased.lease).left.foreach { e =>
            logger.debug(s"Worker $holder: giving back passed-over entry ${leased.entry.id.value}: ${e.message}")
          }
          if rounds < MaxTakeRounds then from(Some(leased.entry.id), rounds + 1) else Right(None)
        case Right(Right(taken)) => Right(taken)
    from(start, 0)

  /** Samples the queue's depth for the worker's agents every `settings.queueDepthEvery`, until shutdown begins. */
  private def depthLoop(): Unit =
    while !stopRequested do
      queue.depth(agents.keySet) match
        case Right(depths) => meter.depths(agents.keySet, depths)
        case Left(error)   => logger.debug(s"Worker $holder could not read the queue's depth: ${error.message}")
      pause(settings.queueDepthEvery)

  /** Waits `d`, or until shutdown begins. */
  private def pause(d: FiniteDuration): Unit = Try(stopping.await(d.toNanos, TimeUnit.NANOSECONDS))

  /** The entries a take passes over now, oldest first: those whose pass-over time has not run out. */
  private def passedOver(): Vector[EntryId] =
    val now = System.nanoTime()
    skipped.entrySet.asScala.toVector.foreach(e => if e.getValue.longValue <= now then skipped.remove(e.getKey))
    skipped.keySet.asScala.toVector.sortBy(_.value)

  private def passOver(id: EntryId, d: FiniteDuration): Unit =
    skipped.put(id, java.lang.Long.valueOf(System.nanoTime() + d.toNanos))

  /**
   * Starts `leased`'s slot: its lease's renewal and its run, whose thread takes the turn's permit over (`owned`, #3240).
   * Always `true`, for the launch's check. A start that throws removes the slot and stops its renewal first.
   */
  private def launch(leased: LeasedEntry, owned: AtomicBoolean): Boolean =
    val slot = new Slot(leased, System.nanoTime())
    slots.put(slot.entryId, slot)
    Try(startSlot(leased, slot)).failed.foreach { thrown =>
      slot.renewing.set(false)
      // only this slot: the entry may have been taken again by a slot of its own (#3259)
      slots.remove(slot.entryId, slot)
      slot.ended.countDown()
      throw thrown
    }
    owned.set(false)
    true

  private def startSlot(leased: LeasedEntry, slot: Slot): Unit =
    Thread.ofVirtual().name(s"llm4s-worker-lease-${leased.entry.id.value}").start(() => renewLoop(slot))
    Thread.ofVirtual().name(s"llm4s-worker-lease-watch-${leased.entry.id.value}").start(() => leaseWatch(slot))
    Thread.ofVirtual().name(s"llm4s-worker-run-${leased.entry.id.value}").start { () =>
      // The slot is given up however its body ends (#3240): `Try` does not catch a fatal throwable - a guardrail's
      // regex overflowing the stack on a long input, out of memory, a linkage error - which would otherwise leave the
      // slot in place, its permit lost and its lease renewed for good. Renewal stops, so the entry's lease expires and
      // it is taken again; the fatal throwable is logged and still ends this thread.
      // scalafix:off DisableSyntax.NoKeywordFinally
      try
        val done = Try(act(slot, decide(slot)))
        done.failed.foreach(thrown =>
          logger.error(s"Worker $holder: entry ${slot.entryId.value} failed in the worker: $thrown", thrown)
        )
      catch
        case fatal: Throwable =>
          logger.error(s"Worker $holder: entry ${slot.entryId.value} ended its run thread with $fatal", fatal)
          throw fatal
      finally
        slot.renewing.set(false)
        slots.remove(slot.entryId, slot)
        slot.ended.countDown()
        permits.release()
      // scalafix:on DisableSyntax.NoKeywordFinally
    }: Unit

  // ---- the lease ----

  /**
   * Renews `slot`'s lease every `lease.renewEvery` until its run ends: a renewal the queue refuses - the lease is not
   * current, or the entry closed - or none landing for a whole `lease.ttl` cancels the run, which stops at once.
   */
  private def renewLoop(slot: Slot): Unit =
    @tailrec def beat(lastSent: Long): Unit =
      val ended = Try(slot.ended.await(lease.renewEvery.toNanos, TimeUnit.NANOSECONDS)).getOrElse(true)
      if !ended && slot.renewing.get then
        val sent = System.nanoTime()
        queue.renew(slot.lease.get, lease.ttl) match
          case Right(renewed) =>
            slot.lastRenewed.set(sent)
            slot.lease.set(renewed)
            // a cancel or an interrupt asked of the entry since the last renewal (W3)
            renewed.stop.foreach(slot.requestStop)
            beat(sent)
          // a refusal that lands once the slot stopped renewing - its entry closed meanwhile - loses nothing (#3259)
          case Left(_) if !slot.renewing.get => ()
          case Left(error @ (_: QueueError.LeaseLost | _: QueueError.EntryClosed)) =>
            meter.leaseLost(slot.entry.agentId, "refused")
            slot.lost(s"its lease renewal was refused: ${error.message}")
          case Left(error) =>
            if System.nanoTime() - lastSent >= lease.ttl.toNanos then
              meter.leaseLost(slot.entry.agentId, "unrenewed")
              slot.lost(s"no lease renewal landed within ${lease.ttl}: ${error.message}")
            else
              logger.warn(s"Worker $holder: renewing the lease of entry ${slot.entryId.value} failed: ${error.message}")
              beat(lastSent)
    beat(slot.takenAt)

  /**
   * Stops `slot`'s run once no renewal has landed for nearly a whole `lease.ttl` (#3259): by the worker's clock, from
   * the sending of the last renewal that landed (or the take), less [[AgentWorker.leaseWatchMargin]], so the run stops
   * before its lease can lapse and the entry be taken by another worker - also while a renewal is still waiting on a
   * slow store, which [[renewLoop]] alone would notice only once it returned - but never before a renewal is due.
   */
  private def leaseWatch(slot: Slot): Unit =
    val margin = AgentWorker.leaseWatchMargin(lease).toNanos
    @tailrec def watch(): Unit =
      val due   = slot.lastRenewed.get + lease.ttl.toNanos - margin
      val wait  = math.max(due - System.nanoTime(), 0L)
      val ended = Try(slot.ended.await(math.min(wait, lease.renewEvery.toNanos), TimeUnit.NANOSECONDS)).getOrElse(true)
      if !ended && slot.renewing.get && !slot.leaseLost.get then
        if System.nanoTime() - slot.lastRenewed.get >= lease.ttl.toNanos - margin then
          meter.leaseLost(slot.entry.agentId, "unrenewed")
          slot.lost(s"no lease renewal landed within ${lease.ttl}, less a margin")
        else watch()
    watch()

  // ---- one entry ----

  /** What a slot does with its entry once it has decided. */
  private enum Next:
    /** Close the entry with this outcome. */
    case Close(outcome: EntryOutcome)

    /** Give the entry back at once, recording nothing more. */
    case Release

    /**
     * Stop renewing: the entry comes back when its lease expires, by the store's clock. After a recorded attempt the
     * entry is given back with a retry's backoff instead ([[RunQueue.releaseRetry]], #3257), so a failed attempt
     * never comes back sooner than its delay.
     */
    case Expire

    /** Nothing: the store closed the entry, or another worker holds it now. */
    case Leave

  private def act(slot: Slot, next: Next): Unit =
    slot.renewing.set(false)
    if slot.leaseLost.get then ()
    else
      next match
        case Next.Close(outcome) =>
          queue.close(slot.lease.get, outcome) match
            case Right(_) => meter.closed(slot.entry.agentId, outcome)
            case Left(e)  => logger.warn(s"Worker $holder: closing entry ${slot.entryId.value} failed: ${e.message}")
        case Next.Release =>
          // an attempt a drain cut short is given back to the entry, so drains never dead-letter it (#3241)
          val released =
            if slot.drained.get && slot.attemptRecorded.get then queue.releaseDrained(slot.lease.get)
            else queue.release(slot.lease.get)
          released.left.foreach { e =>
            logger.debug(s"Worker $holder: releasing entry ${slot.entryId.value}: ${e.message}")
          }
        case Next.Expire if slot.attemptRecorded.get =>
          // a failed attempt waits out its backoff, which grows with the entry's attempts (#3257)
          val delay = settings.retryAfter(slot.attemptNumber.get, Random.nextDouble())
          queue.releaseRetry(slot.lease.get, delay).left.foreach { e =>
            logger.debug(s"Worker $holder: giving entry ${slot.entryId.value} back for a retry: ${e.message}")
          }
          meter.lapsed(slot.entry.agentId)
        case Next.Expire => meter.lapsed(slot.entry.agentId)
        case Next.Leave  => ()

  private def decide(slot: Slot): Next =
    beforeDecide(slot.entry)
    val entry = slot.entry
    val agent = agents(entry.agentId)
    if slot.leaseLost.get then Next.Leave
    else if slot.drained.get then Next.Release
    else
      // the tenant first (rule 9): probing another tenant's busy thread would defer to its run, which the entry's
      // tenant could then time
      // a thread that cannot be read spends an attempt (#3093); a claim probe that fails does not (#3084)
      read(entry).left.map(Left(_)).flatMap(_ => liveClaim(entry).left.map(Right(_))) match
        case Left(Left(mismatch: GraphError.TenantMismatch)) => unread(entry, mismatch)
        case Left(Left(error)) =>
          unread(entry, error) match
            case Next.Expire => unreadable(slot)
            case next        => next
        case Left(Right(error)) =>
          logger.warn(s"Worker $holder: reading the claim of entry ${entry.id.value}'s thread failed: ${error.message}")
          Next.Expire
        case Right(true) =>
          // a live run holds the thread: defer to it, recording no attempt (W2)
          meter.deferred(entry.agentId, "busy")
          passOver(entry.id, settings.pollInterval)
          Next.Release
        case Right(false) =>
          read(entry) match
            case Left(error) =>
              unread(entry, error) match
                case Next.Expire => unreadable(slot)
                case next        => next
            case Right((admitted, latest)) =>
              val continues = AttemptPlan.of(entry, admitted, latest) match
                case AttemptPlan.Close(_) => Right(())
                case _                    => latest.fold[Result[Unit]](Right(()))(agent.agent.canContinue)
              continues match
                // another agent's thread: no version of this agent ever takes it on, so it fails now (#3256)
                case Left(_: GraphError.RestoreRejected) if latest.exists(_.snapshot.graphId != agent.agent.graphId) =>
                  foreign(entry, latest.get)
                // a stop asked of an entry whose input never ran: nothing to settle, so it is acted on now rather
                // than after the unrunnable wait (#3256)
                case Left(_: GraphError.RestoreRejected)
                    if slot.stop.get.isDefined && admitted.isEmpty && !entry.admitted =>
                  Next.Close(slot.stop.get.get.outcome)
                case Left(rejected: GraphError.RestoreRejected) => unrunnable(slot, rejected)
                case Left(error) =>
                  logger.warn(s"Worker $holder: entry ${entry.id.value}'s thread cannot be read: ${error.message}")
                  unreadable(slot)
                case Right(_) =>
                  slot.stop.get match
                    // a stop asked of an entry no run of ours is running - its worker died: acted on with no attempt
                    case Some(request) => stopped(entry, agent, request, admitted, latest)
                    // its run crashed its worker `maxCrashes` times: dead-lettered, as exhausted attempts are - only
                    // by a worker whose graph can take the thread on, so it can settle it (#3287)
                    case None if entry.crashes >= settings.maxCrashes =>
                      logger.warn(
                        s"Worker $holder: entry ${entry.id.value}'s attempts ended in ${entry.crashes} crashes; closing it"
                      )
                      exhausted(entry, agent)
                    case None => attempt(slot, agent)

  /**
   * Whether a live claim holds `entry`'s thread, by the store's clock: a claim is asked for, as a probe that is given
   * back at once, so the store judges the claim it already holds, and no attempt is recorded for a thread that is busy.
   */
  private def liveClaim(entry: QueueEntry): Result[Boolean] =
    checkpointer.claim(entry.threadId, ClaimRequest(RunId.random(), entry.tenantId, probeTtl)) match
      case Left(_: GraphError.ThreadBusy) => Right(true)
      case Left(error)                    => Left(error)
      // a probe whose release failed may still hold the thread: the run would meet it as ThreadBusy, spending an
      // attempt, so the slot goes on only once the probe is given back
      case Right(probe) => checkpointer.release(entry.threadId, probe.token).map(_ => false)

  /**
   * The run-id lookup of `entry`'s runs, and the thread's latest checkpoint (rule 4) - only if the thread is the
   * entry's tenant's: another tenant's thread is `GraphError.TenantMismatch` naming only the entry's tenant, as the
   * runtime answers it, so nothing of that thread - its graph, its checkpoints - is judged or reaches the entry's
   * outcome (rule 9).
   */
  private def read(entry: QueueEntry): Result[(Option[Checkpoint], Option[Checkpoint])] =
    for
      latest <- checkpointer.latest(entry.threadId).map(_.map(_.checkpoint))
      _ <- latest match
        case Some(c) if c.tenantId != entry.tenantId.map(_.value) =>
          Left(GraphError.TenantMismatch(entry.threadId.value, entry.tenantId.map(_.value)))
        case _ => Right(())
      admitted <- checkpointer.latestOfRuns(entry.threadId, entry.runIds)
    yield admitted -> latest

  /**
   * What a slot does when [[read]] fails: another tenant's thread closes the entry `Failed(RunFailed)` at once, with the
   * tenant-safe refusal; a store error lets the lease lapse, for a later attempt.
   */
  private def unread(entry: QueueEntry, error: LLMError): Next = error match
    case mismatch: GraphError.TenantMismatch =>
      Next.Close(EntryOutcome.Failed(FailureReason.RunFailed(mismatch.message)))
    // a stored row that does not decode reads the same on every attempt: closed at once, not retried (#3264)
    case corrupt: GraphError.StoreCorrupt =>
      logger.warn(s"Worker $holder: entry ${entry.id.value}'s thread cannot be read; closing it: ${corrupt.message}")
      Next.Close(EntryOutcome.Failed(FailureReason.Unrunnable(s"its thread cannot be read: ${corrupt.message}")))
    case _ =>
      logger.warn(s"Worker $holder: reading entry ${entry.id.value}'s thread failed: ${error.message}")
      Next.Expire

  /**
   * An entry whose thread could not be read: the failed read spends one of the entry's attempts (#3093), recorded as an
   * attempt that never touched the thread, before the lease is left to lapse - so a thread that never reads (a
   * checkpoint that does not decode) dead-letters the entry after `maxAttempts`, rather than keeping it, and its thread,
   * open for ever. A store that cannot record the attempt either - it is down - records nothing, and the entry comes
   * back as before.
   */
  private def unreadable(slot: Slot): Next =
    queue.recordAttempt(slot.lease.get, RunId.random()) match
      case Right(AttemptStart.Recorded(entry)) =>
        noteAttempt(slot, entry)
        Next.Expire
      case Right(AttemptStart.Exhausted(entry)) =>
        Next.Close(EntryOutcome.Failed(FailureReason.AttemptsExhausted(entry.attempts.size)))
      case Right(AttemptStart.ThreadDeleted(_)) => Next.Leave
      case Left(_: QueueError)                  => Next.Leave
      case Left(error) =>
        logger.warn(s"Worker $holder: recording a failed read of entry ${slot.entryId.value} failed: ${error.message}")
        Next.Expire

  /**
   * An entry whose thread this worker's graph cannot take on: left for a worker whose graph can, passed over for a
   * while, until it has waited `settings.unrunnableAfter`, by the store's clock, since its submission or its latest
   * attempt; then closed `Failed(Unrunnable)`.
   */
  private def unrunnable(slot: Slot, rejected: GraphError.RestoreRejected): Next =
    val entry = slot.entry
    // the store's clock: the lease's expiry less its ttl is when the store granted or last renewed it
    val storeNow = slot.lease.get.expiresAt.minusNanos(lease.ttl.toNanos)
    val since    = entry.attempts.lastOption.fold(entry.submittedAt)(a => latestOf(a.startedAt, entry.submittedAt))
    if !storeNow.isBefore(since.plusNanos(settings.unrunnableAfter.toNanos)) then
      logger.warn(s"Worker $holder: entry ${entry.id.value} has no worker that can run it; closing it")
      Next.Close(
        EntryOutcome.Failed(
          FailureReason.Unrunnable(
            s"no worker's agent '${entry.agentId.value}' could take the thread on within ${settings.unrunnableAfter}: " +
              rejected.problems.mkString("; ")
          )
        )
      )
    else
      meter.deferred(entry.agentId, "unrunnable")
      passOver(entry.id, lease.ttl)
      Next.Release

  /**
   * An entry for a thread another agent's graph created (`latest` names that graph, #3256): told apart from a version
   * difference, which another worker may run, it is closed `Failed(Unrunnable)` at once - also with a stop asked of
   * it - running nothing, rather than holding the thread's queue for `unrunnableAfter`.
   */
  private def foreign(entry: QueueEntry, latest: Checkpoint): Next =
    logger.warn(s"Worker $holder: entry ${entry.id.value}'s thread belongs to another agent's graph; closing it")
    Next.Close(
      EntryOutcome.Failed(
        FailureReason.Unrunnable(
          s"the thread belongs to graph '${latest.snapshot.graphId}', which agent '${entry.agentId.value}' cannot take on"
        )
      )
    )

  private def attempt(slot: Slot, agent: QueuedAgent): Next =
    beforeAttempt(slot.entry)
    val runId    = RunId.random()
    val recorded = queue.recordAttempt(slot.lease.get, runId)
    recorded.foreach(meter.attempted(agent.id, _))
    recorded match
      case Left(_: QueueError) => Next.Leave
      case Left(error) =>
        logger.warn(s"Worker $holder: recording an attempt at entry ${slot.entryId.value} failed: ${error.message}")
        Next.Expire
      case Right(AttemptStart.ThreadDeleted(_)) => Next.Leave
      case Right(AttemptStart.Exhausted(entry)) => exhausted(entry, agent)
      case Right(AttemptStart.Recorded(entry)) =>
        noteAttempt(slot, entry)
        run(slot, entry, agent, runId)

  /** `slot` recorded an attempt at `entry`, which `AttemptStart.Recorded` answered. */
  private def noteAttempt(slot: Slot, entry: QueueEntry): Unit =
    slot.attemptRecorded.set(true)
    slot.attemptNumber.set(entry.attempts.size)

  /**
   * `entry` has made its `maxAttempts` attempts: closed `Failed(AttemptsExhausted)` - after its thread is settled, if
   * its input was admitted and its run is the thread's incomplete latest - or from the thread's state if it is at rest.
   */
  private def exhausted(entry: QueueEntry, agent: QueuedAgent): Next =
    val dead = EntryOutcome.Failed(FailureReason.AttemptsExhausted(entry.attempts.size))
    read(entry) match
      // a thread that cannot be read cannot be settled either: the entry is dead-lettered as it is (#3093)
      case Left(error) =>
        unread(entry, error) match
          case Next.Expire => Next.Close(dead)
          case next        => next
      case Right((admitted, latest)) =>
        AttemptPlan.of(entry, admitted, latest) match
          case AttemptPlan.Close(outcome) => Next.Close(outcome)
          case AttemptPlan.Recover if admitted.isDefined =>
            val message = s"attempts exhausted: queue entry ${entry.id.value} made ${entry.attempts.size} attempts"
            // as the admitted run, so the entry's followers see the dead letter's RunFailed, and a later take finds the
            // settlement by the entry's run ids (#3259)
            settled(entry, agent, dead, RunOutcome.Failed("AttemptsExhausted", message), ExhaustedResult, admitted)
          case _ => Next.Close(dead)

  /**
   * Settles `entry`'s admitted, incomplete thread - its turn's calls closed with `result`, its run with `outcome`
   * (`Agent.settleQueued`) - then closes the entry with `closing`; a thread busy with another run is given back to try
   * later, and a settlement that fails lets the lease lapse.
   */
  private def settled(
    entry: QueueEntry,
    agent: QueuedAgent,
    closing: EntryOutcome,
    outcome: RunOutcome.Failed,
    result: String,
    admitted: Option[Checkpoint]
  ): Next =
    agent.agent.settleQueued(
      entry.threadId,
      entry.runIds,
      outcome,
      outcome.message,
      result,
      entry.attemptConfig(admitted.fold(RunId.random())(a => RunId(a.runId)))
    ) match
      case Right(_) => Next.Close(closing)
      case Left(_: GraphError.ThreadBusy) =>
        passOver(entry.id, settings.pollInterval)
        Next.Release
      case Left(error) =>
        logger.warn(s"Worker $holder: settling entry ${entry.id.value}'s thread failed: ${error.message}")
        Next.Expire

  /**
   * `entry`, a stop `request` asked of it (W3), once no run of its is running here - the run exited, or none was
   * started - closed from how the thread now is, by the run-id lookup `admitted` and the thread's `latest`:
   *
   *  - the entry's run settled itself as it stopped (`RunHandle.stopSettling`) - its latest checkpoint is the stop's
   *    `Failed` one: closed as the request says, `Cancelled` or `Interrupted`;
   *  - the thread is at rest otherwise - the run reached rest before the stop reached it, or the thread moved on: closed
   *    with that outcome, as [[AttemptPlan]] gives it;
   *  - the entry's run is the thread's incomplete latest - its worker died, or the run could not settle itself (its
   *    claim was lost, or its settling commit failed): settled here under a claim of its own (`Agent.settleQueued`,
   *    with the same synthetic results and outcome), then closed as the request says; a thread busy with another
   *    run is given back to try later;
   *  - the entry's input was never admitted: closed as the request says, the thread untouched.
   */
  private def stopped(
    entry: QueueEntry,
    agent: QueuedAgent,
    request: StopRequest,
    admitted: Option[Checkpoint],
    latest: Option[Checkpoint],
    drained: Boolean = false
  ): Next =
    settledByStop(entry, admitted, latest, request) match
      case Some(outcome) => Next.Close(outcome)
      case None =>
        AttemptPlan.of(entry, admitted, latest) match
          case AttemptPlan.Close(outcome) => Next.Close(outcome)
          // a run the drain cancelled - a plain cancel, which withdrew the stop's settlement and may have cut a tool
          // call - is given back for recovery, never settled as if the stop had ended it (Codex, round 4)
          case AttemptPlan.Recover if drained => Next.Release
          case AttemptPlan.Recover if admitted.isDefined =>
            val (result, outcome) = settlementOf(request)
            agent.agent.settleQueued(
              entry.threadId,
              entry.runIds,
              outcome,
              outcome.message,
              result,
              // as the run it settles, so the entry's run-id lookup finds the settlement however the thread moves on
              entry.attemptConfig(admitted.fold(RunId.random())(a => RunId(a.runId)))
            ) match
              case Right(_) => Next.Close(request.outcome)
              case Left(_: GraphError.ThreadBusy) =>
                passOver(entry.id, settings.pollInterval)
                Next.Release
              case Left(error) =>
                logger.warn(
                  s"Worker $holder: settling stopped entry ${entry.id.value}'s thread failed: ${error.message}"
                )
                Next.Expire
          case _ => Next.Close(request.outcome)

  /** The attempt `runId` at `entry`, recorded: acts on [[AttemptPlan]], and on how the run it starts ends. */
  private def run(slot: Slot, entry: QueueEntry, agent: QueuedAgent, runId: RunId): Next =
    read(entry) match
      case Left(error)               => unread(entry, error)
      case Right((admitted, latest)) =>
        // its run id, the entry's tenant and the submitter's trace context, so every attempt is in one trace
        val config = entry.attemptConfig(runId)
        val plan   = AttemptPlan.of(entry, admitted, latest)
        meter.planned(entry.agentId, plan)
        val begun: Either[Next, Result[AgentRun]] = (plan, slot.stop.get) match
          // a stop asked since the take: acted on before a run starts (W3)
          case (_, Some(request))              => Left(stopped(entry, agent, request, admitted, latest))
          case (AttemptPlan.Close(outcome), _) => Left(Next.Close(outcome))
          case (AttemptPlan.Recover, _)        => Right(agent.agent.startRecover(entry.threadId, config))
          case (AttemptPlan.Start, _) =>
            Right(entry.input match
              case QueuedInput.Start(input) =>
                // admitted now: a mark inside a start's input is not trusted (#3258)
                agent
                  .input(input)
                  .map(QueuedAgent.unadmitted)
                  .flatMap(agent.agent.startQueued(entry.threadId, _, config))
              case QueuedInput.Admitted(input) =>
                // its submitter admitted it (#2854): `Agent.admit`, then `QueuedInput.admitted`
                QueuedAgent.admittedInput(input).flatMap(agent.agent.startQueued(entry.threadId, _, config))
              case QueuedInput.Resume(answers) => agent.agent.startResume(entry.threadId, answers, config)
              case QueuedInput.Recover         => agent.agent.startRecover(entry.threadId, config)
              // a take closes an entry it cannot read (#3091); one read so here is never run
              case QueuedInput.Unreadable(problem) => Left(ValidationError("queue.input", problem))
            )
        begun match
          case Left(next)                            => next
          case Right(Left(_: GraphError.ThreadBusy)) =>
            // a direct run took the thread between the probe and the admission: try again later
            passOver(entry.id, settings.pollInterval)
            Next.Release
          case Right(Left(_: CancelledError)) => Next.Release
          case Right(Left(error)) if AgentWorker.admissionTransient(error) =>
            logger.warn(s"Worker $holder: entry ${entry.id.value} could not be admitted: ${error.message}")
            Next.Expire
          case Right(Left(error)) => Next.Close(EntryOutcome.Failed(FailureReason.RunFailed(error.message)))
          case Right(Right(running)) =>
            slot.running(running)
            val result = running.await()
            ended(slot, entry, agent, result)

  /**
   * After the attempt's run has exited: a run a stop was asked of closes as [[stopped]] says; otherwise the entry
   * closes from the thread's state when the run reached rest, a run the drain cancelled is given back at once, and any
   * other is left for its lease to expire, so a later attempt recovers it.
   */
  private def ended(slot: Slot, entry: QueueEntry, agent: QueuedAgent, result: Result[?]): Next =
    if slot.leaseLost.get then Next.Leave
    else
      // read the entry again: its `admitted` mark may have been set by the run's commit and its checkpoint retracted,
      // and a stop may have been asked of it since the last renewal
      val now = queue.entry(entry.tenantId, entry.id).toOption.getOrElse(entry)
      val stop = (slot.stop.get, now.stopRequest) match
        case (cancel @ Some(_: StopRequest.Cancel), _) => cancel
        case (_, Some(asked))                          => Some(asked)
        case (own, None)                               => own
      read(now) match
        case Left(error) => unread(now, error)
        case Right((admitted, latest)) if stop.isDefined =>
          stopped(now, agent, stop.get, admitted, latest, slot.drained.get)
        case Right((admitted, latest)) =>
          AttemptPlan.of(now, admitted, latest) match
            case AttemptPlan.Close(outcome) => Next.Close(outcome)
            case _ if slot.drained.get      => Next.Release
            // a failure no retry can mend - the provider refused the credentials or the request - is not retried: the
            // thread is settled and the entry closed (#3257)
            case AttemptPlan.Recover if admitted.isDefined && result.left.exists(AgentWorker.permanent) =>
              val error   = result.left.toOption.get
              val message = s"the run failed with an error no retry can mend: ${error.message}"
              logger.warn(s"Worker $holder: the run of entry ${entry.id.value} failed for good: ${error.message}")
              settled(
                now,
                agent,
                EntryOutcome.Failed(FailureReason.RunFailed(error.message)),
                RunOutcome.Failed("RunFailed", message),
                FailedResult,
                admitted
              )
            case _ =>
              result.left.foreach(e =>
                logger.info(
                  s"Worker $holder: the run of entry ${entry.id.value} failed; it will be retried: ${e.message}"
                )
              )
              Next.Expire

  // ---- retention ----

  private def sweepLoop(every: FiniteDuration): Unit =
    @tailrec def next(): Unit =
      pause(every)
      if !stopRequested then
        // a pass that throws - a third-party store's - is logged and the schedule goes on (#3240)
        Try(sweepOnce()).toEither match
          case Right(pass) =>
            pass.left.foreach(e => logger.warn(s"Worker $holder: the retention sweep failed: ${e.message}"))
          case Left(thrown) => logger.warn(s"Worker $holder: the retention sweep threw: $thrown", thrown)
        next()
    next()

  /**
   * One pass of the retention sweep, if no other instance is sweeping the store: every page of `Checkpointer.sweep` by
   * `settings.sweep`, its guard keeping each open entry's runs and its thread's tombstone ([[RunQueue.openRuns]]),
   * then every closed entry past the ticket lifetime (`RunQueue.reclaim`) - also when a page of the sweep failed, so
   * one failing page never keeps the queue's closed entries, inputs included, past their lifetime. Other instances are kept out by a store
   * claim on a reserved thread id, held and renewed while the pass runs; a pass that loses it stops.
   */
  private[service] def sweepOnce(): Result[SweepReport] =
    val pass = sweepPass()
    meter.swept(pass)
    pass

  private def sweepPass(): Result[SweepReport] =
    checkpointer.claim(SweepLock, ClaimRequest(RunId.random(), None, lease.ttl)) match
      case Left(_: GraphError.ThreadBusy) => Right(SweepReport(0, 0, 0, skipped = true))
      case Left(error)                    => Left(error)
      case Right(claim) =>
        val guard: SweepGuard = threads => queue.openRuns(threads)
        def held: Boolean     = checkpointer.renew(SweepLock, claim.token, lease.ttl).isRight
        @tailrec def pages(after: Option[ThreadId], examined: Int, tombstones: Int): Result[(Int, Int)] =
          checkpointer.sweep(settings.sweep, after, guard) match
            case Left(error) => Left(error)
            case Right(page) =>
              val (e, t) = (examined + page.examined, tombstones + page.reclaimed)
              page.next match
                case Some(cursor) if !stopRequested && held => pages(Some(cursor), e, t)
                case _                                      => Right(e -> t)
        @tailrec def reclaimed(total: Int): Result[Int] =
          queue.reclaim(queueSettings.ticketLifetime, settings.sweep.batchSize) match
            case Left(error)                                                         => Left(error)
            case Right(n) if n == settings.sweep.batchSize && !stopRequested && held => reclaimed(total + n)
            case Right(n)                                                            => Right(total + n)
        // closed entries are reclaimed whether or not the checkpoint sweep got through (#3086): a page that fails
        // must not keep the queue's inputs past their lifetime; the pass reports the sweep's error first
        val swept = pages(None, 0, 0)
        untaken()
        val entries = reclaimed(0)
        val pass = (swept, entries) match
          case (Right((e, t)), Right(n)) => Right(SweepReport(e, t, n, skipped = false))
          case (Left(error), other) =>
            other.left.foreach(e =>
              logger.warn(s"Worker $holder: reclaiming closed queue entries failed: ${e.message}")
            )
            Left(error)
          case (_, Left(error)) => Left(error)
        checkpointer.release(SweepLock, claim.token).left.foreach { e =>
          logger.debug(s"Worker $holder: releasing the sweep's claim: ${e.message}")
        }
        pass

  /**
   * Closes the queue's heads no worker has taken within `settings.unrunnableAfter` of their submission (#3093) - an
   * agent no worker serves - a batch at a time while the sweep holds its claim, counting and logging each.
   */
  private def untaken(): Unit =
    @tailrec def next(): Unit =
      queue.closeUntaken(settings.unrunnableAfter, settings.sweep.batchSize) match
        case Left(error) => logger.warn(s"Worker $holder: closing untaken queue entries failed: ${error.message}")
        case Right(closed) =>
          closed.foreach { e =>
            logger.warn(
              s"Worker $holder: closed queue entry ${e.id.value}: no worker took it within ${settings.unrunnableAfter} " +
                s"(agent '${e.agentId.value}')"
            )
            e.outcome.foreach(meter.closed(e.agentId, _))
          }
          if closed.size == settings.sweep.batchSize && !stopRequested then next()
    next()

  /** One entry the worker took: its lease, its run once started, and how it is being stopped. */
  final private class Slot(leased: LeasedEntry, val takenAt: Long):
    val entry: QueueEntry             = leased.entry
    val entryId: EntryId              = leased.entry.id
    val lease: AtomicReference[Lease] = new AtomicReference(leased.lease)
    val renewing: AtomicBoolean       = new AtomicBoolean(true)
    val leaseLost: AtomicBoolean      = new AtomicBoolean(false)
    val drained: AtomicBoolean        = new AtomicBoolean(false)

    /** When the last renewal that landed was sent (`System.nanoTime`), or the take: what [[leaseWatch]] times from. */
    val lastRenewed: AtomicLong = new AtomicLong(takenAt)

    /** This slot recorded an attempt at its entry: one a drain that cuts it gives back (#3241). */
    val attemptRecorded: AtomicBoolean = new AtomicBoolean(false)

    /** How many attempts the entry has made with this slot's: what its retry's backoff grows with (#3257). */
    val attemptNumber: AtomicInteger = new AtomicInteger(0)
    val ended: CountDownLatch        = new CountDownLatch(1)
    private val run                  = new AtomicReference[Option[AgentRun]](None)

    /** The stop asked of the entry (W3), from its take and its renewals: a cancel is never replaced by an interrupt. */
    val stop: AtomicReference[Option[StopRequest]] = new AtomicReference(leased.entry.stopRequest)
    private val applied                            = new AtomicReference[Option[StopRequest]](None)

    /** The attempt's run has started: cancelled at once if the lease was lost or the drain cancelled it meanwhile. */
    def running(r: AgentRun): Unit =
      run.set(Some(r))
      if leaseLost.get || drained.get then r.cancel()
      else applyStop(r)

    /** A stop asked of the entry: recorded, and applied to its run if one is running. */
    def requestStop(request: StopRequest): Unit =
      stop.updateAndGet {
        case cancel @ Some(_: StopRequest.Cancel) => cancel
        case _                                    => Some(request)
      }: Unit
      run.get.foreach(applyStop)

    /**
     * Stops `r` as the recorded stop asks, settling it as it stops (`AgentRun.stopSettling`): once per request, and an
     * interrupt applied before is followed by a cancel, which cuts sooner. One at a time, each reading the request
     * current then, so a stale request never overwrites a newer one applied concurrently (Codex, round 3).
     */
    private def applyStop(r: AgentRun): Unit = withLock(applying) {
      stop.get.foreach { request =>
        val before = applied.getAndSet(Some(request))
        // a cancel is final; an interrupt is replaced by a cancel, which cuts sooner, or by a later interrupt, whose
        // entry the settlement must name
        val needed = before match
          case None                           => true
          case Some(_: StopRequest.Interrupt) => !before.contains(request)
          case Some(_)                        => false
        if needed then
          logger.info(s"Worker $holder: stopping the run of entry ${entryId.value} (${request.outcome.state})")
          val (result, outcome) = settlementOf(request)
          r.stopSettling(result, outcome, atBoundary = request.isInstanceOf[StopRequest.Interrupt])
      }
    }

    /** Serialises [[applyStop]]. */
    private val applying = new java.util.concurrent.locks.ReentrantLock()

    /** The lease is gone: the run is cancelled, and nothing more is written under the lease. */
    def lost(why: String): Unit =
      leaseLost.set(true)
      renewing.set(false)
      logger.warn(s"Worker $holder: lost the lease of entry ${entryId.value} ($why); cancelling its run")
      run.get.foreach(_.cancel())

    /** The drain's cancel: the run is cancelled, and the entry given back once it has exited. */
    def cancelForDrain(): Unit =
      drained.set(true)
      onDrained(entryId)
      run.get.foreach(_.cancel())

@Experimental
object AgentWorker:
  private val logger = LoggerFactory.getLogger(classOf[AgentWorker])

  /** How long the claim a worker asks for to judge whether a thread is busy lasts, if its release does not land. */
  private val ProbeTtl: FiniteDuration = 5.seconds

  /** The most takes one turn of the loop makes going on past passed-over heads before it pauses (#3096). */
  private val MaxTakeRounds: Int = 16

  /** The reserved thread id whose claim keeps two instances from sweeping one store at once. */
  val SweepLock: ThreadId = ThreadId("llm4s-worker-retention-sweep") // in ThreadId.Reserved: no run takes it (#3239)

  /** The reserved thread id [[AgentWorker.health]] reads the store at: it has no checkpoints. */
  val HealthProbe: ThreadId = ThreadId("llm4s-worker-health") // in ThreadId.Reserved

  /** The synthetic result a tool call left unanswered gets when an exhausted entry's thread is settled. */
  val ExhaustedResult: String = "cancelled: the run's attempts ran out before this tool call returned a result"

  /** The synthetic result of a tool call left open by a run that failed for good, with an error no retry mends (#3257). */
  val FailedResult: String =
    "cancelled: the run failed before this tool call returned a result, and will not be retried"

  /** The synthetic result a tool call left unanswered gets when a cancelled entry's run is settled (W3). */
  val CancelledResult: String = "cancelled: the run was cancelled before this tool call returned a result"

  /** The synthetic result a tool call not yet started gets when an interrupted entry's run is settled (W3). */
  val InterruptedResult: String = "interrupted: the run was interrupted by a new input before this tool call ran"

  /** The kind of the `RunOutcome.Failed` a cancelled entry's thread is settled with (W3). */
  val CancelledKind: String = "Cancelled"

  /** The kind of the `RunOutcome.Failed` an interrupted entry's thread is settled with (W3). */
  val InterruptedKind: String = "Interrupted"

  /**
   * Whether an attempt whose run could not be admitted is worth another attempt (#3084), its lease left to lapse: a
   * retryable failure, one that only needs time (an open circuit) or a fresh read (a concurrent write), or the store
   * failing as the run is admitted - a `ProcessingError` from the checkpointer (a call timeout, a pool's connection
   * timeout, a busy file), a claim's commit the store refused ([[GraphError.CheckpointWriteFailed]]) or gave up on
   * ([[GraphError.ClaimLost]]), or a throwable from it ([[GraphError.RunCrashed]]). None is the run's own refusal of the
   * input, so the entry is not closed on it: its attempts, bounded by `maxAttempts`, decide. Any other refusal - the
   * thread suspended, at rest, another tenant's, an input that does not validate - closes the entry
   * `Failed(RunFailed)`.
   */
  /**
   * Whether `error` - a run's failure - is one no retry can mend (#3257): a model call's (`GraphError.NodeFailed`) that
   * the provider refused for its credentials, its configuration, its content, its length or its model. Anything else,
   * a tool's failure included, is retried.
   */
  private[service] def permanent(error: LLMError): Boolean = error match
    case GraphError.NodeFailed(_, _, cause) => permanent(cause)
    case _: AuthenticationError | _: ConfigurationError | _: ContentFilteredError | _: ContextLengthError |
        _: InvalidInputError | _: ModelNotFoundError =>
      true
    case _ => false

  /**
   * How long before a lease's ttl runs out, from the sending of its last renewal that landed, the lease watch stops the
   * run (#3259): a tenth of the ttl, but at most half the time between a renewal being due (`renewEvery`) and the
   * lease lapsing, so the watch never fires before the first renewal of a healthy run is sent, whatever the policy -
   * `LeasePolicy` keeps `renewEvery` below `ttl`, so the margin is always positive.
   */
  private[service] def leaseWatchMargin(lease: LeasePolicy): FiniteDuration =
    val slack = (lease.ttl - lease.renewEvery) / 2
    (lease.ttl / 10).min(slack)

  private[service] def admissionTransient(error: LLMError): Boolean = error match
    case _: ProcessingError | _: CircuitOpenError | _: OptimisticLockFailure                      => true
    case _: GraphError.CheckpointWriteFailed | _: GraphError.ClaimLost | _: GraphError.RunCrashed => true
    // the runtime already sent the claim commit again with its id (#3262), and the next attempt reads the thread
    // again; a row that does not decode, or a closed store, is not (#3264)
    case _: GraphError.CommitOutcomeUnknown                     => true
    case _: GraphError.StoreCorrupt | _: GraphError.StoreClosed => false
    case other                                                  => other.isRetryable

  /** The synthetic tool result and the outcome a run stopped by `request` is settled with. */
  private def settlementOf(request: StopRequest): (String, RunOutcome.Failed) = request match
    case StopRequest.Cancel(reason) =>
      val why = reason match
        case CancelReason.Requested(note) => note.fold("the run was cancelled")(n => s"the run was cancelled: $n")
        case CancelReason.ThreadDeleted   => "the run was cancelled: its thread is being deleted"
      CancelledResult -> RunOutcome.Failed(CancelledKind, why)
    case StopRequest.Interrupt(by) =>
      InterruptedResult -> RunOutcome.Failed(InterruptedKind, s"$InterruptedBy${by.value}")

  /**
   * Whether `latest` is the `Failed` checkpoint a stop settled `entry`'s run with: committed by one of its runs as the run
   * stopped, or - by the worker's own settle - over the entry's run's checkpoint `admitted`.
   */
  private def settledByStop(
    entry: QueueEntry,
    admitted: Option[Checkpoint],
    latest: Option[Checkpoint],
    request: StopRequest
  ): Option[EntryOutcome] =
    // the thread's latest, settled by the run or by the worker's fallback over the run's checkpoint; or the entry's own
    // newest checkpoint, the run's settlement, once a direct run has taken the thread on past it (Codex, round 4)
    val ownLatest = latest.filter(c =>
      entry.runIds.contains(RunId(c.runId)) || (admitted.isDefined && c.parent == admitted.map(_.id))
    )
    ownLatest.orElse(admitted).flatMap { c =>
      if c.status != CheckpointStatus.Failed then None
      else
        // the outcome of the stop the checkpoint records, which a later request cannot replace (Codex, round 2): a
        // cancel is never replaced, so it is the request's; an interrupt names its entry in the outcome
        c.outcome.collect {
          case RunOutcome.Failed(CancelledKind, _) =>
            request match
              case StopRequest.Cancel(reason) => EntryOutcome.Cancelled(reason)
              case _                          => EntryOutcome.Cancelled(CancelReason.Requested(None))
          case RunOutcome.Failed(InterruptedKind, message) =>
            EntryOutcome.Interrupted(
              message
                .stripPrefix(InterruptedBy)
                .toLongOption
                .map(EntryId.unsafe)
                .orElse(request match
                  case StopRequest.Interrupt(by) => Some(by)
                  case _                         => None
                )
            )
        }
    }

  /** How the outcome of a thread an interrupt settled names the interrupting entry, its id following. */
  private[service] val InterruptedBy = "the run was interrupted by queue entry "

  /**
   * A worker that runs `queue`'s entries for `agents` - each an id the entries name, its runtime over `checkpointer`,
   * the store `queue` is in - with `settings`, holding leases by `queueSettings.lease` and reclaiming closed entries
   * after `queueSettings.ticketLifetime`, recording its metrics into `metrics` (none by default). Refuses no agents,
   * and two with one id (`ValidationError`).
   */
  def apply(
    queue: RunQueue,
    checkpointer: Checkpointer,
    agents: Seq[QueuedAgent],
    settings: WorkerSettings = WorkerSettings.default,
    queueSettings: RunQueueSettings = RunQueueSettings.default,
    metrics: MetricsCollector = MetricsCollector.noop
  ): Result[AgentWorker] =
    val repeated = agents.groupBy(_.id).collect { case (id, as) if as.size > 1 => id.value }.toVector.sorted
    if agents.isEmpty then Left(ValidationError("agents", "a worker needs at least one agent"))
    else if repeated.nonEmpty then Left(ValidationError("agents", s"agent ids given twice: ${repeated.mkString(", ")}"))
    else
      Right(
        new AgentWorker(
          queue,
          checkpointer,
          agents.map(a => a.id -> a).toMap,
          settings,
          queueSettings,
          new QueueMetrics(metrics),
          ProbeTtl
        )
      )

  /** Whether `latch` opened by `deadline`; an interrupt ends the wait early and is recorded in `interrupted`. */
  private def awaitLatch(latch: CountDownLatch, deadline: Long, interrupted: AtomicBoolean): Boolean =
    CancelledError
      .catchInterrupt(latch.await(math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
      .fold(_ => { interrupted.set(true); latch.getCount == 0 }, identity)

  private def latestOf(a: Instant, b: Instant): Instant = if a.isAfter(b) then a else b
