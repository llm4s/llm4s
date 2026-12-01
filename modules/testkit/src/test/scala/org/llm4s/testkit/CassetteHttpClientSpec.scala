package org.llm4s.testkit

import org.llm4s.error.{ ConfigurationError, LLMError, ValidationError }
import org.llm4s.http.{ HttpMethod, HttpRequest, Llm4sHttpClient, MultipartPart, StreamingHttpResponse }
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ AtomicMoveNotSupportedException, CopyOption, Files, Path, StandardCopyOption }
import scala.collection.mutable.ArrayBuffer
import scala.util.{ Try, Using }

/**
 * `CassetteHttpClient` (#459) at the HTTP layer: the three modes, the cassette format, what is redacted before it is
 * written, how a request is matched on replay and what a request that matches nothing gets. A real provider client
 * over it is `CassetteProviderSpec`.
 */
class CassetteHttpClientSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val Url = "https://api.example.test/v1/chat/completions"

  /** A live client that answers each request with `reply` and keeps what it was sent. */
  final private class StubLive(reply: HttpRequest => Result[StreamingHttpResponse]) extends Llm4sHttpClient {
    val requests: ArrayBuffer[HttpRequest] = ArrayBuffer.empty
    override def send(request: HttpRequest): Result[StreamingHttpResponse] = synchronized {
      requests += request
      reply(request)
    }
  }

  private def bytesReply(
    body: Array[Byte],
    status: Int,
    headers: Map[String, Seq[String]]
  ): Result[StreamingHttpResponse] =
    Right(StreamingHttpResponse(status, new ByteArrayInputStream(body), headers))

  private def textReply(
    body: String,
    status: Int = 200,
    headers: Map[String, Seq[String]] = Map("content-type" -> Seq("application/json"))
  ): Result[StreamingHttpResponse] = bytesReply(body.getBytes(UTF_8), status, headers)

  private def answering(body: String): StubLive = new StubLive(_ => textReply(body))

  private def tempCassette(): Path = Files.createTempDirectory("cassette-spec").resolve("cassettes/test.json")

  private def cassetteJson(path: Path): ujson.Value = ujson.read(Files.readString(path, UTF_8))

  private def interactions(path: Path): Seq[ujson.Value] = cassetteJson(path)("interactions").arr.toSeq

  private def recorder(path: Path, live: Llm4sHttpClient): CassetteHttpClient =
    CassetteHttpClient(path, CassetteMode.Record, live).value

  private def replayer(path: Path): CassetteHttpClient = CassetteHttpClient.replay(path).value

  private def mismatch(result: Result[?]): CassetteMismatchError = {
    val error = result.left.value
    error shouldBe a[CassetteMismatchError]
    error.asInstanceOf[CassetteMismatchError]
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Record
  // ---------------------------------------------------------------------------------------------------------------

  "CassetteHttpClient in Record mode" should "send through the live client and return what it answered" in {
    val live     = new StubLive(_ => textReply("""{"ok":true}""", 201, Map("x-request-id" -> Seq("req-9"))))
    val cassette = recorder(tempCassette(), live)

    val response = cassette.post(Url, Map("Content-Type" -> "application/json"), """{"model":"m"}""").value

    response.statusCode shouldBe 201
    response.body shouldBe """{"ok":true}"""
    response.header("x-request-id") shouldBe Some("req-9")
    live.requests.map(_.url) shouldBe Seq(Url)
    cassette.mode shouldBe CassetteMode.Record
  }

  it should "write the cassette after every exchange, without being closed" in {
    val path     = tempCassette()
    val cassette = recorder(path, answering("{}"))

    cassette.post(Url, body = """{"n":1}""").value
    interactions(path) should have size 1
    cassette.post(Url, body = """{"n":2}""").value
    interactions(path).map(_("request")("body")("json")("n").num) shouldBe Seq(1.0, 2.0)
  }

  it should "start the cassette over when it is created, before any exchange" in {
    val path = tempCassette()
    Files.createDirectories(path.getParent)
    Files.writeString(path, "an old recording", UTF_8)

    recorder(path, answering("{}"))

    cassetteJson(path) shouldBe ujson.Obj("llm4sCassette" -> 1, "interactions" -> ujson.Arr())
  }

  it should "store a JSON request body as JSON with its keys sorted, and a response body exactly as received" in {
    val path = tempCassette()
    val body = "{\n  \"total\" : 3 ,\n  \"choices\": []\n}\n"
    recorder(path, answering(body)).post(Url, body = """{"b":1,"a":{"d":2,"c":3}}""").value

    val interaction = interactions(path).head
    interaction("request")("method").str shouldBe "POST"
    interaction("request")("url").str shouldBe Url
    ujson.write(interaction("request")("body")("json")) shouldBe """{"a":{"c":3,"d":2},"b":1}"""
    interaction("response")("status").num shouldBe 200
    interaction("response")("body")("text").str shouldBe body
    Files.readString(path, UTF_8).indexOf("\"a\"") should be < Files.readString(path, UTF_8).indexOf("\"b\"")
  }

  it should "store a text body that is not JSON as text, and an empty one as no body" in {
    val path = tempCassette()
    val live = new StubLive(_ => textReply(""))
    val c    = recorder(path, live)
    c.post(Url, body = "plain words").value
    c.post(Url, body = "42").value
    c.get(Url).value

    val requests = interactions(path).map(_("request"))
    requests(0)("body") shouldBe ujson.Obj("text" -> "plain words")
    requests(1)("body") shouldBe ujson.Obj("text" -> "42")
    requests(2).obj.contains("body") shouldBe false
    interactions(path)(2)("response").obj.contains("body") shouldBe false
  }

  it should "store bodies that are not UTF-8 as base64, and replay their bytes" in {
    val path      = tempCassette()
    val sent      = Array[Byte](0xc3.toByte, 0x28, 0x00)
    val answered  = Array[Byte](0xff.toByte, 0xfe.toByte, 0x00, 0x41)
    val live      = new StubLive(_ => bytesReply(answered, 200, Map("content-type" -> Seq("image/png"))))
    val request   = HttpRequest(HttpMethod.Post, Url).withBytesBody(sent)
    val recording = recorder(path, live)
    recording.sendRaw(request).value.body shouldBe answered

    val stored = interactions(path).head
    stored("request")("body")("base64").str shouldBe java.util.Base64.getEncoder.encodeToString(sent)
    stored("response")("body")("base64").str shouldBe java.util.Base64.getEncoder.encodeToString(answered)

    replayer(path).sendRaw(request).value.body shouldBe answered
  }

  it should "store a UTF-8 bytes body as a text or JSON body would be" in {
    val path = tempCassette()
    recorder(path, answering("{}"))
      .sendRaw(HttpRequest(HttpMethod.Post, Url).withBytesBody("""{"z":1}""".getBytes(UTF_8)))
      .value
    interactions(path).head("request")("body") shouldBe ujson.Obj("json" -> ujson.Obj("z" -> 1))
  }

  it should "pass a live failure through and record nothing for it" in {
    val path     = tempCassette()
    val failure  = ValidationError("live", "connection refused")
    val cassette = recorder(path, new StubLive(_ => Left(failure)))

    cassette.post(Url, body = "{}").left.value shouldBe failure
    interactions(path) shouldBe empty
  }

  it should "refuse a response body over the limit, and record nothing for it" in {
    val path = tempCassette()
    val live = new StubLive(request => textReply(if (request.url.endsWith("big")) "x" * 17 else "y" * 16))
    val c = CassetteHttpClient.open(path, CassetteMode.Record, live, maxBodyBytes = 16, maxCassetteBytes = 1024).value

    c.post(s"$Url/fits", body = "").value.body shouldBe "y" * 16
    val error = c.post(s"$Url/big", body = "").left.value
    error shouldBe a[ValidationError]
    error.message should include("over 16 bytes")
    interactions(path).map(_("request")("url").str) shouldBe Seq(s"$Url/fits")
  }

  it should "refuse a request body over the limit without sending it" in {
    val path = tempCassette()
    val live = answering("{}")
    val c = CassetteHttpClient.open(path, CassetteMode.Record, live, maxBodyBytes = 16, maxCassetteBytes = 1024).value

    val error = c.post(Url, body = "x" * 17).left.value
    error shouldBe a[ValidationError]
    error.message should include("over 16 bytes")
    live.requests shouldBe empty
  }

  it should "refuse an exchange that would grow the cassette past its limit, and keep what it had" in {
    val sizing = tempCassette()
    recorder(sizing, answering("y" * 100)).post(Url, body = "{}").value
    val oneExchange = Files.size(sizing)

    val path = tempCassette()
    val c = CassetteHttpClient
      .open(path, CassetteMode.Record, answering("y" * 100), 1024, maxCassetteBytes = oneExchange)
      .value
    c.post(Url, body = "{}").value
    val before = Files.readString(path, UTF_8)
    val error  = c.post(Url, body = "{}").left.value
    error shouldBe a[ValidationError]
    error.message should include(s"over the $oneExchange-byte limit")
    Files.readString(path, UTF_8) shouldBe before
  }

  it should "refuse a multipart request body without sending it" in {
    val live = answering("{}")
    val error =
      recorder(tempCassette(), live).postMultipart(Url, parts = Seq(MultipartPart.TextField("a", "b"))).left.value
    error shouldBe a[ValidationError]
    error.message should include("multipart")
    live.requests shouldBe empty
  }

  it should "fail to start when the cassette cannot be written" in {
    val dir     = Files.createTempDirectory("cassette-spec")
    val blocker = Files.writeString(dir.resolve("not-a-dir"), "x", UTF_8)
    val error   = CassetteHttpClient(blocker.resolve("test.json"), CassetteMode.Record, answering("{}")).left.value
    error shouldBe a[ConfigurationError]
    error.message should include("cannot write the cassette")
  }

  it should "replace the cassette whole on every write, leaving no temporary file beside it" in {
    val path = tempCassette()
    val c    = recorder(path, answering("{}"))
    c.post(Url, body = """{"n":1}""").value
    c.post(Url, body = """{"n":2}""").value

    Using.resource(Files.list(path.getParent))(_.toArray.toSeq.map(_.toString)) shouldBe Seq(path.toString)
    interactions(path) should have size 2
  }

  "Writing a cassette file" should "fall back to a plain replacing move where an atomic move is not supported" in {
    val target = tempCassette()
    val tried  = ArrayBuffer.empty[Seq[CopyOption]]
    val move: CassetteHttpClient.Move = (from, to, options) => {
      tried += options
      if (options.contains(StandardCopyOption.ATOMIC_MOVE)) throw new AtomicMoveNotSupportedException("a", "b", "no")
      Files.move(from, to, options*): Unit
    }

    CassetteHttpClient.writeAtomically(target, "whole".getBytes(UTF_8), move).isSuccess shouldBe true
    tried.map(_.contains(StandardCopyOption.ATOMIC_MOVE)) shouldBe Seq(true, false)
    Files.readString(target, UTF_8) shouldBe "whole"
    Using.resource(Files.list(target.getParent))(_.toArray.toSeq.map(_.toString)) shouldBe Seq(target.toString)
  }

  it should "remove its temporary file, and leave the old cassette, when the move fails" in {
    val target = tempCassette()
    Files.createDirectories(target.getParent)
    Files.writeString(target, "old", UTF_8)
    val failing: CassetteHttpClient.Move = (_, _, _) => throw new java.io.IOException("disk full")

    CassetteHttpClient.writeAtomically(target, "new".getBytes(UTF_8), failing).isFailure shouldBe true
    Files.readString(target, UTF_8) shouldBe "old"
    Using.resource(Files.list(target.getParent))(_.toArray.toSeq.map(_.toString)) shouldBe Seq(target.toString)
  }

  "CassetteHttpClient in Record mode" should "leave the live client open when it is closed: the test that made it closes it" in {
    var closed = false
    val live = new Llm4sHttpClient {
      override def send(request: HttpRequest): Result[StreamingHttpResponse] = textReply("{}")
      override def close(): Unit                                             = closed = true
    }
    recorder(tempCassette(), live).close()
    closed shouldBe false
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Redaction
  // ---------------------------------------------------------------------------------------------------------------

  "A recorded cassette" should "keep credential headers' names but never their values" in {
    val path = tempCassette()
    recorder(path, answering("{}"))
      .post(
        Url,
        Map(
          "Authorization"  -> "Bearer sk-header-secret-0001",
          "x-api-key"      -> "header-secret-0002",
          "X-Goog-Api-Key" -> "header-secret-0003",
          "Content-Type"   -> "application/json"
        ),
        "{}"
      )
      .value

    val text = Files.readString(path, UTF_8)
    (text should not).include("header-secret")
    val headers = interactions(path).head("request")("headers")
    headers("Authorization").str shouldBe "[REDACTED]"
    headers("x-api-key").str shouldBe "[REDACTED]"
    headers("X-Goog-Api-Key").str shouldBe "[REDACTED]"
    headers("Content-Type").str shouldBe "application/json"
    headers.obj.keys.toSeq shouldBe headers.obj.keys.toSeq.sorted
  }

  it should "write only a few harmless request headers' values, and mask every other one, custom ones included" in {
    val path = tempCassette()
    recorder(path, answering("""{"r":3}"""))
      .post(
        Url,
        Map(
          "cf-aig-authorization" -> "Bearer gw-token-0001",
          "Helicone-Auth"        -> "Bearer sk-helicone-0002",
          "X-Org"                -> "org-0003",
          "Content-Type"         -> "application/json",
          "Accept"               -> "text/event-stream",
          "User-Agent"           -> "llm4s/1.0",
          "anthropic-version"    -> "2023-06-01"
        ),
        "{}"
      )
      .value

    val text = Files.readString(path, UTF_8)
    Seq("gw-token-0001", "sk-helicone-0002", "org-0003").foreach(v => (text should not).include(v))
    val headers = interactions(path).head("request")("headers")
    headers("cf-aig-authorization").str shouldBe "[REDACTED]"
    headers("Helicone-Auth").str shouldBe "[REDACTED]"
    headers("X-Org").str shouldBe "[REDACTED]"
    headers("Content-Type").str shouldBe "application/json"
    headers("Accept").str shouldBe "text/event-stream"
    headers("User-Agent").str shouldBe "llm4s/1.0"
    headers("anthropic-version").str shouldBe "2023-06-01"

    replayer(path).post(Url, Map("cf-aig-authorization" -> "Bearer other"), "{}").value.body shouldBe """{"r":3}"""
  }

  it should "remove a registered secret from a body that is not UTF-8 too" in {
    val secret = Secret("binary-secret-value-0001")
    val path   = tempCassette()
    val body   = Array[Byte](0xff.toByte, 0) ++ secret.reveal.getBytes(UTF_8) ++ Array[Byte](0xfe.toByte)
    recorder(path, new StubLive(_ => bytesReply(body, 200, Map("content-type" -> Seq("application/octet-stream")))))
      .sendRaw(HttpRequest(HttpMethod.Post, Url).withBytesBody(Array(0xff.toByte) ++ secret.reveal.getBytes(UTF_8)))
      .value

    val stored  = interactions(path).head
    val decoder = java.util.Base64.getDecoder
    val written = Seq(stored("request")("body")("base64").str, stored("response")("body")("base64").str)
      .map(b => new String(decoder.decode(b), java.nio.charset.StandardCharsets.ISO_8859_1))
    written.foreach { w =>
      (w should not).include(secret.reveal)
      w should include("[REDACTED]")
    }
  }

  it should "mask a credential-named query parameter and keep the others" in {
    val path = tempCassette()
    val c    = recorder(path, answering("{}"))
    c.get(s"$Url?key=AIzaQuerySecret0001&alt=sse").value
    c.get(Url, params = Map("api_key" -> "query-secret-0002")).value
    c.get(s"$Url?flag&key=").value

    c.get("https://user:pass-userinfo-0001@api.example.test/v1/models?key=k").value
    c.get("https://user:pass-userinfo-0002@api.example.test").value

    val urls = interactions(path).map(_("request")("url").str)
    urls(0) shouldBe s"$Url?key=[REDACTED]&alt=sse"
    urls(1) shouldBe s"$Url?api_key=[REDACTED]"
    urls(2) shouldBe s"$Url?flag&key=[REDACTED]"
    urls(3) shouldBe "https://***@api.example.test/v1/models?key=[REDACTED]"
    urls(4) shouldBe "https://***@api.example.test"
    (Files.readString(path, UTF_8) should not).include("userinfo")
    CassetteHttpClient.redactUrl("relative/path?key=v") shouldBe "relative/path?key=[REDACTED]"
    CassetteHttpClient.redactUrl("https://api.example.test/a@b") shouldBe "https://api.example.test/a@b"
    (Files.readString(path, UTF_8) should not).include("Secret0001")
    (Files.readString(path, UTF_8) should not).include("secret-0002")
  }

  it should "mask credential fields of the request body" in {
    val path = tempCassette()
    recorder(path, answering("{}")).post(Url, body = """{"model":"m","api_key":"sk-body-secret-0001"}""").value

    val body = interactions(path).head("request")("body")("json")
    body("api_key").str shouldBe "[REDACTED]"
    body("model").str shouldBe "m"
    (Files.readString(path, UTF_8) should not).include("body-secret")
  }

  it should "mask a token under a credential key of a JSON response, even one llm4s does not hold yet, and still replay" in {
    val path = tempCassette()
    val reply =
      """{"access_token": "tok-unregistered-0001", "expires_in": 3600, "nested": [{"id_token": "tok-id-0002"}]}"""
    recorder(path, answering(reply)).post("https://iam.example.test/token", body = "{}").value

    (Files.readString(path, UTF_8) should not).include("tok-unregistered-0001")
    (Files.readString(path, UTF_8) should not).include("tok-id-0002")
    val replayed = replayer(path).post("https://iam.example.test/token", body = "{}").value.body
    replayed shouldBe """{"access_token": "[REDACTED]", "expires_in": 3600, "nested": [{"id_token": "[REDACTED]"}]}"""
  }

  it should "mask credentials inside tool-call arguments sent and returned as a JSON-encoded string, and still match" in {
    val path = tempCassette()
    val sent =
      """{"messages":[{"role":"assistant","tool_calls":[{"function":{"name":"login",""" +
        """"arguments":"{\"password\":\"hunter2-secret\",\"api_key\":\"ak-args-0001\",\"user\":\"ann\"}"}}]}]}"""
    val reply =
      """{"choices":[{"message":{"tool_calls":[{"function":{"name":"login",""" +
        """"arguments":"{\"password\":\"resp-pw-0002\",\"api_key\":\"resp-ak-0003\"}"}}]}}]}"""
    recorder(path, answering(reply)).post(Url, body = sent).value

    val text = Files.readString(path, UTF_8)
    Seq("hunter2-secret", "ak-args-0001", "resp-pw-0002", "resp-ak-0003").foreach(v => (text should not).include(v))
    val call      = interactions(path).head("request")("body")("json")("messages")(0)("tool_calls")(0)
    val arguments = call("function")("arguments").str
    ujson.read(arguments) shouldBe ujson.Obj("password" -> "[REDACTED]", "api_key" -> "[REDACTED]", "user" -> "ann")

    val replayed = replayer(path).post(Url, body = sent).value.body
    replayed should include("""\"password\":\"[REDACTED]\"""")
  }

  it should "mask a JSON string nested past the depth it unpacks as a whole" in {
    val path      = tempCassette()
    val innermost = """{"password":"deep-secret-0001"}"""
    val nested    = (1 to 10).foldLeft(innermost)((inner, _) => ujson.write(ujson.Obj("next" -> inner)))
    recorder(path, answering(nested)).post(Url, body = "{}").value

    (Files.readString(path, UTF_8) should not).include("deep-secret-0001")
    Files.readString(path, UTF_8) should include("[REDACTED]")
  }

  it should "mask a credential or userinfo in a Location header's URL" in {
    val path = tempCassette()
    val live = new StubLive(_ =>
      textReply(
        "",
        302,
        Map(
          "location"         -> Seq("https://u:loc-pass-0001@cb.example.test/done?access_token=tok-loc-0002&state=s"),
          "content-location" -> Seq("https://cb.example.test/r?key=loc-key-0003")
        )
      )
    )
    recorder(path, live).get(Url).value

    val headers = interactions(path).head("response")("headers")
    headers("location").arr.map(_.str) shouldBe
      Seq("https://***@cb.example.test/done?access_token=[REDACTED]&state=s")
    headers("content-location").arr.map(_.str) shouldBe Seq("https://cb.example.test/r?key=[REDACTED]")
  }

  it should "leave the model's own words in a JSON response as they were" in {
    val path  = tempCassette()
    val reply = """{"choices":[{"message":{"content":"Your password: hunter2, and Bearer abc.def"}}]}"""
    recorder(path, answering(reply)).post(Url, body = "{}").value

    replayer(path).post(Url, body = "{}").value.body shouldBe reply
  }

  it should "mask a credential in a form-encoded request body, as a token exchange sends one" in {
    val path = tempCassette()
    recorder(path, answering("{}"))
      .post("https://iam.example.test/token", body = "grant_type=urn:apikey&apikey=form-secret-0001")
      .value

    (Files.readString(path, UTF_8) should not).include("form-secret-0001")
    interactions(path).head("request")("body")("text").str should startWith("grant_type=")
  }

  it should "write the prompts of a JSON request as they were, so two different prompts never match" in {
    val path = tempCassette()
    recorder(path, answering("{}")).post(Url, body = """{"messages":[{"content":"my password: one-0001"}]}""").value

    interactions(path).head("request")("body")("json")("messages")(0)("content").str shouldBe "my password: one-0001"
    mismatch(replayer(path).post(Url, body = """{"messages":[{"content":"my password: two-0002"}]}""")).reason shouldBe
      "the body differs from the recorded one at $.messages[0].content: recorded \"my password: one-0001\", sent \"my password: two-0002\""
  }

  it should "remove a registered secret from the response, and mask credential response headers" in {
    val secret = Secret("resp-secret-value-0001")
    val path   = tempCassette()
    val live = new StubLive(_ =>
      textReply(
        s"""{"echo":"${secret.reveal}"}""",
        headers = Map("x-echo" -> Seq(s"was ${secret.reveal}"), "set-cookie" -> Seq("session=abc123"))
      )
    )
    recorder(path, live).post(Url, body = "{}").value

    val response = interactions(path).head("response")
    (Files.readString(path, UTF_8) should not).include(secret.reveal)
    (Files.readString(path, UTF_8) should not).include("abc123")
    response("headers")("set-cookie").arr.map(_.str) shouldBe Seq("[REDACTED]")
    response("headers")("x-echo").arr.map(_.str) shouldBe Seq("was [REDACTED]")
    response("body")("text").str shouldBe """{"echo":"[REDACTED]"}"""
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Replay
  // ---------------------------------------------------------------------------------------------------------------

  /** A cassette in the format the design pins, written by hand, not by the client. */
  private def handWritten: String =
    s"""{
       |  "llm4sCassette": 1,
       |  "interactions": [
       |    {
       |      "request": {
       |        "method": "POST",
       |        "url": "$Url",
       |        "headers": { "Authorization": "[REDACTED]" },
       |        "body": { "json": { "a": 1, "b": [true, null] } }
       |      },
       |      "response": {
       |        "status": 201,
       |        "headers": { "content-type": ["application/json"], "x-request-id": ["req-1"] },
       |        "body": { "text": "{\\"id\\": \\"chatcmpl-1\\"}" }
       |      }
       |    },
       |    {
       |      "request": { "method": "GET", "url": "https://api.example.test/v1/models", "headers": {} },
       |      "response": { "status": 204, "headers": {} }
       |    }
       |  ]
       |}
       |""".stripMargin

  private def handWrittenCassette(): Path = {
    val path = tempCassette()
    Files.createDirectories(path.getParent)
    Files.writeString(path, handWritten, UTF_8)
  }

  "CassetteHttpClient in Replay mode" should "replay a cassette written by hand in the documented format" in {
    val cassette = replayer(handWrittenCassette())

    val response = cassette.post(Url, Map("Authorization" -> "Bearer anything"), """{ "b": [true, null], "a": 1 }""")
    response.value.statusCode shouldBe 201
    response.value.body shouldBe """{"id": "chatcmpl-1"}"""
    response.value.header("x-request-id") shouldBe Some("req-1")

    val empty = cassette.get("https://api.example.test/v1/models").value
    empty.statusCode shouldBe 204
    empty.body shouldBe ""
    cassette.mode shouldBe CassetteMode.Replay
  }

  it should "never build the live client" in {
    var built    = false
    val cassette = CassetteHttpClient(handWrittenCassette(), CassetteMode.Replay, { built = true; answering("{}") })
    cassette.value.post(Url, body = """{"a":1,"b":[true,null]}""").value.statusCode shouldBe 201
    built shouldBe false
  }

  it should "replay a streamed body as one stream with its headers" in {
    val path = tempCassette()
    val sse  = "data: {\"n\":1}\n\ndata: {\"n\":2}\n\ndata: [DONE]\n\n"
    recorder(path, new StubLive(_ => textReply(sse, headers = Map("content-type" -> Seq("text/event-stream")))))
      .postStream(Url, body = """{"stream":true}""")
      .value
      .body
      .close()

    val replayed = replayer(path).postStream(Url, body = """{"stream":true}""").value
    Using.resource(replayed.body)(in => new String(in.readAllBytes(), UTF_8)) shouldBe sse
    replayed.header("Content-Type") shouldBe Some("text/event-stream")
  }

  it should "match a request whatever its headers, so a dummy key replays a real one's recording" in {
    val path = tempCassette()
    recorder(path, answering("""{"r":1}""")).post(Url, Map("Authorization" -> "Bearer sk-real-key-0001"), "{}").value

    replayer(path).post(Url, Map("Authorization" -> "Bearer dummy"), "{}").value.body shouldBe """{"r":1}"""
  }

  it should "match a request with a credential in its body or query against its redacted recording" in {
    val path = tempCassette()
    val c    = recorder(path, answering("""{"r":2}"""))
    c.post(s"$Url?key=live-query-key-0001", body = """{"api_key":"live-body-key-0001","q":1}""").value

    replayer(path)
      .post(s"$Url?key=other-query-key", body = """{"q":1,"api_key":"other-body-key"}""")
      .value
      .body shouldBe """{"r":2}"""
  }

  it should "play each recorded interaction once, in the order it was recorded" in {
    val path    = tempCassette()
    val answers = Iterator("first", "second")
    recorder(path, new StubLive(_ => textReply(answers.next()))).post(Url, body = "{}").value
    CassetteHttpClient.replay(path).value // a fresh cassette does not change the file
    val again = CassetteHttpClient(path, CassetteMode.Record, new StubLive(_ => textReply(answers.next())))
    again.value.post(Url, body = "{}").value // Record starts over: the file holds only "second"

    val cassette = replayer(path)
    cassette.post(Url, body = "{}").value.body shouldBe "second"
    val error = mismatch(cassette.post(Url, body = "{}"))
    error.reason shouldBe "the 1 recorded interaction with this request was already played"
  }

  it should "give a request made twice its two recordings in order, then count both as played" in {
    val path    = tempCassette()
    val answers = Iterator("one", "two")
    val c       = recorder(path, new StubLive(_ => textReply(answers.next())))
    c.post(Url, body = "{}").value
    c.post(Url, body = "{}").value

    val cassette = replayer(path)
    cassette.post(Url, body = "{}").value.body shouldBe "one"
    cassette.post(Url, body = "{}").value.body shouldBe "two"
    mismatch(cassette.post(Url, body = "{}")).reason shouldBe
      "the 2 recorded interactions with this request were already played"
  }

  it should "fail naming the request when nothing with its method and URL was recorded, and send nothing" in {
    val cassette = replayer(handWrittenCassette())
    val error    = mismatch(cassette.post("https://other.example.test/v1/x", body = "{}"))

    error.request shouldBe "POST https://other.example.test/v1/x"
    error.reason shouldBe "no recorded request has this method and URL (the cassette holds 2 interactions)"
    error.message shouldBe
      s"no recorded interaction in ${error.cassette} matches POST https://other.example.test/v1/x: ${error.reason}"
    error.isRetryable shouldBe false
    mismatch(cassette.get(Url)).reason should startWith("no recorded request has this method and URL")
  }

  it should "name the request without its credentials" in {
    val error = mismatch(replayer(handWrittenCassette()).get(s"$Url?key=query-secret-in-error"))
    error.request shouldBe s"GET $Url?key=[REDACTED]"
    (error.message should not).include("query-secret-in-error")
  }

  private def recordedBody: String =
    """{"model":"m","temperature":0.7,"messages":[{"role":"user","content":"hi"}]}"""

  private def recordedOnce(): Path = {
    val path = tempCassette()
    recorder(path, answering("{}")).post(Url, body = recordedBody).value
    path
  }

  private def reasonFor(path: Path, sent: String): String = mismatch(replayer(path).post(Url, body = sent)).reason

  it should "fail with the first JSON path at which the body differs from the recorded one" in {
    val path = recordedOnce()

    reasonFor(path, """{"model":"m","messages":[{"role":"user","content":"hi"}]}""") shouldBe
      "the body differs from the recorded one at $.temperature: recorded 0.7, sent (absent)"
    reasonFor(path, """{"model":"m","temperature":0.7,"messages":[{"role":"user","content":"ho"}]}""") shouldBe
      "the body differs from the recorded one at $.messages[0].content: recorded \"hi\", sent \"ho\""
    reasonFor(
      path,
      """{"model":"m","temperature":0.7,"max_tokens":2048,"messages":[{"role":"user","content":"hi"}]}"""
    ) shouldBe "the body differs from the recorded one at $.max_tokens: recorded (absent), sent 2048"
    reasonFor(
      path,
      """{"model":"m","temperature":0.7,"messages":[{"role":"user","content":"hi"},{"role":"user","content":"x"}]}"""
    ) shouldBe
      "the body differs from the recorded one at $.messages[1]: recorded (absent), sent {\"content\":\"x\",\"role\":\"user\"}"
    reasonFor(path, """{"model":"m","temperature":0.7,"messages":[]}""") shouldBe
      "the body differs from the recorded one at $.messages[0]: recorded {\"content\":\"hi\",\"role\":\"user\"}, sent (absent)"
    reasonFor(path, """{"model":"m","temperature":"0.7","messages":[{"role":"user","content":"hi"}]}""") shouldBe
      "the body differs from the recorded one at $.temperature: recorded 0.7, sent \"0.7\""
    reasonFor(path, """[1]""") shouldBe
      "the body differs from the recorded one at $: recorded {\"messages\":[{\"content\":\"hi\",\"role\":\"user\"}],\"model\":\"m\",\"temperature\":0.7}, sent [1]"
  }

  it should "cut a long value in the reason" in {
    val path = recordedOnce()
    val long = "y" * 300
    val reason =
      reasonFor(path, s"""{"model":"m","temperature":0.7,"messages":[{"role":"user","content":"$long"}]}""")
    reason should endWith("sent \"" + "y" * 79 + "...")
  }

  it should "say the bodies differ, without a path, when either one is not JSON" in {
    val path = recordedOnce()
    reasonFor(path, "plain text") shouldBe "the body differs from the recorded one (a JSON body, and a text body sent)"
    reasonFor(path, "") shouldBe "the body differs from the recorded one (a JSON body, and no body sent)"

    val textPath = tempCassette()
    recorder(textPath, answering("{}")).post(Url, body = "recorded text").value
    reasonFor(
      textPath,
      "other text"
    ) shouldBe "the body differs from the recorded one (a text body, and a text body sent)"
    val bytes = mismatch(
      replayer(textPath).sendRaw(HttpRequest(HttpMethod.Post, Url).withBytesBody(Array[Byte](0xff.toByte)))
    ).reason
    bytes shouldBe "the body differs from the recorded one (a text body, and a binary body sent)"
  }

  it should "compare against the first unplayed recording with the same method and URL" in {
    val path = tempCassette()
    val c    = recorder(path, answering("{}"))
    c.post(Url, body = """{"n":1}""").value
    c.post(Url, body = """{"n":2}""").value

    val cassette = replayer(path)
    cassette.post(Url, body = """{"n":1}""").value
    mismatch(cassette.post(Url, body = """{"n":3}""")).reason shouldBe
      "the body differs from the recorded one at $.n: recorded 2, sent 3"
    cassette.post(Url, body = """{"n":2}""").value
    mismatch(cassette.post(Url, body = """{"n":3}""")).reason shouldBe
      "the body differs from the recorded one at $.n: recorded 1, sent 3"
  }

  it should "list the recorded interactions no request asked for" in {
    val cassette = replayer(handWrittenCassette())
    cassette.unplayed shouldBe Vector(s"POST $Url", "GET https://api.example.test/v1/models")
    cassette.get("https://api.example.test/v1/models").value
    cassette.unplayed shouldBe Vector(s"POST $Url")
  }

  it should "fail to start without a cassette file" in {
    val path  = tempCassette()
    val error = CassetteHttpClient.replay(path).left.value
    error shouldBe a[ConfigurationError]
    error.message shouldBe s"the cassette $path does not exist: record it with CassetteMode.Record or RecordIfMissing"
  }

  private def written(content: String): Path = {
    val path = tempCassette()
    Files.createDirectories(path.getParent)
    Files.writeString(path, content, UTF_8)
  }

  private def loadError(content: String): String = CassetteHttpClient.replay(written(content)).left.value.message

  it should "fail to start on a file that is not a cassette, saying why" in {
    loadError("not json") should include("is not a cassette")
    loadError("[]") should include("is not a cassette")
    loadError("""{"interactions":[]}""") should include("is not a cassette")
    loadError("""{"llm4sCassette":1}""") should include("is not a cassette")
    loadError(
      """{"llm4sCassette":1,"interactions":[{"request":{"method":"GET","url":"u","headers":{}},"response":{"status":200,"headers":{},"body":{"json":{}}}}]}"""
    ) should include("interaction 1 is malformed")
    loadError("""{"llm4sCassette":2,"interactions":[]}""") should include("version 2, and this llm4s reads version 1")
    loadError("""{"llm4sCassette":1,"interactions":[{"request":{}}]}""") should include("interaction 1 is malformed")
    loadError(
      """{"llm4sCassette":1,"interactions":[{"request":{"method":"FETCH","url":"u","headers":{}},"response":{"status":200,"headers":{}}}]}"""
    ) should include("interaction 1 is malformed")
    loadError(
      """{"llm4sCassette":1,"interactions":[{"request":{"method":"GET","url":"u","headers":{},"body":{"xml":"<a/>"}},"response":{"status":200,"headers":{}}}]}"""
    ) should include("interaction 1 is malformed")
    loadError(
      """{"llm4sCassette":1,"interactions":[{"request":{"method":"GET","url":"u","headers":{}},"response":{"status":200,"headers":{},"body":{"base64":"%%%"}}}]}"""
    ) should include("interaction 1 is malformed")
  }

  it should "refuse a cassette file over the size limit before reading it" in {
    val path  = written(handWritten)
    val error = CassetteHttpClient.open(path, CassetteMode.Replay, answering("{}"), 1024, maxCassetteBytes = 64)
    error.left.value.message should include(s"is ${Files.size(path)} bytes, over the 64-byte limit")
    CassetteHttpClient.open(path, CassetteMode.Replay, answering("{}"), 1024, Files.size(path)).isRight shouldBe true
  }

  "CassetteHttpClient's limits" should "be 8 MiB per body and 64 MiB per cassette" in {
    CassetteHttpClient.MaxBodyBytes shouldBe 8 * 1024 * 1024
    CassetteHttpClient.MaxCassetteBytes shouldBe 64L * 1024 * 1024
  }

  // ---------------------------------------------------------------------------------------------------------------
  // RecordIfMissing
  // ---------------------------------------------------------------------------------------------------------------

  "CassetteHttpClient in RecordIfMissing mode" should "record when the cassette is absent and replay once it exists" in {
    val path = tempCassette()
    val live = answering("""{"recorded":true}""")

    val first = CassetteHttpClient(path, CassetteMode.RecordIfMissing, live).value
    first.mode shouldBe CassetteMode.Record
    first.post(Url, body = "{}").value.body shouldBe """{"recorded":true}"""
    live.requests should have size 1

    var built  = false
    val second = CassetteHttpClient(path, CassetteMode.RecordIfMissing, { built = true; live }).value
    second.mode shouldBe CassetteMode.Replay
    second.post(Url, body = "{}").value.body shouldBe """{"recorded":true}"""
    built shouldBe false
    live.requests should have size 1
    mismatch(second.post(Url, body = """{"new":"step"}""")).reason should include("$.new")
    mismatch(second.get(Url)).reason shouldBe
      "no recorded request has this method and URL (the cassette holds 1 interaction)"
  }

  it should "leave no cassette when nothing was recorded, so the next run records again" in {
    val path   = tempCassette()
    val down   = new StubLive(_ => Left(ValidationError("live", "down")))
    val failed = CassetteHttpClient(path, CassetteMode.RecordIfMissing, down)
    failed.value.post(Url, body = "{}").isLeft shouldBe true
    Files.exists(path) shouldBe false

    val retry = CassetteHttpClient(path, CassetteMode.RecordIfMissing, answering("""{"second":"run"}""")).value
    retry.mode shouldBe CassetteMode.Record
    retry.post(Url, body = "{}").value.body shouldBe """{"second":"run"}"""
    interactions(path) should have size 1
  }

  // ---------------------------------------------------------------------------------------------------------------
  // One cassette, several clients
  // ---------------------------------------------------------------------------------------------------------------

  "Two clients recording to one cassette" should "keep both clients' exchanges, however the path is spelled" in {
    val path   = tempCassette()
    val target = recorder(path, answering("""{"from":"target"}"""))
    val judge  = recorder(path.getParent.resolve("../cassettes/./test.json"), answering("""{"from":"judge"}"""))

    target.post(Url, body = """{"role":"target"}""").value
    judge.post(Url, body = """{"role":"judge"}""").value
    target.post(Url, body = """{"role":"target","turn":2}""").value

    interactions(path) should have size 3
    val targetReplay = replayer(path)
    val judgeReplay  = replayer(path)
    targetReplay.post(Url, body = """{"role":"target"}""").value.body shouldBe """{"from":"target"}"""
    judgeReplay.post(Url, body = """{"role":"judge"}""").value.body shouldBe """{"from":"judge"}"""
    targetReplay.post(Url, body = """{"role":"target","turn":2}""").value.body shouldBe """{"from":"target"}"""
  }

  it should "share the file when both record under RecordIfMissing, and append under RecordNew" in {
    val path   = tempCassette()
    val target = CassetteHttpClient(path, CassetteMode.RecordIfMissing, answering("""{"from":"target"}""")).value
    val judge  = CassetteHttpClient(path, CassetteMode.RecordIfMissing, answering("""{"from":"judge"}""")).value
    target.post(Url, body = """{"role":"target"}""").value
    judge.post(Url, body = """{"role":"judge"}""").value
    interactions(path) should have size 2

    val more = CassetteHttpClient(path, CassetteMode.RecordNew, answering("""{"from":"more"}""")).value
    val also = CassetteHttpClient(path, CassetteMode.RecordNew, answering("""{"from":"also"}""")).value
    more.post(Url, body = """{"role":"more"}""").value
    also.post(Url, body = """{"role":"also"}""").value
    interactions(path) should have size 4
  }

  // ---------------------------------------------------------------------------------------------------------------
  // RecordNew
  // ---------------------------------------------------------------------------------------------------------------

  "CassetteHttpClient in RecordNew mode" should "replay what the cassette holds and record, appended, what it lacks" in {
    val path = tempCassette()
    recorder(path, answering("""{"r":"old"}""")).post(Url, body = """{"step":1}""").value

    val live     = answering("""{"r":"new"}""")
    val cassette = CassetteHttpClient(path, CassetteMode.RecordNew, live).value
    cassette.mode shouldBe CassetteMode.RecordNew
    cassette.post(Url, body = """{"step":1}""").value.body shouldBe """{"r":"old"}"""
    live.requests shouldBe empty
    cassette.post(Url, body = """{"step":2}""").value.body shouldBe """{"r":"new"}"""
    live.requests should have size 1
    cassette.unplayed shouldBe empty

    interactions(path) should have size 2
    val replay = replayer(path)
    replay.post(Url, body = """{"step":1}""").value.body shouldBe """{"r":"old"}"""
    replay.post(Url, body = """{"step":2}""").value.body shouldBe """{"r":"new"}"""
  }

  it should "complete a cassette a failed live call left partial, without writing a 5xx or 429 answer" in {
    val path = tempCassette()
    val flaky = Iterator[Result[StreamingHttpResponse]](
      textReply("""{"r":1}"""),
      Left(ValidationError("live", "timed out"))
    )
    val first = CassetteHttpClient(path, CassetteMode.RecordIfMissing, new StubLive(_ => flaky.next())).value
    first.post(Url, body = """{"step":1}""").value
    first.post(Url, body = """{"step":2}""").isLeft shouldBe true
    interactions(path) should have size 1
    mismatch(replayer(path).post(Url, body = """{"step":2}""")) // the partial cassette fails on replay

    val busy = CassetteHttpClient(path, CassetteMode.RecordNew, new StubLive(_ => textReply("busy", status = 503)))
    busy.value.post(Url, body = """{"step":2}""").value.statusCode shouldBe 503
    interactions(path) should have size 1

    var built  = false
    val second = CassetteHttpClient(path, CassetteMode.RecordNew, { built = true; answering("""{"r":2}""") }).value
    second.post(Url, body = """{"step":1}""").value.body shouldBe """{"r":1}"""
    built shouldBe false
    second.post(Url, body = """{"step":2}""").value.body shouldBe """{"r":2}"""
    built shouldBe true

    val replay = replayer(path)
    replay.post(Url, body = """{"step":1}""").value.body shouldBe """{"r":1}"""
    replay.post(Url, body = """{"step":2}""").value.body shouldBe """{"r":2}"""
  }

  it should "start empty when the cassette is absent" in {
    val path = tempCassette()
    CassetteHttpClient(path, CassetteMode.RecordNew, answering("{}")).value.post(Url, body = "{}").value
    interactions(path) should have size 1
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Matching headers
  // ---------------------------------------------------------------------------------------------------------------

  private def Beta = Map("anthropic-beta" -> "tools-2024", "Authorization" -> "Bearer sk-real-key-0001")

  "A cassette matching on headers" should "write a named header's value and match a request that sends the same" in {
    val path = tempCassette()
    val c    = CassetteHttpClient(path, CassetteMode.Record, answering("{}"), Seq("Anthropic-Beta", "x-variant")).value
    c.post(Url, Beta + ("X-Variant" -> "b"), "{}").value

    val headers = interactions(path).head("request")("headers").obj
    headers("anthropic-beta").str shouldBe "tools-2024"
    headers("X-Variant").str shouldBe "b"
    headers("Authorization").str shouldBe "[REDACTED]"

    val replay = CassetteHttpClient.replay(path, Seq("anthropic-beta", "x-variant")).value
    replay.post(Url, Map("Anthropic-Beta" -> "tools-2024", "x-variant" -> "b"), "{}").value.body shouldBe "{}"
  }

  it should "fail naming the header when a named header differs or is missing" in {
    val path = tempCassette()
    CassetteHttpClient(path, CassetteMode.Record, answering("{}"), Seq("anthropic-beta")).value.post(Url, Beta, "{}")

    val replay = CassetteHttpClient.replay(path, Seq("anthropic-beta")).value
    mismatch(replay.post(Url, Map("anthropic-beta" -> "tools-2025"), "{}")).reason shouldBe
      """the header anthropic-beta differs from the recorded one: recorded "tools-2024", sent "tools-2025""""
    mismatch(replay.post(Url, Map.empty, "{}")).reason shouldBe
      """the header anthropic-beta differs from the recorded one: recorded "tools-2024", sent (absent)"""
    replay.post(Url, Map("anthropic-beta" -> "tools-2024"), "{}").value.body shouldBe "{}"
  }

  it should "ignore headers it is not asked to match" in {
    val path = tempCassette()
    CassetteHttpClient(path, CassetteMode.Record, answering("{}"), Seq("anthropic-beta")).value.post(Url, Beta, "{}")
    replayer(path).post(Url, Map("anthropic-beta" -> "tools-2025"), "{}").value.body shouldBe "{}"
  }

  it should "refuse to compare a credential header" in {
    val path = tempCassette()
    Seq("Authorization", "x-api-key", "Helicone-Auth", "x-goog-api-key", "Cookie", "cf-aig-authorization").foreach {
      name =>
        val error = CassetteHttpClient(path, CassetteMode.Record, answering("{}"), Seq(name)).left.value
        error shouldBe a[ValidationError]
        error.message should include(name)
        CassetteHttpClient.replay(path, Seq(name)).left.value shouldBe a[ValidationError]
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Percent-encoded parameter names
  // ---------------------------------------------------------------------------------------------------------------

  "A recorded cassette" should "mask a credential parameter whose name is percent-encoded or upper case" in {
    val path  = tempCassette()
    val query = "access%5Ftoken=enc-tok-0001&ACCESS_TOKEN=upper-tok-0002&api%2Dkey=enc-key-0003&q=1"
    val live = new StubLive(_ =>
      textReply("{}", status = 302, headers = Map("location" -> Seq(s"https://next.example.test/cb?$query")))
    )
    recorder(path, live).get(s"$Url?$query").value

    val written = Files.readString(path, UTF_8)
    Seq("enc-tok-0001", "upper-tok-0002", "enc-key-0003").foreach(secret => (written should not).include(secret))
    val masked = "access%5Ftoken=[REDACTED]&ACCESS_TOKEN=[REDACTED]&api%2Dkey=[REDACTED]&q=1"
    interactions(path).head("request")("url").str shouldBe s"$Url?$masked"
    interactions(path).head("response")("headers")("location")(0).str shouldBe s"https://next.example.test/cb?$masked"
  }

  // ---------------------------------------------------------------------------------------------------------------
  // RecordNew and masked responses
  // ---------------------------------------------------------------------------------------------------------------

  private def TokenUrl = "https://iam.example.test/token"

  /** A live service: the token endpoint issues `token`, and the chat endpoint answers only that bearer token. */
  private def service(token: String): StubLive = new StubLive(request =>
    if (request.url == TokenUrl) textReply(s"""{"access_token":"$token"}""")
    else if (request.headers.get("Authorization").contains(s"Bearer $token")) textReply("""{"r":"chat"}""")
    else textReply("""{"error":"unauthorized"}""", status = 401)
  )

  /** What a provider client does: exchange for a token, then call with it. */
  private def tokenThenChat(cassette: CassetteHttpClient): Result[String] =
    for {
      issued <- cassette.post(TokenUrl, body = "{}")
      token = ujson.read(issued.body)("access_token").str
      chat <- cassette.post(Url, Map("Authorization" -> s"Bearer $token"), """{"q":1}""")
    } yield chat.body

  "CassetteHttpClient in RecordNew mode" should "send a token exchange whose answer was masked live, so the next call has a real token" in {
    val path    = tempCassette()
    val partial = recorder(path, service("first-tok-0001"))
    partial.post(TokenUrl, body = "{}").value // the chat call that should follow timed out
    interactions(path).head("response")("masked").bool shouldBe true

    val live     = service("fresh-tok-0002")
    val cassette = CassetteHttpClient(path, CassetteMode.RecordNew, live).value
    tokenThenChat(cassette).value shouldBe """{"r":"chat"}"""
    live.requests.map(_.url) shouldBe Seq(TokenUrl, Url)

    val written = Files.readString(path, UTF_8)
    (written should not).include("fresh-tok-0002")
    interactions(path).map(_("request")("url").str) shouldBe Seq(TokenUrl, Url) // the token exchange was replaced
    interactions(path).map(_("response")("masked").bool) shouldBe Seq(true, false)
  }

  it should "treat a recording without the masked field as masked when its body holds the marker" in {
    val path = tempCassette()
    recorder(path, service("first-tok-0001")).post(TokenUrl, body = "{}").value
    val json = cassetteJson(path)
    json("interactions").arr.foreach(_("response").obj.remove("masked"))
    Files.writeString(path, ujson.write(json), UTF_8)

    val live = service("fresh-tok-0002")
    tokenThenChat(CassetteHttpClient(path, CassetteMode.RecordNew, live).value).value shouldBe """{"r":"chat"}"""
    live.requests.map(_.url) shouldBe Seq(TokenUrl, Url)
    // Replay and RecordIfMissing still play the masked recording
    replayer(path).post(TokenUrl, body = "{}").value.body shouldBe """{"access_token":"[REDACTED]"}"""
  }

  it should "not write a 401 or 403 answer" in {
    val path = tempCassette()
    recorder(path, answering("{}")).post(Url, body = "{}").value
    Seq(401, 403).foreach { status =>
      val denied = CassetteHttpClient(path, CassetteMode.RecordNew, new StubLive(_ => textReply("no", status))).value
      denied.post(Url, body = s"""{"status":$status}""").value.statusCode shouldBe status
    }
    interactions(path) should have size 1
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Closing
  // ---------------------------------------------------------------------------------------------------------------

  "Closing cassette clients" should "drop a shared cassette once its last client is closed, so the next reads the file afresh" in {
    val path   = tempCassette()
    val target = recorder(path, answering("""{"from":"target"}"""))
    val judge  = recorder(path, answering("""{"from":"judge"}"""))
    target.post(Url, body = """{"role":"target"}""").value
    CassetteHttpClient.registered(path) shouldBe true

    target.close()
    CassetteHttpClient.registered(path) shouldBe true
    judge.close()
    judge.close() // closing twice does nothing
    CassetteHttpClient.registered(path) shouldBe false
    target.post(Url, body = "{}").left.value.message should include("is closed")

    Files.writeString(path, handWritten, UTF_8) // changed on disk while no client held it
    val next = CassetteHttpClient(path, CassetteMode.RecordNew, answering("{}")).value
    next.unplayed shouldBe replayer(path).unplayed
    next.close()
    CassetteHttpClient.registered(path) shouldBe false
  }

  it should "hold nothing for a replaying client, or a recording one that failed to open" in {
    val path = tempCassette()
    recorder(path, answering("{}")).close()
    CassetteHttpClient.replay(path).value.holds shouldBe false
    CassetteHttpClient(path, CassetteMode.RecordIfMissing, answering("{}")).value.holds shouldBe false
    CassetteHttpClient.registered(path) shouldBe false

    val blocker = Files.createTempFile("cassette-spec", ".blocker")
    CassetteHttpClient(blocker.resolve("test.json"), CassetteMode.Record, answering("{}")).isLeft shouldBe true
    CassetteHttpClient.registered(blocker.resolve("test.json")) shouldBe false
  }

  "A recorded cassette" should "mask the userinfo of a scheme-relative Location URL" in {
    val path = tempCassette()
    val live = new StubLive(_ =>
      textReply(
        "{}",
        status = 302,
        headers = Map(
          "location"         -> Seq("//user:fresh-password-0001@next.example.test/cb?q=1"),
          "content-location" -> Seq("//other:fresh-password-0002@next.example.test/doc")
        )
      )
    )
    recorder(path, live).get(Url).value

    (Files.readString(path, UTF_8) should not).include("fresh-password")
    val headers = interactions(path).head("response")("headers")
    headers("location")(0).str shouldBe "//***@next.example.test/cb?q=1"
    headers("content-location")(0).str shouldBe "//***@next.example.test/doc"
  }

  "CassetteHttpClient in RecordNew mode" should "take two identical recordings in order, re-fetching only the masked first" in {
    val path    = tempCassette()
    val answers = Iterator("""{"access_token":"first-tok-0001"}""", """{"r":"second"}""")
    val c       = recorder(path, new StubLive(_ => textReply(answers.next())))
    c.post(Url, body = "{}").value
    c.post(Url, body = "{}").value
    interactions(path).map(_("response")("masked").bool) shouldBe Seq(true, false)

    val live     = answering("""{"r":"fresh"}""")
    val cassette = CassetteHttpClient(path, CassetteMode.RecordNew, live).value
    cassette.post(Url, body = "{}").value.body shouldBe """{"r":"fresh"}"""
    cassette.post(Url, body = "{}").value.body shouldBe """{"r":"second"}"""
    live.requests should have size 1

    interactions(path).map(_("response")("body")("text").str) shouldBe Seq("""{"r":"fresh"}""", """{"r":"second"}""")
  }

  "Two clients recording to one cassette" should "share it when one reaches it through a symbolic link" in {
    val base = Files.createTempDirectory("cassette-spec")
    val real = Files.createDirectories(base.resolve("real"))
    val link = base.resolve("link")
    assume(Try(Files.createSymbolicLink(link, real)).isSuccess, "symbolic links need a privilege on Windows")

    val direct = recorder(real.resolve("c.json"), answering("""{"from":"direct"}"""))
    val linked = recorder(link.resolve("c.json"), answering("""{"from":"linked"}"""))
    direct.post(Url, body = """{"via":"direct"}""").value
    linked.post(Url, body = """{"via":"link"}""").value

    interactions(real.resolve("c.json")) should have size 2
    direct.close()
    CassetteHttpClient.registered(link.resolve("c.json")) shouldBe true
    linked.close()
    CassetteHttpClient.registered(real.resolve("c.json")) shouldBe false
  }

  "CassetteHttpClient in RecordNew mode" should "replace a masked recording a request replays as, header-name case and unmatched headers aside" in {
    val path = tempCassette()
    recorder(path, answering("""{"access_token":"first-tok-0001"}"""))
      .post(Url, Map("Content-Type" -> "application/json"), "{}")
      .value

    val live     = answering("""{"r":"fresh"}""")
    val cassette = CassetteHttpClient(path, CassetteMode.RecordNew, live).value
    cassette.post(Url, Map("content-type" -> "application/json", "X-Trace" -> "t-1"), "{}").value.body shouldBe
      """{"r":"fresh"}"""
    live.requests should have size 1

    interactions(path) should have size 1
    interactions(path).head("response")("body")("text").str shouldBe """{"r":"fresh"}"""
  }

  "A cassette path that is a symbolic link to a file" should "be written through, keeping the link" in {
    val base   = Files.createTempDirectory("cassette-spec")
    val target = base.resolve("real.json")
    recorder(target, answering("{}")).close()
    val link = base.resolve("link.json")
    assume(Try(Files.createSymbolicLink(link, target)).isSuccess, "symbolic links need a privilege on Windows")

    val viaLink   = recorder(link, answering("""{"from":"link"}"""))
    val viaTarget = CassetteHttpClient(target, CassetteMode.RecordNew, answering("""{"from":"target"}""")).value
    viaLink.post(Url, body = """{"via":"link"}""").value
    viaTarget.post(Url, body = """{"via":"target"}""").value

    Files.isSymbolicLink(link) shouldBe true
    interactions(target) should have size 2
    interactions(link) should have size 2
    base.toFile.list().filter(_.endsWith(".tmp")) shouldBe empty
  }

  "CassetteHttpClient in RecordNew mode" should "leave a masked recording for the retry when its refresh is not written" in {
    val path = tempCassette()
    recorder(path, answering("""{"access_token":"first-tok-0001"}""")).post(Url, body = "{}").value

    val answers  = Iterator(textReply("busy", status = 503), textReply("""{"r":"fresh"}"""))
    val cassette = CassetteHttpClient(path, CassetteMode.RecordNew, new StubLive(_ => answers.next())).value
    cassette.post(Url, body = "{}").value.statusCode shouldBe 503
    cassette.post(Url, body = "{}").value.body shouldBe """{"r":"fresh"}"""

    interactions(path) should have size 1
    interactions(path).head("response")("body")("text").str shouldBe """{"r":"fresh"}"""
  }

  "A cassette path with .. after a symbolic link" should "be the file the file system resolves it to" in {
    val base = Files.createTempDirectory("cassette-spec")
    val sub  = Files.createDirectories(base.resolve("real/sub"))
    val link = base.resolve("link")
    assume(Try(Files.createSymbolicLink(link, sub)).isSuccess, "symbolic links need a privilege on Windows")
    val path = link.resolve("../c.json")

    recorder(path, answering("""{"r":1}""")).post(Url, body = "{}").value

    // POSIX follows the link before `..`: the file is beside the link's target. Windows applies `..` by name first:
    // the file is beside the link.
    val (written, untouched) =
      if (java.io.File.separatorChar == '\\') (base.resolve("c.json"), base.resolve("real/c.json"))
      else (base.resolve("real/c.json"), base.resolve("c.json"))
    Files.exists(untouched) shouldBe false
    interactions(written) should have size 1
    Files.readString(path, UTF_8) shouldBe Files.readString(written, UTF_8) // the OS reads what was written
    replayer(path).post(Url, body = "{}").value.body shouldBe """{"r":1}"""
  }

  "A cassette's file" should "collapse .. by name first where the file system does (Windows), and after links elsewhere" in {
    val base = Files.createTempDirectory("cassette-spec")
    val sub  = Files.createDirectories(base.resolve("real/sub"))
    val link = base.resolve("link")
    assume(Try(Files.createSymbolicLink(link, sub)).isSuccess, "symbolic links need a privilege on Windows")
    val path = link.resolve("../c.json")
    val real = base.toRealPath()

    CassetteHttpClient.registryKey(path, dotDotByName = true) shouldBe real.resolve("c.json")
    val afterLinks = CassetteHttpClient.registryKey(path, dotDotByName = false)
    // resolving the link's parent is the file system's own `..`: by name on Windows, after the link elsewhere
    if (java.io.File.separatorChar == '\\') afterLinks shouldBe real.resolve("c.json")
    else afterLinks shouldBe real.resolve("real/c.json")
  }

  "A replaying cassette's live client" should "refuse to send" in {
    CassetteHttpClient.NoLiveClient.get(Url).left.value.message shouldBe "a replaying cassette has no live client"
  }

  "CassetteMismatchError" should "carry its fields into its context" in {
    val error = CassetteMismatchError("c.json", "GET u", "why")
    error.context shouldBe Map("cassette" -> "c.json", "request" -> "GET u")
    (error: LLMError).message shouldBe "no recorded interaction in c.json matches GET u: why"
  }
}
