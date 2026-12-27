package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, FailingLLMClient, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.error.ValidationError
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, TimeUnit }

/** `configuration.returnImmediately`: `SendMessage` answers the task as it starts, `SendStreamingMessage` ignores it. */
class A2aReturnImmediatelySpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport._

  private val immediately = ujson.Obj("returnImmediately" -> true)

  private def sendImmediately(s: A2aServer, message: ujson.Obj) =
    s.rpcCall("SendMessage", ujson.Obj("message" -> message, "configuration" -> immediately))

  /** The task as `GetTask` has it, once it is in `wanted`: a task settles on a thread of its own. */
  @scala.annotation.tailrec
  private def settled(
    s: A2aServer,
    id: ujson.Value,
    wanted: String,
    deadline: Long = System.nanoTime() + 10_000_000_000L
  ): ujson.Value =
    val t = s.rpcCall("GetTask", ujson.Obj("id" -> id))("result")
    if state(t) == wanted || System.nanoTime() >= deadline then t
    else
      Thread.sleep(10)
      settled(s, id, wanted, deadline)

  /** A server whose agent holds in a tool until `release` is counted down, and the latch that says it is there. */
  private def held(release: CountDownLatch, entered: CountDownLatch) =
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      release.await(60, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("done")))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("finished"))
    server(AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow))))

  "SendMessage with returnImmediately" should "answer the working task at once, and the task completes later" in {
    val release = new CountDownLatch(1)
    val entered = new CountDownLatch(1)
    val s       = held(release, entered)

    val started = task(sendImmediately(s, userMessage(Seq(text("go")), Some("c"))))
    state(started) shouldBe "TASK_STATE_WORKING"
    entered.await(10, TimeUnit.SECONDS) shouldBe true // the run is on, and the reply has been made
    state(s.rpcCall("GetTask", ujson.Obj("id" -> started("id")))("result")) shouldBe "TASK_STATE_WORKING"

    release.countDown()
    val done = settled(s, started("id"), "TASK_STATE_COMPLETED")
    state(done) shouldBe "TASK_STATE_COMPLETED"
    answerText(done) shouldBe "finished"
  }

  it should "be canceled by CancelTask while it runs, leaving the context usable" in {
    val release = new CountDownLatch(1)
    val entered = new CountDownLatch(1)
    val s       = held(release, entered)

    val started = task(sendImmediately(s, userMessage(Seq(text("go")), Some("c"))))
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    state(s.rpcCall("CancelTask", ujson.Obj("id" -> started("id")))("result")) shouldBe "TASK_STATE_CANCELED"
    state(settled(s, started("id"), "TASK_STATE_CANCELED")) shouldBe "TASK_STATE_CANCELED"
    errorCode(s.rpcCall("CancelTask", ujson.Obj("id" -> started("id")))) shouldBe -32002
    release.countDown()
  }

  it should "end a failed run as a failed task, without exposing the error" in {
    val s = server(AgentFixture.plain(new FailingLLMClient(ValidationError("model", "secret upstream detail"))))

    val started = task(sendImmediately(s, userMessage(Seq(text("go")))))
    state(started) shouldBe "TASK_STATE_WORKING"
    val failed = settled(s, started("id"), "TASK_STATE_FAILED")
    state(failed) shouldBe "TASK_STATE_FAILED"
    (ujson.write(failed) should not).include("secret upstream detail")
  }

  it should "still wait for the task when returnImmediately is false or not set" in {
    val s =
      server(AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("one"), CompletionFixture.simple("two"))))

    val off = ujson.Obj("returnImmediately" -> false)
    state(
      task(s.rpcCall("SendMessage", ujson.Obj("message" -> userMessage(Seq(text("a"))), "configuration" -> off)))
    ) shouldBe
      "TASK_STATE_COMPLETED"
    state(task(s.send(userMessage(Seq(text("b")))))) shouldBe "TASK_STATE_COMPLETED"
  }

  it should "still refuse a returnImmediately that is not a boolean" in {
    val s = server(AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("never"))))
    errorCode(
      s.rpcCall(
        "SendMessage",
        ujson.Obj("message" -> userMessage(Seq(text("hi"))), "configuration" -> ujson.Obj("returnImmediately" -> "yes"))
      )
    ) shouldBe -32602
  }

  "SendStreamingMessage with returnImmediately" should "ignore it and stream the task to its end" in {
    val s = server(AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("streamed"))))
    val out = events(
      s.handle(
        rpc(
          "SendStreamingMessage",
          ujson.Obj("message" -> userMessage(Seq(text("go"))), "configuration" -> immediately)
        ),
        A2aScope.Unscoped
      )
    )

    state(out.head("result")("task")) shouldBe "TASK_STATE_WORKING"
    out.last("result")("statusUpdate")("status")("state").str shouldBe "TASK_STATE_COMPLETED"
  }
