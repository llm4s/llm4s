package org.llm4s.deploy

import org.llm4s.error.CancelledError

import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration.FiniteDuration
import scala.util.{ Try, Using }

/**
 * The Server-Sent Events body of a turn that runs in this process, an AG-UI ([[AguiRoutes]]) or an A2A one
 * ([[A2aRoutes]]): `body` runs on the request's thread and is given a `write` that sends one framed event. Beside it, a
 * keep-alive comment is written every `keepAlive`; the first that fails interrupts the request's thread, so the
 * protocol's adapter learns the client left even when no event is due. Writes are one at a time.
 */
final private[deploy] class SseStream(keepAlive: FiniteDuration, body: (String => Unit) => Unit) extends geny.Writable {

  override def httpContentType: Option[String] = Some(SseStream.ContentType)

  override def writeBytesTo(out: OutputStream): Unit = {
    // locks, not monitors: the writers are virtual threads, which a blocking write inside `synchronized` would pin
    // to their carrier on JDK 21
    val writes = new ReentrantLock()
    val flag   = new ReentrantLock()
    val wake   = flag.newCondition()
    var open   = true // guarded by flag: while true the keep-alive may interrupt the request's thread
    val caller = Thread.currentThread()

    def locked[A](lock: ReentrantLock)(f: => A): A = {
      lock.lock()
      Using.resource(new AutoCloseable { def close(): Unit = lock.unlock() })(_ => f)
    }

    def write(text: String): Unit = locked(writes) {
      out.write(text.getBytes(StandardCharsets.UTF_8))
      out.flush()
    }

    // whether the stream is still open after one keep-alive interval: close (below) wakes it early. The keep-alive is
    // never interrupted, since an interrupt during its write would close the connection's channel
    def waited(): Boolean = locked(flag) {
      var left = keepAlive.toNanos
      while open && left > 0 do left = CancelledError.catchInterrupt(wake.awaitNanos(left)).getOrElse(0L)
      open
    }

    val beat = Thread.ofVirtual().name("sse-keep-alive").start { () =>
      var alive = true
      while alive do
        alive = waited() && Try(write(AgentRoutes.KeepAlive)).fold(
          _ => {
            // the client left: the request's thread is interrupted, so the protocol's adapter cancels the run
            locked(flag)(if open then caller.interrupt())
            false
          },
          _ => true
        )
    }
    Using.resource(new AutoCloseable {
      def close(): Unit = {
        locked(flag) {
          open = false
          wake.signalAll()
        }
        // an interrupt of this thread was the keep-alive's signal, or the adapter setting it again: not the server's to
        // see. Cleared before the join, which would otherwise throw, and after it
        Thread.interrupted(): Unit
        while beat.isAlive do CancelledError.catchInterrupt(beat.join()): Unit
        Thread.interrupted(): Unit
      }
    })(_ => body(write))
  }
}

private[deploy] object SseStream {

  val ContentType: String = "text/event-stream"

  val Headers: Seq[(String, String)] =
    Seq("Content-Type" -> ContentType, "Cache-Control" -> "no-cache", "X-Accel-Buffering" -> "no")
}
