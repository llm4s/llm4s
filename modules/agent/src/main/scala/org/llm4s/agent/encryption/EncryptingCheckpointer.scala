package org.llm4s.agent.encryption

import org.llm4s.agent.graph.*
import org.llm4s.annotation.Experimental
import org.llm4s.types.Result

import scala.concurrent.duration.FiniteDuration

/**
 * A [[org.llm4s.agent.graph.Checkpointer Checkpointer]] that encrypts what `inner` stores, with keys from `keys`
 * (#2449; spec `docs/superpowers/specs/2026-11-22-checkpoint-encryption-design.md`). It works over any store - it is
 * `CheckpointerContract` that checks it - so give it to every runtime and worker in place of the store, and wrap the
 * store's run queue with [[EncryptingRunQueue]] over the same keys:
 *
 * {{{
 * for
 *   store <- CheckpointerConfigLoader.open()            // llm4s.agent.checkpointer
 *   queue <- store.runQueue
 *   key   <- EncryptionKey.fromBase64(KeyId("2026-11"), keyFromYourSecretStore)
 *   keys         = StaticKeySource(key)
 *   checkpointer = MeteredCheckpointer(EncryptingCheckpointer(store.checkpointer, keys), metrics)
 *   agent  <- Agent.builder("assistant", client).withRuntime(new GraphRuntime(checkpointer)).build()
 *   worker <- AgentWorker(EncryptingRunQueue(queue, keys), checkpointer, Seq(QueuedAgent(agent)), metrics = metrics)
 * yield worker
 * }}}
 *
 * '''What is encrypted''' - every value the application's codecs wrote: a checkpoint's state values, its pending
 * tasks' inputs and replayed routes, and its parked questions; a pending write's updates, route payloads and
 * question; a custom event's payload; an effect record's outcome and presumed outcome; and the error text of a
 * settled run's outcome (#2853) - a `RunOutcome.Failed`'s message and a `RunOutcome.OutputInvalid`'s errors, which
 * can quote a tool's result or the model's answer.
 *
 * '''What stays in plain''', because the store orders, fences, lists or prunes by it: thread, run, checkpoint, task,
 * node, state-key, interrupt and tenant ids; statuses, timestamps and which way a run settled - an outcome's case,
 * a blocking guardrail's name and a failure's kind; the graph's id, version, fingerprint
 * and shape; fencing tokens and sequence numbers; thread metadata; trace contexts; lineages, effect keys and the
 * digests recorded beside a value (an unkeyed digest lets someone who can guess a value confirm the guess); the
 * built-in events, which hold ids, counts, token usage and failure messages; and the size of every encrypted value.
 *
 * Each value is sealed on its own with AES-256-GCM under a subkey of its thread, bound to its key id, its thread and
 * its place - for a checkpoint's values, the tenant and checkpoint id too - so one moved to another thread, tenant,
 * checkpoint or field does not open. A read that cannot open a value is a `Left` ([[EncryptionError]]): it never
 * returns the stored value in its place. A thread's key is its tenant's ([[EncryptionKeySource.current]]), taken from
 * the commit's checkpoint, or for a commit with none from the thread's latest one.
 *
 * Stack [[org.llm4s.agent.metrics.MeteredCheckpointer MeteredCheckpointer]] outside it, as above: it then times
 * commits with their encryption, and reads the child-task events it counts before they are sealed.
 */
@Experimental
final class EncryptingCheckpointer private (
  val inner: Checkpointer,
  keys: EncryptionKeySource,
  settings: EncryptionSettings
) extends Checkpointer:
  import EncryptingCheckpointer.*
  import PayloadCipher.{ traverse, Codec }

  /** Each thread's tenant, by the claim it was read under: what a commit with no checkpoint is keyed by. */
  private val tenants = new java.util.LinkedHashMap[String, (Long, Option[String])](16, 0.75f, false):
    override def removeEldestEntry(eldest: java.util.Map.Entry[String, (Long, Option[String])]): Boolean =
      size() > TenantCacheLimit

  private def remember(threadId: ThreadId, token: FencingToken, tenant: Option[String]): Unit =
    tenants.synchronized(tenants.put(threadId.value, token.value -> tenant)): Unit

  private def forget(threadId: ThreadId): Unit = tenants.synchronized(tenants.remove(threadId.value)): Unit

  /**
   * The tenant whose key `commit` is sealed with: its checkpoint's, or the thread's latest checkpoint's. A thread's
   * tenant cannot change under a claim except by that claim's own commits, so it is read once per claim.
   */
  private def tenantOf(threadId: ThreadId, commit: Commit): Result[Option[String]] =
    commit.checkpoint match
      case Some(checkpoint) => Right(checkpoint.tenantId)
      case None =>
        tenants.synchronized(Option(tenants.get(threadId.value))).filter(_._1 == commit.token.value) match
          case Some((_, tenant)) => Right(tenant)
          case None =>
            inner.owner(threadId).map { owner =>
              owner.foreach(o => remember(threadId, commit.token, o.tenantId))
              owner.flatMap(_.tenantId)
            }

  private def cipher(threadId: ThreadId) = PayloadCipher.ofThread(threadId, keys, settings)

  // ---- writes ----

  def commit(threadId: ThreadId, commit: Commit): Result[Vector[EventRecord]] =
    if !holdsPayload(commit) then inner.commit(threadId, commit)
    else
      val thread = cipher(threadId)
      for
        tenant <- tenantOf(threadId, commit)
        key    <- keys.current(tenant.map(TenantId(_)))
        seal = (place: Vector[String], value: ujson.Value) => thread.seal(key, place, value)
        checkpoint <- commit.checkpoint.fold[Result[Option[Checkpoint]]](Right(None))(c =>
          checkpointed(seal, c, sealing = true).map(Some(_))
        )
        writes <- traverse(commit.pendingWrites)(written(seal, _))
        events <- traverse(commit.events)(d =>
          evented(seal, d.runId, d.checkpointId, d.taskId, d.nodeId, d.event).map(e => d.withEvent(e))
        )
        effects <- traverse(commit.effects)(effected(seal, _))
        records <- inner.commit(
          threadId,
          commit.withCheckpoint(checkpoint).withPendingWrites(writes).withEvents(events).withEffects(effects)
        )
        _ = commit.checkpoint.foreach(c => remember(threadId, commit.token, c.tenantId))
        opened <- traverse(records)(record(thread.open, _))
      yield opened

  def release(threadId: ThreadId, token: FencingToken): Result[Unit] =
    forget(threadId)
    inner.release(threadId, token)

  def deleteThread(threadId: ThreadId, token: FencingToken, fence: Option[(ThreadId, FencingToken)]): Result[Unit] =
    forget(threadId)
    inner.deleteThread(threadId, token, fence)

  // ---- reads ----

  def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]] =
    inner.latest(threadId).flatMap {
      case None => Right(None)
      case Some(stored) =>
        val open = cipher(threadId).open
        for
          checkpoint <- checkpointed(open, stored.checkpoint, sealing = false)
          writes     <- traverse(stored.pendingWrites)(written(open, _))
        yield Some(StoredCheckpoint(checkpoint, writes))
    }

  def history(threadId: ThreadId, before: Option[String], limit: Int): Result[Vector[Checkpoint]] =
    inner.history(threadId, before, limit).flatMap { found =>
      val open = cipher(threadId).open
      traverse(found)(checkpointed(open, _, sealing = false))
    }

  def checkpoint(threadId: ThreadId, checkpointId: String): Result[Option[Checkpoint]] =
    inner.checkpoint(threadId, checkpointId).flatMap(opened(threadId, _))

  def latestOfRuns(threadId: ThreadId, runIds: Set[RunId]): Result[Option[Checkpoint]] =
    inner.latestOfRuns(threadId, runIds).flatMap(opened(threadId, _))

  private def opened(threadId: ThreadId, found: Option[Checkpoint]): Result[Option[Checkpoint]] =
    found.fold[Result[Option[Checkpoint]]](Right(None))(c =>
      checkpointed(cipher(threadId).open, c, sealing = false).map(Some(_))
    )

  def effect(threadId: ThreadId, key: EffectKey): Result[Option[EffectRecord]] =
    inner.effect(threadId, key).flatMap {
      case None         => Right(None)
      case Some(record) => effected(cipher(threadId).open, record).map(Some(_))
    }

  def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int): Result[Vector[EventRecord]] =
    inner.eventsAfter(threadId, afterSeq, limit).flatMap(records(threadId, _))

  override def awaitEventsAfter(
    threadId: ThreadId,
    afterSeq: Long,
    limit: Int,
    timeout: FiniteDuration
  ): Result[Vector[EventRecord]] =
    inner.awaitEventsAfter(threadId, afterSeq, limit, timeout).flatMap(records(threadId, _))

  private def records(threadId: ThreadId, found: Vector[EventRecord]): Result[Vector[EventRecord]] =
    if found.exists(r => isCustom(r.event)) then
      val open = cipher(threadId).open
      traverse(found)(record(open, _))
    else Right(found)

  // ---- forwarded as they are: nothing they carry is encrypted ----

  def claim(threadId: ThreadId, request: ClaimRequest): Result[RunClaim] = inner.claim(threadId, request)
  def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration): Result[RunClaim] =
    inner.renew(threadId, token, ttl)
  override def owner(threadId: ThreadId): Result[Option[ThreadOwner]]  = inner.owner(threadId)
  def prune(threadId: ThreadId, policy: RetentionPolicy): Result[Unit] = inner.prune(threadId, policy)
  override private[agent] def deleteIdle(threadId: ThreadId, token: FencingToken): Result[Boolean] =
    inner.deleteIdle(threadId, token)
  override private[agent] def pruneKeeping(
    threadId: ThreadId,
    policy: RetentionPolicy,
    keep: Set[RunId]
  ): Result[Unit] =
    inner.pruneKeeping(threadId, policy, keep)
  def children(parent: ThreadId, after: Option[ThreadId], limit: Int): Result[Vector[ChildThread]] =
    inner.children(parent, after, limit)
  def threads(query: ThreadQuery): Result[ThreadPage] = inner.threads(query)
  def incompleteThreads(tenantId: Option[TenantId], after: Option[ThreadCursor], limit: Int): Result[ThreadPage] =
    inner.incompleteThreads(tenantId, after, limit)
  def sweep(policy: SweepPolicy, after: Option[ThreadId], guard: SweepGuard): Result[SweepPage] =
    inner.sweep(policy, after, guard)
  def compactEvents(threadId: ThreadId, beforeSeq: Long): Result[Unit] = inner.compactEvents(threadId, beforeSeq)

  // ---- the store's rewrite capability, through the encryption (#3242) ----

  override private[agent] def effectRecords(threadId: ThreadId): Result[Vector[EffectRecord]] =
    inner.effectRecords(threadId).flatMap { found =>
      val open = cipher(threadId).open
      traverse(found)(effected(open, _))
    }

  /** `rewrite`'s values sealed as a commit seals them - a checkpoint with its tenant's key, the rest with the thread's. */
  override private[agent] def rewrite(threadId: ThreadId, token: FencingToken, rewrite: StoredRewrite): Result[Unit] =
    val thread = cipher(threadId)
    def sealer(tenant: Option[String]): Result[Codec] =
      keys.current(tenant.map(TenantId(_))).map(key => (place, value) => thread.seal(key, place, value))
    for
      owner       <- inner.owner(threadId)
      seal        <- sealer(owner.flatMap(_.tenantId))
      checkpoints <- traverse(rewrite.checkpoints)(c => sealer(c.tenantId).flatMap(checkpointed(_, c, sealing = true)))
      writes <- rewrite.pendingWrites.fold[Result[Option[Vector[PendingWrite]]]](Right(None))(ws =>
        traverse(ws)(written(seal, _)).map(Some(_))
      )
      effects <- traverse(rewrite.effects)(effected(seal, _))
      events  <- traverse(rewrite.events)(record(seal, _))
      _       <- inner.rewrite(threadId, token, StoredRewrite(checkpoints, writes, effects, events))
    yield ()

  // ---- key rotation (#3242) ----

  /**
   * One bounded page of a key scan (#3242): for the threads of the store after `after`, at most `batchSize` of them,
   * how many values each key id seals and how many are stored in plain - every checkpoint of each history, the
   * latest one's pending writes, the effect records and the custom events - read without opening anything, so a key
   * the source no longer holds is reported too. Call it again with each page's `next` until it is `None`, adding the
   * pages' inventories up: a retired key can be dropped once no page counts a value under it and none lists a failed
   * thread, and `plaintextReads` turned off once none counts a plaintext.
   *
   * It visits the threads in the store's sweep order ([[org.llm4s.agent.graph.Checkpointer.sweep Checkpointer.sweep]],
   * asked only for the page's ids: its guard stops it before it changes anything), needs no claim, and changes
   * nothing. A thread written meanwhile is counted as it was read. `batchSize` is 1 to `SweepPolicy.MaxBatchSize`.
   */
  def scanKeys(after: Option[ThreadId], batchSize: Int = SweepPolicy.DefaultBatchSize): Result[KeyScanPage] =
    listed(after, batchSize).map { (page, next) =>
      val found = page.map(t => t -> rowsOf(t).flatMap(inventoryOf(t, _)))
      KeyScanPage(
        page.size,
        found.collect { case (_, Right(inventory)) => inventory }.foldLeft(KeyInventory.empty)(_ ++ _),
        found.collect { case (t, Left(error)) => t -> error }.toMap,
        next
      )
    }

  /**
   * One bounded page of a rewrap (#3242): re-seals, under the key each thread is written with now
   * ([[EncryptionKeySource.current]]), every value of the threads after `after` that is sealed under another key or
   * stored in plain - each checkpoint of its history, the latest one's pending writes, its effect records and its
   * custom events - in place. Ids, sequence numbers, positions and commit times stay as they were, and every value
   * opens to what it held, so `latest`, `history`, `recover`, `resume` and a replay see the thread exactly as before.
   *
   * Each thread to change is claimed first, as a run would claim it, so a live run is never raced: a thread a run
   * holds is left as it is and listed in `busy`, for a later call; while the rewrap holds a thread, a run asking for
   * it is refused `ThreadBusy` and retries as it would for any run. A thread already sealed under its current key is
   * read, not claimed or written. So a rewrap is idempotent, and safe to stop and run again from any cursor: the next
   * call finds only what is left. A plaintext value is re-sealed only with `plaintextReads` on, as it is read; with it
   * off the thread fails with `NotEncrypted`, listed in `failed` with every other thread it could not finish.
   *
   * A call visits at most `policy.batchSize` threads for about `policy.budget`, finishing the thread it is in, and
   * hands back the cursor to call again with until it is `None`. Then run [[scanKeys]] over the store: a retired key
   * is droppable once it counts nothing under it and nothing failed - and once every entry of an
   * [[EncryptingRunQueue]] over the same keys submitted before the rotation has closed, for neither visits the queue.
   * Needs every key the store's values name.
   */
  def rewrap(after: Option[ThreadId], policy: RewrapPolicy = RewrapPolicy()): Result[RewrapPage] =
    listed(after, policy.batchSize).flatMap { (page, next) =>
      val deadline  = System.nanoTime() + policy.budget.toNanos
      var examined  = 0
      var rewrapped = 0
      var rows      = 0L
      val busy      = Vector.newBuilder[ThreadId]
      val failed    = Map.newBuilder[ThreadId, org.llm4s.error.LLMError]
      var cursor    = next
      var cancelled = Option.empty[org.llm4s.error.LLMError]
      val threads   = page.iterator
      // a call always finishes the thread it is in, then stops once its budget is spent
      while cancelled.isEmpty && threads.hasNext && (examined == 0 || System.nanoTime() - deadline < 0) do
        val threadId = threads.next()
        rewrapThread(threadId, policy) match
          case Left(stop: org.llm4s.error.CancelledError) => cancelled = Some(stop)
          case Right(Rewrapped.Clean)                     => ()
          case Right(Rewrapped.Busy)                      => busy += threadId
          case Right(Rewrapped.Resealed(n)) =>
            rewrapped += 1
            rows += n
          case Left(error) => failed += threadId -> error
        examined += 1
        if threads.hasNext then cursor = Some(threadId)
      if !threads.hasNext then cursor = next
      cancelled.toLeft(RewrapPage(examined, rewrapped, rows, busy.result(), failed.result(), cursor))
    }

  /**
   * Everything of a thread that holds a sealed value, as the store holds it - also of a thread with no checkpoint,
   * whose commits of effect records or custom events alone are sealed as well.
   */
  private def rowsOf(threadId: ThreadId): Result[Rows] =
    for
      latest <- inner.latest(threadId)
      history <- latest.fold[Result[Vector[Checkpoint]]](Right(Vector.empty))(_ =>
        wholeHistory(threadId, None, Vector.empty)
      )
      effects <- inner.effectRecords(threadId)
      events  <- customEvents(threadId, 0L, Vector.empty)
    yield Rows(latest, history, effects, events)

  @scala.annotation.tailrec
  private def wholeHistory(
    threadId: ThreadId,
    before: Option[String],
    done: Vector[Checkpoint]
  ): Result[Vector[Checkpoint]] =
    inner.history(threadId, before, RowsPerCall) match
      case Left(error)                            => Left(error)
      case Right(page) if page.size < RowsPerCall => Right(done ++ page)
      case Right(page)                            => wholeHistory(threadId, page.lastOption.map(_.id), done ++ page)

  @scala.annotation.tailrec
  private def customEvents(threadId: ThreadId, after: Long, done: Vector[EventRecord]): Result[Vector[EventRecord]] =
    inner.eventsAfter(threadId, after, RowsPerCall) match
      // compacted: the log starts at its floor
      case Left(GraphError.ReplayUnavailable(_, earliest)) if after < earliest - 1 =>
        customEvents(threadId, earliest - 1, done)
      case Left(error)                 => Left(error)
      case Right(page) if page.isEmpty => Right(done)
      case Right(page) => customEvents(threadId, page.last.seq, done ++ page.filter(r => isCustom(r.event)))

  /** What `rows` holds, by key id, without opening anything. */
  private def inventoryOf(threadId: ThreadId, rows: Rows): Result[KeyInventory] =
    val counted = Counted(threadId)
    for
      _ <- traverse(rows.history)(checkpointed(counted, _, sealing = false))
      _ <- traverse(rows.pendingWrites)(written(counted, _))
      _ <- traverse(rows.effects)(effected(counted, _))
      _ <- traverse(rows.events)(record(counted, _))
    yield counted.inventory

  /**
   * The rows of `rows` to re-seal, re-sealed: each that holds a value under a key other than the one it is written
   * with now, or in plain. The pending writes are replaced one for one, so all of them, if any is.
   */
  private def planned(threadId: ThreadId, rows: Rows): Result[StoredRewrite] =
    val thread                            = cipher(threadId)
    val open                              = thread.open
    def keyOf(tenant: Option[String])     = keys.current(tenant.map(TenantId(_)))
    def sealer(key: EncryptionKey): Codec = (place, value) => thread.seal(key, place, value)
    def current(key: EncryptionKey)(count: Codec => Result[Any]): Result[Boolean] =
      val counted = Counted(threadId)
      count(counted).map(_ => counted.inventory.onlyUnder(Set(key.id)))
    def resealed[A](key: EncryptionKey, item: A)(through: (Codec, A, Boolean) => Result[A]): Result[Option[A]] =
      current(key)(through(_, item, false)).flatMap { fresh =>
        if fresh then Right(None)
        else through(open, item, false).flatMap(through(sealer(key), _, true)).map(Some(_))
      }
    val tenant = rows.tenant
    for
      threadKey <- keyOf(tenant)
      checkpoints <- traverse(rows.history)(c =>
        keyOf(c.tenantId).flatMap(resealed(_, c)((codec, c0, sealing) => checkpointed(codec, c0, sealing)))
      )
      writes <- traverse(rows.pendingWrites)(w =>
        resealed(threadKey, w)((codec, w0, _) => written(codec, w0)).map(_.toRight(w))
      )
      effects <- traverse(rows.effects)(e => resealed(threadKey, e)((codec, e0, _) => effected(codec, e0)))
      events  <- traverse(rows.events)(r => resealed(threadKey, r)((codec, r0, _) => record(codec, r0)))
    yield StoredRewrite(
      checkpoints.flatten,
      Option.when(writes.exists(_.isRight))(writes.map(_.fold(identity, identity))),
      effects.flatten,
      events.flatten
    )

  /** Rewraps one thread under a claim of its own, page by page, renewing the claim between them. */
  private def rewrapThread(threadId: ThreadId, policy: RewrapPolicy): Result[Rewrapped] =
    rowsOf(threadId).flatMap { rows =>
      planned(threadId, rows).flatMap { plan =>
        if plan.isEmpty then Right(Rewrapped.Clean)
        else
          val tenant  = rows.tenant.map(TenantId(_))
          val request = ClaimRequest(RunId(s"llm4s-rewrap-${java.util.UUID.randomUUID()}"), tenant, policy.claimTtl)
          inner.claim(threadId, request) match
            case Left(_: GraphError.ThreadBusy) => Right(Rewrapped.Busy)
            case Left(error)                    => Left(error)
            case Right(claim) =>
              val token = claim.token
              // read again under the claim: nothing changes the thread from here but this rewrap, and prune
              val written = rowsOf(threadId).flatMap { held =>
                planned(threadId, held).flatMap { plan =>
                  val first = StoredRewrite(
                    plan.checkpoints.take(RowsPerCall),
                    plan.pendingWrites,
                    plan.effects,
                    plan.events.take(RowsPerCall)
                  )
                  val rest = (plan.checkpoints
                    .drop(RowsPerCall)
                    .grouped(RowsPerCall)
                    .map(cs => StoredRewrite(checkpoints = cs)) ++
                    plan.events
                      .drop(RowsPerCall)
                      .grouped(RowsPerCall)
                      .map(es => StoredRewrite(events = es))).toVector
                  val steps = (first +: rest).filterNot(_.isEmpty)
                  traverse(steps.zipWithIndex) { (step, i) =>
                    (if i == 0 then Right(()) else inner.renew(threadId, token, policy.claimTtl).map(_ => ()))
                      .flatMap(_ => inner.rewrite(threadId, token, step))
                  }.map(_ =>
                    val rows = plan.checkpoints.size + plan.pendingWrites.fold(0)(_.size) + plan.effects.size +
                      plan.events.size
                    if rows == 0 then Rewrapped.Clean else Rewrapped.Resealed(rows.toLong)
                  )
                }
              }
              val released = inner.release(threadId, token)
              written.flatMap(outcome => released.map(_ => outcome))
      }
    }

  /** The ids of one page of the store's threads, in its sweep order, and the cursor of the next. */
  private def listed(after: Option[ThreadId], batchSize: Int): Result[(Vector[ThreadId], Option[ThreadId])] =
    SweepPolicy.of(batchSize = batchSize).flatMap { policy =>
      val page = new java.util.concurrent.atomic.AtomicReference(Vector.empty[ThreadId])
      // the guard is asked before the sweep changes anything, and a Left from it ends the call changing nothing
      val stop = org.llm4s.error.ValidationError("scan", "listed the page")
      val guard: SweepGuard = threads =>
        page.set(threads)
        Left(stop)
      inner.sweep(policy, after, guard) match
        case Left(error) if !(error eq stop) => Left(error)
        // a sweep that visited threads without asking its guard: the page is unknown, so nothing is vouched for
        case Right(swept) if swept.examined > 0 =>
          Left(org.llm4s.error.ValidationError("scan", "the store's sweep visited threads without asking its guard"))
        case _ =>
          val ids = page.get()
          Right(ids -> Option.when(ids.size == batchSize)(ids.last))
    }

@Experimental
object EncryptingCheckpointer:
  import PayloadCipher.{ traverse, Codec }

  /** The most rows - checkpoints, or events - a rewrap reads or rewrites in one call to the store. */
  private val RowsPerCall = 100

  /** A thread's sealed rows; `latest` is `None` for a thread whose commits held only effect records or events. */
  final private case class Rows(
    latest: Option[StoredCheckpoint],
    history: Vector[Checkpoint],
    effects: Vector[EffectRecord],
    events: Vector[EventRecord]
  ):
    /** Whose the thread is, as a commit with no checkpoint is keyed: its latest checkpoint's tenant, else none. */
    def tenant: Option[String]              = latest.flatMap(_.checkpoint.tenantId)
    def pendingWrites: Vector[PendingWrite] = latest.fold(Vector.empty[PendingWrite])(_.pendingWrites)

  private enum Rewrapped:
    case Clean, Busy
    case Resealed(rows: Long)

  /**
   * A codec that opens nothing: it counts what each value is sealed under, or that it is plaintext, and hands back a
   * stand-in - one empty text, which every place a value goes accepts - since only where the values are matters.
   */
  final private class Counted(threadId: ThreadId) extends Codec:
    private val sealedWith = scala.collection.mutable.Map.empty[KeyId, Long]
    private var plain      = 0L
    def apply(place: Vector[String], stored: ujson.Value): Result[ujson.Value] =
      PayloadCipher.sealedUnder(stored) match
        case None =>
          plain += 1
          Right(Standin)
        case Some(Right(keyId)) =>
          sealedWith.update(keyId, sealedWith.getOrElse(keyId, 0L) + 1)
          Right(Standin)
        case Some(Left(_)) =>
          Left(
            EncryptionError.MalformedCiphertext(EncryptionError.Owner.Thread(threadId), PayloadCipher.describe(place))
          )
    def inventory: KeyInventory = KeyInventory(sealedWith.toMap, plain)

  private def Standin: ujson.Value = ujson.Arr(ujson.Str(""))

  /** The most threads whose tenant a checkpointer remembers between commits; the oldest is forgotten first, and read again. */
  val TenantCacheLimit: Int = 10000

  /** `inner`, storing its payloads encrypted with `keys`. */
  def apply(
    inner: Checkpointer,
    keys: EncryptionKeySource,
    settings: EncryptionSettings = EncryptionSettings()
  ): EncryptingCheckpointer = new EncryptingCheckpointer(inner, keys, settings)

  private def isCustom(event: RunEvent): Boolean = event match
    case _: RunEvent.Custom => true
    case _                  => false

  /** Whether `commit` writes anything to encrypt: a claim's bookkeeping and the built-in events need no key. */
  private def holdsPayload(commit: Commit): Boolean =
    commit.checkpoint.isDefined || commit.pendingWrites.nonEmpty || commit.effects.nonEmpty ||
      commit.events.exists(d => isCustom(d.event))

  private def tenantPlace(tenant: Option[String]): Vector[String] = tenant.fold(Vector("-", ""))(Vector("t", _))

  private def versioned(codec: Codec, place: Vector[String], json: VersionedJson): Result[VersionedJson] =
    codec(place, json.value).map(value => json.copy(value = value))

  private def routed(codec: Codec, place: Vector[String], routes: Vector[EncodedRoute]): Result[Vector[EncodedRoute]] =
    traverse[(EncodedRoute, Int), EncodedRoute](routes.zipWithIndex) {
      case (goto: EncodedRoute.Goto, _) => Right(goto)
      case (EncodedRoute.Send(node, payload), i) =>
        versioned(codec, place ++ Vector("route", i.toString), payload).map(EncodedRoute.Send(node, _))
      case (EncodedRoute.FanOut(join, node, payloads), i) =>
        traverse(payloads.zipWithIndex)((p, j) => versioned(codec, place ++ Vector("route", i.toString, j.toString), p))
          .map(EncodedRoute.FanOut(join, node, _))
    }

  /**
   * `checkpoint` with every value of its snapshot, and its outcome's error text, through `codec` - sealed when
   * `sealing`, else opened - each bound to the tenant, the checkpoint and its place.
   */
  private def checkpointed(codec: Codec, checkpoint: Checkpoint, sealing: Boolean): Result[Checkpoint] =
    val place    = Vector("checkpoint") ++ tenantPlace(checkpoint.tenantId) :+ checkpoint.id
    val snapshot = checkpoint.snapshot
    for
      state <- traverse(snapshot.state.toVector)((key, v) =>
        versioned(codec, place ++ Vector("state", key), v).map(key -> _)
      )
      frontier <- traverse(snapshot.frontier) { task =>
        val at = place ++ Vector("task", task.taskId)
        for
          input <- versioned(codec, at :+ "input", task.input)
          replay <- task.replay
            .fold[Result[Option[Vector[EncodedRoute]]]](Right(None))(routed(codec, at, _).map(Some(_)))
        yield task.withInput(input).withReplay(replay)
      }
      parked <- traverse(snapshot.parked) { continuation =>
        val at = place ++ Vector("parked", continuation.interruptId)
        for
          question <- versioned(codec, at :+ "question", continuation.question)
          held     <- routed(codec, at, continuation.heldRoutes)
        yield continuation.withQuestion(question).withHeldRoutes(held)
      }
      outcome <- checkpoint.outcome.fold[Result[Option[RunOutcome]]](Right(None))(
        settledAs(codec, place, _, sealing).map(Some(_))
      )
    yield checkpoint
      .withSnapshot(snapshot.withState(state.toMap).withFrontier(frontier).withParked(parked))
      .withOutcome(outcome)

  /**
   * `outcome` with its error text sealed, or opened (#2853), bound to its checkpoint as a state value is. The text
   * keeps its field: sealed, a failure's message is the envelope's JSON, and an invalid output's errors are one
   * element, the envelope of them all, so a store needs no column and no codec for it. Which way the run settled -
   * the case, a guardrail's name, a failure's kind - stays readable; a `Blocked` outcome holds no text to seal.
   */
  private def settledAs(
    codec: Codec,
    place: Vector[String],
    outcome: RunOutcome,
    sealing: Boolean
  ): Result[RunOutcome] =
    val at = place :+ "outcome"
    outcome match
      case RunOutcome.Failed(kind, message) =>
        texts(codec, at :+ "message", Vector(message), sealing).flatMap {
          case Vector(one) => Right(RunOutcome.Failed(kind, one))
          case other       => Left(malformed(at, s"a failure's message opened as ${other.size} texts"))
        }
      case RunOutcome.OutputInvalid(errors) =>
        texts(codec, at :+ "errors", errors, sealing).map(RunOutcome.OutputInvalid(_))
      case other => Right(other)

  /**
   * `all` through `codec` as one value, the JSON array of them. Sealed, they are one text: the envelope's JSON.
   * Opened, one text that is an envelope gives back the texts it holds; texts that are no envelope are a
   * plaintext, which `codec` refuses or passes on as the store's plaintext-reads setting says.
   */
  private def texts(
    codec: Codec,
    place: Vector[String],
    all: Vector[String],
    sealing: Boolean
  ): Result[Vector[String]] =
    val plain = ujson.Arr.from(all.map(ujson.Str(_)))
    if sealing then codec(place, plain).map(envelope => Vector(ujson.write(envelope)))
    else
      val stored = all match
        case Vector(one) => scala.util.Try(ujson.read(one)).toOption.filter(PayloadCipher.envelope(_).isDefined)
        case _           => None
      codec(place, stored.getOrElse(plain)).flatMap { opened =>
        opened.arrOpt
          .map(_.toVector.map(_.strOpt))
          .filter(_.forall(_.isDefined))
          .map(_.flatten)
          .toRight(malformed(place, "an outcome's text did not open as a list of texts"))
      }

  private def malformed(place: Vector[String], problem: String): org.llm4s.error.LLMError =
    org.llm4s.error.ValidationError(place.filter(_.nonEmpty).mkString("/"), problem)

  private def written(codec: Codec, write: PendingWrite): Result[PendingWrite] =
    val place = Vector("write", write.checkpointId, write.taskId)
    for
      operations <- traverse[(EncodedOperation, Int), EncodedOperation](write.operations.zipWithIndex) {
        case (EncodedOperation.Update(key, update), i) =>
          versioned(codec, place ++ Vector("update", i.toString, key), update).map(EncodedOperation.Update(key, _))
        case (remove, _) => Right(remove)
      }
      routes <- routed(codec, place, write.routes)
      suspension <- write.suspension.fold[Result[Option[EncodedSuspension]]](Right(None)) { s =>
        versioned(codec, place :+ "question", s.question).map(q => Some(s.copy(question = q)))
      }
    yield write.withOperations(operations).withRoutes(routes).withSuspension(suspension)

  /**
   * `event` with a custom event's payload through `codec`, bound to what a draft and its record share - the store
   * numbers an event inside the commit, so its sequence number is not known when it is sealed.
   */
  private def evented(
    codec: Codec,
    runId: String,
    checkpointId: Option[String],
    taskId: Option[String],
    nodeId: Option[String],
    event: RunEvent
  ): Result[RunEvent] = event match
    case RunEvent.Custom(name, version, payload) =>
      val place =
        Vector(
          "event",
          runId,
          checkpointId.getOrElse(""),
          taskId.getOrElse(""),
          nodeId.getOrElse(""),
          name,
          version.toString
        )
      codec(place, payload).map(RunEvent.Custom(name, version, _))
    case other => Right(other)

  private def record(codec: Codec, r: EventRecord): Result[EventRecord] =
    evented(codec, r.runId, r.checkpointId, r.taskId, r.nodeId, r.event).map(event => r.withEvent(event))

  /** `record` with its outcome and its presumed outcome through `codec`, in its JSON form: its body is the guard's. */
  private def effected(codec: Codec, record: EffectRecord): Result[EffectRecord] =
    val json  = EffectRecord.toJson(record)
    val place = Vector("effect", record.key.operation, record.key.value)
    def through(holder: ujson.Value, field: String): Result[Unit] =
      holder.objOpt.flatMap(_.get(field)) match
        case Some(value) => codec(place :+ field, value).map(sealedValue => holder(field) = sealedValue)
        case None        => Right(())
    for
      _       <- through(json("intent"), "presumed")
      _       <- json.obj.get("outcome").fold[Result[Unit]](Right(()))(through(_, "value"))
      rebuilt <- EffectRecord.fromJson(json)
    yield rebuilt
