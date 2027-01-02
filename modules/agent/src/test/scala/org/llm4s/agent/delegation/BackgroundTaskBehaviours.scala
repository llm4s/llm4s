package org.llm4s.agent.delegation

import org.llm4s.agent.{ Agent, AgentId, AgentStatus, CompletionFixture, Handoff }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.GraphTestSupport.continue
import org.llm4s.agent.graph.HarnessTestSupport.stateOf
import org.llm4s.agent.graph.toolloop.{ AgentInput, LoopKeys }
import org.llm4s.agent.events.TaskEnded
import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.types.Result
import org.llm4s.agent.graph.middleware.{
  AgentMiddleware,
  MiddlewareId,
  ModelContext,
  ModelRequest,
  ModelResponse,
  ToolCallRequest
}
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolContext, ToolOutcome }
import org.llm4s.error.ProcessingError
import org.llm4s.llmconnect.model.{ CompletionOptions, Message, ToolCallId }
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration.*

/** Real background-tool behavior, executed identically over memory and reopened SQLite. */
trait BackgroundTaskBehaviours extends AnyFlatSpec with Matchers with EitherValues with OptionValues with LoneElement {
  import DelegationSpec.*

  protected def storage(): () => Checkpointer

  private def runtime(store: Checkpointer): GraphRuntime = new GraphRuntime(store)

  private def backgroundAgent(client: RoutingClient, runtime: GraphRuntime, max: Int = 8): Agent =
    lead(client)
      .withRuntime(runtime)
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig().withMaxBackgroundTasks(max)))
      .withSubagents(researcher.withBackground(), general.withBackground())
      .build()
      .value

  private val rootId = AgentId.unsafe("lead")

  private def researchBound(
    client: RoutingClient,
    runtime: GraphRuntime,
    config: DelegationConfig = DelegationConfig().withBackground(BackgroundConfig())
  ): BoundAgent[Question, Findings] =
    val scope = ParentScope(
      rootId,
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
    researcher.bindUnder(scope).value._1

  private def directTools(
    bound: BoundAgent[Question, Findings],
    config: DelegationConfig,
    driver: InProcessBackgroundDriver
  ): BackgroundTools =
    val catalog = new BackgroundCatalog
    catalog.add(rootId, bound)
    new BackgroundTools(
      Vector(bound),
      config,
      config.background.value,
      rootId,
      0,
      20,
      BackgroundTools.startNames(Vector(bound.definition)),
      catalog,
      driver
    )

  private def toolContext(parent: ThreadId, key: String, config: RunConfig = RunConfig()): ToolContext =
    ToolContext(
      RunContext.outsideRuntime(parent, config),
      ToolCallId(key),
      IdempotencyKey(key),
      stateOf(LoopKeys.usage)
    )

  private def executeCheck(tools: BackgroundTools, taskId: String, context: ToolContext): ToolOutcome =
    tools.tools
      .find(_.spec.name == BackgroundTools.CheckTask)
      .value
      .asInstanceOf[AgentTool[BackgroundTools.TaskIdCall]]
      .execute(BackgroundTools.TaskIdCall(taskId), context)

  private def executeCancel(tools: BackgroundTools, taskId: String, context: ToolContext): ToolOutcome =
    tools.tools
      .find(_.spec.name == BackgroundTools.CancelTask)
      .value
      .asInstanceOf[AgentTool[BackgroundTools.TaskIdCall]]
      .execute(BackgroundTools.TaskIdCall(taskId), context)

  private def jsonOutcome(outcome: ToolOutcome): ujson.Value = outcome match
    case ToolOutcome.Success(success) =>
      success.content match
        case ToolContent.Json(value) => value
        case other                   => fail(s"expected JSON tool content, got $other")
    case other => fail(s"expected a successful tool result, got $other")

  private def collectedKey(bound: BoundAgent[Question, Findings], child: ThreadId, config: RunConfig = RunConfig()) =
    bound.agent.runtime
      .childAtRest(child, bound.agent.loop.graph, config)
      .value
      .value
      ._2
      .state
      .get(DelegationKeys.collected)
      .value

  private def awaitTerminal(runtime: GraphRuntime, child: ThreadId, config: RunConfig = RunConfig()): Checkpoint = {
    val deadline = System.nanoTime() + 8.seconds.toNanos
    var found    = Option.empty[Checkpoint]
    while found.isEmpty && System.nanoTime() < deadline do
      found = runtime
        .storedCheckpoint(child, config)
        .value
        .filter(c => c.status == CheckpointStatus.Completed || c.status == CheckpointStatus.Failed)
      if found.isEmpty then TimeUnit.MILLISECONDS.sleep(10L)
    found.getOrElse(fail(s"child ${child.value} did not settle"))
  }

  private def awaitFailedAttempt(agent: Agent, child: ThreadId): Unit = {
    val deadline = System.nanoTime() + 8.seconds.toNanos
    var failed   = false
    while !failed && System.nanoTime() < deadline do
      failed = agent.runtime.storedEvents(child, 0L, 10_000).value.exists(_.event.isInstanceOf[RunEvent.RunFailed])
      if !failed then TimeUnit.MILLISECONDS.sleep(10L)
    failed shouldBe true
  }

  final private class ClaimBarrier(
    delegate: Checkpointer,
    child: ThreadId,
    arrivals: CountDownLatch,
    release: CountDownLatch,
    armed: AtomicBoolean
  ) extends ForwardingCheckpointer(delegate):
    override def claim(threadId: ThreadId, request: ClaimRequest): Result[RunClaim] =
      if armed.get() && threadId == child then
        arrivals.countDown()
        if release.await(8, TimeUnit.SECONDS) then delegate.claim(threadId, request)
        else Left(ProcessingError("test", "timed out waiting to release the child claim"))
      else delegate.claim(threadId, request)

  private def crashAfter(toolName: String, fire: AtomicBoolean): AgentMiddleware = new AgentMiddleware {
    val id: MiddlewareId = MiddlewareId(s"crash-after-$toolName")
    override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome = {
      val result = next()
      if request.call.name == toolName && fire.getAndSet(false) then
        ToolOutcome.Fatal(ProcessingError("crash", "after tool"))
      else result
    }
  }

  private def twice(toolName: String): AgentMiddleware = new AgentMiddleware {
    val id: MiddlewareId = MiddlewareId(s"twice-$toolName")
    override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome =
      if request.call.name == toolName then
        next()
        next()
      else next()
  }

  private def failModelOnce(fire: AtomicBoolean): AgentMiddleware = new AgentMiddleware {
    val id: MiddlewareId = MiddlewareId("background-fail-model-once")
    override def wrapModelCall(request: ModelRequest, context: ModelContext)(
      next: ModelRequest => Result[ModelResponse]
    ): Result[ModelResponse] =
      next(request).flatMap(response =>
        if fire.getAndSet(false) then Left(ProcessingError("model", "lost child attempt")) else Right(response)
      )
  }

  private def durable(agent: Agent, parent: ThreadId, name: String): Int =
    agent.runtime
      .storedEvents(parent, 0L, 10_000)
      .value
      .count(_.event match {
        case RunEvent.Custom(`name`, _, _) => true
        case _                             => false
      })

  private def endUsages(agent: Agent, parent: ThreadId): Vector[org.llm4s.llmconnect.model.UsageSummary] =
    agent.runtime
      .storedEvents(parent, 0L, 10_000)
      .value
      .flatMap(_.event match {
        case RunEvent.Custom("agent.task_ended", _, payload) =>
          scala.util.Try(upickle.default.read[TaskEnded](payload)).toOption.map(_.usage)
        case _ => None
      })

  private def awaitChild(agent: Agent, parent: ThreadId): Unit = {
    val deadline = System.nanoTime() + 8.seconds.toNanos
    var settled  = false
    while !settled && System.nanoTime() < deadline do
      settled = agent
        .children(parent)
        .value
        .exists(c => c.status == CheckpointStatus.Completed || c.status == CheckpointStatus.Failed)
      if !settled then TimeUnit.MILLISECONDS.sleep(10L)
    settled shouldBe true
  }

  private def idFrom(messages: Vector[Message]): String = {
    val start = toolResults(messages).head
    ujson.read(start)("task_id").str
  }

  "background start_task" should "continue the parent, return a typed report, and collect usage only once" in {
    val release     = new CountDownLatch(1)
    val entered     = new CountDownLatch(1)
    val parentSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "tides"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case 3 => Right(CompletionFixture.simple(toolResults(messages).last))
          case 4 => Right(calling(call("c3", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple("again"))
      case Child("researcher", _) =>
        childCalls.incrementAndGet()
        entered.countDown()
        release.await(8, TimeUnit.SECONDS)
        Right(CompletionFixture.simple("""{"summary":"the moon","sources":2}"""))
    }
    val agent  = backgroundAgent(client, runtime(storage()()))
    val parent = ThreadId("background-repeat")

    val first = agent.run(parent, "start").value
    first.status shouldBe AgentStatus.Completed("started")
    release.getCount shouldBe 1 // the child was not awaited by start_task
    entered.await(1, TimeUnit.SECONDS) shouldBe true
    release.countDown()
    awaitChild(agent, parent)
    childCalls.get shouldBe 1

    val second = agent.run(parent, "collect").value
    second.answer.value should include(""""summary":"the moon"""")
    val counted = agent.runtime
      .storedCheckpoint(parent, RunConfig())
      .value
      .value
      .snapshot
      .state
      .get(DelegationKeys.counted.id.value)
      .map(stored => upickle.default.read[Set[String]](stored.value))
      .getOrElse(Set.empty[String])
    counted shouldBe empty
    val third = agent.run(parent, "read again").value
    third.answer.value shouldBe "again"
    third.usage.requestCount shouldBe second.usage.requestCount + 2
    third.usage.inputTokens shouldBe second.usage.inputTokens + 20
    third.usage.outputTokens shouldBe second.usage.outputTokens + 40
    childCalls.get shouldBe 1
    val prompts = client.sentTo(LeadPrompt).map(_.head.content)
    prompts(1) should include("Background tasks")
    prompts(2) should include("completed")
    (prompts(3) should not).include("Background tasks")
    (prompts(4) should not).include("Background tasks")
    agent.children(parent).value.loneElement.origin.isBackground shouldBe true
  }

  it should "replay at the background bound after register without duplicating the child, model call, or started event" in {
    val crash       = new AtomicBoolean(true)
    val parentSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    val entered     = new CountDownLatch(1)
    val release     = new CountDownLatch(1)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(_) if parentSteps.getAndIncrement() == 0 =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "once"))))
      case Lead(_) => Right(CompletionFixture.simple("started"))
      case Child("researcher", _) =>
        childCalls.incrementAndGet()
        entered.countDown()
        release.await(8, TimeUnit.SECONDS)
        Right(CompletionFixture.simple("""{"summary":"once","sources":1}"""))
    }
    val open = storage()
    def freshAgent() = lead(client)
      .withRuntime(runtime(open()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig().withMaxBackgroundTasks(1)))
      .withMiddleware(crashAfter("start_task_researcher", crash))
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("background-after-register")
    freshAgent().run(parent, "go").left.value.message should include("after tool")
    durable(freshAgent(), parent, "agent.background_task_started") shouldBe 0
    entered.await(8, TimeUnit.SECONDS) shouldBe true

    val recovered = freshAgent().recover(parent).value
    recovered.answer.value shouldBe "started"
    release.countDown()
    awaitChild(freshAgent(), parent)
    freshAgent().children(parent).value should have size 1
    childCalls.get shouldBe 1
    durable(freshAgent(), parent, "agent.background_task_started") shouldBe 1
  }

  it should "not replay a committed start result when a later model call fails" in {
    val failModel   = new AtomicBoolean(true)
    val parentSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    val open        = storage()
    lazy val client: RoutingClient = RoutingClient {
      case Lead(_) if parentSteps.getAndIncrement() == 0 =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "committed"))))
      case Lead(_) if failModel.getAndSet(false) => Left(ProcessingError("model", "after start result"))
      case Lead(_)                               => Right(CompletionFixture.simple("started"))
      case Child("researcher", _) =>
        childCalls.incrementAndGet()
        Right(CompletionFixture.simple("""{"summary":"committed","sources":1}"""))
    }
    def freshAgent() = lead(client)
      .withRuntime(runtime(open()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("background-after-result")
    freshAgent().run(parent, "go").left.value.message should include("after start result")
    durable(freshAgent(), parent, "agent.background_task_started") shouldBe 1
    freshAgent().recover(parent).value.answer.value shouldBe "started"
    freshAgent().children(parent).value should have size 1
    childCalls.get shouldBe 1
    durable(freshAgent(), parent, "agent.background_task_started") shouldBe 1
  }

  it should "list and re-drive a registered orphan without inventing a started event" in {
    val parentSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    val open        = storage()
    lazy val client: RoutingClient = RoutingClient {
      case Lead(_) if parentSteps.getAndIncrement() == 0 => Right(CompletionFixture.simple("seed"))
      case Lead(_) if parentSteps.get() == 2             => Right(calling(call("c2", "list_tasks", ujson.Obj())))
      case Lead(messages) => Right(CompletionFixture.simple(toolResults(messages).mkString))
      case Child("researcher", _) =>
        childCalls.incrementAndGet()
        Right(CompletionFixture.simple("""{"summary":"orphan","sources":1}"""))
    }
    def freshAgent() = lead(client)
      .withRuntime(runtime(open()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent  = ThreadId("background-orphan")
    val initial = freshAgent()
    initial.run(parent, "seed").value
    val scope = ParentScope(
      AgentId.unsafe("lead"),
      client,
      CompletionOptions(),
      initial.runtime,
      None,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      1,
      DelegationConfig().withBackground(BackgroundConfig())
    )
    val bound = researcher.bindUnder(scope).value._1
    val origin = RunOrigin(
      parent,
      IdempotencyKey("orphan-call"),
      bound.id,
      initial.runtime.now(),
      1,
      None,
      Some(AgentId.unsafe("lead"))
    )
    val grant = ChildGrant(Some(20), None, Some(initial.runtime.now().plusSeconds(3600)), Some(4))
    val query = AgentInput(bound.definition.rendered(Question("orphan")))
    new InProcessBackgroundDriver()
      .register(
        bound,
        Question("orphan"),
        origin,
        RunConfig(),
        grant,
        DelegationKeys.digest(query),
        None,
        drive = false
      )
      .value
    childCalls.get shouldBe 0
    durable(initial, parent, "agent.background_task_started") shouldBe 0

    val listed = freshAgent().run(parent, "what is running").value
    listed.answer.value should include("researcher")
    listed.answer.value should (include("running").or(include("completed")))
    awaitChild(freshAgent(), parent)
    childCalls.get shouldBe 1
    durable(initial, parent, "agent.background_task_started") shouldBe 0
  }

  it should "authorize same-key check replay after the collection mark committed but its result did not" in {
    val crash       = new AtomicBoolean(true)
    val parentSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "collect"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) =>
        childCalls.incrementAndGet()
        Right(CompletionFixture.simple("""{"summary":"collected","sources":1}"""))
    }
    val open = storage()
    def freshAgent() = lead(client)
      .withRuntime(runtime(open()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withMiddleware(crashAfter("check_task", crash))
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("background-after-mark")
    freshAgent().run(parent, "start").value
    awaitChild(freshAgent(), parent)
    freshAgent().run(parent, "collect").left.value.message should include("after tool")
    durable(freshAgent(), parent, "agent.task_ended") shouldBe 0
    val recovered = freshAgent().recover(parent).value
    recovered.answer.value should include("collected")
    durable(freshAgent(), parent, "agent.task_ended") shouldBe 1
    childCalls.get shouldBe 1
  }

  it should "return the report without usage or TaskEnded to a different collector after a replan" in {
    val crash       = new AtomicBoolean(true)
    val parentSteps = new AtomicInteger(0)
    val open        = storage()
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "different"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case 3 => Right(calling(call("c3", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"different","sources":1}"""))
    }
    def freshAgent() = lead(client)
      .withRuntime(runtime(open()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withMiddleware(crashAfter("check_task", crash))
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("background-other-collector")
    freshAgent().run(parent, "start").value
    awaitChild(freshAgent(), parent)
    freshAgent().run(parent, "collect").left.value.message should include("after tool")
    freshAgent().abandon(parent, "different replan").value
    val reread = freshAgent().run(parent, "read differently").value
    reread.answer.value should include("different")
    reread.runUsage.requestCount shouldBe 2
    durable(freshAgent(), parent, "agent.task_ended") shouldBe 0
  }

  it should "check a live child without waiting, then cancel and collect it once" in {
    val release     = new CountDownLatch(1)
    val parentSteps = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 =>
            Right(calling(call("c1", "start_task", ujson.Obj("subagent_type" -> "general", "description" -> "wait"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case 3 => Right(CompletionFixture.simple(toolResults(messages).last))
          case 4 => Right(calling(call("c3", "cancel_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case 5 => Right(CompletionFixture.simple(toolResults(messages).last))
          case 6 => Right(calling(call("c4", "cancel_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case 7 => Right(CompletionFixture.simple(toolResults(messages).last))
          case 8 => Right(calling(call("c5", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("general", _) =>
        release.await(8, TimeUnit.SECONDS)
        Right(CompletionFixture.simple("too late"))
    }
    val agent  = backgroundAgent(client, runtime(storage()()))
    val parent = ThreadId("background-cancel")
    try {
      agent.run(parent, "start").value
      val running = ujson.read(agent.run(parent, "check while running").value.answer.value)
      val child   = agent.children(parent).value.loneElement
      running("task_id").str shouldBe BackgroundTools.taskId(child.threadId)
      running("subagent_type").str shouldBe "general"
      running("status").str shouldBe "running"
      running.obj.get("report") shouldBe None
      durable(agent, parent, "agent.task_ended") shouldBe 0

      agent.run(parent, "cancel").value.answer.value should include("cancelled")
      val stored = agent.runtime.storedCheckpoint(child.threadId, RunConfig()).value.value
      stored.outcome.value shouldBe RunOutcome.Failed("Cancelled", "cancelled by cancel_task")
      agent.run(parent, "cancel again").value.answer.value should include("cancelled")
      durable(agent, parent, "agent.task_ended") shouldBe 0
    } finally release.countDown()
    val checked = agent.run(parent, "collect cancellation").value
    checked.answer.value should include("cancelled")
    durable(agent, parent, "agent.task_ended") shouldBe 1
  }

  it should "replay a cancelled result without overwriting the child or emitting TaskEnded" in {
    val crash       = new AtomicBoolean(true)
    val parentSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    val entered     = new CountDownLatch(1)
    val release     = new CountDownLatch(1)
    val open        = storage()
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 =>
            Right(calling(call("c1", "start_task", ujson.Obj("subagent_type" -> "general", "description" -> "wait"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "cancel_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("general", _) =>
        childCalls.incrementAndGet()
        entered.countDown()
        release.await(8, TimeUnit.SECONDS)
        Right(CompletionFixture.simple("too late"))
    }
    def freshAgent() = lead(client)
      .withRuntime(runtime(open()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withMiddleware(crashAfter("cancel_task", crash))
      .withSubagents(general.withBackground())
      .build()
      .value
    val parent  = ThreadId("background-cancel-replay")
    val initial = freshAgent()
    initial.run(parent, "start").value
    entered.await(8, TimeUnit.SECONDS) shouldBe true
    initial.run(parent, "cancel").left.value.message should include("after tool")
    val child = initial.children(parent).value.loneElement
    awaitTerminal(initial.runtime, child.threadId).outcome shouldBe Some(
      RunOutcome.Failed("Cancelled", "cancelled by cancel_task")
    )

    val replayed = freshAgent().recover(parent).value
    replayed.answer.value should include("cancelled")
    release.countDown()
    durable(freshAgent(), parent, "agent.task_ended") shouldBe 0
    childCalls.get shouldBe 1
  }

  it should "let two racing checks read the report while only one collects usage and TaskEnded" in {
    val parentSteps = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "race"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 =>
            val id = idFrom(messages)
            Right(
              calling(
                call("c2", "check_task", ujson.Obj("task_id" -> id)),
                call("c3", "check_task", ujson.Obj("task_id" -> id))
              )
            )
          case _ => Right(CompletionFixture.simple(toolResults(messages).mkString(" | ")))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"race","sources":1}"""))
    }
    val agent  = backgroundAgent(client, runtime(storage()()))
    val parent = ThreadId("background-racing-checks")
    agent.run(parent, "start").value
    awaitChild(agent, parent)
    val collected = agent.run(parent, "race").value
    collected.answer.value should include("race")
    collected.runUsage.requestCount shouldBe 3
    durable(agent, parent, "agent.task_ended") shouldBe 1
  }

  it should "deduplicate collection when a middleware wrapper repeats check_task" in {
    val parentSteps = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "twice"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"twice","sources":1}"""))
    }
    val agent = lead(client)
      .withRuntime(runtime(storage()()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withMiddleware(twice("check_task"))
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("background-repeating-wrapper")
    agent.run(parent, "start").value
    awaitChild(agent, parent)
    val collected = agent.run(parent, "collect twice").value
    collected.answer.value should include("twice")
    collected.runUsage.requestCount shouldBe 3
    durable(agent, parent, "agent.task_ended") shouldBe 1
  }

  it should "filter list_tasks without reports or collection side effects" in {
    val parentSteps = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(_) if parentSteps.getAndIncrement() == 0 =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "list"))))
      case Lead(_) if parentSteps.get() == 2 => Right(CompletionFixture.simple("started"))
      case Lead(_) if parentSteps.get() == 3 =>
        Right(calling(call("c2", "list_tasks", ujson.Obj("status" -> "completed"))))
      case Lead(messages)         => Right(CompletionFixture.simple(toolResults(messages).mkString))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"not-in-list","sources":1}"""))
    }
    val agent  = backgroundAgent(client, runtime(storage()()))
    val parent = ThreadId("background-list")
    agent.run(parent, "start").value
    awaitChild(agent, parent)
    val listed = agent.run(parent, "list").value
    listed.answer.value should include("completed")
    listed.answer.value should include("started_at")
    (listed.answer.value should not).include("not-in-list")
    listed.runUsage.requestCount shouldBe 2
  }

  it should "read terminal failures and bound oversized reports while collecting only once" in {
    val childCalls = new AtomicInteger(0)
    val client = RoutingClient { case Child("researcher", _) =>
      childCalls.incrementAndGet()
      Right(CompletionFixture.simple(ujson.write(ujson.Obj("summary" -> ("x" * 300), "sources" -> 1))))
    }
    val bound  = researchBound(client, runtime(storage()()))
    val config = DelegationConfig(maxReportBytes = 128).withBackground(BackgroundConfig())
    val driver = new InProcessBackgroundDriver
    val tools  = directTools(bound, config, driver)
    val parent = ThreadId("background-terminal-reads")
    def origin(call: String) =
      RunOrigin(parent, IdempotencyKey(call), bound.id, bound.agent.runtime.now(), 1, None, Some(rootId))
    def grant                = ChildGrant(Some(20), None, Some(bound.agent.runtime.now().plusSeconds(3600)), Some(4))
    def input(topic: String) = AgentInput(bound.definition.rendered(Question(topic)))

    val oversized = driver
      .register(
        bound,
        Question("oversized"),
        origin("oversized"),
        RunConfig(),
        grant,
        DelegationKeys.digest(input("oversized")),
        None
      )
      .value
    awaitTerminal(bound.agent.runtime, oversized)
    val oversizedId       = BackgroundTools.taskId(oversized)
    val collectingContext = toolContext(parent, "oversized-collector")
    executeCheck(tools, oversizedId, collectingContext) match
      case ToolOutcome.Error(message) => message should include("report over")
      case other                      => fail(s"expected an oversized report error, got $other")
    collectingContext.run.usage.summary.requestCount shouldBe 1L
    collectedKey(bound, oversized) shouldBe Some(IdempotencyKey("oversized-collector"))

    val laterContext = toolContext(parent, "oversized-later")
    executeCheck(tools, oversizedId, laterContext) match
      case ToolOutcome.Error(message) => message should include("report over")
      case other                      => fail(s"expected the retained oversized report error, got $other")
    laterContext.run.usage.summary.requestCount shouldBe 0L

    val failed = driver
      .register(
        bound,
        Question("failed"),
        origin("failed"),
        RunConfig(),
        grant.copy(deadline = Some(bound.agent.runtime.now().minusSeconds(1))),
        DelegationKeys.digest(input("failed")),
        None,
        drive = false
      )
      .value
    val failedResult =
      jsonOutcome(executeCheck(tools, BackgroundTools.taskId(failed), toolContext(parent, "failed-read")))
    failedResult("status").str shouldBe "failed"
    failedResult("error").str should include("DeadlineExceeded")
    collectedKey(bound, failed) shouldBe Some(IdempotencyKey("failed-read"))
    childCalls.get shouldBe 1
  }

  it should "collect failed-attempt and recovered usage once in the whole-life roll-up" in {
    val fail        = new AtomicBoolean(true)
    val parentSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "failed attempt"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case step if toolResults(messages).last.contains("\"status\":\"running\"") =>
            Right(calling(call(s"c$step", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) =>
        childCalls.incrementAndGet()
        Right(CompletionFixture.simple("""{"summary":"recovered","sources":1}"""))
    }
    val agent = lead(client)
      .withRuntime(runtime(storage()()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withSubagents(researcher.withBackground().withMiddleware(failModelOnce(fail)))
      .build()
      .value
    val parent = ThreadId("background-failed-attempt-usage")
    agent.run(parent, "start").value
    val collected = agent.run(parent, "recover and collect").value
    collected.answer.value should include("recovered")
    childCalls.get shouldBe 2
    endUsages(agent, parent).loneElement.requestCount shouldBe 2
  }

  it should "include collected usage in runUsage without charging it to the collecting run token budget" in {
    val parentSteps = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "budget"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case 4 => Right(calling(call("c3", "list_tasks", ujson.Obj())))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"budget","sources":1}"""))
    }
    val agent  = backgroundAgent(client, runtime(storage()()))
    val parent = ThreadId("background-token-budget")
    // The parent has spent 30 tokens before its second call. Charging the child too would make that 60.
    val config = RunConfig().withBudgets(RunBudgets(maxTokens = Some(50)))
    agent.run(parent, "start", config).value
    awaitChild(agent, parent)
    val collected = agent.run(parent, "collect", config).value
    collected.status shouldBe a[AgentStatus.Completed]
    collected.answer.value should include("budget")
    collected.runUsage.requestCount shouldBe 3 // two parent model calls plus the collected child, not a token-budget stop
    collected.usage.requestCount shouldBe 5

    // The next run still pays for its own model calls. Earlier collections give it no extra allowance.
    val limited = RunConfig().withBudgets(RunBudgets.default.withMaxTokens(30))
    val next    = agent.run(parent, "list", limited).value
    next.status shouldBe AgentStatus.TokenLimitReached
    next.runUsage.requestCount shouldBe 1
    next.usage.requestCount shouldBe 6
  }

  it should "bound nine mixed parallel starts by committed call order without waiting" in {
    val release      = new CountDownLatch(1)
    val firstEntered = new CountDownLatch(8)
    val ninthEntered = new CountDownLatch(1)
    val childCalls   = new AtomicInteger(0)
    val parentSteps  = new AtomicInteger(0)
    val starts = (1 to 9).map { n =>
      if n % 2 == 0 then
        call(s"c$n", "start_task", ujson.Obj("subagent_type" -> "general", "description" -> s"task $n"))
      else call(s"c$n", "start_task_researcher", ujson.Obj("topic" -> s"topic $n"))
    }
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(starts*))
          case 2 => Right(calling(call("c10", "start_task_researcher", ujson.Obj("topic" -> "settled slot"))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).mkString("\n")))
      case Child(_, _) =>
        val callNumber = childCalls.incrementAndGet()
        if callNumber <= 8 then firstEntered.countDown() else ninthEntered.countDown()
        release.await(8, TimeUnit.SECONDS)
        Right(CompletionFixture.simple("""{"summary":"s","sources":1}"""))
    }
    val agent  = backgroundAgent(client, runtime(storage()()))
    val parent = ThreadId("background-bound")
    val result = agent.run(parent, "fan out").value

    agent.children(parent).value should have size 8
    result.answer.value should include("maxBackgroundTasks = 8")
    firstEntered.await(8, TimeUnit.SECONDS) shouldBe true
    childCalls.get shouldBe 8
    release.countDown()
    val deadline = System.nanoTime() + 8.seconds.toNanos
    while agent
        .children(parent)
        .value
        .exists(c => c.status == CheckpointStatus.Running || c.status == CheckpointStatus.Suspended) &&
      System.nanoTime() < deadline
    do TimeUnit.MILLISECONDS.sleep(10L)
    agent.children(parent).value.forall(c => c.status == CheckpointStatus.Completed) shouldBe true
    agent.run(parent, "one settled slot").value
    agent.children(parent).value should have size 9
    ninthEntered.await(8, TimeUnit.SECONDS) shouldBe true
    childCalls.get shouldBe 9
  }

  it should "return a usable task id when the parent id itself contains the child delimiter" in {
    val parentSteps = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) =>
        parentSteps.getAndIncrement() match
          case 0 => Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "delimiter"))))
          case 1 => Right(CompletionFixture.simple("started"))
          case 2 => Right(calling(call("c2", "check_task", ujson.Obj("task_id" -> idFrom(messages)))))
          case _ => Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) => Right(CompletionFixture.simple("""{"summary":"delimiter","sources":1}"""))
    }
    val agent  = backgroundAgent(client, runtime(storage()()))
    val parent = ThreadId("team/~task/alpha")
    agent.run(parent, "start").value
    val child = agent.children(parent).value.loneElement
    (BackgroundTools.taskId(child.threadId) should fullyMatch).regex("[a-zA-Z0-9_-]+/[0-9a-f]{24}")
    awaitChild(agent, parent)

    val checked = agent.run(parent, "collect").value
    checked.answer.value should include(""""summary":"delimiter"""")
  }

  it should "refuse to adopt an existing background child whose input digest is absent" in {
    val childCalls = new AtomicInteger(0)
    val client = RoutingClient { case Child("researcher", _) =>
      childCalls.incrementAndGet()
      Right(CompletionFixture.simple("""{"summary":"adopted","sources":1}"""))
    }
    val bound  = researchBound(client, runtime(storage()()))
    val parent = ThreadId("background-missing-digest")
    val origin = RunOrigin(
      parent,
      IdempotencyKey("legacy-start"),
      bound.id,
      bound.agent.runtime.now(),
      1,
      None,
      Some(rootId)
    )
    val child = ThreadId.child(origin.parent, origin.agent, origin.call)
    val query = AgentInput(bound.definition.rendered(Question("legacy")))
    bound.agent.runtime
      .registerChild(child, bound.agent.loop.graph, query, origin, RunConfig(), None)
      .value

    val driver = new InProcessBackgroundDriver
    val replay = driver.register(
      bound,
      Question("legacy"),
      origin,
      RunConfig(),
      ChildGrant(Some(20), None, Some(bound.agent.runtime.now().plusSeconds(3600)), Some(4)),
      DelegationKeys.digest(query),
      None
    )
    replay.left.value.message should include("started with other input")
    childCalls.get shouldBe 0
    bound.agent.runtime.storedCheckpoint(child, RunConfig()).value.value.status shouldBe CheckpointStatus.Running
  }

  it should "refuse changed input for the same derived background child" in {
    val childCalls = new AtomicInteger(0)
    val client = RoutingClient { case Child("researcher", _) =>
      childCalls.incrementAndGet()
      Right(CompletionFixture.simple("""{"summary":"adopted","sources":1}"""))
    }
    val bound  = researchBound(client, runtime(storage()()))
    val parent = ThreadId("background-changed-input")
    val origin =
      RunOrigin(parent, IdempotencyKey("same-call"), bound.id, bound.agent.runtime.now(), 1, None, Some(rootId))
    val driver     = new InProcessBackgroundDriver
    val firstQuery = AgentInput(bound.definition.rendered(Question("before")))
    val child = driver
      .register(
        bound,
        Question("before"),
        origin,
        RunConfig(),
        ChildGrant(Some(20), None, Some(bound.agent.runtime.now().plusSeconds(3600)), Some(4)),
        DelegationKeys.digest(firstQuery),
        None,
        drive = false
      )
      .value
    val changedQuery = AgentInput(bound.definition.rendered(Question("after")))
    val replay = driver.register(
      bound,
      Question("after"),
      origin,
      RunConfig(),
      ChildGrant(Some(20), None, Some(bound.agent.runtime.now().plusSeconds(3600)), Some(4)),
      DelegationKeys.digest(changedQuery),
      None
    )

    replay.left.value.message should include("started with other input")
    childCalls.get shouldBe 0
    val execution = bound.agent.runtime.childAtRest(child, bound.agent.loop.graph, RunConfig()).value.value._2
    execution.state.get(DelegationKeys.input).value shouldBe Some(DelegationKeys.digest(firstQuery))
  }

  it should "re-drive an orphan after a failed start result and a different parent replan" in {
    val crash      = new AtomicBoolean(true)
    val childCalls = new AtomicInteger(0)
    val open       = storage()
    def latestQuery(messages: Vector[Message]): Option[String] =
      messages.collect { case u: org.llm4s.llmconnect.model.UserMessage => u.content }.lastOption
    lazy val client: RoutingClient = RoutingClient {
      case Lead(messages) if latestQuery(messages).contains("go") && toolResults(messages).isEmpty =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "replan"))))
      case Lead(messages)
          if latestQuery(messages).contains("list instead") && !toolResults(messages).exists(_.contains("\"tasks\"")) =>
        Right(calling(call("c2", "list_tasks", ujson.Obj())))
      case Lead(messages) => Right(CompletionFixture.simple(toolResults(messages).mkString))
      case Child("researcher", _) =>
        childCalls.incrementAndGet() match
          case 1 => Left(ProcessingError("provider", "first child attempt failed"))
          case _ => Right(CompletionFixture.simple("""{"summary":"replanned","sources":1}"""))
    }
    def freshAgent() = lead(client)
      .withRuntime(runtime(open()))
      .withDelegation(DelegationConfig().withBackground(BackgroundConfig()))
      .withMiddleware(crashAfter("start_task_researcher", crash))
      .withSubagents(researcher.withBackground())
      .build()
      .value
    val parent = ThreadId("background-different-replan")
    freshAgent().run(parent, "go").left.value.message should include("after tool")
    val child = freshAgent().children(parent).value.loneElement
    awaitFailedAttempt(freshAgent(), child.threadId)
    durable(freshAgent(), parent, "agent.background_task_started") shouldBe 0

    freshAgent().abandon(parent, "different replan").value
    val listed = freshAgent().run(parent, "list instead").value
    listed.answer.value should include("researcher")
    awaitChild(freshAgent(), parent)
    childCalls.get shouldBe 2
    durable(freshAgent(), parent, "agent.background_task_started") shouldBe 0
  }

  it should "reject malformed, foreign, top-level, synchronous, unknown-agent and other-tenant resolution" in {
    val client = RoutingClient { case Child("researcher", _) =>
      Right(CompletionFixture.simple("""{"summary":"secret","sources":1}"""))
    }
    val bound   = researchBound(client, runtime(storage()()))
    val config  = DelegationConfig().withBackground(BackgroundConfig())
    val driver  = new InProcessBackgroundDriver
    val tools   = directTools(bound, config, driver)
    val parent  = ThreadId("resolution-parent")
    val tenantA = TenantId("resolution-a")
    val tenantB = TenantId("resolution-b")
    val configA = RunConfig().withTenantId(tenantA)
    val query   = AgentInput(bound.definition.rendered(Question("resolution")))
    def origin(parent: ThreadId, call: String, agent: AgentId, background: Option[AgentId]): RunOrigin =
      RunOrigin(parent, IdempotencyKey(call), agent, bound.agent.runtime.now(), 1, None, background)
    def grant = ChildGrant(Some(20), None, Some(bound.agent.runtime.now().plusSeconds(3600)), Some(4))
    def register(o: RunOrigin): ThreadId =
      driver
        .register(bound, Question("resolution"), o, configA, grant, DelegationKeys.digest(query), None, drive = false)
        .value

    val realOrigin = origin(parent, "real", bound.id, Some(rootId))
    val realChild  = register(realOrigin)
    val realId     = BackgroundTools.taskId(realChild)

    val topChild = ThreadId.child(parent, bound.id, IdempotencyKey("top-level"))
    val builder  = GraphBuilder("top-level-lookalike", "v1")
    val start    = builder.node[Unit]("start")((_, _, _) => continue(Command.empty))
    val plain    = builder.compile(start)(_ => Right(())).value
    bound.agent.runtime.start(topChild, plain, (), configA).value.await().value

    val synchronousOrigin = origin(parent, "synchronous", bound.id, None)
    val synchronousChild  = ThreadId.child(synchronousOrigin.parent, synchronousOrigin.agent, synchronousOrigin.call)
    bound.agent.runtime
      .registerChild(synchronousChild, bound.agent.loop.graph, query, synchronousOrigin, configA, None)
      .value

    val unknownOrigin = origin(parent, "unknown", AgentId.unsafe("unknown"), Some(rootId))
    val unknownChild  = register(unknownOrigin)
    val unknownId     = BackgroundTools.taskId(unknownChild)

    val refused = Vector(
      "malformed" -> executeCheck(tools, "not-a-task", toolContext(parent, "malformed", configA)),
      "foreign parent" -> executeCheck(
        tools,
        realId,
        toolContext(ThreadId("another-parent"), "foreign", configA)
      ),
      "top-level" -> executeCheck(tools, BackgroundTools.taskId(topChild), toolContext(parent, "top", configA)),
      "synchronous" -> executeCheck(
        tools,
        BackgroundTools.taskId(synchronousChild),
        toolContext(parent, "synchronous-check", configA)
      ),
      "unknown agent" -> executeCheck(tools, unknownId, toolContext(parent, "unknown-check", configA)),
      "other tenant" -> executeCheck(
        tools,
        realId,
        toolContext(parent, "tenant-check", RunConfig().withTenantId(tenantB))
      )
    )
    refused.foreach { (label, outcome) =>
      val message = outcome match
        case ToolOutcome.Error(problem) => problem
        case other                      => fail(s"$label should be a bounded tool error, got $other")
      withClue(label) {
        (message should not).include("\"status\"")
        (message should not).include("secret")
        (message should not).include("\"report\"")
      }
    }

    def collect(child: ThreadId) = bound.agent.runtime.collectBackgroundChild(
      child,
      bound.agent.loop.graph,
      IdempotencyKey("refused-collection"),
      configA
    )
    collect(topChild).left.value.message should include("is not a background child")
    collect(realChild).left.value.message should include("is not terminal")
    val missing = ThreadId.child(parent, bound.id, IdempotencyKey("missing"))
    collect(missing).left.value shouldBe GraphError.NothingToRecover(missing.value)
    collectedKey(bound, realChild, configA) shouldBe None
    executeCancel(tools, "not-a-task", toolContext(parent, "malformed-cancel", configA)) shouldBe
      ToolOutcome.Error("Invalid task_id: malformed background task id 'not-a-task'")
  }

  it should "surface backend errors without launching, cancelling or collecting the child" in {
    val parent  = ThreadId("background-claim-error")
    val childId = ThreadId.child(parent, AgentId.unsafe("researcher"), IdempotencyKey("start"))
    val problem = ProcessingError("checkpointer", "child claim failed")
    val fail    = new AtomicBoolean(false)
    val store = new ForwardingCheckpointer(storage()()) {
      override def claim(threadId: ThreadId, request: ClaimRequest): Result[RunClaim] =
        if threadId == childId && fail.get() then Left(problem) else super.claim(threadId, request)
    }
    val client = RoutingClient { case Child("researcher", _) =>
      Right(CompletionFixture.simple("""{"summary":"unexpected","sources":1}"""))
    }
    val bound  = researchBound(client, runtime(store))
    val config = DelegationConfig().withBackground(BackgroundConfig())
    val driver = new InProcessBackgroundDriver
    val tools  = directTools(bound, config, driver)
    val now    = bound.agent.runtime.now()
    val origin = RunOrigin(parent, IdempotencyKey("start"), bound.id, now, 1, None, Some(rootId))
    val input  = Question("storage error")
    val grant  = ChildGrant(Some(20), None, Some(now.plusSeconds(3600)), Some(4))
    val digest = DelegationKeys.digest(AgentInput(bound.definition.rendered(input)))
    driver.register(bound, input, origin, RunConfig(), grant, digest, None, drive = false).value shouldBe childId

    val id       = BackgroundTools.taskId(childId)
    val expected = ToolOutcome.Fatal(GraphError.CheckpointWriteFailed(childId.value, problem))
    fail.set(true)
    executeCheck(tools, id, toolContext(parent, "drive-failed")) shouldBe expected
    executeCancel(tools, id, toolContext(parent, "cancel-failed")) shouldBe expected
    bound.agent.runtime.storedCheckpoint(childId, RunConfig()).value.value.status shouldBe CheckpointStatus.Running
    client.sentTo("CHILD:researcher") shouldBe empty

    fail.set(false)
    jsonOutcome(executeCancel(tools, id, toolContext(parent, "cancel-retry")))("status").str shouldBe "cancelled"
    fail.set(true)
    val failedCollection = toolContext(parent, "collect-failed")
    executeCheck(tools, id, failedCollection) shouldBe expected
    failedCollection.run.usage.summary.requestCount shouldBe 0L
    collectedKey(bound, childId) shouldBe None

    fail.set(false)
    jsonOutcome(executeCheck(tools, id, toolContext(parent, "collect-retry")))("status").str shouldBe "cancelled"
    collectedKey(bound, childId) shouldBe Some(IdempotencyKey("collect-retry"))
  }

  it should "report a task that disappears between resolution and the terminal read" in {
    val parent      = ThreadId("background-disappears")
    val childId     = ThreadId.child(parent, AgentId.unsafe("researcher"), IdempotencyKey("start"))
    val readsToLoss = new AtomicInteger(-1)
    val store = new ForwardingCheckpointer(storage()()) {
      override def latest(threadId: ThreadId): Result[Option[StoredCheckpoint]] =
        if threadId == childId && readsToLoss.getAndUpdate(n => if n > 0 then n - 1 else n) == 1 then Right(None)
        else super.latest(threadId)
    }
    val client = RoutingClient { case Child("researcher", _) =>
      Right(CompletionFixture.simple("""{"summary":"settled","sources":1}"""))
    }
    val bound  = researchBound(client, runtime(store))
    val config = DelegationConfig().withBackground(BackgroundConfig())
    val driver = new InProcessBackgroundDriver
    val tools  = directTools(bound, config, driver)
    val now    = bound.agent.runtime.now()
    val origin = RunOrigin(parent, IdempotencyKey("start"), bound.id, now, 1, None, Some(rootId))
    val input  = Question("disappear")
    val grant  = ChildGrant(Some(20), None, Some(now.plusSeconds(3600)), Some(4))
    val digest = DelegationKeys.digest(AgentInput(bound.definition.rendered(input)))
    driver.register(bound, input, origin, RunConfig(), grant, digest, None).value shouldBe childId
    awaitTerminal(bound.agent.runtime, childId)

    // Resolution reads metadata and restores the checkpoint before check_task reads it again.
    readsToLoss.set(3)
    val context = toolContext(parent, "check-disappeared")
    executeCheck(tools, BackgroundTools.taskId(childId), context) shouldBe ToolOutcome.Error(
      "background task disappeared"
    )
    context.run.usage.summary.requestCount shouldBe 0L
    collectedKey(bound, childId) shouldBe None
  }

  it should "cancel a registered child before its first drive and preserve an already completed child" in {
    val childCalls = new AtomicInteger(0)
    val client = RoutingClient { case Child("researcher", _) =>
      childCalls.incrementAndGet()
      Right(CompletionFixture.simple("""{"summary":"completed","sources":1}"""))
    }
    val store  = storage()()
    val bound  = researchBound(client, runtime(store))
    val config = DelegationConfig().withBackground(BackgroundConfig())
    val driver = new InProcessBackgroundDriver
    val tools  = directTools(bound, config, driver)
    val parent = ThreadId("registered-cancel")
    val query  = AgentInput(bound.definition.rendered(Question("cancel")))
    def origin(call: String) =
      RunOrigin(parent, IdempotencyKey(call), bound.id, bound.agent.runtime.now(), 1, None, Some(rootId))
    def grant = ChildGrant(Some(20), None, Some(bound.agent.runtime.now().plusSeconds(3600)), Some(4))

    val registeredOrigin = origin("registered-only")
    val registered = driver
      .register(
        bound,
        Question("cancel"),
        registeredOrigin,
        RunConfig(),
        grant,
        DelegationKeys.digest(query),
        None,
        drive = false
      )
      .value
    val registeredId = BackgroundTools.taskId(registered)
    childCalls.get shouldBe 0

    // A different runtime owns the child. A cancellation must leave the parent free to retry.
    val owner = store.claim(registered, ClaimRequest(RunId("other-runtime"), None, 1.minute)).value
    try
      jsonOutcome(executeCancel(tools, registeredId, toolContext(parent, "cancel-busy")))(
        "status"
      ).str shouldBe "running"
      collectedKey(bound, registered) shouldBe None
    finally store.release(registered, owner.token).value

    jsonOutcome(executeCancel(tools, registeredId, toolContext(parent, "cancel-registered")))(
      "status"
    ).str shouldBe "cancelled"
    val cancelled = bound.agent.runtime.storedCheckpoint(registered, RunConfig()).value.value
    cancelled.outcome.value shouldBe RunOutcome.Failed("Cancelled", "cancelled by cancel_task")
    collectedKey(bound, registered) shouldBe None

    jsonOutcome(executeCancel(tools, registeredId, toolContext(parent, "cancel-registered-again")))(
      "status"
    ).str shouldBe "cancelled"
    collectedKey(bound, registered) shouldBe None
    jsonOutcome(executeCheck(tools, registeredId, toolContext(parent, "collect-registered")))(
      "status"
    ).str shouldBe "cancelled"
    collectedKey(bound, registered) shouldBe Some(IdempotencyKey("collect-registered"))
    childCalls.get shouldBe 0

    val completedOrigin = origin("completed-before-cancel")
    val completed = driver
      .register(
        bound,
        Question("completed"),
        completedOrigin,
        RunConfig(),
        grant,
        DelegationKeys.digest(AgentInput(bound.definition.rendered(Question("completed")))),
        None
      )
      .value
    awaitTerminal(bound.agent.runtime, completed)
    val completedId = BackgroundTools.taskId(completed)
    val collector   = store.claim(completed, ClaimRequest(RunId("collector"), None, 1.minute)).value
    try
      jsonOutcome(executeCancel(tools, completedId, toolContext(parent, "cancel-collecting")))(
        "status"
      ).str shouldBe "completed"
      collectedKey(bound, completed) shouldBe None
    finally store.release(completed, collector.token).value
    jsonOutcome(executeCancel(tools, completedId, toolContext(parent, "cancel-completed")))(
      "status"
    ).str shouldBe "completed"
    bound.agent.runtime.storedCheckpoint(completed, RunConfig()).value.value.outcome shouldBe Some(RunOutcome.Answered)
    collectedKey(bound, completed) shouldBe None
    childCalls.get shouldBe 1
  }

  it should "allow only one owner when independent runtimes ensure the same child concurrently" in {
    val entered    = new CountDownLatch(1)
    val release    = new CountDownLatch(1)
    val childCalls = new AtomicInteger(0)
    val client = RoutingClient { case Child("researcher", _) =>
      childCalls.incrementAndGet()
      entered.countDown()
      release.await(8, TimeUnit.SECONDS)
      Right(CompletionFixture.simple("""{"summary":"owned","sources":1}"""))
    }
    val parent        = ThreadId("concurrent-ensure")
    val probe         = ThreadId.child(parent, AgentId.unsafe("researcher"), IdempotencyKey("shared-child"))
    val arrivals      = new CountDownLatch(2)
    val claims        = new CountDownLatch(1)
    val armed         = new AtomicBoolean(false)
    val open          = storage()
    val firstStore    = new ClaimBarrier(open(), probe, arrivals, claims, armed)
    val secondStore   = new ClaimBarrier(open(), probe, arrivals, claims, armed)
    val firstRuntime  = runtime(firstStore)
    val secondRuntime = runtime(secondStore)
    val firstBound    = researchBound(client, firstRuntime)
    val secondBound   = researchBound(client, secondRuntime)
    val origin =
      RunOrigin(parent, IdempotencyKey("shared-child"), firstBound.id, firstRuntime.now(), 1, None, Some(rootId))
    val query        = AgentInput(firstBound.definition.rendered(Question("owned")))
    val firstDriver  = new InProcessBackgroundDriver
    val secondDriver = new InProcessBackgroundDriver
    firstDriver
      .register(
        firstBound,
        Question("owned"),
        origin,
        RunConfig(),
        ChildGrant(Some(20), None, Some(firstRuntime.now().plusSeconds(3600)), Some(4)),
        DelegationKeys.digest(query),
        None,
        drive = false
      )
      .value

    val begin   = new CountDownLatch(1)
    val results = new LinkedBlockingQueue[Result[Unit]]()
    def drive(driver: InProcessBackgroundDriver, bound: BoundAgent[Question, Findings]): Unit =
      Thread.ofVirtual().start { () =>
        begin.await(8, TimeUnit.SECONDS)
        results.put(driver.ensureRunning(bound, probe, RunConfig()))
      }: Unit
    armed.set(true)
    drive(firstDriver, firstBound)
    drive(secondDriver, secondBound)
    begin.countDown()
    val bothAtClaim = arrivals.await(8, TimeUnit.SECONDS)
    val early       = results.toArray.toVector.mkString(" | ")
    armed.set(false)
    claims.countDown()
    withClue(s"early ensure result: $early")(bothAtClaim shouldBe true)
    def result: Result[Unit] = Option(results.poll(8, TimeUnit.SECONDS)).getOrElse(fail("ensureRunning did not return"))
    result.value
    result.value
    val childEntered = entered.await(8, TimeUnit.SECONDS)
    release.countDown()
    childEntered shouldBe true
    awaitTerminal(firstRuntime, probe)
    childCalls.get shouldBe 1
  }

  it should "race two terminal checks at the child claim while only one collects usage" in {
    val childCalls = new AtomicInteger(0)
    val client = RoutingClient { case Child("researcher", _) =>
      childCalls.incrementAndGet()
      Right(CompletionFixture.simple("""{"summary":"claim-race","sources":1}"""))
    }
    val parent        = ThreadId("collection-claim-race")
    val probe         = ThreadId.child(parent, AgentId.unsafe("researcher"), IdempotencyKey("race-child"))
    val arrivals      = new CountDownLatch(2)
    val claims        = new CountDownLatch(1)
    val armed         = new AtomicBoolean(false)
    val open          = storage()
    val firstStore    = new ClaimBarrier(open(), probe, arrivals, claims, armed)
    val secondStore   = new ClaimBarrier(open(), probe, arrivals, claims, armed)
    val firstRuntime  = runtime(firstStore)
    val secondRuntime = runtime(secondStore)
    val firstBound    = researchBound(client, firstRuntime)
    val secondBound   = researchBound(client, secondRuntime)
    val config        = DelegationConfig().withBackground(BackgroundConfig())
    val firstTools    = directTools(firstBound, config, new InProcessBackgroundDriver)
    val secondTools   = directTools(secondBound, config, new InProcessBackgroundDriver)
    val origin =
      RunOrigin(parent, IdempotencyKey("race-child"), firstBound.id, firstRuntime.now(), 1, None, Some(rootId))
    val query = AgentInput(firstBound.definition.rendered(Question("race")))
    val child = new InProcessBackgroundDriver()
      .register(
        firstBound,
        Question("race"),
        origin,
        RunConfig(),
        ChildGrant(Some(20), None, Some(firstRuntime.now().plusSeconds(3600)), Some(4)),
        DelegationKeys.digest(query),
        None
      )
      .value
    child shouldBe probe
    val terminal = awaitTerminal(firstRuntime, probe)
    val taskId   = BackgroundTools.taskId(probe)

    val firstContext  = toolContext(parent, "collector-a")
    val secondContext = toolContext(parent, "collector-b")
    val begin         = new CountDownLatch(1)
    val results       = new LinkedBlockingQueue[ToolOutcome]()
    def check(tools: BackgroundTools, context: ToolContext): Unit =
      Thread.ofVirtual().start { () =>
        begin.await(8, TimeUnit.SECONDS)
        results.put(executeCheck(tools, taskId, context))
      }: Unit
    armed.set(true)
    check(firstTools, firstContext)
    check(secondTools, secondContext)
    begin.countDown()
    val bothAtClaim = arrivals.await(8, TimeUnit.SECONDS)
    val early       = results.toArray.toVector.mkString(" | ")
    armed.set(false)
    claims.countDown()
    withClue(s"early check result: $early")(bothAtClaim shouldBe true)
    def result: ToolOutcome = Option(results.poll(8, TimeUnit.SECONDS)).getOrElse(fail("check_task did not return"))
    jsonOutcome(result)("report")("summary").str shouldBe "claim-race"
    jsonOutcome(result)("report")("summary").str shouldBe "claim-race"

    val counts = Vector(firstContext.run.usage.summary.requestCount, secondContext.run.usage.summary.requestCount)
    counts.count(_ == 0L) shouldBe 1
    counts.count(_ == 1L) shouldBe 1
    Set("collector-a", "collector-b").contains(collectedKey(firstBound, probe).value.asString) shouldBe true
    firstBound.agent.runtime.storedCheckpoint(probe, RunConfig()).value.value.runId shouldBe terminal.runId
    childCalls.get shouldBe 1
  }

  it should "count background starts deterministically across a handoff in one turn" in {
    val leadSteps   = new AtomicInteger(0)
    val closerSteps = new AtomicInteger(0)
    val childCalls  = new AtomicInteger(0)
    lazy val client: RoutingClient = RoutingClient {
      case Lead(_) if leadSteps.getAndIncrement() == 0 =>
        Right(calling(call("c1", "start_task_researcher", ujson.Obj("topic" -> "first"))))
      case Lead(_) => Right(calling(call("h1", "handoff_to_closer", ujson.Obj("reason" -> "second"))))
      case messages
          if messages.headOption.exists(_.content.startsWith("CLOSER")) && closerSteps.getAndIncrement() == 0 =>
        Right(calling(call("c2", "start_task_researcher", ujson.Obj("topic" -> "second"))))
      case messages if messages.headOption.exists(_.content.startsWith("CLOSER")) =>
        Right(CompletionFixture.simple(toolResults(messages).last))
      case Child("researcher", _) =>
        childCalls.incrementAndGet()
        Right(CompletionFixture.simple("""{"summary":"first","sources":1}"""))
    }
    val closer = Agent.builder("closer", client).withSystemPrompt("CLOSER").withSubagents(researcher.withBackground())
    val agent = lead(client)
      .withRuntime(runtime(storage()()))
      .withDelegation(
        DelegationConfig(maxTasksPerTurn = 1).withBackground(BackgroundConfig().withMaxBackgroundTasks(2))
      )
      .withSubagents(researcher.withBackground())
      .withHandoffs(Handoff.to("closer", closer))
      .build()
      .value
    val parent = ThreadId("background-handoff-count")
    val result = agent.run(parent, "go").value

    result.activeAgent.value shouldBe "closer"
    result.answer.value should include("over maxTasksPerTurn = 1")
    agent.children(parent).value should have size 1
    awaitChild(agent, parent)
    childCalls.get shouldBe 1
  }
}
