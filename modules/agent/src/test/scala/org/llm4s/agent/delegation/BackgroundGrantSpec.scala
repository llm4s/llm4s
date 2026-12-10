package org.llm4s.agent.delegation

import org.llm4s.agent.{ AgentId, CompletionFixture }
import org.llm4s.agent.graph.GraphTestSupport.testRunContext
import org.llm4s.agent.graph.HarnessTestSupport.stateOf
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.tool.ToolContext
import org.llm4s.agent.graph.toolloop.{ AgentInput, LoopKeys }
import org.llm4s.agent.delegation.InheritanceSpec.ManualClock
import org.llm4s.llmconnect.model.{ CompletionOptions, ToolCallId }
import org.llm4s.toolapi.IdempotencyKey
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration.*

class BackgroundGrantSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {
  import DelegationSpec.*

  private def context(config: RunConfig): ToolContext =
    ToolContext(testRunContext(config), ToolCallId("c1"), IdempotencyKey("start"), stateOf(LoopKeys.usage))

  "BackgroundLimits" should "fix steps, tokens and time without the parent turn's remainder or deadline" in {
    val now      = Instant.parse("2026-12-09T00:00:00Z")
    val parent   = RunConfig().withBudgets(RunBudgets(timeout = Some(1.second), maxTokens = Some(90)))
    val budget   = TaskBudget().withMaxSteps(5).withMaxTokens(500).withTimeout(10.minutes).withMaxConcurrency(2)
    val computed = BackgroundLimits.at(budget, 20, Some(7), BackgroundConfig(), context(parent), now)
    computed.left.foreach(problem => fail(problem))
    val grant = computed.toOption.value
    grant.steps shouldBe Some(5)
    grant.tokens shouldBe Some(90)
    grant.deadline shouldBe Some(now.plusSeconds(600))
    grant.concurrency shouldBe Some(2)

    val inherited = BackgroundLimits
      .at(TaskBudget(), 20, Some(7), BackgroundConfig().withMaxLifetime(3.seconds), context(RunConfig()), now)
      .toOption
      .value
    inherited.steps shouldBe Some(7)
    inherited.tokens shouldBe None
    inherited.deadline shouldBe Some(now.plusSeconds(3))
  }

  it should "settle at maxLifetime on a later read without calling the child model" in {
    val clock   = new ManualClock(Instant.parse("2026-12-09T00:00:00Z"))
    val store   = new InMemoryCheckpointer(clock)
    val runtime = new GraphRuntime(store, clock)
    val client = RoutingClient { case Child("researcher", _) =>
      Right(CompletionFixture.simple("""{"summary":"too late","sources":1}"""))
    }
    val config = DelegationConfig().withBackground(BackgroundConfig().withMaxLifetime(1.second))
    val scope = ParentScope(
      AgentId.unsafe("lead"),
      client,
      CompletionOptions(),
      runtime,
      None,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      1,
      config
    )
    val bound = researcher.bindUnder(scope).value._1
    val origin = RunOrigin(
      ThreadId("lifetime"),
      IdempotencyKey("start"),
      bound.id,
      clock.instant(),
      1,
      None,
      Some(AgentId.unsafe("lead"))
    )
    val grant = BackgroundLimits
      .at(TaskBudget(), 20, None, config.background.value, context(RunConfig()), clock.instant())
      .toOption
      .value
    val query  = AgentInput(bound.definition.rendered(Question("late")))
    val driver = new InProcessBackgroundDriver
    driver
      .register(bound, Question("late"), origin, RunConfig(), grant, DelegationKeys.digest(query), None, drive = false)
      .value

    clock.advance(2.seconds)
    driver.ensureRunning(bound, ThreadId.child(origin.parent, origin.agent, origin.call), RunConfig()).value
    val terminal =
      runtime.storedCheckpoint(ThreadId.child(origin.parent, origin.agent, origin.call), RunConfig()).value.value
    terminal.status shouldBe CheckpointStatus.Failed
    terminal.outcome.value should matchPattern { case RunOutcome.Failed("DeadlineExceeded", _) => }
    client.sentTo("CHILD:researcher") shouldBe empty
  }

  it should "measure the fixed lifetime from the exact origin instant recorded at registration" in {
    final class AdvancingClock(start: Instant) extends java.time.Clock:
      private val ticks                                              = new AtomicLong(0L)
      override def getZone: java.time.ZoneId                         = java.time.ZoneOffset.UTC
      override def withZone(zone: java.time.ZoneId): java.time.Clock = this
      override def instant(): Instant                                = start.plusSeconds(ticks.getAndIncrement())

    val clock   = new AdvancingClock(Instant.parse("2026-12-09T00:00:00Z"))
    val store   = new InMemoryCheckpointer(clock)
    val runtime = new GraphRuntime(store, clock)
    val client = RoutingClient {
      case Lead(messages) if toolResults(messages).isEmpty =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "clock"))))
      case Lead(_)                => Right(CompletionFixture.simple("started"))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"clock","sources":1}"""))
    }
    val delegation = DelegationConfig().withBackground(BackgroundConfig().withMaxLifetime(1.hour))
    val agent = lead(client)
      .withRuntime(runtime)
      .withDelegation(delegation)
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("background-origin-clock")
    agent.run(parent, "go").value

    val child = agent.children(parent).value.head
    val scope = ParentScope(
      AgentId.unsafe("lead"),
      client,
      CompletionOptions(),
      runtime,
      None,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      1,
      delegation
    )
    val bound     = researcher.bindUnder(scope).value._1
    val execution = runtime.childAtRest(child.threadId, bound.agent.loop.graph, RunConfig()).value.value._2
    val grant     = execution.state.get(DelegationKeys.grant).value.value
    grant.deadline.value shouldBe child.origin.startedAt.plusSeconds(3600)
  }
}
