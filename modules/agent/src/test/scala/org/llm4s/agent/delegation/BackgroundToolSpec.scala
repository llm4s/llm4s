package org.llm4s.agent.delegation

import org.llm4s.agent.{ AgentStatus, CompletionFixture }
import org.llm4s.agent.graph.middleware.{ PermissionMiddleware, PermissionRule }
import org.llm4s.agent.graph.tool.Operation
import org.llm4s.agent.graph.{ GraphRuntime, ThreadId }
import org.llm4s.llmconnect.model.SystemMessage
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BackgroundToolSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues with LoneElement {
  import DelegationSpec.*

  private val enabled = DelegationConfig().withBackground(BackgroundConfig())

  "background tool specs" should "keep the typed input schema and bounded id validation" in {
    val typed = BackgroundTools.typedStartSpec(researcher)
    typed.name shouldBe "start_task_researcher"
    typed.schema shouldBe researcher.inputSchema
    BackgroundTools.startSpec(Vector(general)).toolDefinition.render() should include(
      "\"enum\":[\"general\"]"
    )
    BackgroundTools.validTaskId("researcher/0123456789abcdef01234567").isRight shouldBe true
    BackgroundTools.validTaskId("researcher/not-hex").isLeft shouldBe true
  }

  "background tools" should "use the synchronous task grant and register nothing on denial" in {
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "secret"))))
      case Lead(messages) => Right(CompletionFixture.simple(toolResults(messages).mkString))
    }
    val agent = lead(client)
      .withRuntime(GraphRuntime.inMemory())
      .withMiddleware(new PermissionMiddleware(Seq(PermissionRule.deny(Operation.Invoke, "task:researcher"))))
      .withDelegation(enabled)
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val result = agent.run(ThreadId("denied"), "go").value
    result.answer.value.toLowerCase should include("denied")
    agent.children(ThreadId("denied")).value shouldBe empty
  }

  it should "ask before registration and run one edited approved child" in {
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "before"))))
      case Lead(_) => Right(CompletionFixture.simple("approved"))
      case Child("researcher", messages) =>
        messages.collect { case u: org.llm4s.llmconnect.model.UserMessage => u.content }.mkString should include(
          "after"
        )
        Right(CompletionFixture.simple("""{"summary":"edited","sources":1}"""))
    }
    val agent = lead(client)
      .withRuntime(GraphRuntime.inMemory())
      .withMiddleware(new PermissionMiddleware(Seq(PermissionRule.ask(Operation.Invoke, "task:researcher"))))
      .withDelegation(enabled)
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("ask-edit")
    val parked = agent.run(parent, "go").value
    val id = parked.status match
      case AgentStatus.Suspended(s) => s.approvals.map(_._1).loneElement
      case other                    => fail(s"expected approval, got $other")
    agent.children(parent).value shouldBe empty

    val resumed = agent.resume(parent, Map(parked.edit(id, ujson.Obj("topic" -> "after")))).value
    resumed.answer.value shouldBe "approved"
    val children = agent.children(parent).value
    children should have size 1
    children.head.origin.isBackground shouldBe true
    client.sentTo("CHILD:researcher") should have size 1
  }

  it should "put live status only in the next model prompt, never in stored messages" in {
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "start_task", ujson.Obj("subagent_type" -> "general", "description" -> "work"))))
      case Lead(_)             => Right(CompletionFixture.simple("started"))
      case Child("general", _) => Right(CompletionFixture.simple("done"))
    }
    val agent = lead(client)
      .withRuntime(GraphRuntime.inMemory())
      .withDelegation(enabled)
      .withSubagents(general.withBackground())
      .build()
      .value
    val result = agent.run(ThreadId("prompt"), "go").value
    client.sentTo(LeadPrompt)(1).head.content should include("Background tasks")
    client.sentTo(LeadPrompt)(1).head.content should include("check_task")
    (result.messages.collect { case s: SystemMessage => s.content }.mkString should not).include("Background tasks")
    (client.toolsSentTo(LeadPrompt).head.toSet should contain)
      .allOf("start_task", "check_task", "list_tasks", "cancel_task")
  }
}
