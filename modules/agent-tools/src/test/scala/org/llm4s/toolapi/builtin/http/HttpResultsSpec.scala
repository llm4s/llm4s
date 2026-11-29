package org.llm4s.toolapi.builtin.http

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.toolapi.SafeParameterExtractor
import org.scalatest.{ BeforeAndAfterAll, EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream

/** #3057: `http_request`'s wrong results, against an in-process server on loopback. */
class HttpResultsSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues with BeforeAndAfterAll {

  private var server: HttpServer = scala.compiletime.uninitialized
  private def base               = s"http://127.0.0.1:${server.getAddress.getPort}"

  private def respond(ex: HttpExchange, status: Int, body: Array[Byte], headers: (String, String)*): Unit = {
    headers.foreach { case (k, v) => ex.getResponseHeaders.add(k, v) }
    if (ex.getRequestMethod == "HEAD") ex.sendResponseHeaders(status, -1)
    else {
      ex.sendResponseHeaders(status, if (body.isEmpty) -1 else body.length.toLong)
      if (body.nonEmpty) ex.getResponseBody.write(body)
    }
    ex.close()
  }

  override def beforeAll(): Unit = {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/missing", (ex: HttpExchange) => respond(ex, 404, Array.emptyByteArray))
    server.createContext(
      "/gzip-empty",
      (ex: HttpExchange) =>
        respond(ex, if (ex.getRequestMethod == "HEAD") 200 else 404, Array.emptyByteArray, "Content-Encoding" -> "gzip")
    )
    server.createContext(
      "/latin1",
      (ex: HttpExchange) =>
        respond(
          ex,
          200,
          "café".getBytes(StandardCharsets.ISO_8859_1),
          "Content-Type" -> "text/plain; charset=ISO-8859-1"
        )
    )
    server.createContext(
      "/gzip",
      (ex: HttpExchange) => {
        val out = new ByteArrayOutputStream()
        val gz  = new GZIPOutputStream(out)
        gz.write("compressed text".getBytes(StandardCharsets.UTF_8))
        gz.close()
        respond(ex, 200, out.toByteArray, "Content-Type" -> "text/plain", "Content-Encoding" -> "gzip")
      }
    )
    server.createContext(
      "/image",
      (ex: HttpExchange) =>
        respond(ex, 200, Array[Byte](0x89.toByte, 'P', 'N', 'G', 0, 1, 2), "Content-Type" -> "image/png")
    )
    server.createContext(
      "/cookies",
      (ex: HttpExchange) => respond(ex, 200, "ok".getBytes, "Set-Cookie" -> "a=1", "Set-Cookie" -> "b=2")
    )
    server.createContext(
      "/see-other",
      (ex: HttpExchange) => respond(ex, 303, Array.emptyByteArray, "Location" -> "/done")
    )
    server.createContext(
      "/done",
      (ex: HttpExchange) => respond(ex, 200, ex.getRequestMethod.getBytes)
    )
    server.start()
  }

  override def afterAll(): Unit = if (server != null) server.stop(0)

  private val config =
    HttpConfig(blockedDomains = Seq.empty, blockInternalIPs = false).withAllMethods

  private def call(config: HttpConfig, params: (String, ujson.Value)*) =
    HTTPTool
      .createSafe(config)
      .fold(e => fail(e.formatted), identity)
      .handler(SafeParameterExtractor(ujson.Obj.from(params)))
      .left
      .map(_.message)

  "http_request" should "refuse PATCH with a reason rather than fail to send it" in {
    call(
      config.copy(allowedMethods = config.allowedMethods :+ "PATCH"),
      "url"    -> s"$base/done",
      "method" -> "PATCH"
    ).left.value should include("PATCH")
  }

  it should "report a HEAD that answers 404 as a 404, not a transport failure" in {
    val result = call(config, "url" -> s"$base/missing", "method" -> "HEAD").value
    result.statusCode shouldBe 404
    result.body shouldBe ""
  }

  it should "not decompress a gzip-labelled response that has no body" in {
    call(config, "url" -> s"$base/gzip-empty", "method" -> "HEAD").value.statusCode shouldBe 200
    val missing = call(config, "url" -> s"$base/gzip-empty").value
    missing.statusCode shouldBe 404
    missing.body shouldBe ""
  }

  it should "decode a body in the charset its Content-Type names" in {
    call(config, "url" -> s"$base/latin1").value.body shouldBe "café"
  }

  it should "decompress a gzip body" in {
    call(config, "url" -> s"$base/gzip").value.body shouldBe "compressed text"
  }

  it should "flag a binary body instead of decoding it" in {
    val result = call(config, "url" -> s"$base/image").value
    result.binary shouldBe true
    result.body shouldBe ""
  }

  it should "keep every value of a repeated response header" in {
    val cookies = call(config, "url" -> s"$base/cookies").value.headers.collectFirst {
      case (k, v) if k.equalsIgnoreCase("Set-Cookie") => v
    }
    cookies.value should (include("a=1").and(include("b=2")))
  }

  it should "follow a 303 with a GET" in {
    val result =
      call(config.copy(followRedirects = true), "url" -> s"$base/see-other", "method" -> "POST", "body" -> "{}")
    result.value.body shouldBe "GET"
  }

  it should "refuse a redirect's GET when GET is not allowed" in {
    val postOnly = config.copy(followRedirects = true, allowedMethods = Seq("POST"))
    call(postOnly, "url" -> s"$base/see-other", "method" -> "POST", "body" -> "{}").left.value should include(
      "not allowed"
    )
  }

  it should "report a name that does not resolve as a DNS failure, not SSRF_BLOCKED" in {
    val message = call(HttpConfig(), "url" -> "https://no-such-host.invalid/").left.value
    message should startWith("DNS_FAILURE")
  }

  it should "refuse wrongly typed arguments rather than drop them" in {
    call(config, "url" -> s"$base/done", "method" -> "POST", "body" -> ujson.Obj("a" -> 1)).isLeft shouldBe true
    call(config, "url" -> s"$base/done", "method" -> 3).isLeft shouldBe true
    call(config, "url" -> s"$base/done", "headers" -> ujson.Arr("x")).isLeft shouldBe true
    call(config, "url" -> s"$base/done", "headers" -> ujson.Obj("X-N" -> 1)).isLeft shouldBe true
  }
}
