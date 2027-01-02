package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling, Text }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolContext, ToolOutcome }
import org.llm4s.error.CancelledError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter

import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters._
import scala.util.Using

/** [[A2aClient]] against this module's own [[A2aServer]], over core's HTTP client and a loopback port. */
class A2aClientSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport.{ Served, Slow, StreamingClient }

  final case class Confirm(prompt: String) derives ReadWriter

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

  "An answer" should "decide an approval, and answer a plain question with text" in {
    val deploy = SpecTools.tool("deploy")((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("deployed"))))
    val asking = new AgentTool.Asking[Text, Confirm, String](SpecTools.spec("name")) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm("your name?"))
      def resume(args: Text, question: Confirm, answer: String, context: ToolContext): ToolOutcome =
        ToolOutcome.success(ToolContent.Json(ujson.Str(s"hello $answer")))
    }
    for streaming <- Seq(true, false) do
      val model = ScriptedLLMClient.of(
        calling(call("c1", "deploy", "prod")),
        calling(call("c2", "name", "x")),
        CompletionFixture.simple("greeted")
      )
      val agent = AgentFixture.built(
        Agent
          .builder("assistant", model)
          .withToolSet(SpecTools.set(deploy, asking))
          .withMiddleware(new ApprovalMiddleware(c => Option.when(c.call.name == "deploy")("review it")))
      )
      withClient(agent, streaming) { (client, served) =>
        def question(answer: Result[A2aAnswer]) = answer.fold(e => fail(e.message), identity).question.get
        val approval                            = question(client.send("deploy, then greet"))
        val pending                             = approval.data.head("interrupts")(0)
        pending("kind").str shouldBe "approval"
        val decision = ujson.Obj("answers" -> ujson.Obj(pending("id").str -> ujson.Obj("decision" -> "approve")))

        val name = question(client.answer(approval, A2aInput.Data(decision)))
        name.taskId shouldBe approval.taskId
        name.prompt should include("your name?")
        // the approval was given already: the server is asked, and the decision is not sent to the next question
        question(client.answer(approval, A2aInput.Data(decision))) shouldBe name

        client.answer(name, A2aInput.Text("Ada")).map(_.text) shouldBe Right("greeted")
        model.sent.last.map(_.content) should contain("hello Ada")
        served.methods.asScala.count(_.startsWith("Send")) shouldBe 3
      }
  }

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
