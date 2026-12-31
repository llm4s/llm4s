package org.llm4s.agent.a2a

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.error.CancelledError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.{ InetAddress, InetSocketAddress }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters._
import scala.util.Using

/** [[A2aClient]] against this module's own [[A2aServer]], over core's HTTP client and a loopback port. */
class A2aClientSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport.StreamingClient

  /** `agent` served as a transport serves it, on a free port. `methods` are the JSON-RPC methods called so far. */
  final private class Served(agent: Agent, streaming: Boolean = true) extends AutoCloseable:
    private val http     = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    val url: String      = s"http://127.0.0.1:${http.getAddress.getPort}"
    val methods          = new CopyOnWriteArrayList[String]()
    val server: A2aServer =
      A2aServer(agent, A2aAgentCard("Helper", "Answers questions", s"$url/a2a")).fold(e => fail(e.message), identity)

    http.setExecutor(executor)
    http.createContext(A2aAgentCard.WellKnownPath, x => answer(x, ujson.write(card)))
    http.createContext("/a2a", x => rpc(x))
    http.start()

    private def card =
      val json = server.card.toJson
      json("capabilities")("streaming") = streaming
      json

    private def rpc(x: HttpExchange): Unit =
      val body = new String(x.getRequestBody.readAllBytes(), UTF_8)
      methods.add(ujson.read(body)("method").str)
      server.handle(body, A2aScope.Unscoped, Option(x.getRequestHeaders.getFirst("A2A-Version"))) match
        case A2aReply.Single(json) => answer(x, json)
        case A2aReply.NoReply      => x.sendResponseHeaders(204, -1)
        case A2aReply.Events(write) =>
          x.getResponseHeaders.set("Content-Type", A2aSse.ContentType)
          x.sendResponseHeaders(200, 0)
          Using.resource(x.getResponseBody) { out =>
            write { json =>
              out.write(A2aSse.frame(json).getBytes(UTF_8))
              out.flush()
            }
          }

    private def answer(x: HttpExchange, json: String): Unit =
      val bytes = json.getBytes(UTF_8)
      x.getResponseHeaders.set("Content-Type", "application/json")
      x.sendResponseHeaders(200, bytes.length)
      Using.resource(x.getResponseBody)(_.write(bytes))

    def close(): Unit =
      http.stop(0)
      executor.shutdownNow(): Unit

  private def withClient[A](agent: Agent, streaming: Boolean = true)(test: (A2aClient, Served) => A): A =
    Using.resource(new Served(agent, streaming)) { served =>
      Using.resource(Llm4sHttpClient.create()) { http =>
        test(A2aClient.connect(served.url, http).fold(e => fail(e.message), identity), served)
      }
    }

  private def greeter = AgentFixture.built(Agent.builder("assistant", new StreamingClient("Hel", "lo")).withStreaming())

  "A client" should "read the agent's card and stream its answer" in withClient(greeter) { (client, served) =>
    client.agent shouldBe A2aRemoteAgent("Helper", "Answers questions", s"${served.url}/a2a", streaming = true)

    val heard  = new CopyOnWriteArrayList[A2aUpdate]()
    val answer = client.stream("greet")(u => heard.add(u): Unit).fold(e => fail(e.message), identity)

    answer.state shouldBe A2aTaskState.Completed
    // the server sends "Hel", "lo" and then the whole answer again, in place of the pieces
    answer.text shouldBe "Hello"
    answer.otherParts shouldBe empty
    heard.asScala.head shouldBe A2aUpdate.Started(answer.taskId.get, answer.contextId)
    heard.asScala.collect { case t: A2aUpdate.Text => (t.text, t.append) } shouldBe
      Seq(("Hel", false), ("lo", true), ("Hello", false))
    served.methods.asScala shouldBe Seq("SendStreamingMessage")
  }

  it should "use SendMessage for an agent that does not stream" in withClient(greeter, streaming = false) {
    (client, served) =>
      val answer = client.send("greet").fold(e => fail(e.message), identity)
      (answer.state, answer.text) shouldBe ((A2aTaskState.Completed, "Hello"))
      served.methods.asScala shouldBe Seq("SendMessage")
  }

  it should "continue a conversation by its contextId, each message being a task of its own" in {
    val model = ScriptedLLMClient.of(CompletionFixture.simple("one"), CompletionFixture.simple("two"))
    withClient(AgentFixture.built(Agent.builder("assistant", model))) { (client, _) =>
      val first  = client.send("first").fold(e => fail(e.message), identity)
      val second = client.send("second", first.contextId).fold(e => fail(e.message), identity)
      second.contextId shouldBe first.contextId
      second.taskId should not be first.taskId
      (model.sent.last.map(_.content) should contain).inOrder("first", "one", "second")
    }
  }

  it should "return the question when the agent asks for input, with the ids an answer needs" in {
    val deploy = SpecTools.tool("deploy")((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("deployed"))))
    def agent = AgentFixture.built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))))
        .withToolSet(SpecTools.set(deploy))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review it")))
    )
    for streaming <- Seq(true, false) do
      withClient(agent, streaming) { (client, served) =>
        val asked = client.send("deploy").fold(e => fail(e.message), identity)
        asked.state shouldBe A2aTaskState.InputRequired
        asked.statusMessage.get should include("needs input")
        asked.text shouldBe asked.statusMessage.get
        asked.otherParts shouldBe Vector("data (application/json)")
        asked.contextId should not be empty
        client.cancel(asked.taskId.get) shouldBe Right(A2aTaskState.Canceled)
        served.methods.asScala.last shouldBe "CancelTask"
      }
  }

  /** An agent whose tool runs until it is cancelled: `entered` when it starts, `stopped` when it is interrupted. */
  final private class Slow:
    val entered = new CountDownLatch(1)
    val stopped = new CountDownLatch(1)
    private val tool = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      if CancelledError.attempt("slow")(Right(Thread.sleep(60_000))).isLeft then stopped.countDown()
      ToolOutcome.success(ToolContent.Json(ujson.Str("never")))
    }
    val agent: Agent = AgentFixture.built(
      Agent.builder("assistant", ScriptedLLMClient.of(calling(call("c1", "slow")))).withToolSet(SpecTools.set(tool))
    )

  "A call whose thread is interrupted" should "cancel the remote task and keep the interrupt" in {
    // an interrupt ends a blocked read in another way on a virtual thread
    for thread <- Seq[Runnable => Thread](Thread.ofPlatform().start(_), Thread.ofVirtual().start(_)) do
      val slow = new Slow
      withClient(slow.agent) { (client, served) =>
        val outcome = new AtomicReference[(Result[A2aAnswer], Boolean)]()
        val started = new CountDownLatch(1)
        val caller = thread { () =>
          val answer = client.stream("go") {
            case _: A2aUpdate.Started => started.countDown()
            case _                    => ()
          }
          outcome.set((answer, Thread.currentThread().isInterrupted))
        }
        slow.entered.await(20, TimeUnit.SECONDS) shouldBe true
        started.await(20, TimeUnit.SECONDS) shouldBe true
        caller.interrupt()
        caller.join(20_000)
        val (answer, interrupted) = outcome.get
        answer.left.map(_.getClass) shouldBe Left(classOf[CancelledError])
        interrupted shouldBe true
        served.methods.asScala shouldBe Seq("SendStreamingMessage", "CancelTask")
        slow.stopped.await(20, TimeUnit.SECONDS) shouldBe true
      }
  }

  "cancel" should "work from an interrupted thread, and say when there is nothing to cancel" in {
    val slow = new Slow
    withClient(slow.agent) { (client, _) =>
      val taskId = new AtomicReference[String]()
      val ended  = new AtomicReference[Result[A2aAnswer]]()
      val caller = Thread.ofVirtual().start { () =>
        ended.set(client.stream("go") {
          case A2aUpdate.Started(id, _) => taskId.set(id)
          case _                        => ()
        })
      }
      slow.entered.await(20, TimeUnit.SECONDS) shouldBe true
      while taskId.get == null do Thread.sleep(5)

      Thread.currentThread().interrupt()
      val canceled = client.cancel(taskId.get)
      // the flag is kept; clearing it here lets the rest of the test run
      Thread.interrupted() shouldBe true
      canceled shouldBe Right(A2aTaskState.Canceled)

      caller.join(20_000)
      ended.get shouldBe a[Left[?, ?]]
      ended.get.left.toOption.get should matchPattern {
        case A2aError.NotCompleted(A2aTaskState.Canceled, id, _, Some(_)) if id == taskId.get =>
      }
      client.cancel(taskId.get).left.toOption.get should matchPattern { case A2aError.Refused(-32002, _) => }
      client.cancel("no-such-task").left.toOption.get should matchPattern { case A2aError.Refused(-32001, _) => }
    }
  }
