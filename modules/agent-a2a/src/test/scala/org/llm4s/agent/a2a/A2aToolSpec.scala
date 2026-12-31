package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.ThreadId
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolOutcome }
import org.llm4s.error.{ CancelledError, NetworkError }
import org.llm4s.http.{ HttpBody, HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.model.ToolMessage
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ ByteArrayInputStream, FilterInputStream }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, LinkedBlockingQueue, TimeUnit }
import scala.concurrent.duration.{ DurationInt, FiniteDuration }
import scala.jdk.CollectionConverters._
import scala.util.Using

/** [[A2aTool]] as an llm4s agent uses it: its model calls the tool, and reads what the tool made of the reply. */
class A2aToolSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport.{ Served, Slow, StreamingClient }

  /** An agent whose model asks the remote agent `message` once, then ends its turn. */
  final private class Caller(client: A2aClient, message: String = "greet", timeout: Option[FiniteDuration] = None):
    val model = ScriptedLLMClient.of(
      CompletionFixture.withToolCall("helper", ujson.Obj("message" -> message)),
      CompletionFixture.simple("done")
    )

    /** What each call of the tool came to, as the tool loop gets it. */
    val outcomes     = new LinkedBlockingQueue[ToolOutcome]()
    private val tool = A2aTool(client, "helper", "Knows how to greet", timeout)
    private val recording = AgentTool(tool.spec) { (args, context) =>
      val outcome = tool.execute(args, context)
      outcomes.add(outcome)
      outcome
    }
    val agent: Agent = AgentFixture.built(Agent.builder("caller", model).withToolSet(SpecTools.set(recording)))

    /** Runs the turn and returns the tool's result, as the model reads it. */
    def result(): String =
      agent.run("go").fold(e => fail(e.message), _ => ())
      model.sent.last.collect { case m: ToolMessage => m.content }.last

  private def withClient[A](agent: Agent)(test: (A2aClient, Served) => A): A =
    Using.resource(new Served(agent)) { served =>
      Using.resource(Llm4sHttpClient.create())(http => test(connected(served, http), served))
    }

  private def connected(served: Served, http: Llm4sHttpClient): A2aClient =
    A2aClient.connect(served.url, http).fold(e => fail(e.message), identity)

  /**
   * `http`, whose `waiting` opens when the client has read an event, and so the task's id, and waits for another. It
   * keeps the ids of the messages sent.
   */
  final private class Watched(http: Llm4sHttpClient) extends Llm4sHttpClient:
    val waiting    = new CountDownLatch(1)
    val messageIds = new CopyOnWriteArrayList[String]()

    def send(request: HttpRequest): Result[StreamingHttpResponse] =
      request.body match
        case HttpBody.Text(body) =>
          ujson.read(body)("params").obj.get("message").foreach(m => messageIds.add(m("messageId").str))
        case _ => ()
      http.send(request).map { response =>
        response.withBody(new FilterInputStream(response.body):
          private var last = ""
          override def read(bytes: Array[Byte], offset: Int, length: Int): Int =
            if last.endsWith("\n\n") then waiting.countDown()
            val n = super.read(bytes, offset, length)
            if n > 0 then last = (last + new String(bytes, offset, n, UTF_8)).takeRight(2)
            n
        )
      }

  "An agent" should "use a remote agent as a tool and read its answer" in {
    val greeter = AgentFixture.built(Agent.builder("assistant", new StreamingClient("Hel", "lo")).withStreaming())
    withClient(greeter) { (client, served) =>
      val caller = new Caller(client)
      caller.result() shouldBe "Hello"
      served.methods.asScala shouldBe Seq("SendStreamingMessage")

      // the model sees the application's words, none of the card's
      val offered = caller.model.calls.head._2.tools
      offered.map(t => (t.name, t.description)) shouldBe Seq(("helper", "Knows how to greet"))
    }
  }

  "A cancelled run" should "cancel the remote task" in {
    val slow = new Slow
    withClient(slow.agent) { (_, served) =>
      Using.resource(Llm4sHttpClient.create()) { http =>
        val watched = new Watched(http)
        val caller  = new Caller(connected(served, watched))
        val run     = caller.agent.start(ThreadId("t"), "go").fold(e => fail(e.message), identity)
        slow.entered.await(20, TimeUnit.SECONDS) shouldBe true
        watched.waiting.await(20, TimeUnit.SECONDS) shouldBe true
        run.cancel()
        slow.stopped.await(20, TimeUnit.SECONDS) shouldBe true
        // a cancellation, not an error that a retrying wrapper would run again
        caller.outcomes.poll(20, TimeUnit.SECONDS) should matchPattern { case ToolOutcome.Fatal(_: CancelledError) => }
        served.methods.asScala shouldBe Seq("SendStreamingMessage", "CancelTask")
      }
    }
  }

  "A recovered run" should "send the message again under the same id, so that the remote agent can tell" in {
    val slow = new Slow
    withClient(slow.agent) { (_, served) =>
      Using.resource(Llm4sHttpClient.create()) { http =>
        val watched = new Watched(http)
        val caller  = new Caller(connected(served, watched))
        val run     = caller.agent.start(ThreadId("t"), "go").fold(e => fail(e.message), identity)
        watched.waiting.await(20, TimeUnit.SECONDS) shouldBe true
        run.cancel()
        run.await().isLeft shouldBe true

        caller.agent.recover(ThreadId("t")).fold(e => fail(e.message), _.answer) shouldBe Some("done")
        watched.messageIds.asScala should have size 2
        watched.messageIds.asScala.distinct should have size 1

        // another call is another message
        new Caller(connected(served, watched)).result()
        watched.messageIds.asScala.distinct should have size 2
      }
    }
  }

  "A call past the tool's timeout" should "cancel the remote task, and the run goes on" in {
    val slow = new Slow
    withClient(slow.agent) { (client, served) =>
      new Caller(client, timeout = Some(2.seconds)).result() should include("timed out after 2000 ms")
      slow.stopped.await(20, TimeUnit.SECONDS) shouldBe true
      served.methods.asScala shouldBe Seq("SendStreamingMessage", "CancelTask")
    }
  }

  "A remote agent that asks for input" should "have its task cancelled, and the model sees that it asked" in {
    val deploy = SpecTools.tool("deploy")((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("deployed"))))
    val asking = AgentFixture.built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))))
        .withToolSet(SpecTools.set(deploy))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review it")))
    )
    withClient(asking) { (client, served) =>
      (new Caller(client).result() should include).regex("asked for input, which this call cannot give: .*needs input")
      served.methods.asScala shouldBe Seq("SendStreamingMessage", "CancelTask")
    }
  }

  /** A remote agent that streams `events` and answers `GetTask` and `CancelTask` with a working task. */
  final private class Scripted(events: ujson.Value*) extends Llm4sHttpClient:
    val methods = new CopyOnWriteArrayList[String]()

    def send(request: HttpRequest): Result[StreamingHttpResponse] =
      if request.url.endsWith(A2aAgentCard.WellKnownPath) then Right(json(card))
      else
        val method = request.body match
          case HttpBody.Text(body) => ujson.read(body)("method").str
          case other               => fail(s"expected a text body, got $other")
        methods.add(method)
        if method != "SendStreamingMessage" then Right(json(result(task("WORKING"))))
        else if events.isEmpty then Left(NetworkError("connection refused", None, request.url))
        else
          val body = events.map(e => A2aSse.frame(ujson.write(result(e)))).mkString.getBytes(UTF_8)
          Right(
            StreamingHttpResponse(200, new ByteArrayInputStream(body), Map("content-type" -> Seq(A2aSse.ContentType)))
          )

    def client: A2aClient = A2aClient.connect("https://agents.example.com", this).fold(e => fail(e.message), identity)

    private def json(value: ujson.Value) =
      HttpResponse(200, ujson.write(value), Map("content-type" -> Seq("application/json"))).toStreaming
    private def result(value: ujson.Value) = ujson.Obj("jsonrpc" -> "2.0", "id" -> 1, "result" -> value)
    private def card = ujson.Obj(
      "name"         -> "Helper",
      "capabilities" -> ujson.Obj("streaming" -> true),
      "supportedInterfaces" -> ujson.Arr(
        ujson
          .Obj("url" -> "https://agents.example.com/a2a", "protocolBinding" -> "JSONRPC", "protocolVersion" -> "1.0")
      )
    )

  private def task(state: String, says: Option[String] = None, parts: Seq[ujson.Value] = Nil): ujson.Obj =
    val status = ujson.Obj("state" -> s"TASK_STATE_$state")
    says.foreach { t =>
      status("message") =
        ujson.Obj("role" -> "ROLE_AGENT", "messageId" -> "m", "parts" -> ujson.Arr(ujson.Obj("text" -> t)))
    }
    val json = ujson.Obj("id" -> "t1", "contextId" -> "c1", "status" -> status)
    if parts.nonEmpty then json("artifacts") = ujson.Arr(ujson.Obj("artifactId" -> "a", "parts" -> parts))
    json
  private def whole(t: ujson.Obj): ujson.Obj = ujson.Obj("task" -> t)

  "A failure of the remote agent" should "be an error the model sees, sent once and left with no task running" in {
    val once = Seq("SendStreamingMessage")
    val cases = Seq(
      ("failed", new Scripted(whole(task("FAILED", Some("no such order")))), "no such order", once),
      ("rejected", new Scripted(whole(task("REJECTED"))), "TASK_STATE_REJECTED", once),
      ("sign-in", new Scripted(whole(task("AUTH_REQUIRED"))), "waits for a sign-in", once :+ "CancelTask"),
      ("lost", new Scripted(whole(task("WORKING"))), "gave no answer", once ++ Seq("GetTask", "CancelTask")),
      ("not reached", new Scripted(), "connection refused", once)
    )
    for (how, remote, says, methods) <- cases do
      withClue(how) {
        new Caller(remote.client).result() should include(says)
        remote.methods.asScala shouldBe methods
      }
  }

  "An answer" should "name the parts that are not shown, and say so when there is nothing at all" in {
    val file = ujson.Obj("url" -> "https://x.example/r.pdf", "filename" -> "r.pdf", "mediaType" -> "application/pdf")
    def read(parts: ujson.Value*) = new Caller(new Scripted(whole(task("COMPLETED", parts = parts))).client).result()

    read(
      ujson.Obj("text" -> "see the file"),
      file
    ) shouldBe "see the file\n[Not shown: file link r.pdf (application/pdf)]"
    read(file) shouldBe "[Not shown: file link r.pdf (application/pdf)]"
    read() shouldBe "[The remote agent finished without an answer.]"
  }

  "A blank message" should "not be sent" in {
    val remote = new Scripted(whole(task("COMPLETED")))
    new Caller(remote.client, message = " ").result() should include("must not be blank")
    remote.methods.asScala shouldBe empty
  }
