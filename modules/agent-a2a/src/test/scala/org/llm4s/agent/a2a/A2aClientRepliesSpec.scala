package org.llm4s.agent.a2a

import org.llm4s.error.{ CancelledError, LLMError, NetworkError, ServiceError, TimeoutError, ValidationError }
import org.llm4s.http.{ HttpBody, HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ ByteArrayInputStream, IOException, InputStream, SequenceInputStream }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CopyOnWriteArrayList
import scala.concurrent.duration.{ DurationInt, FiniteDuration }
import scala.jdk.CollectionConverters._

/** What [[A2aClient]] makes of cards and replies, the wrong and broken ones too, that a scripted agent sends. */
class A2aClientRepliesSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  private val Url = "https://agents.example.com"

  /** Answers the card with `card` and each JSON-RPC method with `reply`. `seen` are the requests, in order. */
  final private class Remote(card: ujson.Value = card())(reply: PartialFunction[String, Result[StreamingHttpResponse]])
      extends Llm4sHttpClient:
    val seen = new CopyOnWriteArrayList[HttpRequest]()
    def send(request: HttpRequest): Result[StreamingHttpResponse] =
      seen.add(request)
      if request.url.endsWith(A2aAgentCard.WellKnownPath) then Right(json(card)) else reply(methodOf(request))
    def methods: Seq[String] = seen.asScala.toSeq.drop(1).map(methodOf)

    def client(options: A2aClientOptions = A2aClientOptions.default): A2aClient =
      connect(options).fold(e => fail(e.message), identity)
    def connect(options: A2aClientOptions = A2aClientOptions.default, url: String = Url): Result[A2aClient] =
      A2aClient.connect(url, this, options)

  private def bodyOf(request: HttpRequest): ujson.Value = request.body match
    case HttpBody.Text(text) => ujson.read(text)
    case other               => fail(s"expected a text body, got $other")
  private def methodOf(request: HttpRequest): String = bodyOf(request)("method").str

  private def card(url: String = s"$Url/a2a", version: String = "1.0", streaming: Boolean = true): ujson.Obj =
    ujson.Obj(
      "name"                -> "Helper",
      "description"         -> "Helps",
      "supportedInterfaces" -> ujson.Arr(interface(url, version)),
      "capabilities"        -> ujson.Obj("streaming" -> streaming)
    )
  private def interface(url: String, version: String = "1.0"): ujson.Obj =
    ujson.Obj("url" -> url, "protocolBinding" -> "JSONRPC", "protocolVersion" -> version)

  private def json(value: ujson.Value, status: Int = 200): StreamingHttpResponse =
    HttpResponse(status, ujson.write(value), Map("content-type" -> Seq("application/json"))).toStreaming
  private def result(value: ujson.Value): ujson.Obj = ujson.Obj("jsonrpc" -> "2.0", "id" -> 1, "result" -> value)

  private def stream(body: InputStream): Result[StreamingHttpResponse] =
    Right(StreamingHttpResponse(200, body, Map("content-type" -> Seq("text/event-stream; charset=utf-8"))))
  private def bytes(text: String): InputStream      = new ByteArrayInputStream(text.getBytes(UTF_8))
  private def frames(all: Seq[ujson.Value]): String = all.map(e => A2aSse.frame(ujson.write(result(e)))).mkString
  private def events(all: ujson.Value*): Result[StreamingHttpResponse] = stream(bytes(frames(all)))

  /** A body that fails with `error` once it has been read. */
  private def broken(before: String, error: => IOException): InputStream =
    new SequenceInputStream(
      bytes(before),
      new InputStream:
        def read(): Int = throw error
    )

  private def status(state: String, says: ujson.Value*): ujson.Obj =
    val json = ujson.Obj("state" -> s"TASK_STATE_$state")
    if says.nonEmpty then json("message") = ujson.Obj("role" -> "ROLE_AGENT", "messageId" -> "m", "parts" -> says)
    json
  private def text(value: String): ujson.Obj                       = ujson.Obj("text" -> value)
  private def artifact(id: String, parts: ujson.Value*): ujson.Obj = ujson.Obj("artifactId" -> id, "parts" -> parts)
  private def task(state: ujson.Obj, artifacts: ujson.Value*): ujson.Obj =
    ujson.Obj("id" -> "t1", "contextId" -> "c1", "status" -> state, "artifacts" -> artifacts)
  private def update(state: ujson.Obj): ujson.Obj =
    ujson.Obj("statusUpdate" -> ujson.Obj("taskId" -> "t1", "contextId" -> "c1", "status" -> state))
  private def piece(append: Boolean, artifact: ujson.Obj): ujson.Obj =
    ujson.Obj(
      "artifactUpdate" -> ujson.Obj("taskId" -> "t1", "contextId" -> "c1", "artifact" -> artifact, "append" -> append)
    )
  private val working = ujson.Obj("task" -> task(status("WORKING")))
  private val done    = update(status("COMPLETED"))

  private def failure[A](result: Result[A]): LLMError = result.fold(identity, r => fail(s"expected an error, got $r"))
  private def answer(result: Result[A2aAnswer]): A2aAnswer = result.fold(e => fail(e.message), identity)

  // ---- the card ----

  "connect" should "take an endpoint on the card's own origin, however it is written" in {
    for url <- Seq(s"$Url/a2a", "HTTPS://Agents.Example.com:443/other") do
      new Remote(card(url))(PartialFunction.empty).client().agent.url shouldBe url
    new Remote()(PartialFunction.empty).connect(url = s"$Url/team/").isRight shouldBe true
  }

  it should "refuse an endpoint elsewhere, where the credentials would go, unless the application allows it" in {
    val elsewhere = Seq(
      "https://evil.example.com/a2a",
      s"$Url.evil.example.com/a2a",
      s"$Url:8443/a2a",
      "https://agents.example.com@evil.example.com/a2a",
      "https://user:password@agents.example.com/a2a"
    )
    for url <- elsewhere do
      val remote = new Remote(card(url))(PartialFunction.empty)
      withClue(url)(failure(remote.connect()) shouldBe a[ValidationError])
      remote.seen should have size 1
    new Remote(card("https://evil.example.com/a2a"))(PartialFunction.empty)
      .connect(A2aClientOptions(allowedOrigins = Set("https://evil.example.com")))
      .map(_.agent.url) shouldBe Right("https://evil.example.com/a2a")
  }

  it should "send nothing over plain http, except to a loopback host or when the application says so" in {
    val http                = "http://agents.example.com"
    def remote(url: String) = new Remote(card(s"$url/a2a"))(PartialFunction.empty)
    for url <- Seq(http, "http://127.0.0.1.example.com", "ftp://agents.example.com", "agents.example.com") do
      val refusing = remote(url)
      withClue(url)(failure(refusing.connect(url = url)) shouldBe a[ValidationError])
      refusing.seen shouldBe empty
    remote(http).connect(A2aClientOptions(allowInsecureHttp = true), http).isRight shouldBe true
    for url <- Seq("http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:8080") do
      withClue(url)(remote(url).connect(url = url).isRight shouldBe true)
    // the card cannot take a call down to plain http either
    failure(new Remote(card(s"$http/a2a"))(PartialFunction.empty).connect()).message should include("https")
  }

  it should "choose the interface that speaks JSON-RPC and A2A 1.0, and say when there is none" in {
    val several = card()
    several("supportedInterfaces") = ujson.Arr(
      ujson.Obj("url" -> s"$Url/grpc", "protocolBinding" -> "GRPC", "protocolVersion" -> "1.0"),
      interface(s"$Url/old", "0.3"),
      interface("https://other.example.com/a2a"),
      interface(s"$Url/new", "1.0")
    )
    new Remote(several)(PartialFunction.empty).client().agent.url shouldBe s"$Url/new"
    failure(new Remote(card(version = "0.3"))(PartialFunction.empty).connect()).message should include("A2A 1.0")

    val tenant = card()
    tenant("supportedInterfaces")(0)("tenant") = "acme"
    failure(new Remote(tenant)(PartialFunction.empty).connect()).message should include("tenant")
    failure(new Remote(ujson.Arr())(PartialFunction.empty).connect()) shouldBe a[ValidationError]
  }

  it should "stop reading a card that is too long, and refuse options that cannot work" in {
    val long = card()
    long("description") = "x" * 5000
    val error = failure(new Remote(long)(PartialFunction.empty).connect(A2aClientOptions(maxCardBytes = 4096)))
    error shouldBe a[ValidationError]
    error.message should include("4096")

    val remote = new Remote()(PartialFunction.empty)
    failure(remote.connect(A2aClientOptions(idleTimeout = 0.seconds))).message should include("idleTimeout")
    failure(remote.connect(A2aClientOptions(allowedOrigins = Set("example.com")))).message should include("example.com")
    remote.seen shouldBe empty
  }

  // ---- what is sent ----

  "A request" should "carry the application's headers and wait longer than a server's 15 s keep-alive" in {
    val remote = new Remote()({ case _ => events(working, done) })
    val options =
      A2aClientOptions(headers = Map("Authorization" -> "Bearer s3cr3t-t0ken-value", "a2a-version" -> "0.3"))
    remote.client(options).send("hi", Some("c1")).isRight shouldBe true

    val Seq(cardRequest, message) = remote.seen.asScala.toSeq
    cardRequest.headers("Authorization") shouldBe "Bearer s3cr3t-t0ken-value"
    cardRequest.responseTimeout shouldBe 10.seconds
    message.headers("Authorization") shouldBe "Bearer s3cr3t-t0ken-value"
    message.headers.filter(_._1.equalsIgnoreCase("A2A-Version")) shouldBe Map("A2A-Version" -> "1.0")
    message.responseTimeout should be > 15.seconds
    message.idleTimeout should be > 15.seconds
    val sent = bodyOf(message)("params")("message")
    (sent("role").str, sent("contextId").str, sent("parts")) shouldBe (("ROLE_USER", "c1", ujson.Arr(text("hi"))))

    val whole = new Remote(card(streaming = false))({ case _ =>
      Right(json(result(ujson.Obj("task" -> task(status("COMPLETED"))))))
    })
    whole.client().send("hi").isRight shouldBe true
    // SendMessage answers when the task has ended, so its wait is the whole call's
    whole.seen.asScala.last.responseTimeout shouldBe A2aClientOptions.default.callTimeout
  }

  "A credential" should "appear in no error, and in no text of the options" in {
    val secret  = "zx9-very-private-value"
    val options = A2aClientOptions(headers = Map("X-API-Key" -> secret))
    options.toString should (include("X-API-Key").and(not).include(secret))
    failure(
      new Remote()(PartialFunction.empty).connect(A2aClientOptions(headers = Map("X-API-Key" -> s"$secret\n")))
    ).formatted should (include("X-API-Key").and(not).include(secret))

    val echo = s"your key $secret is not known"
    val replies = Seq[Result[StreamingHttpResponse]](
      Right(json(ujson.Obj("error" -> echo), status = 401)),
      Right(json(ujson.Obj("jsonrpc" -> "2.0", "id" -> 1, "error" -> ujson.Obj("code" -> -32600, "message" -> echo)))),
      events(working, update(status("REJECTED", text(echo))))
    )
    val errors = replies.map(reply => failure(new Remote()({ case _ => reply }).client(options).send("hi")))
    errors
      .map(_.getClass) shouldBe Seq(classOf[ServiceError], classOf[A2aError.Refused], classOf[A2aError.NotCompleted])
    errors.foreach { error =>
      error.formatted should (include("is not known").and(not).include(secret))
      (error.toString should not).include(secret)
    }
  }

  it should "not come back in the task's id, which the agent chooses, nor may that id be of any length" in {
    val secret = "zx9-another-private-value"
    val id     = s"id-$secret-" + "x" * 5000
    def named(state: String) =
      ujson.Obj("task" -> ujson.Obj("id" -> id, "contextId" -> s"c-$secret", "status" -> status(state)))
    val options = A2aClientOptions(headers = Map("X-API-Key" -> secret))
    val errors  = Map("FAILED" -> classOf[A2aError.NotCompleted], "WORKING" -> classOf[A2aError.NoAnswer])
    for (state, kind) <- errors do
      val error = failure(new Remote()({
        case "GetTask" => Right(json(result(named(state)("task"))))
        case _         => events(named(state))
      }).client(options).send("hi"))
      withClue(state) {
        error.getClass shouldBe kind
        for shown <- Seq(error.formatted, error.toString) do
          shown should (include("id-").and(not).include(secret))
          shown.length should be < 3000
        // `cancel` needs the id as it is
        (error match
          case e: A2aError.NotCompleted => e.taskId
          case e: A2aError.NoAnswer     => e.taskId
          case other                    => fail(s"unexpected $other")
        ) shouldBe id
      }
  }

  // ---- what comes back ----

  "An answer" should "join the pieces of each artifact, and start one again when it is replaced" in {
    val remote = new Remote()({ case _ =>
      events(
        working,
        piece(append = false, artifact("a", text("draft"))),
        piece(append = false, artifact("a", text("One "), text("two"))),
        piece(append = false, artifact("b", text("second"))),
        piece(append = true, artifact("a", text(" three"))),
        done
      )
    })
    answer(remote.client().send("go")).text shouldBe "One two three\nsecond"
  }

  it should "name the parts that are not text" in {
    val parts = Seq[ujson.Value](
      text("see"),
      ujson.Obj("raw"  -> "AAAA", "filename" -> "r.pdf", "mediaType" -> "application/pdf"),
      ujson.Obj("url"  -> "https://x.example.com/f"),
      ujson.Obj("data" -> ujson.Obj("a" -> 1))
    )
    val got = answer(new Remote()({ case _ =>
      events(ujson.Obj("task" -> task(status("COMPLETED"), artifact("a", parts*))))
    }).client().send("go"))
    got.text shouldBe "see"
    got.otherParts shouldBe Vector("file r.pdf (application/pdf)", "file link", "data")
  }

  it should "be the text of a plain message, or of the status when the task has no artifact" in {
    val message = ujson.Obj(
      "message" -> ujson.Obj(
        "role"      -> "ROLE_AGENT",
        "messageId" -> "m",
        "contextId" -> "c9",
        "parts"     -> ujson.Arr(text("hello"))
      )
    )
    val expected = A2aAnswer(A2aTaskState.Completed, "hello", Some("hello"), None, Some("c9"), Vector.empty, None)
    answer(new Remote()({ case _ => events(message) }).client().send("go")) shouldBe expected
    answer(
      new Remote(card(streaming = false))({ case _ => Right(json(result(message))) }).client().send("go")
    ) shouldBe expected

    val noted = answer(
      new Remote()({ case _ => events(working, update(status("COMPLETED", text("all done")))) }).client().send("go")
    )
    (noted.text, noted.taskId) shouldBe (("all done", Some("t1")))
  }

  it should "be given at INPUT_REQUIRED although the server keeps the stream open" in {
    val open  = broken(frames(Seq(working, update(status("INPUT_REQUIRED", text("which one?"))))), fail("read on"))
    val asked = answer(new Remote()({ case _ => stream(open) }).client().send("go"))
    asked shouldBe A2aAnswer(
      A2aTaskState.InputRequired,
      "which one?",
      Some("which one?"),
      Some("t1"),
      Some("c1"),
      Vector.empty,
      Some(A2aQuestion(s"$Url/a2a", "t1", Some("c1"), Some("m"), "which one?", Vector.empty))
    )
  }

  it should "not be made of a task that failed, was canceled or refused" in {
    val states = Map(
      "FAILED"   -> A2aTaskState.Failed,
      "CANCELED" -> A2aTaskState.Canceled,
      "REJECTED" -> A2aTaskState.Rejected
    )
    for (wire, state) <- states do
      val remote = new Remote()({ case _ =>
        events(working, piece(append = false, artifact("a", text("half"))), update(status(wire, text("because"))))
      })
      val error = failure(remote.client().send("go"))
      error shouldBe A2aError.NotCompleted(state, "t1", Some("c1"), Some("because"))
      error.message should include("because")
      error.isRetryable shouldBe false
      remote.methods shouldBe Seq("SendStreamingMessage")
  }

  // ---- replies that break ----

  private def half = frames(Seq(working, piece(append = false, artifact("a", text("half")))))

  /** The three ways a stream is lost: it just ends, in the middle of an event too, it fails, or it falls silent. */
  private def lost: Map[String, InputStream] = Map(
    "ends"    -> bytes(half),
    "is cut"  -> bytes(half + A2aSse.frame(ujson.write(result(done))).dropRight(1)),
    "fails"   -> broken(half, new IOException("connection reset")),
    "is idle" -> broken(half, new java.net.SocketTimeoutException("no response data"))
  )

  "A stream that ends early" should "be made good by asking for the task once" in {
    for (how, body) <- lost do
      val remote = new Remote()({
        case "SendStreamingMessage" => stream(body)
        case "GetTask" => Right(json(result(task(status("COMPLETED"), artifact("a", text("the whole answer"))))))
      })
      withClue(how) {
        answer(remote.client().send("go")).text shouldBe "the whole answer"
        remote.methods shouldBe Seq("SendStreamingMessage", "GetTask")
        bodyOf(remote.seen.asScala.last)("params") shouldBe ujson.Obj("id" -> "t1")
        remote.seen.asScala.last.responseTimeout shouldBe 10.seconds
      }
  }

  it should "be an error that names the state, never half an answer, when the task is not over" in {
    for (how, body) <- lost do
      val remote = new Remote()({
        case "SendStreamingMessage" => stream(body)
        case "GetTask"              => Right(json(result(task(status("WORKING")))))
      })
      withClue(how) {
        val error = failure(remote.client().send("go"))
        error should matchPattern { case A2aError.NoAnswer("t1", Some("c1"), Some(A2aTaskState.Working), _) => }
        error.message should include("TASK_STATE_WORKING")
        error.isRetryable shouldBe false
        remote.methods shouldBe Seq("SendStreamingMessage", "GetTask")
      }
  }

  it should "report the first failure when asking for the task fails too" in {
    val remote = new Remote()({
      case "SendStreamingMessage" => stream(broken(half, new IOException("connection reset")))
      case "GetTask"              => Left(NetworkError("still down", None, Url))
    })
    failure(remote.client().send("go")).message should include("connection reset")
  }

  it should "be an error when nothing came at all" in {
    val remote = new Remote()({ case _ => stream(bytes(": keep-alive\n\n")) })
    failure(remote.client().send("go")) shouldBe a[ValidationError]
    remote.methods shouldBe Seq("SendStreamingMessage")
  }

  "A reply" should "be refused when it is not A2A, or is about another task" in {
    val other = ujson.Obj("statusUpdate" -> ujson.Obj("taskId" -> "t2", "status" -> status("COMPLETED")))
    val wrong = Seq(
      stream(bytes("data: {not json\n\n")),
      events(ujson.Obj("surprise" -> 1)),
      events(ujson.Obj("task" -> ujson.Obj("id" -> 5))),
      events(working, other),
      events(working, update(ujson.Obj("state" -> "TASK_STATE_MADE_UP"))),
      // a task that says it is complete, with an artifact that cannot be read
      events(ujson.Obj("task" -> task(status("COMPLETED"), artifact("a", text("good")), ujson.Obj("parts" -> "x")))),
      Right(json(ujson.Obj("jsonrpc" -> "2.0", "id" -> 1))),
      Right(json(ujson.Arr()))
    )
    for (reply, i) <- wrong.zipWithIndex do
      val remote = new Remote()({ case "SendStreamingMessage" => reply })
      withClue(s"reply $i: ")(
        failure(remote.client().send("go")) should (be(a[ValidationError]).or(be(a[A2aError.NoAnswer])))
      )
  }

  it should "be read up to its limit and no further, however it is sent" in {
    var served = 0
    val endless = new InputStream:
      def read(): Int = { served += 1; if served > 200_000 then fail("read far past the limit") else 'x' }
    val limited = A2aClientOptions(maxResponseBytes = 10_000)
    val pieces  = Seq.fill(200)(piece(append = true, artifact("a", text("x" * 100))))
    for reply <- Seq(stream(endless), Right(json(ujson.Obj()).withBody(endless)), events(working +: pieces*)) do
      val remote = new Remote()({ case "SendStreamingMessage" => reply })
      failure(remote.client(limited).send("go")).message should include("10000 bytes")
  }

  it should "not last longer than callTimeout, although the server keeps the stream alive" in {
    val alive = new InputStream:
      private val beat = ": keep-alive\n\n".getBytes(UTF_8)
      def read(): Int  = beat(0)
      override def read(b: Array[Byte], off: Int, len: Int): Int =
        Thread.sleep(5)
        System.arraycopy(beat, 0, b, off, beat.length)
        beat.length
    val remote = new Remote()({
      case "SendStreamingMessage" => stream(new SequenceInputStream(bytes(frames(Seq(working))), alive))
      case "GetTask"              => Right(json(result(task(status("WORKING")))))
    })
    val limit: FiniteDuration = 200.millis
    failure(remote.client(A2aClientOptions(callTimeout = limit)).send("go")) should matchPattern {
      case A2aError.NoAnswer("t1", _, _, Some(e: TimeoutError)) if e.timeoutDuration == limit =>
    }
  }

  it should "close the stream however the call ends, and pass on what the listener throws" in {
    var closed = 0
    def closing(text: String) = new ByteArrayInputStream(text.getBytes(UTF_8)):
      override def close(): Unit = closed += 1
    val remote = new Remote()({ case "SendStreamingMessage" => stream(closing(frames(Seq(working, done)))) })
    remote.client().send("go").isRight shouldBe true
    closed shouldBe 1
    (the[IllegalStateException] thrownBy
      remote.client().stream("go")(_ => throw new IllegalStateException("mine")) should have).message("mine")
    closed shouldBe 2
  }

  "A call interrupted before the task is known" should "return CancelledError and cancel nothing" in {
    val remote = new Remote()({ case _ => Left(CancelledError("http.POST")) })
    failure(remote.client().send("go")) shouldBe a[CancelledError]
    remote.methods shouldBe Seq("SendStreamingMessage")
  }
