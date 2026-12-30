package org.llm4s.trace

import com.sun.net.httpserver.HttpServer
import org.llm4s.llmconnect.config.TracingSettings
import org.scalatest.{ BeforeAndAfterAll, EitherValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * `protocol = "http/protobuf"` against a local HTTP server standing in for a collector: the request as it goes over the
 * wire (#4573). Nothing leaves the machine.
 */
class OpenTelemetryOtlpHttpSpec extends AnyFlatSpec with Matchers with EitherValues with BeforeAndAfterAll {

  final private case class Received(method: String, path: String, headers: Map[String, String], body: String)

  private val received = new ConcurrentLinkedQueue[Received]

  private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
  server.createContext(
    "/",
    exchange => {
      // a protobuf string field is its UTF-8 bytes, so a name can be looked for in the body as text
      val body = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.ISO_8859_1)
      val headers = exchange.getRequestHeaders.asScala.map { case (k, v) =>
        k.toLowerCase -> v.asScala.mkString(",")
      }.toMap
      received.add(Received(exchange.getRequestMethod, exchange.getRequestURI.getPath, headers, body))
      exchange.sendResponseHeaders(200, -1)
      exchange.close()
    }
  )

  override def beforeAll(): Unit = server.start()
  override def afterAll(): Unit  = server.stop(0)

  "The opentelemetry backend" should "POST spans as protobuf to the endpoint, with the headers, over http/protobuf" in {
    val settings = TracingSettings(
      mode = TracingMode.fromString("opentelemetry"),
      extras = Map(
        "serviceName"           -> "otlp-http-spec",
        "endpoint"              -> s"http://127.0.0.1:${server.getAddress.getPort}/v1/traces",
        "protocol"              -> "http/protobuf",
        "headers.Authorization" -> "Bearer collector-token",
        "headers.X-Team"        -> "search"
      )
    )

    val tracing = new OpenTelemetryTracingBackend().create(settings).value
    tracing.traceEvent(TraceEvent.CustomEvent("over-http", ujson.Obj())) shouldBe Right(())
    tracing.close() // flushes the batch

    val requests = received.asScala.toList
    requests.map(r => (r.method, r.path)) shouldBe List("POST" -> "/v1/traces")
    val request = requests.head
    request.headers("content-type") shouldBe "application/x-protobuf"
    request.headers("authorization") shouldBe "Bearer collector-token"
    request.headers("x-team") shouldBe "search"
    request.body should include("otlp-http-spec")
    request.body should include("over-http")
  }
}
