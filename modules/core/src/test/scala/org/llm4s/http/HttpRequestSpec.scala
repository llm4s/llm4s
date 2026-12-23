package org.llm4s.http

import org.llm4s.error.ValidationError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Paths
import scala.concurrent.duration.*

class HttpRequestSpec extends AnyFlatSpec with Matchers {

  private val url  = "https://api.example.com/v1/items"
  private val base = HttpRequest(HttpMethod.Get, url)

  private val textField = MultipartPart.TextField("purpose", "fine-tune")
  private val filePart =
    MultipartPart.FilePart.ofBytes("file", "{\"a\":1}".getBytes(UTF_8), "data.json", "application/json")

  /** `request` encoded, or the test fails. */
  private def encoded(request: HttpRequest): HttpRequest =
    request.withMultipartEncoded.fold(e => fail(s"expected the body encoded, got $e"), identity)

  /** The boundary a request's single `Content-Type` header names. */
  private def boundaryOf(request: HttpRequest): String = {
    val contentTypes = request.headers.filter { case (name, _) => name.equalsIgnoreCase("Content-Type") }
    contentTypes.keySet shouldBe Set("Content-Type")
    val value = contentTypes("Content-Type")
    value should startWith("multipart/form-data; boundary=")
    value.stripPrefix("multipart/form-data; boundary=")
  }

  private def bodyText(request: HttpRequest): String =
    request.body match {
      case HttpBody.Bytes(bytes) => new String(bytes, UTF_8)
      case other                 => fail(s"expected a body of bytes, got $other")
    }

  "HttpRequest.apply" should "default to no headers, no query, no body and the default timeouts" in {
    base.method shouldBe HttpMethod.Get
    base.url shouldBe url
    base.headers shouldBe empty
    base.queryParams shouldBe empty
    base.body shouldBe HttpBody.Empty
    base.responseTimeout shouldBe HttpRequest.DefaultTimeout
    base.idleTimeout shouldBe HttpRequest.DefaultTimeout
    HttpRequest.DefaultTimeout shouldBe 10.seconds
  }

  "the with* setters" should "each change only their own field" in {
    base.withMethod(HttpMethod.Post) shouldBe HttpRequest(HttpMethod.Post, url)
    base.withUrl("https://other.example.com") shouldBe HttpRequest(HttpMethod.Get, "https://other.example.com")
    base.withHeaders(Map("A" -> "1")) shouldBe HttpRequest(HttpMethod.Get, url, headers = Map("A" -> "1"))
    base.withQueryParams(Map("q" -> "x")) shouldBe HttpRequest(HttpMethod.Get, url, queryParams = Map("q" -> "x"))
    base.withBody(HttpBody.Text("t")) shouldBe HttpRequest(HttpMethod.Get, url, body = HttpBody.Text("t"))
    base.withTextBody("t") shouldBe HttpRequest(HttpMethod.Get, url, body = HttpBody.Text("t"))
    base.withMultipartBody(Seq(textField)) shouldBe
      HttpRequest(HttpMethod.Get, url, body = HttpBody.Multipart(Seq(textField)))
    base.withResponseTimeout(3.seconds) shouldBe HttpRequest(HttpMethod.Get, url, responseTimeout = 3.seconds)
    base.withIdleTimeout(4.seconds) shouldBe HttpRequest(HttpMethod.Get, url, idleTimeout = 4.seconds)
  }

  it should "set a body of bytes" in {
    val bytes   = Array[Byte](1, 2, 3)
    val request = base.withBytesBody(bytes)
    request.body match {
      case HttpBody.Bytes(value) => value shouldBe theSameInstanceAs(bytes)
      case other                 => fail(s"expected bytes, got $other")
    }
    request.withBody(HttpBody.Empty) shouldBe base
  }

  "withHeader" should "add a header, and replace one of the same name" in {
    val one = base.withHeader("Accept", "text/plain")
    one.headers shouldBe Map("Accept" -> "text/plain")
    val two = one.withHeader("X-Trace", "1")
    two.headers shouldBe Map("Accept" -> "text/plain", "X-Trace" -> "1")
    two.withHeader("Accept", "application/json").headers shouldBe
      Map("Accept" -> "application/json", "X-Trace" -> "1")
  }

  "withTimeout" should "set both timeouts" in {
    val request = base.withTimeout(42.seconds)
    request.responseTimeout shouldBe 42.seconds
    request.idleTimeout shouldBe 42.seconds
    request shouldBe HttpRequest(HttpMethod.Get, url, responseTimeout = 42.seconds, idleTimeout = 42.seconds)
  }

  "fullUrl" should "be the URL alone with no query parameters" in {
    base.fullUrl shouldBe url
    base.withUrl(s"$url?page=2").fullUrl shouldBe s"$url?page=2"
  }

  it should "append the parameters after ? or, when the URL has a query, after &" in {
    base.withQueryParams(Map("limit" -> "10")).fullUrl shouldBe s"$url?limit=10"
    base.withUrl(s"$url?page=2").withQueryParams(Map("limit" -> "10")).fullUrl shouldBe s"$url?page=2&limit=10"
    val two = base.withQueryParams(Map("a" -> "1", "b" -> "2")).fullUrl
    two should startWith(s"$url?")
    two.stripPrefix(s"$url?").split('&').toSet shouldBe Set("a=1", "b=2")
  }

  it should "form-encode keys and values" in {
    base.withQueryParams(Map("a b" -> "c&d=e")).fullUrl shouldBe s"$url?a+b=c%26d%3De"
    base.withQueryParams(Map("q" -> "café")).fullUrl shouldBe s"$url?q=caf%C3%A9"
    base.withQueryParams(Map("clé" -> "a b")).fullUrl shouldBe s"$url?cl%C3%A9=a+b"
  }

  "withMultipartEncoded" should "return a request with a text, bytes or empty body unchanged" in {
    Seq(base.withTextBody("t"), base.withBytesBody(Array[Byte](1)), base).foreach { request =>
      request.withMultipartEncoded.map(_ eq request) shouldBe Right(true)
    }
  }

  it should "encode a multipart body as bytes under one Content-Type naming the boundary" in {
    val request = encoded(base.withHeader("content-type", "text/plain").withMultipartBody(Seq(textField, filePart)))
    request.body shouldBe a[HttpBody.Bytes]
    val boundary = boundaryOf(request)
    boundary should not be empty
  }

  it should "write each part between boundaries, a file part with its file name and content type" in {
    val request  = encoded(base.withMultipartBody(Seq(textField, filePart)))
    val boundary = boundaryOf(request)
    bodyText(request) shouldBe
      s"--$boundary\r\n" +
      "Content-Disposition: form-data; name=\"purpose\"\r\n\r\n" +
      "fine-tune\r\n" +
      s"--$boundary\r\n" +
      "Content-Disposition: form-data; name=\"file\"; filename=\"data.json\"\r\n" +
      "Content-Type: application/json\r\n\r\n" +
      "{\"a\":1}\r\n" +
      s"--$boundary--\r\n"
  }

  it should "write a text value with non-ASCII characters as UTF-8" in {
    val value   = "naïve 中文 😀"
    val request = encoded(base.withMultipartBody(Seq(MultipartPart.TextField("note", value))))
    val bytes = request.body match {
      case HttpBody.Bytes(b) => b
      case other             => fail(s"expected bytes, got $other")
    }
    val valueBytes = value.getBytes(UTF_8)
    bytes.toSeq.containsSlice(valueBytes.toSeq) shouldBe true
    bodyText(request) should include(s"\r\n\r\n$value\r\n")
  }

  it should "use a new boundary each time" in {
    val request = base.withMultipartBody(Seq(textField))
    boundaryOf(encoded(request)) should not be boundaryOf(encoded(request))
  }

  it should "refuse a file part whose file does not exist" in {
    val missing = Paths.get("no-such-dir-for-HttpRequestSpec", "missing.bin")
    val result =
      base.withMultipartBody(Seq(MultipartPart.FilePart("file", missing, "missing.bin"))).withMultipartEncoded
    result match {
      case Left(error: ValidationError) => error.message should include("Failed to read")
      case other                        => fail(s"expected a ValidationError, got $other")
    }
  }

  it should "refuse a part content type holding a line break" in {
    val result =
      base.withMultipartBody(Seq(filePart.withContentType("text/plain\r\nX-Injected: 1"))).withMultipartEncoded
    result match {
      case Left(error: ValidationError) => error.message should include("line break")
      case other                        => fail(s"expected a ValidationError, got $other")
    }
  }

  "toString" should "show the method and the URL without its user info, query or headers" in {
    val shown = HttpRequest(HttpMethod.Post, "https://user:pass@api.example.com/v1/x?key=secret")
      .withHeader("Authorization", "Bearer token")
      .toString
    shown shouldBe "HttpRequest(POST https://api.example.com/v1/x)"
    (shown should not).include("token")
  }
}
