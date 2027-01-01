package org.llm4s.agent.a2a

import org.llm4s.agent.{ AgentId, Suspension }
import org.llm4s.agent.delegation.{ ChildInterrupt, ChildRef, DelegatedRequest }
import org.llm4s.agent.graph.{ Breakpoint, BreakpointPhase, InterruptId, NodeId, RunId, ThreadId }
import org.llm4s.agent.graph.toolloop.{ BreakpointRequest, ToolQuestionRequest }
import org.llm4s.llmconnect.model.{ ToolCall, ToolCallId }
import org.llm4s.toolapi.IdempotencyKey
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import scala.concurrent.duration.DurationInt

/** A subagent's interrupt as a client sees and answers it, and a cancel that meets a resume being started. */
class A2aInterruptsSpec extends AnyFlatSpec with Matchers:

  "A delegated interrupt" should "list the subagent and what it waits on, and nothing of the child run" in {
    val id    = InterruptId("task-1~bp-1")
    val child = ChildRef(ThreadId("secret-thread"), RunId("secret-run"), AgentId.unsafe("researcher"), None, 1)
    val request =
      ChildInterrupt.Breakpoint(InterruptId("bp-1"), BreakpointRequest(NodeId("tools"), BreakpointPhase.Before))
    val pending = Interrupts.pending(Suspension(delegated = Vector(id -> DelegatedRequest(child, request))))

    pending.map(_.description) shouldBe Vector(
      ujson.Obj(
        "id"      -> "task-1~bp-1",
        "kind"    -> "delegated",
        "agent"   -> "researcher",
        "request" -> ujson.Obj("kind" -> "breakpoint", "node" -> "tools", "phase" -> "Before")
      )
    )
    (ujson.write(pending.head.description) should not).include("secret")
    // answered as the interrupt the subagent waits on: a breakpoint proceeds, whatever the value
    val answer = ujson.Obj("data" -> ujson.Obj("answers" -> ujson.Obj("task-1~bp-1" -> "go")))
    Interrupts.answers(pending, Vector(answer)) shouldBe Right(Map(id -> Breakpoint.proceed))
  }

  it should "list the schema of the answer to a subagent's question" in {
    val id     = InterruptId("task-1~q-1")
    val child  = ChildRef(ThreadId("thread"), RunId("run"), AgentId.unsafe("researcher"), None, 1)
    val schema = ujson.Obj("type" -> "integer")
    val key    = IdempotencyKey("k")
    val asked =
      ToolQuestionRequest(
        "m1",
        ToolCall(ToolCallId("c1"), "ask", ujson.Obj()),
        "How many?",
        key,
        answerSchema = Some(schema)
      )
    val request = DelegatedRequest(child, ChildInterrupt.Question(InterruptId("q-1"), asked))

    val listed = Interrupts.pending(Suspension(delegated = Vector(id -> request))).head.description("request")
    listed("question").str shouldBe "How many?"
    listed("answerSchema") shouldBe schema
  }

  "The text of an input-required status" should "carry the questions, for a client that shows text only" in {
    def described(fields: (String, ujson.Value)*) =
      PendingInterrupt(InterruptId("i"), InterruptKind.Question, ujson.Obj.from(fields), InterruptKind.Question)
    def shown(pending: PendingInterrupt*) = Interrupts.parts(pending.toVector).head("text").str

    val one    = "The agent needs input: answer 1 pending interrupt."
    val prompt = described("question" -> ujson.Obj("prompt" -> "Which card?"))
    val bare   = described("question" -> "How many?")
    val inChild =
      described("agent" -> "bank", "request" -> ujson.Obj("question" -> ujson.Obj("prompt" -> "Which bank?")))

    shown(prompt) shouldBe s"$one\nWhich card?"
    shown(bare) shouldBe s"$one\nHow many?"
    shown(inChild) shouldBe s"$one\nWhich bank?"
    shown(prompt, bare) shouldBe "The agent needs input: answer 2 pending interrupts.\nWhich card?\nHow many?"

    // nothing to show as text: only the data part describes these
    Seq[ujson.Value](ujson.Obj("options" -> ujson.Arr("a", "b")), ujson.Obj("prompt" -> 7), ujson.Num(7), "  ")
      .foreach(q => shown(described("question" -> q)) shouldBe one)
    shown(described("tool" -> "refund", "arguments" -> ujson.Obj("iban" -> "secret"))) shouldBe one
  }

  "CancelTask's read of a task" should "wait while a resume is being started, then see how it began" in {
    val store = new TaskStore(10, 10, 1.hour)
    val task  = new TaskRecord("t1", "c1", ThreadId("a2a/c1"), A2aScope.Unscoped)
    store.reserve(task) shouldBe true
    task.state = TaskState.InputRequired
    store.claim(task) shouldBe Right(Vector.empty)

    val seen = new java.util.concurrent.atomic.AtomicReference[TaskState](null)
    val done = new CountDownLatch(1)
    val reader = new Thread(() =>
      seen.set(store.current(task)._1)
      done.countDown()
    )
    reader.start()
    done.await(100, TimeUnit.MILLISECONDS) shouldBe false
    store.release(task, Vector.empty)
    done.await(10, TimeUnit.SECONDS) shouldBe true
    seen.get shouldBe TaskState.InputRequired
    store.cancelWaiting(task) shouldBe true
    store.cancelWaiting(task) shouldBe false
  }
