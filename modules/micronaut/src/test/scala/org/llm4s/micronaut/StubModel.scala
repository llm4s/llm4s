package org.llm4s.micronaut

import com.sun.net.httpserver.{ HttpExchange, HttpServer }

import java.net.{ InetAddress, InetSocketAddress }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ CopyOnWriteArrayList, Executors }
import scala.jdk.CollectionConverters.*

/** A loopback server speaking enough of Ollama's API for the real `llm4s-ollama` client, keeping what it was sent. */
final private[micronaut] class StubModel(
  status: Int = 200,
  delayMillis: Long = 0L,
  message: String = """{"role":"assistant","content":"Hello from the stub"}"""
) extends AutoCloseable {

  private val received = new CopyOnWriteArrayList[(ujson.Value, Map[String, String])]()
  private val workers  = Executors.newCachedThreadPool()
  private val server   = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)

  server.setExecutor(workers)
  server.createContext(
    "/api/chat",
    exchange =>
      answer(
        exchange,
        s"""{"model":"stub","message":$message,"done":true,"prompt_eval_count":12,"eval_count":5}"""
      )
  )
  server.createContext("/api/embeddings", exchange => answer(exchange, """{"embedding":[0.1,0.2,0.3]}"""))
  server.start()

  val url: String = s"http://127.0.0.1:${server.getAddress.getPort}"

  /** The JSON body of every request so far, in order. */
  def bodies: List[ujson.Value] = received.asScala.toList.map(_._1)

  /** The model each request named. */
  def models: List[String] = bodies.map(_("model").str)

  /** The value of `header` on the last request. */
  def lastHeader(header: String): Option[String] =
    received.asScala.lastOption.flatMap(_._2.get(header.toLowerCase))

  override def close(): Unit = {
    server.stop(0)
    workers.shutdownNow()
    ()
  }

  private def answer(exchange: HttpExchange, reply: String): Unit = {
    val body    = ujson.read(exchange.getRequestBody.readAllBytes())
    val headers = exchange.getRequestHeaders.asScala.map((k, v) => k.toLowerCase -> v.asScala.mkString(",")).toMap
    received.add(body -> headers)
    Thread.sleep(delayMillis)
    val bytes = (if (status == 200) reply else """{"error":"no such key sk-abcdef123456789"}""").getBytes(UTF_8)
    exchange.getResponseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, bytes.length.toLong)
    exchange.getResponseBody.write(bytes)
    exchange.close()
  }
}
