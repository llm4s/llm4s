package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.withLock
import org.llm4s.annotation.Experimental
import org.llm4s.types.Result

import java.time.Clock
import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable

/**
 * Where versioned assistants live (#2448, decision 2 of `docs/superpowers/specs/2026-12-05-versioned-assistants-design.md`):
 * every instance that opens the same store sees the same assistants, versions and active versions, and [[Assistants]]
 * reads the active version from it on each call, so an activation made on one instance is the one every instance runs
 * from its next call on.
 *
 * Implementations must be safe to call from several threads and processes, and must:
 *
 *  - '''create''' an assistant under its id, which is unique: a second create of the id is refused
 *    ([[AssistantStoreError.Exists]]) and leaves the first as it was; the created assistant has version 1, active;
 *  - '''number versions''' 1, 2, 3, ... in the order they are added, each add taking the next number in one step, so
 *    of concurrent adds each gets a number of its own and none is lost;
 *  - '''keep versions''' as written, never removing one or changing its number, configuration or created time;
 *  - '''activate''' only a version the assistant has ([[AssistantStoreError.NoSuchVersion]] otherwise), any of them,
 *    older or newer than the active one;
 *  - '''stamp''' an assistant's created and updated times, and a version's created time, by the store's clock;
 *  - '''record activation''': a version's `activatedAt` is set, by the store's clock, the first time it becomes the
 *    active version - created or added active, or activated - and is kept from then on, whichever version is
 *    activated afterwards, itself included; a version added staged has none until it is activated. [[Assistants]]
 *    reads it to keep a version that was never active away from threads.
 *
 * `AssistantStoreContract` in `llm4s-agent-testkit` is the executable form of this contract.
 */
@Experimental
trait AssistantStore:

  /** Stores a new assistant `id` over the graph `agentId`, with `config` as its version 1, active from that moment. */
  def create(id: AssistantId, agentId: AgentId, config: AssistantConfig): Result[Assistant]

  /**
   * Adds `config` as the next version of assistant `id` and answers the assistant as it then stands: with the new
   * version active (and its `activatedAt` set) when `activate` is set, otherwise with its active version unchanged
   * and the new version staged: no `activatedAt` until it is activated.
   */
  def addVersion(id: AssistantId, config: AssistantConfig, activate: Boolean): Result[Assistant]

  /**
   * Makes `version` of assistant `id` its active version - a rollback when it is older - and answers the assistant.
   * The version's `activatedAt` is set when it has none, and no other version's is changed.
   */
  def activate(id: AssistantId, version: Int): Result[Assistant]

  /** Assistant `id`, or `None` when the store has none. */
  def assistant(id: AssistantId): Result[Option[Assistant]]

  /** Version `version` of assistant `id`, or `None` when it has no such version or there is no such assistant. */
  def version(id: AssistantId, version: Int): Result[Option[AssistantVersion]]

  /** Every version of assistant `id`, oldest first; [[AssistantStoreError.NotFound]] when there is no such assistant. */
  def versions(id: AssistantId): Result[Vector[AssistantVersion]]

  /** Every assistant, by id ([[AssistantId]]'s ordering). */
  def assistants(): Result[Vector[Assistant]]

/**
 * The reference [[AssistantStore]]: assistants and their versions in memory, under one lock, stamped by `clock`. Each
 * call is one step under the lock. For tests and one process: another process does not see it.
 */
@Experimental
final class InMemoryAssistantStore(clock: Clock) extends AssistantStore:

  def this() = this(Clock.systemUTC())

  private val lock    = new ReentrantLock()
  private val records = mutable.Map.empty[AssistantId, Assistant]
  private val history = mutable.Map.empty[AssistantId, Vector[AssistantVersion]]

  def create(id: AssistantId, agentId: AgentId, config: AssistantConfig): Result[Assistant] = withLock(lock) {
    if records.contains(id) then Left(AssistantStoreError.Exists(id))
    else
      val at        = clock.instant()
      val assistant = Assistant(id, agentId, 1, 1, at, at)
      records.update(id, assistant)
      history.update(id, Vector(AssistantVersion(id, 1, config, at, Some(at))))
      Right(assistant)
  }

  def addVersion(id: AssistantId, config: AssistantConfig, activate: Boolean): Result[Assistant] = withLock(lock) {
    records.get(id).toRight(AssistantStoreError.NotFound(id)).map { current =>
      val at          = clock.instant()
      val next        = current.latestVersion + 1
      val updated     = current.withLatestVersion(next).withUpdatedAt(at)
      val stored      = if activate then updated.withActiveVersion(next) else updated
      val activatedAt = if activate then Some(at) else None
      history.update(id, history.getOrElse(id, Vector.empty) :+ AssistantVersion(id, next, config, at, activatedAt))
      records.update(id, stored)
      stored
    }
  }

  def activate(id: AssistantId, version: Int): Result[Assistant] = withLock(lock) {
    records.get(id) match
      case None => Left(AssistantStoreError.NotFound(id))
      case Some(current) if version < 1 || version > current.latestVersion =>
        Left(AssistantStoreError.NoSuchVersion(id, version, current.latestVersion))
      case Some(current) =>
        val at     = clock.instant()
        val stored = current.withActiveVersion(version).withUpdatedAt(at)
        records.update(id, stored)
        // the first activation is the one recorded: a rollback to a version that has been active leaves its time
        history.update(
          id,
          history.getOrElse(id, Vector.empty).map { v =>
            if v.version == version && v.activatedAt.isEmpty then v.withActivatedAt(at) else v
          }
        )
        Right(stored)
  }

  def assistant(id: AssistantId): Result[Option[Assistant]] = withLock(lock)(Right(records.get(id)))

  def version(id: AssistantId, version: Int): Result[Option[AssistantVersion]] = withLock(lock) {
    Right(history.get(id).flatMap(_.find(_.version == version)))
  }

  def versions(id: AssistantId): Result[Vector[AssistantVersion]] = withLock(lock) {
    history.get(id).toRight(AssistantStoreError.NotFound(id))
  }

  def assistants(): Result[Vector[Assistant]] = withLock(lock)(Right(records.values.toVector.sortBy(_.id)))
