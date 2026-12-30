package org.llm4s.agent.a2a

import org.llm4s.error.{ CancelledError, LLMError, NetworkError, TimeoutError, ValidationError }
import org.llm4s.http.{ HttpBody, HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ read, write }

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ ConcurrentLinkedDeque, CopyOnWriteArrayList }
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters._

/** How [[A2aClient]] goes on with a remote task that waits for its caller: a question answered, a sign-in done. */
class A2aClientAnswersSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  private val Url = "https://agents.example.com"

  /** An agent that replies with `script`, one entry for each JSON-RPC request; the last one is repeated. */
  final private class Remote(script: (() => Result[StreamingHttpResponse])*) extends Llm4sHttpClient:
    private val left = new ConcurrentLinkedDeque(script.asJava)
    val requests     = new CopyOnWriteArrayList[ujson.Value]()
    def send(request: HttpRequest): Result[StreamingHttpResponse] =
      if request.url.endsWith(A2aAgentCard.WellKnownPath) then Right(json(card(request.url)))
      else
        request.body match
          case HttpBody.Text(text) => requests.add(ujson.read(text))
          case other               => fail(s"expected a text body, got $other")
        (if left.size > 1 then left.poll() else left.peek()) ()
    def methods: Seq[String] = requests.asScala.toSeq.map(_("method").str)
    def client(options: A2aClientOptions = A2aClientOptions.default, url: String = Url): A2aClient =
      A2aClient.connect(url, this, options).fold(e => fail(e.message), identity)

  private def card(url: String): ujson.Value = ujson.Obj(
    "name"        -> "Helper",
    "description" -> "Helps",
    "supportedInterfaces" -> ujson.Arr(
      ujson.Obj(
        "url"             -> url.replace(A2aAgentCard.WellKnownPath, "/a2a"),
        "protocolBinding" -> "JSONRPC",
        "protocolVersion" -> "1.0"
      )
    ),
    "capabilities" -> ujson.Obj("streaming" -> true)
  )

  private def json(value: ujson.Value): StreamingHttpResponse =
    HttpResponse(200, ujson.write(value), Map("content-type" -> Seq("application/json"))).toStreaming
  private def result(value: ujson.Value): ujson.Obj = ujson.Obj("jsonrpc" -> "2.0", "id" -> 1, "result" -> value)

  private def text(value: String): ujson.Obj      = ujson.Obj("text" -> value)
  private def data(value: ujson.Value): ujson.Obj = ujson.Obj("data" -> value, "mediaType" -> "application/json")

  /** The task `t1` in `state`, whose status message has the id `says` and `parts`. */
  private def task(state: String, says: String, parts: ujson.Value*): ujson.Obj =
    val message = ujson.Obj("role" -> "ROLE_AGENT", "parts" -> parts)
    if says.nonEmpty then message("messageId") = says
    ujson.Obj(
      "id"        -> "t1",
      "contextId" -> "c1",
      "status"    -> ujson.Obj("state" -> s"TASK_STATE_$state", "message" -> message)
    )

  // the replies: a task as `GetTask` gives it, a stream of its changes, a JSON-RPC error, a lost connection
  private def now(task: ujson.Obj)(): Result[StreamingHttpResponse] = Right(json(result(task)))
  private def stream(tasks: ujson.Obj*)(): Result[StreamingHttpResponse] =
    val body = tasks.map(t => A2aSse.frame(ujson.write(result(ujson.Obj("task" -> t))))).mkString.getBytes(UTF_8)
    Right(StreamingHttpResponse(200, new ByteArrayInputStream(body), Map("content-type" -> Seq("text/event-stream"))))
  private def refusal(code: Int)(): Result[StreamingHttpResponse] =
    Right(json(ujson.Obj("jsonrpc" -> "2.0", "id" -> 1, "error" -> ujson.Obj("code" -> code, "message" -> "no"))))
  private def reset(): Result[StreamingHttpResponse] = Left(NetworkError("connection reset", None, Url))

  private val which = task("INPUT_REQUIRED", "m1", text("Which order?"), data(ujson.Obj("orders" -> ujson.Arr(17, 18))))
  private val when  = task("INPUT_REQUIRED", "m2", text("Which day?"))
  private val working = task("WORKING", "m3", text("looking"))
  private val done    = task("COMPLETED", "m4", text("It is on its way."))
  private val failed  = task("FAILED", "m5", text("no such order"))
  private val signIn  = task("AUTH_REQUIRED", "a1", text("Sign in at https://login.example.com/x"))

  private def failure[A](result: Result[A]): LLMError = result.fold(identity, r => fail(s"expected an error, got $r"))
  private def answer(result: Result[A2aAnswer]): A2aAnswer = result.fold(e => fail(e.message), identity)

  /** The question in `task`, as `send` returns it. */
  private def asked(task: ujson.Obj = which): A2aQuestion =
    answer(new Remote(stream(task)).client().send("go")).question.get
  private def toSignIn: A2aSignIn = failure(new Remote(stream(signIn)).client().send("go")) match
    case A2aError.SignInRequired(it) => it
    case other                       => fail(s"expected a sign-in, got $other")

  private val seventeen = A2aInput.Text("17")

  "A question" should "hold all that its answer needs, and be the same after it was stored" in {
    val question = asked()
    question.agent shouldBe s"$Url/a2a"
    (question.taskId, question.contextId, question.questionId) shouldBe (("t1", Some("c1"), Some("m1")))
    question.prompt shouldBe "Which order?"
    question.data shouldBe Vector(ujson.Obj("orders" -> ujson.Arr(17, 18)))
    read[A2aQuestion](write(question)) shouldBe question
    // a finished task asks nothing
    answer(new Remote(stream(done)).client().send("go")).question shouldBe None
  }

  "An answer" should "go to the task that asked, with the message id given" in {
    val remote = new Remote(now(which), stream(working, done))
    val heard  = new CopyOnWriteArrayList[A2aUpdate]()
    val reply  = answer(remote.client().answer(asked(), seventeen, Some("stable-1"), u => heard.add(u): Unit))
    (reply.state, reply.text, reply.taskId) shouldBe ((A2aTaskState.Completed, "It is on its way.", Some("t1")))
    remote.methods shouldBe Seq("GetTask", "SendStreamingMessage")
    remote.requests.get(1)("params")("message") shouldBe ujson.Obj(
      "messageId" -> "stable-1",
      "role"      -> "ROLE_USER",
      "parts"     -> ujson.Arr(text("17")),
      "contextId" -> "c1",
      "taskId"    -> "t1"
    )
    heard.asScala should contain(A2aUpdate.Status(A2aTaskState.Working, Some("looking")))
  }

  it should "be sent as data when it is JSON, with an id of its own when none is given" in {
    val remote = new Remote(now(which), stream(done), now(which), stream(done))
    val client = remote.client()
    val value  = ujson.Obj("order" -> 17)
    for _ <- 1 to 2 do answer(client.answer(asked(), A2aInput.Data(value)))
    val sent = Seq(1, 3).map(remote.requests.get(_)("params")("message"))
    sent.map(_("parts")) shouldBe Seq.fill(2)(ujson.Arr(data(value)))
    sent.map(_("messageId").str).distinct should have size 2
  }

  it should "bring the agent's next question, if it has one" in {
    val next = answer(new Remote(now(which), stream(working, when)).client().answer(asked(), seventeen))
    (next.state, next.question.map(_.prompt)) shouldBe ((A2aTaskState.InputRequired, Some("Which day?")))
  }

  it should "not reach another question than the one it is for" in {
    val remote = new Remote(now(when))
    answer(remote.client().answer(asked(), seventeen)).question.map(_.questionId) shouldBe Some(Some("m2"))
    remote.methods shouldBe Seq("GetTask")
  }

  it should "not be sent again when the task went on: its end is waited for, and returned" in {
    val remote = new Remote(now(working), now(working), now(done))
    answer(remote.client().answer(asked(), seventeen)).text shouldBe "It is on its way."
    remote.methods shouldBe Seq("GetTask", "GetTask", "GetTask")

    val over = new Remote(now(failed))
    failure(over.client().answer(asked(), seventeen)) shouldBe
      A2aError.NotCompleted(A2aTaskState.Failed, "t1", Some("c1"), Some("no such order"))
    over.methods shouldBe Seq("GetTask")
  }

  it should "not take the question it answers, repeated by the stream, for a new one" in {
    val remote = new Remote(now(which), stream(which, working, done))
    answer(remote.client().answer(asked(), seventeen)).text shouldBe "It is on its way."
    remote.methods should have size 2
  }

  it should "not be sent twice when the reply is lost" in {
    val remote = new Remote(now(which), stream(working), now(done))
    answer(remote.client().answer(asked(), seventeen)).text shouldBe "It is on its way."
    remote.methods shouldBe Seq("GetTask", "SendStreamingMessage", "GetTask")

    // lost before the agent said anything, and the agent still asks: that is what the caller hears
    val unheard = new Remote(now(which), () => reset(), now(which))
    answer(unheard.client().answer(asked(), seventeen)).question shouldBe Some(asked())
    unheard.methods shouldBe Seq("GetTask", "SendStreamingMessage", "GetTask")
  }

  it should "be matched by the question's text and data when the agent gave the question no id" in {
    val unnamed = task("INPUT_REQUIRED", "", text("Which order?"))
    val same    = new Remote(now(unnamed), stream(done))
    answer(same.client().answer(asked(unnamed), seventeen)).text shouldBe "It is on its way."
    same.methods should have size 2

    val others = Seq(
      task("INPUT_REQUIRED", "", text("Which day?")),
      task("INPUT_REQUIRED", "", text("Which order?"), data(1)),
      task("INPUT_REQUIRED", "m9", text("Which order?"))
    )
    for other <- others do
      val remote = new Remote(now(other))
      answer(remote.client().answer(asked(unnamed), seventeen)).question should not be empty
      withClue(other)(remote.methods shouldBe Seq("GetTask"))
  }

  it should "say so when the task is gone, and start no other" in {
    val before = new Remote(refusal(-32001))
    failure(before.client().answer(asked(), seventeen)) shouldBe A2aError.TaskUnavailable("t1")
    before.methods shouldBe Seq("GetTask")

    val after = new Remote(now(which), refusal(-32001))
    failure(after.client().answer(asked(), seventeen)) shouldBe A2aError.TaskUnavailable("t1")
    after.methods shouldBe Seq("GetTask", "SendStreamingMessage")

    // another refusal is the agent's own reason
    failure(new Remote(now(which), refusal(-32602)).client().answer(asked(), seventeen)) shouldBe
      A2aError.Refused(-32602, "no")

    val error = A2aError.TaskUnavailable("t" * 5000)
    error.isRetryable shouldBe false
    error.formatted.length should be < 3000
  }

  it should "go to no other agent, and not be empty" in {
    val remote = new Remote(now(which), stream(done))
    val other  = remote.client(url = "https://other.example.com")
    failure(other.answer(asked(), seventeen)) shouldBe a[ValidationError]
    failure(other.signedIn(toSignIn)) shouldBe a[ValidationError]
    failure(remote.client().answer(asked(), A2aInput.Text(" \n"))) shouldBe a[ValidationError]
    failure(remote.client().answer(asked(), seventeen, Some(" "))) shouldBe a[ValidationError]
    remote.requests shouldBe empty
  }

  "A task that waits for a sign-in" should "be an error of its own, with the instructions as the agent wrote them" in {
    val it = toSignIn
    (it.agent, it.taskId, it.contextId, it.requestId) shouldBe ((s"$Url/a2a", "t1", Some("c1"), Some("a1")))
    it.instructions shouldBe "Sign in at https://login.example.com/x"
    read[A2aSignIn](write(it)) shouldBe it
    A2aError.SignInRequired(it).isRetryable shouldBe false
  }

  it should "be waited for after the sign-in, with no message sent" in {
    val remote = new Remote(now(signIn), now(working), now(done))
    answer(remote.client().signedIn(toSignIn)).text shouldBe "It is on its way."
    remote.methods shouldBe Seq("GetTask", "GetTask", "GetTask")
    failure(new Remote(refusal(-32001)).client().signedIn(toSignIn)) shouldBe A2aError.TaskUnavailable("t1")
  }

  it should "be asked for again when the agent does not see it in time, and at once when it is another one" in {
    val quick = A2aClientOptions(requestTimeout = 400.millis)
    failure(new Remote(now(signIn)).client(quick).signedIn(toSignIn)) shouldBe A2aError.SignInRequired(toSignIn)

    val second = new Remote(now(task("AUTH_REQUIRED", "a2", text("Now the other one"))))
    failure(second.client().signedIn(toSignIn)) should matchPattern {
      case A2aError.SignInRequired(it) if it.requestId.contains("a2") =>
    }
    second.methods shouldBe Seq("GetTask")
  }

  "Waiting" should "end after callTimeout, with the task's id" in {
    val remote = new Remote(now(working))
    failure(remote.client(A2aClientOptions(callTimeout = 400.millis)).await("t1")) should matchPattern {
      case A2aError.NoAnswer("t1", Some("c1"), Some(A2aTaskState.Working), Some(_: TimeoutError)) =>
    }
    remote.requests.size should be < 5
  }

  it should "refuse another task than the one asked for" in {
    failure(new Remote(now(done)).client().await("t2")) shouldBe a[ValidationError]
  }

  it should "cancel the remote task when its thread is interrupted, and keep the interrupt" in {
    val remote  = new Remote(now(working))
    val client  = remote.client()
    val outcome = new AtomicReference[(Result[A2aAnswer], Boolean)]()
    val caller = Thread.ofPlatform().start { () =>
      val ended = client.await("t1")
      outcome.set((ended, Thread.currentThread().isInterrupted))
    }
    while remote.requests.isEmpty do Thread.sleep(5)
    Thread.sleep(50)
    caller.interrupt()
    caller.join(10_000)
    val (ended, interrupted) = outcome.get
    ended.left.map(_.getClass) shouldBe Left(classOf[CancelledError])
    interrupted shouldBe true
    remote.methods.last shouldBe "CancelTask"
  }
