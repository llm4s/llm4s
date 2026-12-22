package org.llm4s.mcp

import org.llm4s.http.Llm4sHttpClient

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.util.Using

/**
 * The HTTP client of a transport, which closes it with itself if it created it ([[owned]]); one it was given is the
 * caller's (#3078).
 *
 * Closing a JDK client waits for its requests, so while a handshake runs ([[handshake]]) the client is left to it: a
 * close need not wait for a server that does not answer, and the handshake can still end a session it was given. The
 * handshake does not wait either: the event stream it opened may still be open as it returns, for its caller to close.
 */
final private[mcp] class TransportHttpClient(val client: Llm4sHttpClient, owned: Boolean) {
  private val handshakes = new AtomicInteger(0)
  private val closing    = new AtomicBoolean(false)
  private val closed     = new AtomicBoolean(false)

  /** Runs `body`, which the client stays open for; the last to finish after [[close]] has it closed, on another thread. */
  def handshake[A](body: => A): A = {
    handshakes.incrementAndGet(): Unit
    Using.resource(new AutoCloseable {
      def close(): Unit =
        if (handshakes.decrementAndGet() == 0 && closing.get) Thread.ofVirtual().start(() => release()): Unit
    })(_ => body)
  }

  def close(): Unit = {
    closing.set(true)
    if (handshakes.get == 0) release()
  }

  private def release(): Unit = if (owned && closed.compareAndSet(false, true)) client.close()
}

private[mcp] object TransportHttpClient {
  def of(http: MCPHttpOptions): TransportHttpClient =
    new TransportHttpClient(http.httpClient.getOrElse(Llm4sHttpClient.create()), http.httpClient.isEmpty)
}
