package org.llm4s.agent.service

import org.llm4s.agent.{ Agent, AgentId, AgentResult, AgentStatus, CompletionFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.graph.{ GraphError, GraphRuntime, InMemoryCheckpointer, NodeId, RunConfig, ThreadId }
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.llmconnect.model.SystemMessage
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger

/**
 * Versioned assistants (#2448): versions added, staged, activated and rolled back without a deploy; a configuration
 * its template refuses never stored; each version's agent built once; and the version a thread runs on - the active
 * one for a new thread or one at rest, the version whose graph can take it on for a thread in flight.
 */
class AssistantsSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues {

  private val support = AgentId.unsafe("support")
  private val holdAtModel =
    RunConfig().withInterruptBefore(Set(NodeId("support/model")))

  private val echo = SpecTools.tool("echo")((t, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(t.text))))
  private val memo = SpecTools.tool("memo")((t, _) => ToolOutcome.success(ToolContent.Json(ujson.Str(t.text))))

  /** A deployment: one runtime, one client per model name, the `support` template over them, and its assistants. */
  final private class Fixture(answers: Int = 8) {
    val runtime = new GraphRuntime(new InMemoryCheckpointer)
    val clients: Map[String, ScriptedLLMClient] =
      Map(
        "small" -> ScriptedLLMClient.of((1 to answers).map(i => CompletionFixture.simple(s"small $i"))*),
        "large" -> ScriptedLLMClient.of((1 to answers).map(i => CompletionFixture.simple(s"large $i"))*)
      )
    val builds = new AtomicInteger(0)

    val template: AssistantTemplate = AssistantTemplate(support) { config =>
      builds.incrementAndGet()
      val catalog = Map("echo" -> echo, "memo" -> memo)
      for {
        client <- clients
          .get(config.model.getOrElse("small"))
          .toRight(ValidationError("model", s"unknown model ${config.model}"))
        tools <- config.tools
          .getOrElse(Vector("echo"))
          .foldLeft[Result[Vector[org.llm4s.agent.graph.tool.AgentTool[?]]]](
            Right(Vector.empty)
          ) { (acc, name) =>
            acc.flatMap(ts => catalog.get(name).toRight(ValidationError("tools", s"unknown tool $name")).map(ts :+ _))
          }
        agent <- Agent
          .builder("support", client)
          .withRuntime(runtime)
          .withSystemPrompt(config.systemPrompt.getOrElse("You help."))
          .withToolSet(SpecTools.set(tools*))
          .build()
      } yield agent
    }

    val store      = new InMemoryAssistantStore
    val assistants = Assistants(store, Seq(template)).value
    val id         = AssistantId.of("support-en").value

    def systemPrompt(model: String, call: Int): Option[String] =
      clients(model).sent(call).collectFirst { case SystemMessage(text) => text }
  }

  /**
   * `inner`, with what a test needs to get between `Assistants` and its store: `failVersion` fails the read of a
   * version, `failVersions` the read of them all, and `afterAdd` runs once a create or an add has been stored, before
   * the call returns - where another caller's `agent(id, version)` can land.
   */
  final private class WrappedStore(inner: AssistantStore) extends AssistantStore {
    @volatile var failVersion: Int => Option[LLMError] = _ => None
    @volatile var failVersions: Option[LLMError]       = None
    @volatile var afterAdd: Assistant => Unit          = _ => ()

    def create(id: AssistantId, agentId: AgentId, config: AssistantConfig): Result[Assistant] =
      inner.create(id, agentId, config).map { a =>
        afterAdd(a); a
      }
    def addVersion(id: AssistantId, config: AssistantConfig, activate: Boolean): Result[Assistant] =
      inner.addVersion(id, config, activate).map { a =>
        afterAdd(a); a
      }
    def activate(id: AssistantId, version: Int): Result[Assistant] = inner.activate(id, version)
    def assistant(id: AssistantId): Result[Option[Assistant]]      = inner.assistant(id)
    def version(id: AssistantId, version: Int): Result[Option[AssistantVersion]] =
      failVersion(version).toLeft(()).flatMap(_ => inner.version(id, version))
    def versions(id: AssistantId): Result[Vector[AssistantVersion]] =
      failVersions.toLeft(()).flatMap(_ => inner.versions(id))
    def assistants(): Result[Vector[Assistant]] = inner.assistants()
  }

  private def suspended(result: AgentResult) = result.status match {
    case AgentStatus.Suspended(s) => s.breakpoints.head._1
    case other                    => fail(s"expected Suspended, got $other")
  }

  "An assistant" should "start at version 1, active, and make each update a new active version" in {
    val f       = new Fixture
    val created = f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    (created.activeVersion, created.latestVersion, created.agentId) shouldBe ((1, 1, support))
    val updated = f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two")).value
    (updated.activeVersion, updated.latestVersion) shouldBe ((2, 2))
    f.assistants.versions(f.id).value.map(v => v.version -> v.config.systemPrompt) shouldBe
      Vector(1 -> Some("one"), 2 -> Some("two"))
    f.assistants.assistants().value.map(_.id) shouldBe Vector(f.id)
  }

  it should "stage a version without activating it, and activate any version, older or newer" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    val staged = f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two"), activate = false).value
    (staged.activeVersion, staged.latestVersion) shouldBe ((1, 2))
    f.assistants.activate(f.id, 2).value.activeVersion shouldBe 2
    f.assistants.activate(f.id, 1).value.activeVersion shouldBe 1
    f.assistants.activate(f.id, 3).left.value shouldBe AssistantStoreError.NoSuchVersion(f.id, 3, 2)
    f.assistants.activate(f.id, 0).left.value shouldBe AssistantStoreError.NoSuchVersion(f.id, 0, 2)
  }

  it should "refuse a second create of its id, and calls for an id that has none" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig.empty).value
    f.assistants.create(f.id, support, AssistantConfig.empty).left.value shouldBe AssistantStoreError.Exists(f.id)
    val missing = AssistantId.of("missing").value
    f.assistants.update(missing, AssistantConfig.empty).left.value shouldBe AssistantStoreError.NotFound(missing)
    f.assistants.activate(missing, 1).left.value shouldBe AssistantStoreError.NotFound(missing)
    f.assistants.agent(missing).left.value shouldBe AssistantStoreError.NotFound(missing)
    f.assistants.versions(missing).left.value shouldBe AssistantStoreError.NotFound(missing)
  }

  it should "never store a configuration its template refuses" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withModel("unheard-of")).left.value shouldBe a[ValidationError]
    f.assistants.assistants().value shouldBe empty
    f.assistants.create(f.id, support, AssistantConfig.empty).value
    f.assistants.update(f.id, AssistantConfig().withTools(Vector("missing"))).left.value shouldBe a[ValidationError]
    f.assistants.versions(f.id).value.map(_.version) shouldBe Vector(1)
    f.assistants.assistant(f.id).value.activeVersion shouldBe 1
  }

  it should "refuse a graph no template builds" in {
    val f = new Fixture
    f.assistants.create(f.id, AgentId.unsafe("other"), AssistantConfig.empty).left.value.message should include(
      "no template for agent 'other'"
    )
  }

  "Each version's agent" should "be built once and kept" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig.empty).value
    val afterCreate = f.builds.get()
    val first       = f.assistants.agent(f.id).value
    (f.assistants.agent(f.id).value should be).theSameInstanceAs(first)
    (f.assistants.agent(f.id, 1).value should be).theSameInstanceAs(first)
    f.builds.get() shouldBe afterCreate
  }

  it should "stay the one already handed out when create or update finishes after it" in {
    val f          = new Fixture
    val store      = new WrappedStore(f.store)
    val assistants = Assistants(store, Seq(f.template)).value
    // another caller asks for the version between its being stored and create/update keeping the agent it built
    var handedOut = Vector.empty[Agent]
    store.afterAdd = a => handedOut = handedOut :+ assistants.agent(f.id, a.latestVersion).value

    assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    assistants.update(f.id, AssistantConfig().withSystemPrompt("two")).value
    handedOut should have size 2
    (assistants.agent(f.id, 1).value should be).theSameInstanceAs(handedOut(0))
    (assistants.agent(f.id, 2).value should be).theSameInstanceAs(handedOut(1))
  }

  it should "be built from its store when this instance did not add it" in {
    val f       = new Fixture
    val sibling = Assistants(f.store, Seq(f.template)).value
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("from the other instance")).value
    val agent = sibling.agent(f.id).value
    agent.run(ThreadId("t-sibling"), "hi").value.answer shouldBe Some("small 1")
    f.systemPrompt("small", 0) shouldBe Some("from the other instance")
  }

  "A template" should "be refused when it builds another agent id" in {
    val store      = new InMemoryAssistantStore
    val wrong      = AssistantTemplate(support)(_ => Agent.builder("someone-else", ScriptedLLMClient.of()).build())
    val assistants = Assistants(store, Seq(wrong)).value
    assistants
      .create(AssistantId.of("a").value, support, AssistantConfig.empty)
      .left
      .value
      .message should include("built agent 'someone-else'")
  }

  it should "be refused when its versions would run on different runtimes" in {
    val store      = new InMemoryAssistantStore
    val loose      = AssistantTemplate(support)(_ => Agent.builder("support", ScriptedLLMClient.of()).build())
    val assistants = Assistants(store, Seq(loose)).value
    val id         = AssistantId.of("a").value
    assistants.create(id, support, AssistantConfig.empty).value
    assistants.update(id, AssistantConfig().withSystemPrompt("two")).left.value.message should include(
      "different runtimes"
    )
  }

  "Assistants" should "need a template, and one per agent id" in {
    val f = new Fixture
    Assistants(f.store, Nil).left.value shouldBe a[ValidationError]
    Assistants(f.store, Seq(f.template, f.template)).left.value.message should include("support")
  }

  "A new thread, and one at rest" should "run on the active version, moving at its next turn" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    val thread = ThreadId("t-rest")
    f.assistants.agentFor(f.id, thread).value.run(thread, "first").value.answer shouldBe Some("small 1")
    f.systemPrompt("small", 0) shouldBe Some("one")

    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two").withModel("large")).value
    f.assistants.agentFor(f.id, thread).value.run(thread, "second").value.answer shouldBe Some("large 1")
    f.systemPrompt("large", 0) shouldBe Some("two")

    f.assistants.activate(f.id, 1).value // a rollback, no deploy
    f.assistants.agentFor(f.id, thread).value.run(thread, "third").value.answer shouldBe Some("small 2")
    f.systemPrompt("small", 1) shouldBe Some("one")
  }

  "A suspended thread" should "be resumed by its own graph version when the active version changed the prompt" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    val thread = ThreadId("t-held")
    val parked = f.assistants.agent(f.id).value.run(thread, "hold", holdAtModel).value
    val held   = suspended(parked)

    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two")).value
    // the active version's graph cannot take a thread in flight at another graph version
    f.assistants.agent(f.id).value.resume(thread, Map(parked.proceed(held))).left.value shouldBe
      a[GraphError.RestoreRejected]

    val chosen = f.assistants.agentFor(f.id, thread).value
    (chosen should be).theSameInstanceAs(f.assistants.agent(f.id, 1).value)
    chosen.resume(thread, Map(parked.proceed(held))).value.answer shouldBe Some("small 1")
    f.systemPrompt("small", 0) shouldBe Some("one")

    // at rest again, its next turn moves to the active version
    (f.assistants.agentFor(f.id, thread).value should be).theSameInstanceAs(f.assistants.agent(f.id, 2).value)
  }

  it should "be resumed by the active version when that changed only the model" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    val thread = ThreadId("t-model")
    val parked = f.assistants.agent(f.id).value.run(thread, "hold", holdAtModel).value
    val held   = suspended(parked)

    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("one").withModel("large")).value
    val chosen = f.assistants.agentFor(f.id, thread).value
    (chosen should be).theSameInstanceAs(f.assistants.agent(f.id, 2).value)
    chosen.resume(thread, Map(parked.proceed(held))).value.answer shouldBe Some("large 1")
    f.clients("small").callCount shouldBe 0
  }

  it should "never be resumed by a staged version, whatever its graph" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    val thread = ThreadId("t-staged")
    val parked = f.assistants.agent(f.id).value.run(thread, "hold", holdAtModel).value
    val held   = suspended(parked)

    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two")).value
    // version 3 has version 1's graph (its prompt and tools) and a model no thread has run on, and is only staged
    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("one").withModel("large"), activate = false).value
    f.assistants.versions(f.id).value.map(_.hasBeenActive) shouldBe Vector(true, true, false)

    val chosen = f.assistants.agentFor(f.id, thread).value
    (chosen should be).theSameInstanceAs(f.assistants.agent(f.id, 1).value)
    chosen.resume(thread, Map(parked.proceed(held))).value.answer shouldBe Some("small 1")
    f.clients("large").callCount shouldBe 0
  }

  it should "be resumed by a version that was activated and then rolled back, the newest whose graph can take it" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    val thread = ThreadId("t-rolled-back")
    val parked = f.assistants.agent(f.id).value.run(thread, "hold", holdAtModel).value
    val held   = suspended(parked)

    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two")).value
    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("one").withModel("large"), activate = false).value
    (f.assistants.agentFor(f.id, thread).value should be).theSameInstanceAs(f.assistants.agent(f.id, 1).value)

    // once activated the staged version has been active, and stays eligible after a rollback: the accepted limit
    f.assistants.activate(f.id, 3).value
    f.assistants.activate(f.id, 2).value
    val chosen = f.assistants.agentFor(f.id, thread).value
    (chosen should be).theSameInstanceAs(f.assistants.agent(f.id, 3).value)
    chosen.resume(thread, Map(parked.proceed(held))).value.answer shouldBe Some("large 1")
    f.clients("small").callCount shouldBe 0
  }

  it should "get the store's failure, not a refusal, when a version it might fall back to cannot be read" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one")).value
    val thread = ThreadId("t-store-down")
    val parked = f.assistants.agent(f.id).value.run(thread, "hold", holdAtModel).value
    val held   = suspended(parked)
    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two")).value

    // another instance over the same store: it has built no version, so it reads each from the store
    val store   = new WrappedStore(f.store)
    val sibling = Assistants(store, Seq(f.template)).value
    val down    = ValidationError("store", "unreachable")

    store.failVersion = v => Option.when(v == 1)(down)
    sibling.agentFor(f.id, thread).left.value shouldBe down
    store.failVersion = _ => None
    store.failVersions = Some(down)
    sibling.agentFor(f.id, thread).left.value shouldBe down

    store.failVersions = None
    sibling.agentFor(f.id, thread).value.resume(thread, Map(parked.proceed(held))).value.answer shouldBe
      Some("small 1")
  }

  it should "get the template's failure, not a refusal, when a version it might fall back to no longer builds" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig().withSystemPrompt("one").withSetting("legacy", "on")).value
    val thread = ThreadId("t-unbuildable")
    f.assistants.agent(f.id).value.run(thread, "hold", holdAtModel).value
    f.assistants.update(f.id, AssistantConfig().withSystemPrompt("two")).value

    // a later deploy, whose template no longer takes version 1's configuration
    val strict = AssistantTemplate(support) { config =>
      if (config.settings.contains("legacy")) Left(ValidationError("settings", "legacy is gone"))
      else f.template.agent(config)
    }
    val redeployed = Assistants(f.store, Seq(strict)).value
    redeployed.agentFor(f.id, thread).left.value shouldBe ValidationError("settings", "legacy is gone")
  }

  "Another graph's thread" should "be refused with the active version's refusal" in {
    val f = new Fixture
    f.assistants.create(f.id, support, AssistantConfig.empty).value
    val other  = Agent.builder("other", ScriptedLLMClient.of(CompletionFixture.simple("x"))).withRuntime(f.runtime)
    val thread = ThreadId("t-other")
    other.build().value.run(thread, "hi").value
    f.assistants.agentFor(f.id, thread).left.value shouldBe a[GraphError.RestoreRejected]
  }

  "An AssistantId" should "be 1 to 64 characters of A-Z a-z 0-9 _ . -" in {
    AssistantId.of("support-en_v.2").value.value shouldBe "support-en_v.2"
    AssistantId.of("").left.value shouldBe a[ValidationError]
    AssistantId.of("a" * 65).left.value shouldBe a[ValidationError]
    AssistantId.of("has space").left.value shouldBe a[ValidationError]
  }

  "An AssistantConfig" should "set each field by its setter" in {
    val config = AssistantConfig.empty
      .withSystemPrompt("p")
      .withModel("m")
      .withTools(Vector("echo"))
      .withSetting("temperature", "0.2")
    config shouldBe AssistantConfig(Some("p"), Some("m"), Some(Vector("echo")), Map("temperature" -> "0.2"))
    config.withSystemPrompt(None).withModel(None).withTools(None).withSettings(Map.empty) shouldBe AssistantConfig.empty
  }
}
