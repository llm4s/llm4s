package org.llm4s.mcp

import scala.util.Using

/**
 * The sessions a server has opened for one Streamable HTTP transport: the current one, and those that later handshakes
 * have replaced and that are not over yet.
 *
 * A session that is replaced has to be ended on the server, or it stays open there. A server stops what runs on a
 * session it is asked to end, so a replaced one is ended only once the last request on it is done, and not at all if the
 * server has said it lost it. An interrupted thread ends none, so as not to hold up a call that was cancelled: the next
 * request that is done does, or [[endAll]].
 *
 * @param end asks the server to end the session of this id, without waiting for that; `false` if it could not, and the
 *            server is still to be asked. It must not throw
 */
final private[mcp] class HttpSessions(end: String => Boolean) {
  import HttpSessions.Session

  // guarded by this object, as the sessions' fields are; nothing is sent while it is held
  private var current: Option[Session] = None
  private var replaced                 = Vector.empty[Session]
  private var ending                   = Vector.empty[Session] // some thread is about to ask the server to end them
  private var over                     = false                 // `endAll` was called

  /** Runs `request` on the current session, if there is one, which only [[endAll]] ends meanwhile. */
  def using[A](request: Option[Session] => A): A = {
    val session = synchronized {
      current.foreach(_.running += 1)
      current
    }
    val leave: AutoCloseable = () => {
      synchronized(session.foreach(_.running -= 1))
      endReplaced()
    }
    Using.resource(leave)(_ => request(session))
  }

  /** The server has said that it no longer has `session`. */
  def lost(session: Session): Unit = synchronized { session.lost = true }

  /**
   * Makes the session `id` the current one, or none if the server gave none; the one before is replaced. An id the
   * server gives again is the session it was. Handshakes are made one at a time.
   */
  def open(id: Option[String]): Unit = synchronized {
    val next = id.map(issued => (ending ++ replaced ++ current).find(_.id == issued).getOrElse(new Session(issued)))
    next.foreach(_.lost = false)
    replaced = (replaced ++ current).filterNot(session => next.exists(_ eq session))
    current = next
  }

  /** Ends the replaced sessions that no request is running on, unless this thread is interrupted. */
  def endReplaced(): Unit = if (!Thread.currentThread().isInterrupted) {
    val idle = synchronized {
      val (done, busy) = replaced.partition(_.running == 0)
      val toEnd        = done.filterNot(_.lost)
      replaced = busy
      ending = ending ++ toEnd
      toEnd
    }
    idle.foreach { session =>
      val asked = end(session.id)
      synchronized {
        ending = ending.filterNot(_ eq session)
        if (!asked && !over && !current.exists(_ eq session)) replaced = replaced :+ session
      }
    }
  }

  /**
   * Ends every session there still is, whatever is running on it, and leaves none. One that another thread is about to
   * end is ended here too, for once this returns the server has been asked: it may be asked twice.
   */
  def endAll(): Unit = {
    val all = synchronized {
      ending = ending ++ replaced.filterNot(_.lost) ++ current
      replaced = Vector.empty
      current = None
      over = true
      ending
    }
    all.foreach { session =>
      end(session.id): Unit
      synchronized { ending = ending.filterNot(_ eq session) }
    }
  }
}

private[mcp] object HttpSessions {

  /** One session: how many requests run on it, and whether the server has said it lost it. */
  final class Session(val id: String) {
    private[HttpSessions] var running = 0
    private[HttpSessions] var lost    = false
  }
}
