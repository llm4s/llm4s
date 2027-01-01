package org.llm4s.runner

import io.undertow.websockets.WebSocketConnectionCallback
import io.undertow.websockets.core.{
  AbstractReceiveListener,
  BufferedBinaryMessage,
  BufferedTextMessage,
  CloseMessage,
  StreamSourceFrameChannel,
  WebSocketChannel,
  WebSockets
}
import io.undertow.websockets.spi.WebSocketHttpExchange

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The runner's WebSocket endpoint as cask's `WsHandler` makes it, but with a bound on each inbound text message
 * (#3413): cask's listener leaves Undertow's `getMaxTextBufferSize` at its default, unbounded, so a frame of any size
 * was buffered whole and parsed before any limit was checked. A message larger than `maxTextBytes` is refused while
 * it is read: the connection is closed with an error (its commands killed, as on any disconnect), and nothing of it
 * is parsed.
 *
 * Events reach `f`'s actor as they do through cask's handler: `Text`, `Binary`, `Ping`, `Pong`, `Close`, then
 * `ChannelClosed`; and `Error` for a message refused or a read that failed. A ping is answered before the actor hears
 * it, so the actor sends no pong.
 */
private[runner] object BoundedWebSocket {

  /**
   * The largest text message the runner reads: a `writeFile` of `maxFileSize` bytes, each written as JSON's longest
   * escape (`\u0000`, six bytes), plus the protocol's own fields.
   */
  def maxTextBytes(maxFileSize: Long): Long = math.max(maxFileSize, 1L) * 6L + ProtocolOverhead

  /** Room for a message's fields besides its content: its type, ids, path and options. */
  val ProtocolOverhead: Long = 64L * 1024L

  def apply(maxTextBytes: Long)(f: cask.endpoints.WsChannelActor => castor.Actor[cask.Ws.Event])(implicit
    ac: castor.Context,
    log: cask.util.Logger
  ): cask.WebsocketResult =
    cask.endpoints.WebsocketResult.Listener(new Callback(maxTextBytes, f))

  final private class Callback(
    maxTextBytes: Long,
    f: cask.endpoints.WsChannelActor => castor.Actor[cask.Ws.Event]
  )(implicit ac: castor.Context, log: cask.util.Logger)
      extends WebSocketConnectionCallback {

    override def onConnect(exchange: WebSocketHttpExchange, channel: WebSocketChannel): Unit = {
      channel.suspendReceives()
      val actor = f(new cask.endpoints.WsChannelActor(channel)(using ac, log))
      channel.addCloseTask(_ => actor.send(cask.Ws.ChannelClosed()))
      channel.getReceiveSetter.set(new Listener(maxTextBytes, actor))
      channel.resumeReceives()
    }
  }

  final private class Listener(maxTextBytes: Long, actor: castor.Actor[cask.Ws.Event]) extends AbstractReceiveListener {

    // copied out, then the pooled buffers given back (Undertow's message API still hands out xnio's deprecated Pooled)
    @scala.annotation.nowarn("cat=deprecation")
    private def bytes(message: BufferedBinaryMessage): Array[Byte] =
      scala.util.Using.resource(message.getData)(d => WebSockets.mergeBuffers(d.getResource: _*).array())

    override protected def getMaxTextBufferSize: Long = maxTextBytes

    /**
     * A text message read here, counting every byte against `maxTextBytes`, rather than through Undertow's
     * `BufferedTextMessage`, whose own bound a message sent in several fragments (or arriving over several reads)
     * passes. Past the bound the connection is closed (1009, "message too big") and nothing of it is kept.
     */
    override protected def onText(channel: WebSocketChannel, frame: StreamSourceFrameChannel): Unit = {
      val received = new java.io.ByteArrayOutputStream()
      var size     = 0L
      def tooBig(): Unit = {
        val why = s"a WebSocket message over $maxTextBytes bytes was refused unread (#3413)"
        WebSockets.sendClose(new CloseMessage(CloseMessage.MSG_TOO_BIG, why), channel, null)
        onError(channel, new java.io.IOException(why))
      }
      def pump(): Unit =
        scala.util.Using.resource(channel.getBufferPool.allocate()) { pooled =>
          val buffer = pooled.getBuffer
          var n      = frame.read(buffer)
          var over   = false
          while (n > 0 && !over) {
            size += n
            if (size > maxTextBytes) over = true
            else {
              buffer.flip()
              // the pool's buffers may be direct: copied out, never read through array()
              val chunk = new Array[Byte](buffer.remaining())
              buffer.get(chunk)
              received.write(chunk)
              buffer.clear()
              n = frame.read(buffer)
            }
          }
          if (over) { frame.getReadSetter.set(null); tooBig() }
          else if (n == -1) {
            frame.getReadSetter.set(null)
            actor.send(cask.Ws.Text(new String(received.toByteArray, java.nio.charset.StandardCharsets.UTF_8)))
          } else {
            // nothing more to read yet: continued when the rest arrives
            frame.getReadSetter.set((_: StreamSourceFrameChannel) => pump())
            frame.resumeReads()
          }
        }
      pump()
    }

    override protected def onFullTextMessage(channel: WebSocketChannel, message: BufferedTextMessage): Unit =
      actor.send(cask.Ws.Text(message.getData))

    override protected def onFullBinaryMessage(channel: WebSocketChannel, message: BufferedBinaryMessage): Unit =
      actor.send(cask.Ws.Binary(bytes(message)))

    // answered here, as Undertow's own handling, which this replaces, does: the client's library drops a connection
    // whose pings get no pong, and with it the command in flight (#4649)
    override protected def onFullPingMessage(channel: WebSocketChannel, message: BufferedBinaryMessage): Unit = {
      val payload = bytes(message)
      WebSockets.sendPong(ByteBuffer.wrap(payload), channel, null)
      actor.send(cask.Ws.Ping(payload))
    }

    override protected def onFullPongMessage(channel: WebSocketChannel, message: BufferedBinaryMessage): Unit =
      actor.send(cask.Ws.Pong(bytes(message)))

    override protected def onCloseMessage(message: CloseMessage, channel: WebSocketChannel): Unit =
      actor.send(cask.Ws.Close(message.getCode, message.getReason))

    // a message over the bound (Undertow's "exceeds max size") or a failed read: the actor hears it, and the
    // connection is closed, as Undertow's own handling does
    override protected def onError(channel: WebSocketChannel, error: Throwable): Unit = {
      actor.send(cask.Ws.Error(error))
      super.onError(channel, error)
    }
  }
}

/**
 * How many requests each connection may have pending at once (#3413): each is a task on the runner's pool, and a file
 * operation can wait at the gate for up to `gateWait`, so without a bound one client's flood of requests is a thread
 * apiece. A request past `perConnection` (or past `total` across every connection) is refused `WORKSPACE_BUSY` at
 * once, never queued.
 */
final private[runner] class PendingRequests(perConnection: Int, total: Int) {
  // an owner is here only while it has a request pending: its entry goes with its last slot, so a connection that
  // closed with requests in flight is not kept once they end
  private val byOwner = new ConcurrentHashMap[AnyRef, Integer]()
  private val all     = new AtomicInteger(0)

  /** Takes a slot for one of `owner`'s requests; `false` (nothing taken) when it or the runner is at its bound. */
  def tryAcquire(owner: AnyRef): Boolean = {
    val taken = new java.util.concurrent.atomic.AtomicBoolean(false)
    byOwner.compute(
      owner,
      (_, n) => {
        val count = Option(n).fold(0)(_.intValue)
        if (count >= perConnection) n
        else { taken.set(true); Integer.valueOf(count + 1) }
      }
    ): Unit
    if (!taken.get()) false
    else if (all.incrementAndGet() > total) { all.decrementAndGet(); releaseOwner(owner); false }
    else true
  }

  /** Gives back a slot [[tryAcquire]] took; the owner's entry goes with its last. */
  def release(owner: AnyRef): Unit = {
    releaseOwner(owner)
    all.decrementAndGet(): Unit
  }

  private def releaseOwner(owner: AnyRef): Unit =
    byOwner.computeIfPresent(owner, (_, n) => if (n.intValue <= 1) null else Integer.valueOf(n.intValue - 1)): Unit

  /**
   * A closed connection: nothing to do while it has requests pending, whose releases remove it with their last; one
   * with none is not held already.
   */
  def forget(owner: AnyRef): Unit = byOwner.computeIfPresent(owner, (_, n) => if (n.intValue <= 0) null else n): Unit

  /** The requests pending now, of `owner` and in all; and how many owners are held. */
  def pending(owner: AnyRef): Int = Option(byOwner.get(owner)).fold(0)(_.intValue)
  def pendingTotal: Int           = all.get()
  def owners: Int                 = byOwner.size()
}

private[runner] object PendingRequests {

  /** The most requests one connection may have pending at once. */
  val PerConnection: Int = 64

  /** The most requests pending across every connection. */
  val Total: Int = 256
}
