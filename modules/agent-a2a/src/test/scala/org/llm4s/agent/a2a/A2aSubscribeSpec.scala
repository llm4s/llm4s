package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import scala.jdk.CollectionConverters._

/** `SubscribeToTask`: the task as it is, then how its turn ends. */
class A2aSubscribeSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport._

  /** A server whose turn holds in a tool until `release`, with one task started on it. */
  private class Held:
    val release = new CountDownLatch(1)
    private val slow = SpecTools.tool("slow") { (_, _) =>
      release.await(60, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("done")))
    }
    private val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("finished"))
    val s              = server(AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow))))
    val id = task(
      s.rpcCall(
        "SendMessage",
        ujson.Obj(
          "message"       -> userMessage(Seq(text("go")), Some("c")),
          "configuration" -> ujson.Obj("returnImmediately" -> true)
        )
      )
    )("id")

  /** A subscription read on a thread of its own, so the test can act while it is open. */
  private class Subscriber(s: A2aServer, id: ujson.Value):
    private val seen  = new CopyOnWriteArrayList[String]()
    private val first = new CountDownLatch(1)
    val thread: Thread = Thread.ofVirtual().start { () =>
      s.handle(rpc("SubscribeToTask", ujson.Obj("id" -> id)), A2aScope.Unscoped) match
        case A2aReply.Events(write) =>
          write { json =>
            val _ = seen.add(json)
            first.countDown()
          }
        case _ => ()
    }

    def opened(): Unit = first.await(10, TimeUnit.SECONDS) shouldBe true

    def results(): Vector[ujson.Value] =
      thread.join(10_000)
      thread.isAlive shouldBe false
      seen.asScala.toVector.map(ujson.read(_)("result"))

  "SubscribeToTask" should "send the working task, then its answer and final status, to every subscriber" in {
    val held   = new Held
    val first  = new Subscriber(held.s, held.id)
    val second = new Subscriber(held.s, held.id)
    first.opened()
    second.opened()
    held.release.countDown()

    Seq(first.results(), second.results()).foreach { out =>
      out.size shouldBe 3
      state(out(0)("task")) shouldBe "TASK_STATE_WORKING"
      out(1)("artifactUpdate")("artifact")("parts")(0)("text").str shouldBe "finished"
      out(2)("statusUpdate")("status")("state").str shouldBe "TASK_STATE_COMPLETED"
    }
  }

  it should "end with the canceled status when the task is canceled" in {
    val held       = new Held
    val subscriber = new Subscriber(held.s, held.id)
    subscriber.opened()
    held.s.rpcCall("CancelTask", ujson.Obj("id" -> held.id))

    val out = subscriber.results()
    out.size shouldBe 2
    out(1)("statusUpdate")("status")("state").str shouldBe "TASK_STATE_CANCELED"
    held.release.countDown()
  }

  it should "end without touching the run when the client leaves" in {
    val held       = new Held
    val subscriber = new Subscriber(held.s, held.id)
    subscriber.opened()
    subscriber.thread.interrupt() // what a server does when the connection drops

    subscriber.results().size shouldBe 1
    state(held.s.rpcCall("GetTask", ujson.Obj("id" -> held.id))("result")) shouldBe "TASK_STATE_WORKING"
    held.release.countDown()
  }

  it should "send a task that waits for input, and end" in {
    val deploy =
      SpecTools.tool("deploy")((a, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(s"deployed ${a.text}"))))
    val s = server(
      AgentFixture.built(
        Agent
          .builder("assistant", ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))))
          .withToolSet(SpecTools.set(deploy))
          .withMiddleware(new ApprovalMiddleware(request => Some(s"review ${request.call.id}")))
      )
    )
    val parked = task(s.send(userMessage(Seq(text("deploy")))))

    val out = events(s.handle(rpc("SubscribeToTask", ujson.Obj("id" -> parked("id"))), A2aScope.Unscoped))
    out.size shouldBe 1
    state(out.head("result")("task")) shouldBe "TASK_STATE_INPUT_REQUIRED"
  }

  it should "refuse a finished task, an unknown one and a missing id" in {
    val s    = server(AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("done"))))
    val done = task(s.send(userMessage(Seq(text("hi")))))

    def refusal(params: ujson.Obj) =
      val out = events(s.handle(rpc("SubscribeToTask", params), A2aScope.Unscoped))
      out.size shouldBe 1
      errorCode(out.head)

    refusal(ujson.Obj("id" -> done("id"))) shouldBe -32004
    refusal(ujson.Obj("id" -> "no-such-task")) shouldBe -32001
    refusal(ujson.Obj()) shouldBe -32602
  }
