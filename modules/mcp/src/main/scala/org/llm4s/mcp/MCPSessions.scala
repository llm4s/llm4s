package org.llm4s.mcp

import org.slf4j.Logger

import java.util.UUID
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.FiniteDuration

/**
 * The Streamable HTTP sessions of a server: a session expires after it has gone unused for `idleTimeout`, and at most
 * `maxSessions` are kept (#3081). Each belongs to the caller that opened it (#4353): to any other caller it does not
 * exist.
 *
 * @param now the clock sessions expire by, in milliseconds
 */
final private[mcp] class MCPSessions[C](
  logger: Logger,
  idleTimeout: FiniteDuration,
  maxSessions: Int,
  now: () => Long
) {
  private class Session(val id: String, val owner: C, @volatile var lastUsed: Long)

  private val sessions   = TrieMap[String, Session]()
  private val idleMillis = idleTimeout.toMillis

  private def expired(session: Session, at: Long): Boolean = at - session.lastUsed > idleMillis

  /**
   * Opens a session for `owner`; its id. When the limit is reached, the caller that has the most, the new one counted,
   * loses the one it has not used for longest. So a caller that opens many sessions does not end the others'.
   */
  def open(owner: C): String = synchronized {
    val at = now()
    sessions.foreach { case (id, session) => if (expired(session, at)) sessions.remove(id) }
    while (sessions.size >= math.max(1, maxSessions))
      toEvict(owner).foreach { session =>
        logger.debug("Evicting an MCP session: the session limit is reached")
        sessions.remove(session.id)
      }
    val session = new Session(UUID.randomUUID().toString, owner, at)
    sessions(session.id) = session
    session.id
  }

  /** Of the callers that have the most sessions once `opening` has one more, the session unused for longest. */
  private def toEvict(opening: C): Option[Session] =
    sessions.values.toSeq
      .groupBy(_.owner)
      .toSeq
      .map { case (owner, held) => (if (owner == opening) held.size + 1 else held.size) -> held.minBy(_.lastUsed) }
      .minByOption { case (count, oldest) => (-count, oldest.lastUsed) }
      .map(_._2)

  /** Whether `id` names a live session of `caller`, marked used now if so. An expired one is removed. */
  def touch(id: String, caller: C): Boolean = {
    val at = now()
    sessions.get(id).filter(_.owner == caller).exists { session =>
      if (expired(session, at)) {
        sessions.remove(id)
        false
      } else {
        session.lastUsed = at
        true
      }
    }
  }

  /** Ends `caller`'s session `id`; `false` when `caller` has no such session. */
  def close(id: String, caller: C): Boolean =
    sessions.get(id).exists(session => session.owner == caller && sessions.remove(id, session))

  /** Ends every session. */
  def closeAll(): Unit = sessions.clear()

  /** Whether session `id` is kept, expired or not, without marking it used. */
  def contains(id: String): Boolean = sessions.contains(id)

  def size: Int = sessions.size
}
