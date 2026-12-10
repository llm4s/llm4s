package org.llm4s.agent.delegation

import org.llm4s.agent.{ Agent, CompletionFixture, Handoff }
import org.llm4s.agent.graph.{ CheckpointStatus, GraphRuntime, ThreadId }
import org.llm4s.agent.graph.middleware.{ AgentMiddleware, MiddlewareId }
import org.llm4s.agent.graph.tool.ToolSet
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

class BackgroundFamilySpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {
  import DelegationSpec.*

  "background configuration" should "refuse an eligible marker without config and unsupported wake" in {
    val client = RoutingClient(PartialFunction.empty)
    lead(client).withSubagents(researcher.withBackground()).build().left.value.message should include(
      "require DelegationConfig.background"
    )
    lead(client)
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig().withNotifyParent(true)))
      .withSubagents(researcher.withBackground())
      .build()
      .left
      .value
      .message should include("notifyParent")
  }

  it should "keep background tools at depth 0 while allowing synchronous nested delegation" in {
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "task", ujson.Obj("subagent_type" -> "general", "description" -> "nested"))))
      case Lead(messages) => Right(CompletionFixture.simple(toolResults(messages).mkString))
      case Child("general", messages) if toolResults(messages).isEmpty =>
        Right(calling(call("g1", "task_researcher", ujson.Obj("topic" -> "nested"))))
      case Child("general", messages) => Right(CompletionFixture.simple(toolResults(messages).mkString))
      case Child("researcher", _)     => Right(CompletionFixture.simple("""{"summary":"nested","sources":1}"""))
    }
    val nested = general.withBackground().withInheritance(Inheritance(delegate = true)).withSubagents(researcher)
    val agent = lead(client)
      .withRuntime(GraphRuntime.inMemory())
      .withDelegation(DelegationConfig(maxDepth = 2).withBackground(BackgroundConfig()))
      .withSubagents(nested)
      .build()
      .value
    agent.run(ThreadId("nested-depth"), "go").value.answer.value should include("nested")
    client.toolsSentTo("CHILD:general").head.toSet shouldBe Set("task_researcher")
  }

  it should "collect through the family catalog after a handoff to an agent with no direct subagents" in {
    val leadSteps   = new AtomicInteger(0)
    val closerSteps = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(_) if leadSteps.getAndIncrement() == 0 =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "family"))))
      case Lead(_) => Right(calling(call("h1", "handoff_to_closer", ujson.Obj("reason" -> "collect"))))
      case messages
          if messages.headOption.exists(_.content.startsWith("CLOSER")) && closerSteps.getAndIncrement() == 0 =>
        Right(CompletionFixture.simple("handed"))
      case messages if messages.headOption.exists(_.content.startsWith("CLOSER")) && closerSteps.get() == 2 =>
        val start = toolResults(messages).head
        val id    = ujson.read(start)("task_id").str
        Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> id))))
      case messages if messages.headOption.exists(_.content.startsWith("CLOSER")) =>
        Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"family","sources":1}"""))
    }
    val closer = Agent.builder("closer", client).withSystemPrompt("CLOSER")
    val agent = lead(client)
      .withRuntime(GraphRuntime.inMemory())
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withSubagents(researcher.withBackground())
      .withHandoffs(Handoff.to("closer", closer))
      .build()
      .value
    val parent = ThreadId("family")
    agent.run(parent, "start").value.answer.value shouldBe "handed"
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while agent.children(parent).value.head.status == CheckpointStatus.Running && System.nanoTime() < deadline do
      TimeUnit.MILLISECONDS.sleep(10L)
    agent.children(parent).value.head.status shouldBe CheckpointStatus.Completed

    val collected = agent.run(parent, "collect").value
    collected.answer.value should include(""""summary":"family"""")
    collected.activeAgent.value shouldBe "closer"
  }

  it should "refuse a handoff family whose background bounds differ" in {
    val client = RoutingClient(PartialFunction.empty)
    val closer = Agent
      .builder("closer", client)
      .withDelegation(
        DelegationConfig().withBackground(BackgroundConfig().withMaxBackgroundTasks(2))
      )
    lead(client)
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withSubagents(researcher.withBackground())
      .withHandoffs(Handoff.to("closer", closer))
      .build()
      .left
      .value
      .message should include("different delegation bounds")
  }

  it should "refuse background names that collide with ordinary or middleware tools" in {
    val client = RoutingClient(PartialFunction.empty)
    lead(client)
      .withToolSet(ToolSet.of(echo("start_task_researcher")).value)
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withSubagents(researcher.withBackground())
      .build()
      .left
      .value
      .message should include("start_task_researcher")

    val middleware = new AgentMiddleware {
      val id: MiddlewareId                                                = MiddlewareId("background-collision")
      override val tools: Vector[org.llm4s.agent.graph.tool.AgentTool[?]] = Vector(echo("check_task"))
    }
    lead(client)
      .withMiddleware(middleware)
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withSubagents(researcher.withBackground())
      .build()
      .left
      .value
      .message should include("check_task")
  }
}
