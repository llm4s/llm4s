package org.llm4s.agent.delegation

import org.llm4s.agent.{ Agent, CompletionFixture, Suspension }
import org.llm4s.agent.graph.{ GraphRuntime, InterruptId, ThreadId }
import org.llm4s.llmconnect.model.*
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger

/**
 * AG-UI slice U0 (#2451, RFC 0012): `Suspension.taskCalls` names, for each delegated interrupt's first segment, the
 * root thread's `task` call it goes through, in the suspending run's result and in `Agent.pending` alike. The
 * scenarios are DelegatedSuspensionSpec's.
 */
class DelegatedTaskCallsSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues with LoneElement {
  import DelegationSpec.*
  import DelegatedSuspensionSpec.*

  private def root(id: InterruptId): InterruptId = InterruptId(id.value.takeWhile(_ != DelegatedAnswers.Separator))

  private def pendingOf(agent: Agent, thread: ThreadId): Suspension = agent.pending(thread).value.value

  "Suspension.taskCalls" should "map a child approval's root interrupt to the root task call, at depth 1" in {
    val agent = lead(approvingClient()).withSubagents(asking(probe(new AtomicInteger(0)))).build().value
    val first = agent.run(ThreadId("t1"), "go").value

    val suspended     = suspendedOf(first)
    val (id, request) = suspended.delegated.loneElement
    suspended.taskCalls shouldBe Map(root(id) -> ToolCallId("c1"))
    // at depth 1 the child's own ref names the same call
    request.child.toolCallId shouldBe Some(ToolCallId("c1"))

    pendingOf(agent, ThreadId("t1")) shouldBe suspended
  }

  it should "map each of two parallel children to its own task call, and keep only the one left after a resume" in {
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(
          calling(
            call("c1", "task_researcher", ujson.Obj("topic" -> "a")),
            call("c2", "task_researcher", ujson.Obj("topic" -> "b"))
          )
        )
      case Lead(messages) => Right(CompletionFixture.simple(s"composed ${toolResults(messages).mkString(" | ")}"))
      case Child("researcher", messages) if toolResults(messages).isEmpty =>
        Right(calling(ToolCall(ToolCallId("k1"), "probe", ujson.Obj("text" -> "x"))))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"done","sources":1}"""))
    }
    val agent = lead(client).withSubagents(asking(probe(new AtomicInteger(0)))).build().value
    val first = agent.run(ThreadId("t1"), "go").value

    val delegated = suspendedOf(first).delegated
    delegated should have size 2
    suspendedOf(first).taskCalls shouldBe delegated.map((id, r) => root(id) -> r.child.toolCallId.value).toMap
    suspendedOf(first).taskCalls.values.toSet shouldBe Set(ToolCallId("c1"), ToolCallId("c2"))
    pendingOf(agent, ThreadId("t1")) shouldBe suspendedOf(first)

    val second = agent.resume(ThreadId("t1"), Map(first.approve(delegated.head._1))).value
    val left   = suspendedOf(second).delegated.loneElement
    suspendedOf(second).taskCalls shouldBe Map(root(left._1) -> delegated(1)._2.child.toolCallId.value)
    pendingOf(agent, ThreadId("t1")).taskCalls shouldBe suspendedOf(second).taskCalls
  }

  it should "map p of p~c~g to the root's task call c1, not the child's g1, at maxDepth = 2" in {
    val runtime = GraphRuntime.inMemory()
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "task", ujson.Obj("subagent_type" -> "general", "description" -> "delegate"))))
      case Lead(messages) => Right(CompletionFixture.simple(s"lead: ${toolResults(messages).mkString}"))
      case Child("general", messages) if toolResults(messages).isEmpty =>
        Right(calling(call("g1", "task_researcher", ujson.Obj("topic" -> "deep"))))
      case Child("general", messages) => Right(CompletionFixture.simple(s"general: ${toolResults(messages).mkString}"))
      case Child("researcher", messages) if toolResults(messages).isEmpty =>
        Right(calling(ToolCall(ToolCallId("k1"), "probe", ujson.Obj("text" -> "x"))))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"deep","sources":3}"""))
    }
    val runs       = new AtomicInteger(0)
    val grandchild = asking(probe(runs)).bind(client, runtime).value
    val nested     = new DelegationMiddleware(Vector(grandchild), DelegationConfig().withMaxDepth(2), depth = 1)
    val agent = lead(client)
      .withRuntime(runtime)
      .withDelegation(DelegationConfig().withMaxDepth(2))
      .withSubagents(general.withMiddleware(nested))
      .build()
      .value

    val first         = agent.run(ThreadId("t1"), "go").value
    val suspended     = suspendedOf(first)
    val (id, request) = suspended.delegated.loneElement
    id.value.count(_ == DelegatedAnswers.Separator) shouldBe 2
    request.child.toolCallId shouldBe Some(ToolCallId("g1"))
    suspended.taskCalls shouldBe Map(root(id) -> ToolCallId("c1"))
    pendingOf(agent, ThreadId("t1")) shouldBe suspended

    agent.resume(ThreadId("t1"), Map(first.approve(id))).value.answer.value should include("deep")
    runs.get shouldBe 1
    agent.pending(ThreadId("t1")).value shouldBe None
  }
}
