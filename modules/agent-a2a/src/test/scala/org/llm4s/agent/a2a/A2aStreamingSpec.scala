package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, AgentRun, CompletionFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.{ ClaimRequest, ForwardingCheckpointer, GraphRuntime, InMemoryCheckpointer, ThreadId }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.concurrent.Eventually.{ eventually, interval, timeout }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters._

/** `SendStreamingMessage`: the task, the answer's text as artifact updates, the final status; and `CancelTask`. */
class A2aStreamingSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport._

  private def streamed(s: A2aServer, message: ujson.Obj, id: ujson.Value = ujson.Num(1)) =
    events(s.handle(rpc("SendStreamingMessage", sendParams(message), id), A2aScope.Unscoped))

  private def kind(response: ujson.Value): String = response("result").obj.keys.head

  "A streamed message" should "write the task, then each text chunk, the whole answer and the final status" in {
    val agent = AgentFixture.built(Agent.builder("assistant", new StreamingClient("Hel", "lo")).withStreaming())
    val out   = streamed(server(agent), userMessage(Seq(text("greet"))), ujson.Str("req-1"))

    out.map(kind) shouldBe Vector("task", "artifactUpdate", "artifactUpdate", "artifactUpdate", "statusUpdate")
    out.foreach(_("id") shouldBe ujson.Str("req-1"))
    out.foreach(_("jsonrpc") shouldBe ujson.Str("2.0"))
    val t = out.head("result")("task")
    state(t) shouldBe "TASK_STATE_WORKING"

    val updates = out.slice(1, 4).map(_("result")("artifactUpdate"))
    updates.map(u => (u("artifact")("parts")(0)("text").str, u("append").bool, u("lastChunk").bool)) shouldBe Vector(
      ("Hel", false, false),
      ("lo", true, false),
      ("Hello", false, true)
    )
    updates.foreach { u =>
      u("taskId") shouldBe t("id")
      u("contextId") shouldBe t("contextId")
      u("artifact")("artifactId").str shouldBe s"${t("id").str}-answer"
    }
    val status = out.last("result")("statusUpdate")
    status("taskId") shouldBe t("id")
    status("status")("state").str shouldBe "TASK_STATE_COMPLETED"
  }

  it should "replace the text of an earlier model call when the next one starts" in {
    val client = new TwoCalls
    val agent = AgentFixture.built(
      Agent
        .builder("assistant", client)
        .withToolSet(SpecTools.set(SpecTools.tool("look") { (_, _) =>
          ToolOutcome.success(ToolContent.Json(ujson.Str("found")))
        }))
        .withStreaming()
    )
    val out     = streamed(server(agent), userMessage(Seq(text("go"))))
    val updates = out.filter(kind(_) == "artifactUpdate").map(_("result")("artifactUpdate"))
    updates.map(u => (u("artifact")("parts")(0)("text").str, u("append").bool)) shouldBe Vector(
      ("Let me look", false),
      ("Done", false),
      ("Done", false)
    )
  }

  it should "end with an input-required status when the turn suspends, and resume on a streamed answer" in {
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("shipped"))
    val agent = AgentFixture.built(
      Agent
        .builder("assistant", client)
        .withToolSet(
          SpecTools.set(SpecTools.tool("deploy")((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("ok")))))
        )
        .withMiddleware(new ApprovalMiddleware(_ => Some("review")))
    )
    val s      = server(agent)
    val parked = streamed(s, userMessage(Seq(text("deploy"))))
    parked.map(kind) shouldBe Vector("task", "statusUpdate")
    val status = parked.last("result")("statusUpdate")("status")
    status("state").str shouldBe "TASK_STATE_INPUT_REQUIRED"
    val taskId = parked.head("result")("task")("id").str
    val id     = status("message")("parts")(1)("data")("interrupts")(0)("id").str

    val resumed =
      streamed(s, userMessage(Seq(answers(id -> ujson.Obj("decision" -> "approve"))), taskId = Some(taskId)))
    resumed.map(kind) shouldBe Vector("task", "artifactUpdate", "statusUpdate")
    resumed.head("result")("task")("id").str shouldBe taskId
    resumed.last("result")("statusUpdate")("status")("state").str shouldBe "TASK_STATE_COMPLETED"
  }

  it should "write no text after the whole answer when the client read too slowly for the run to wait" in {
    // A couple of hundred chunks are enough to leave the run with text to write once the client stalls; the count is
    // not what made this test slow, the race below was.
    val chunks  = (1 to 200).map(i => s"$i,")
    val opened  = new CountDownLatch(1)
    // no text before the task is written: text held until then is written by the thread that settles the task, and
    // the client would stall that thread instead of the run's listener
    val client = new StreamingClient(chunks*):
      override def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] =
        val _ = opened.await(10, TimeUnit.SECONDS)
        super.streamComplete(conversation, options)(onChunk)
    val s       = server(AgentFixture.built(Agent.builder("assistant", client).withStreaming()))
    val seen    = new CopyOnWriteArrayList[ujson.Value]()
    val stalled = new CountDownLatch(1)
    val resume  = new CountDownLatch(1)
    val writer = Thread.ofVirtual().start { () =>
      s.handle(rpc("SendStreamingMessage", sendParams(userMessage(Seq(text("go"))))), A2aScope.Unscoped) match
        case A2aReply.Events(write) =>
          write { json =>
            seen.add(ujson.read(json))
            opened.countDown()
            // the client stops reading at the first text
            if seen.size == 2 then
              stalled.countDown()
              val _ = resume.await(30, TimeUnit.SECONDS)
          }
        case _ => ()
    }
    stalled.await(10, TimeUnit.SECONDS) shouldBe true
    // the run is over, and has given up waiting for the text still to be written
    val id = ujson.Obj("id" -> seen.get(0)("result")("task")("id"))
    // The one wait here that is not a signal: the run gives up on a stuck listener after `AgentRun.Drain`, so the
    // bound is that wait plus a margin, and it stays well inside the suite's own time limit. Everything else in this
    // test waits on a latch.
    eventually(timeout(AgentRun.Drain + 10.seconds), interval(25.millis)) {
      state(s.rpcCall("GetTask", id)("result")) shouldBe "TASK_STATE_COMPLETED"
    }
    resume.countDown()
    writer.join(10_000)

    // what a client shows that follows A2A's append rules
    val shown =
      seen.asScala.toVector.filter(kind(_) == "artifactUpdate").map(_("result")("artifactUpdate")).foldLeft("") {
        (shown, u) =>
          val text = u("artifact")("parts")(0)("text").str
          if u("append").bool then shown + text else text
      }
    (shown == chunks.mkString) shouldBe true
    kind(seen.asScala.last) shouldBe "statusUpdate"
  }

  "CancelTask" should "cancel a running task, end its stream canceled, and leave the context usable" in {
    val entered = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      Thread.sleep(60_000) // interrupted by the cancel
      ToolOutcome.success(ToolContent.Json(ujson.Str("never")))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("after"))
    val s      = server(AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow))))
    val seen   = new CopyOnWriteArrayList[String]()
    val wrote  = new CountDownLatch(1)
    val reply =
      s.handle(rpc("SendStreamingMessage", sendParams(userMessage(Seq(text("go")), Some("c")))), A2aScope.Unscoped)
    val writer = Thread.ofVirtual().start { () =>
      reply match
        case A2aReply.Events(write) =>
          write { json =>
            seen.add(json)
            wrote.countDown()
          }
        case _ => ()
    }
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    wrote.await(10, TimeUnit.SECONDS) shouldBe true // the tool can start before the task is written
    val taskId = ujson.read(seen.get(0))("result")("task")("id")

    val canceled = s.rpcCall("CancelTask", ujson.Obj("id" -> taskId))("result")
    state(canceled) shouldBe "TASK_STATE_CANCELED"
    writer.join(10_000)
    val last = ujson.read(seen.asScala.last)
    last("result")("statusUpdate")("status")("state").str shouldBe "TASK_STATE_CANCELED"
    errorCode(s.rpcCall("CancelTask", ujson.Obj("id" -> taskId))) shouldBe -32002

    answerText(task(s.send(userMessage(Seq(text("again")), Some("c"))))) shouldBe "after"
  }

  it should "report the task canceled only once its context can take the next message" in {
    val entered   = new CountDownLatch(1)
    val closing   = new CountDownLatch(1)
    val mayClose  = new CountDownLatch(1)
    val cancelled = new AtomicBoolean(false)
    // holds the claim that abandons the canceled turn: the first one after the run's own
    val store = new ForwardingCheckpointer(new InMemoryCheckpointer) {
      override def claim(threadId: ThreadId, request: ClaimRequest) =
        if cancelled.getAndSet(false) then
          closing.countDown()
          mayClose.await(10, TimeUnit.SECONDS)
        super.claim(threadId, request)
    }
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      Thread.sleep(60_000) // interrupted by the cancel
      ToolOutcome.success(ToolContent.Json(ujson.Str("never")))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("after"))
    val s = server(
      AgentFixture.built(
        Agent.builder("assistant", client).withToolSet(SpecTools.set(slow)).withRuntime(new GraphRuntime(store))
      )
    )
    val seen  = new CopyOnWriteArrayList[String]()
    val wrote = new CountDownLatch(1)
    val writer = Thread.ofVirtual().start { () =>
      s.handle(
        rpc("SendStreamingMessage", sendParams(userMessage(Seq(text("go")), Some("c")))),
        A2aScope.Unscoped
      ) match
        case A2aReply.Events(write) =>
          write { json =>
            seen.add(json)
            wrote.countDown()
          }
        case _ => ()
    }
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    wrote.await(10, TimeUnit.SECONDS) shouldBe true // the tool can start before the task is written
    val id = ujson.Obj("id" -> ujson.read(seen.get(0))("result")("task")("id"))

    cancelled.set(true)
    val canceled = new AtomicReference[ujson.Value](null)
    val canceler = Thread.ofVirtual().start(() => canceled.set(s.rpcCall("CancelTask", id)))
    closing.await(10, TimeUnit.SECONDS) shouldBe true
    // the turn is not closed yet, so neither the stream, nor CancelTask, nor GetTask says the task is over
    state(s.rpcCall("GetTask", id)("result")) shouldBe "TASK_STATE_WORKING"
    canceler.join(200) // whichever of the two callers does not close the turn waits for the one that does
    canceled.get shouldBe null
    seen.size shouldBe 1

    mayClose.countDown()
    canceler.join(10_000)
    writer.join(10_000)
    state(canceled.get()("result")) shouldBe "TASK_STATE_CANCELED"
    ujson.read(seen.asScala.last)("result")("statusUpdate")("status")("state").str shouldBe "TASK_STATE_CANCELED"
    answerText(task(s.send(userMessage(Seq(text("again")), Some("c"))))) shouldBe "after"
  }

  "The end of a run" should "be one caller's to close, and the others wait for it even when interrupted" in {
    val store = new TaskStore(10, 10, 1.minute)
    val task  = new TaskRecord("t", "c", ThreadId("a2a/c"), A2aScope.Unscoped)
    val run = AgentFixture
      .plain(ScriptedLLMClient.of(CompletionFixture.simple("done")))
      .start(ThreadId("a2a/c"), "hi")
      .fold(e => fail(e.message), identity)
    store.reserve(task) shouldBe true
    store.started(task, run)
    store.ending(task, run) shouldBe true

    val other = new AtomicReference[(Boolean, Boolean)](null)
    val waiter = Thread.ofPlatform().start { () =>
      val mine = store.ending(task, run)
      other.set(mine -> Thread.currentThread().isInterrupted)
    }
    waiter.interrupt()
    waiter.join(200)
    other.get shouldBe null

    store.settle(task, TaskState.Completed, Some("done"), None, Vector.empty)
    waiter.join(10_000)
    other.get shouldBe (false -> true)
  }

  "A SendMessage whose thread is interrupted" should "stop the run before the task is canceled" in {
    val entered = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      Thread.sleep(60_000) // interrupted when the run is cancelled
      ToolOutcome.success(ToolContent.Json(ujson.Str("never")))
    }
    val client = ScriptedLLMClient.of(calling(call("c1", "slow")), CompletionFixture.simple("after"))
    val s      = server(AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow))))
    val sent   = new java.util.concurrent.atomic.AtomicReference[ujson.Value](null)
    val caller = Thread.ofPlatform().start(() => sent.set(s.send(userMessage(Seq(text("go")), Some("ci")))))
    entered.await(10, TimeUnit.SECONDS) shouldBe true

    caller.interrupt()
    caller.join(10_000)
    state(task(sent.get)) shouldBe "TASK_STATE_CANCELED"
    // the run has ended, not only the wait for it: its thread is free for the next turn
    answerText(task(s.send(userMessage(Seq(text("again")), Some("ci"))))) shouldBe "after"
  }

  "A client that goes away" should "cancel the task's run, and nothing more is written" in {
    val entered = new CountDownLatch(1)
    val slow = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      Thread.sleep(60_000)
      ToolOutcome.success(ToolContent.Json(ujson.Str("never")))
    }
    val client  = ScriptedLLMClient.of(calling(call("c1", "slow")))
    val s       = server(AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(slow))))
    val written = new AtomicInteger(0)
    val first   = new CopyOnWriteArrayList[String]()
    s.handle(rpc("SendStreamingMessage", sendParams(userMessage(Seq(text("go"))))), A2aScope.Unscoped) match
      case A2aReply.Events(write) =>
        write { json =>
          written.incrementAndGet()
          first.add(json)
          throw new java.io.IOException("connection reset")
        }
      case other => fail(s"expected a stream, got $other")
    written.get shouldBe 1
    val taskId = ujson.read(first.get(0))("result")("task")("id")
    state(s.rpcCall("GetTask", ujson.Obj("id" -> taskId))("result")) shouldBe "TASK_STATE_CANCELED"
  }

  /** Streams "Let me look" with a tool call, then "Done". */
  final private class TwoCalls extends LLMClient:
    private val calls = new AtomicInteger(0)
    private def completion(text: String, tools: List[ToolCall]) =
      Completion("c", Instant.EPOCH, ModelName("m"), AssistantMessage(Some(text), tools), None)
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Left(org.llm4s.error.ValidationError("complete", "streaming only"))
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      if calls.getAndIncrement() == 0 then
        val tool = ToolCall(ToolCallId("t1"), "look", ujson.Obj("text" -> "x"))
        onChunk(StreamedChunk("c", Some("Let me look")))
        onChunk(StreamedChunk("c", None, toolCallDelta = Some(tool)))
        Right(completion("Let me look", List(tool)))
      else
        onChunk(StreamedChunk("c", Some("Done")))
        Right(completion("Done", Nil))
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 1024
