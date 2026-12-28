package org.llm4s.vectorstore.redis

import org.llm4s.testutil.TestTls

import java.io.{ BufferedInputStream, InputStream, OutputStream }
import java.net.{ InetAddress, InetSocketAddress, ServerSocket, Socket }
import java.nio.charset.StandardCharsets.UTF_8
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.{ KeyManagerFactory, SSLContext, SSLSocket }
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * A local server that speaks enough RESP to be connected to, and then misbehaves.
 *
 * It answers a client's opening commands (`HELLO`, `CLIENT`) and `PING`. To `EXEC` it answers that the first command of
 * the transaction worked and the second one failed. On `STALL` it reads nothing more from that
 * connection, and never answers. On `DRIP` it answers with a bulk string, a byte at a time, one every 100 ms, so that
 * no single read waits long. Over TLS its certificate is for `localhost` and `127.0.0.1`, signed by [[TestTls]]'s CA.
 */
final class StalledRedis(tls: Boolean, address: String = "127.0.0.1") extends AutoCloseable {

  private val server = new ServerSocket()
  server.setReceiveBufferSize(8 * 1024)
  server.bind(new InetSocketAddress(InetAddress.getByName(address), 0))

  private val sockets  = new ConcurrentLinkedQueue[Socket]()
  private val accepted = new AtomicInteger(0)
  private val received = new ConcurrentLinkedQueue[String]()

  val port: Int = server.getLocalPort

  /** How many connections were opened. */
  def connections: Int = accepted.get()

  /** The names of the commands that arrived, on every connection. */
  def commands: Seq[String] = received.asScala.toSeq

  daemon {
    while (!server.isClosed) {
      val socket = server.accept()
      sockets.add(socket)
      accepted.incrementAndGet()
      daemon(serve(if (tls) overTls(socket) else socket))
    }
  }

  private def daemon(body: => Unit): Unit = {
    val thread = new Thread(() => Try(body): Unit, "stalled-redis")
    thread.setDaemon(true)
    thread.start()
  }

  private def overTls(socket: Socket): Socket = {
    val password = TestTls.Password.toCharArray
    val keys     = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keys.init(KeyStore.getInstance(TestTls.store("server").toFile, password), password)
    val context = SSLContext.getInstance("TLS")
    context.init(keys.getKeyManagers, null, null)
    val secured = context.getSocketFactory.createSocket(socket, null, true).asInstanceOf[SSLSocket]
    secured.setUseClientMode(false)
    secured.startHandshake()
    secured
  }

  private def serve(socket: Socket): Unit = {
    val in  = new BufferedInputStream(socket.getInputStream)
    val out = socket.getOutputStream
    Iterator.continually(readName(in)).takeWhile(_ != "STALL").foreach {
      case "HELLO" => reply(out, "*2\r\n$5\r\nproto\r\n:2\r\n")
      case "EXEC"  => reply(out, "*2\r\n:1\r\n-ERR refused inside\r\n")
      case "DRIP"  => drip(out)
      case _       => reply(out, "+OK\r\n")
    }
  }

  private def drip(out: OutputStream): Unit = {
    reply(out, "$100\r\n")
    (1 to 100).foreach { _ =>
      Thread.sleep(100)
      reply(out, "x")
    }
    reply(out, "\r\n")
  }

  private def reply(out: OutputStream, text: String): Unit = {
    out.write(text.getBytes(UTF_8))
    out.flush()
  }

  /** The name of the next command; its arguments are read too, except those of `STALL`. */
  private def readName(in: InputStream): String = {
    val size = readLine(in).drop(1).toInt
    val name = new String(readBulk(in), UTF_8)
    received.add(name): Unit
    if (name != "STALL") (1 until size).foreach(_ => readBulk(in))
    name
  }

  private def readBulk(in: InputStream): Array[Byte] = {
    val bytes = in.readNBytes(readLine(in).drop(1).toInt)
    in.readNBytes(2): Unit
    bytes
  }

  private def readLine(in: InputStream): String = {
    val line = Iterator.continually(in.read()).takeWhile(b => b != '\r' && b != -1).map(_.toChar).mkString
    if (line.isEmpty) throw new java.io.EOFException()
    in.read(): Unit
    line
  }

  override def close(): Unit = {
    server.close()
    sockets.asScala.foreach(s => Try(s.close()))
  }
}
