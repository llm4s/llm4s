package org.llm4s.agent.encryption

import org.llm4s.agent.graph.{ SweepPolicy, ThreadId }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.types.Result

import scala.concurrent.duration.*

/**
 * What a store holds, by key (#3242): how many values are sealed under each key id, and how many are stored in plain.
 * A key whose id is not in `sealedWith` seals nothing the scan visited, and can be dropped once every thread has been
 * scanned; `plaintext` at 0 means `EncryptionSettings.plaintextReads` can be turned off. Add pages up with `++`.
 */
@Experimental
final case class KeyInventory private (sealedWith: Map[KeyId, Long], plaintext: Long):

  /** Both inventories together. */
  def ++(other: KeyInventory): KeyInventory =
    KeyInventory(
      other.sealedWith.foldLeft(sealedWith)((acc, kv) => acc.updated(kv._1, acc.getOrElse(kv._1, 0L) + kv._2)),
      plaintext + other.plaintext
    )

  /** The key ids that seal at least one value. */
  def keyIds: Set[KeyId] = sealedWith.keySet

  /** Whether every value is sealed under one of `keys`: none in plain, and none under another key. */
  def onlyUnder(keys: Set[KeyId]): Boolean = plaintext == 0 && keyIds.subsetOf(keys)

  def withSealedWith(counts: Map[KeyId, Long]): KeyInventory = KeyInventory(counts, plaintext)
  def withPlaintext(count: Long): KeyInventory               = KeyInventory(sealedWith, count)

@Experimental
object KeyInventory:
  def apply(sealedWith: Map[KeyId, Long], plaintext: Long): KeyInventory = new KeyInventory(sealedWith, plaintext)

  /** Nothing. */
  val empty: KeyInventory = apply(Map.empty, 0L)

/**
 * One call of [[EncryptingCheckpointer.scanKeys]]: how many threads it visited, what they hold ([[KeyInventory]]), the
 * threads it could not read - whose keys it cannot vouch for, so a key is not droppable while one is listed - and the
 * cursor of the next page, `None` once the whole store has been visited.
 */
@Experimental
final case class KeyScanPage private (
  examined: Int,
  inventory: KeyInventory,
  failed: Map[ThreadId, LLMError],
  next: Option[ThreadId]
)

@Experimental
object KeyScanPage:
  def apply(examined: Int, inventory: KeyInventory, failed: Map[ThreadId, LLMError], next: Option[ThreadId]) =
    new KeyScanPage(examined, inventory, failed, next)

/**
 * How one call of [[EncryptingCheckpointer.rewrap]] works: on at most `batchSize` threads, for about `budget` - it
 * finishes the thread it is in, so a call always makes progress, then hands back its cursor - claiming each thread it
 * changes for `claimTtl`, renewed as it goes.
 *
 * `apply` and the `with*` setters throw `IllegalArgumentException` for a `batchSize` outside 1 to
 * [[org.llm4s.agent.graph.SweepPolicy.MaxBatchSize SweepPolicy.MaxBatchSize]], or a non-positive `budget` or
 * `claimTtl`; [[RewrapPolicy.of]] returns a `ValidationError`.
 */
@Experimental
final case class RewrapPolicy private (batchSize: Int, budget: FiniteDuration, claimTtl: FiniteDuration):
  def withBatchSize(n: Int): RewrapPolicy             = RewrapPolicy(n, budget, claimTtl)
  def withBudget(d: FiniteDuration): RewrapPolicy     = RewrapPolicy(batchSize, d, claimTtl)
  def withClaimTtl(ttl: FiniteDuration): RewrapPolicy = RewrapPolicy(batchSize, budget, ttl)

@Experimental
object RewrapPolicy:
  private def problems(batchSize: Int, budget: FiniteDuration, claimTtl: FiniteDuration): List[String] =
    List(
      Option.when(batchSize < 1 || batchSize > SweepPolicy.MaxBatchSize)(
        s"batchSize must be between 1 and ${SweepPolicy.MaxBatchSize}, was $batchSize"
      ),
      Option.when(budget.length <= 0)(s"budget must be positive, was $budget"),
      Option.when(claimTtl.length <= 0)(s"claimTtl must be positive, was $claimTtl")
    ).flatten

  /** Throws `IllegalArgumentException` for an invalid limit; use [[of]] for untrusted input. */
  def apply(
    batchSize: Int = SweepPolicy.DefaultBatchSize,
    budget: FiniteDuration = 5.seconds,
    claimTtl: FiniteDuration = 1.minute
  ): RewrapPolicy =
    val found = problems(batchSize, budget, claimTtl)
    require(found.isEmpty, found.mkString("; "))
    new RewrapPolicy(batchSize, budget, claimTtl)

  def of(
    batchSize: Int = SweepPolicy.DefaultBatchSize,
    budget: FiniteDuration = 5.seconds,
    claimTtl: FiniteDuration = 1.minute
  ): Result[RewrapPolicy] =
    problems(batchSize, budget, claimTtl) match
      case Nil   => Right(new RewrapPolicy(batchSize, budget, claimTtl))
      case found => Left(ValidationError("rewrap", found))

/**
 * One call of [[EncryptingCheckpointer.rewrap]]: how many threads it visited, how many of them it changed, how many
 * stored rows - checkpoints, pending writes, effect records and events - it re-sealed, the threads a live run held
 * (left as they were: a later call does them), the threads it could not rewrap and why, and the cursor of the next
 * page, `None` once the whole store has been visited.
 */
@Experimental
final case class RewrapPage private (
  examined: Int,
  rewrapped: Int,
  rows: Long,
  busy: Vector[ThreadId],
  failed: Map[ThreadId, LLMError],
  next: Option[ThreadId]
)

@Experimental
object RewrapPage:
  def apply(
    examined: Int,
    rewrapped: Int,
    rows: Long,
    busy: Vector[ThreadId],
    failed: Map[ThreadId, LLMError],
    next: Option[ThreadId]
  ): RewrapPage = new RewrapPage(examined, rewrapped, rows, busy, failed, next)
