package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, FailingLLMClient, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.{ ForwardingCheckpointer, GraphRuntime, InMemoryCheckpointer, RunId, ThreadId }
import org.llm4s.agent.graph.middleware.{ ApprovalMiddleware, GuardrailMiddleware }
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.agent.guardrails.InputGuardrail
import org.llm4s.agent.guardrails.builtin.LengthCheck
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

  it should "settle a task as failed when the settling thread meets a throw, not leave it working" in {
    // a guardrail block makes AgentRun.await read the store; a store that throws there would end the settling thread
    val store = new ForwardingCheckpointer(new InMemoryCheckpointer):
      override def latestOfRuns(threadId: ThreadId, runIds: Set[RunId]) = throw new LinkageError("the store is broken")
    val agent = AgentFixture.built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(CompletionFixture.simple("never")))
        .withMiddleware(new GuardrailMiddleware(input = Seq(LengthCheck(1, 3)), output = Nil))
        .withRuntime(new GraphRuntime(store))
    )
    val s       = server(agent)
    val started = task(sendImmediately(s, userMessage(Seq(text("far too long")))))

    state(settled(s, started("id"), "TASK_STATE_FAILED")) shouldBe "TASK_STATE_FAILED"
  }

  it should "keep the permit free when a guardrail throws while the run starts" in {
    val throwing = new InputGuardrail:
      val name = "throwing"
      def validate(value: String) =
        if value == "boom" then throw new LinkageError("the guardrail is broken") else Right(value)
    val s = server(
      AgentFixture.built(
        Agent
          .builder("assistant", ScriptedLLMClient.of(CompletionFixture.simple("fine")))
          .withInputGuardrails(throwing)
      ),
      A2aOptions.default.withMaxImmediateTasks(1)
    )

    a[LinkageError] should be thrownBy sendImmediately(s, userMessage(Seq(text("boom")), Some("a")))
    state(task(sendImmediately(s, userMessage(Seq(text("ok")), Some("b"))))) shouldBe "TASK_STATE_WORKING"
  }

  it should "settle a task and free its permit when the store interrupts the settling thread" in {
    val store = new ForwardingCheckpointer(new InMemoryCheckpointer):
      override def latestOfRuns(threadId: ThreadId, runIds: Set[RunId]) = throw new InterruptedException("stopped")
    val agent = AgentFixture.built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(CompletionFixture.simple("never")))
        .withMiddleware(new GuardrailMiddleware(input = Seq(LengthCheck(1, 3)), output = Nil))
        .withRuntime(new GraphRuntime(store))
    )
    val s       = server(agent, A2aOptions.default.withMaxImmediateTasks(1))
    val started = task(sendImmediately(s, userMessage(Seq(text("far too long")), Some("a"))))

    val deadline = System.nanoTime() + 10_000_000_000L
    @scala.annotation.tailrec
    def next(): ujson.Value =
      val r = sendImmediately(s, userMessage(Seq(text("far too long")), Some("b")))
      if r.obj.contains("error") && System.nanoTime() < deadline then
        Thread.sleep(10)
        next()
      else r
    state(task(next())) shouldBe "TASK_STATE_WORKING"
    state(s.rpcCall("GetTask", ujson.Obj("id" -> started("id")))("result")) should not be "TASK_STATE_WORKING"
  }

  it should "refuse a message past maxImmediateTasks before its run starts, and take one again when a task ends" in {
    val release = new CountDownLatch(1)
    val entered = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      release.await(60, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("done")))
    }
    val client = ScriptedLLMClient.of(
      calling(call("c1", "slow")),
      CompletionFixture.simple("blocking"),
      CompletionFixture.simple("first"),
      CompletionFixture.simple("again")
    )
    val s = server(
      AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow))),
      A2aOptions.default.withMaxImmediateTasks(1)
    )

    val first = task(sendImmediately(s, userMessage(Seq(text("one")), Some("a"))))
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    val refused = sendImmediately(s, userMessage(Seq(text("two")), Some("b")))
    errorCode(refused) shouldBe -32603
    refused("error")("message").str should include("send the message again later")
    client.sent.size shouldBe 1 // the refused message started no run
    // a blocking message is not counted
    state(task(s.send(userMessage(Seq(text("three")), Some("c"))))) shouldBe "TASK_STATE_COMPLETED"

    release.countDown()
    state(settled(s, first("id"), "TASK_STATE_COMPLETED")) shouldBe "TASK_STATE_COMPLETED"
    val deadline = System.nanoTime() + 10_000_000_000L
    @scala.annotation.tailrec
    def again(): ujson.Value =
      val r = sendImmediately(s, userMessage(Seq(text("four")), Some("d")))
      if r.obj.contains("error") && System.nanoTime() < deadline then
        Thread.sleep(10)
        again()
      else r
    state(task(again())) shouldBe "TASK_STATE_WORKING" // the permit came back after the first task was settled
  }

  it should "keep the task that finished last when the store is full, whatever the order they were created in" in {
    val release = new CountDownLatch(1)
    val entered = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      release.await(60, TimeUnit.SECONDS)
      ToolOutcome.success(ToolContent.Json(ujson.Str("done")))
    }
    // a: the long task, started first; b finishes before it; c needs room
    val client = ScriptedLLMClient.of(
      calling(call("c1", "slow")),
      CompletionFixture.simple("b"),
      CompletionFixture.simple("a"),
      CompletionFixture.simple("c")
    )
    val s = server(
      AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow))),
      A2aOptions.default.withMaxTasks(2)
    )

    val a = task(sendImmediately(s, userMessage(Seq(text("a")), Some("a"))))
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    val b = task(s.send(userMessage(Seq(text("b")), Some("b"))))
    release.countDown()
    state(settled(s, a("id"), "TASK_STATE_COMPLETED")) shouldBe "TASK_STATE_COMPLETED"

    state(task(s.send(userMessage(Seq(text("c")), Some("c"))))) shouldBe "TASK_STATE_COMPLETED"
    state(s.rpcCall("GetTask", ujson.Obj("id" -> a("id")))("result")) shouldBe "TASK_STATE_COMPLETED"
    errorCode(s.rpcCall("GetTask", ujson.Obj("id" -> b("id")))) shouldBe -32001 // the one that finished first
  }

  it should "park a task for input and finish it when the answer also says returnImmediately" in {
    val deploy =
      SpecTools.tool("deploy")((a, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(s"deployed ${a.text}"))))
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("shipped"))
    val s = server(
      AgentFixture.built(
        Agent
          .builder("assistant", client)
          .withToolSet(SpecTools.set(deploy))
          .withMiddleware(new ApprovalMiddleware(request => Some(s"review ${request.call.id}")))
      )
    )

    val started = task(sendImmediately(s, userMessage(Seq(text("deploy")), Some("c"))))
    val parked  = settled(s, started("id"), "TASK_STATE_INPUT_REQUIRED")
    state(parked) shouldBe "TASK_STATE_INPUT_REQUIRED"

    val answer  = answers(interrupts(parked).head("id").str -> ujson.Obj("decision" -> "approve"))
    val resumed = task(sendImmediately(s, userMessage(Seq(answer), Some("c"), Some(parked("id").str))))
    resumed("id") shouldBe parked("id")
    val done = settled(s, parked("id"), "TASK_STATE_COMPLETED")
    state(done) shouldBe "TASK_STATE_COMPLETED"
    answerText(done) shouldBe "shipped"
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
