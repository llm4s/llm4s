package org.llm4s.eval.agent

import org.llm4s.agent.{ Agent, AgentBuilder, AgentNode }
import org.llm4s.agent.guardrails.OutputGuardrail
import org.llm4s.agent.guardrails.builtin.LengthCheck
import org.llm4s.agent.graph.{ RunBudgets, RunConfig }
import org.llm4s.error.ValidationError
import org.llm4s.eval.{ CaseContext, Eval, EvalOptions, Meter, Target }
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolHandlerError, ToolRegistry }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * `AgentTarget` (docs/design/llm4s-eval.md, "Targets"): one `Agent.run` per case on a fresh thread, its result as an
 * `AgentOutcome`. Every model is a `ScriptedLLMClient`; the expected values come from the design and from
 * `AgentStatus`'s and `AgentResult`'s documented behaviour, not from running the target.
 */
class AgentTargetSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val adds = new AtomicInteger(0)

  private val add = ToolBuilder[ujson.Value](
    "add",
    "Adds two whole numbers",
    Schema
      .`object`[Map[String, Any]]("two numbers")
      .withRequiredField("a", Schema.integer("first"))
      .withRequiredField("b", Schema.integer("second"))
  ).withHandler { params =>
    adds.incrementAndGet()
    for {
      a <- params.getInt("a")
      b <- params.getInt("b")
    } yield ujson.Obj("sum" -> (a + b))
  }.build()
    .value

  private val lookup = ToolBuilder[ujson.Value]("lookup", "Looks a word up", Schema.`object`[Map[String, Any]]("none"))
    .withHandler(_ => Left(ToolHandlerError.failed("no such word")))
    .build()
    .value

  private def hasToolResult(c: Conversation): Boolean = c.messages.exists(_.role == MessageRole.Tool)

  private def addThenAnswer(answer: String = "5"): ScriptedLLMClient = ScriptedLLMClient.respondingTo {
    case c if hasToolResult(c) => Reply.text(answer).withUsage(TokenUsage(12, 1, 13))
    case _                     => Reply.toolCall("add", """{"a":2,"b":3}""").withUsage(TokenUsage(10, 2, 12))
  }

  private def builder(client: LLMClient): AgentBuilder =
    Agent.builder("calc", client).withTools(ToolRegistry.of(Seq(add, lookup)).value)

  private def agentOf(client: LLMClient)(f: AgentBuilder => AgentBuilder = identity): Agent =
    f(builder(client)).build().value

  private def context(meter: Meter): CaseContext = CaseContext(ExampleId("case"), meter = meter)

  private def outcome(target: Target[String, AgentOutcome], input: String, meter: Meter = new Meter): AgentOutcome =
    target.run(input, context(meter)).value.value

  /** Blocks every answer, so the turn's tool calls are removed from the thread. */
  private object NoAnswers extends OutputGuardrail {
    val name: String                            = "no-answers"
    def validate(value: String): Result[String] = Left(ValidationError("answer", "no answer may leave"))
  }

  /** A model that stops at its output limit: its answer is cut off. */
  private val cutOff: LLMClient = new LLMClient {
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(
        Completion(
          id = "cut",
          created = Instant.EPOCH,
          model = ModelName("cut-model"),
          message = AssistantMessage("The answer is a long"),
          usage = Some(TokenUsage(5, 4, 9)),
          finishReason = FinishReason.Length
        )
      )
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 8192
    def reserveCompletion: Int = 1024
  }

  private val questions = Dataset[String, String](
    id = DatasetId("sums"),
    name = "sums",
    description = "",
    examples =
      List(Example(ExampleId("a"), "What is 2 plus 3?", Some("5")), Example(ExampleId("b"), "And 2 + 3?", Some("5"))),
    createdAt = Instant.EPOCH
  )

  private val scorers = Seq(
    Trajectory.calledTools[String, String](Seq("add"), ToolOrder.InOrder),
    Trajectory.onAnswer(org.llm4s.eval.Scorers.exactMatch[String])
  )

  "AgentTarget" should "run the agent to its answer and record the answer, tool calls in order, steps and usage" in {
    val client = addThenAnswer()
    val meter  = new Meter
    val output = AgentTarget("calc", "1", agentOf(client)()).run("What is 2 plus 3?", context(meter)).value

    output.value shouldBe AgentOutcome(
      answer = Some("5"),
      status = OutcomeStatus.Completed,
      toolCalls = Vector(CalledTool("add", ujson.Obj("a" -> 2, "b" -> 3))),
      steps = 2,
      usage = output.value.usage
    )
    output.value.usage.requestCount shouldBe 2
    output.value.usage.inputTokens shouldBe 22
    output.value.usage.outputTokens shouldBe 3
    output.models shouldBe Set(ModelName(Reply.DefaultModel))
    // the case meter has the run's committed calls
    meter.calls shouldBe 2
    meter.usage.inputTokens shouldBe 22
  }

  it should "run each case on a fresh thread, so one case's messages are never another's" in {
    val client = addThenAnswer()
    val target = AgentTarget("calc", "1", agentOf(client)())

    outcome(target, "first").steps shouldBe 2
    outcome(target, "second").steps shouldBe 2

    // the second case's first model call saw its own query only
    client.calls(2).messages.collect { case u: UserMessage => u.content } shouldBe Seq("second")
  }

  it should "run a case again on a new thread when the same input comes twice" in {
    val client = addThenAnswer()
    val target = AgentTarget("calc", "1", agentOf(client)())
    outcome(target, "same").steps shouldBe 2
    outcome(target, "same").steps shouldBe 2
    client.callCount shouldBe 4
  }

  it should "return the run's Left as the case's error, and record no usage for it" in {
    val client = ScriptedLLMClient.always(Reply.failure(ValidationError("model", "the provider is down")))
    val meter  = new Meter
    val result = AgentTarget("calc", "1", agentOf(client)()).run("anything", context(meter))
    result.left.value.message should include("the provider is down")
    meter.usage.requestCount shouldBe 0
  }

  it should "return a block by an input guardrail as a Blocked outcome naming it, with no step and no model call" in {
    val client = addThenAnswer()
    val target = AgentTarget("calc", "1", agentOf(client)(_.withInputGuardrails(LengthCheck(1, 10))))

    outcome(target, "a query far longer than ten characters") shouldBe
      AgentOutcome(None, OutcomeStatus.Blocked("LengthCheck"))
    client.callCount shouldBe 0
  }

  it should "return an output block as Blocked with no tool call and no step, though a tool ran" in {
    val client = addThenAnswer()
    val before = adds.get()
    val target = AgentTarget("calc", "1", agentOf(client)(_.withOutputGuardrails(NoAnswers)))

    val o = outcome(target, "What is 2 plus 3?")
    o.status shouldBe OutcomeStatus.Blocked("no-answers")
    o.answer shouldBe None
    o.toolCalls shouldBe empty
    o.steps shouldBe 0
    adds.get() shouldBe before + 1 // the tool did run: the block removed its call from the messages
    // AgentStatus.Blocked: "Usage keeps the turn's model calls"
    o.usage.requestCount shouldBe 2
  }

  it should "return a run that spends its steps as StepLimitReached, with the steps and calls it made" in {
    val client = ScriptedLLMClient.always(Reply.toolCall("add", """{"a":1,"b":1}"""))
    val target = AgentTarget("calc", "1", agentOf(client)(_.withMaxSteps(2)))

    val o = outcome(target, "keep adding")
    o.status shouldBe OutcomeStatus.StepLimitReached
    o.answer shouldBe None
    o.steps shouldBe 2
    o.toolCalls.map(_.name) shouldBe Vector("add", "add")
  }

  it should "return a run that spends its token budget as TokenLimitReached" in {
    val client = addThenAnswer()
    val config = RunConfig().withBudgets(RunBudgets(maxTokens = Some(10L)))
    val target = AgentTarget("calc", "1", agentOf(client)(), config)

    val o = outcome(target, "What is 2 plus 3?")
    o.status shouldBe OutcomeStatus.TokenLimitReached
    o.answer shouldBe None
    o.steps shouldBe 1
    o.usage.inputTokens + o.usage.outputTokens shouldBe 12
    client.callCount shouldBe 1
  }

  it should "return a run held at a breakpoint as Suspended, listing the call that waits" in {
    val client = addThenAnswer()
    val target = AgentTarget("calc", "1", agentOf(client)(_.withInterruptBefore(AgentNode.Tool)))

    val o = outcome(target, "What is 2 plus 3?")
    o.status shouldBe OutcomeStatus.Suspended
    o.answer shouldBe None
    o.toolCalls.map(_.name) shouldBe Vector("add")
    o.steps shouldBe 1
  }

  it should "return a cut-off answer as Truncated, with no answer" in {
    val o = outcome(AgentTarget("calc", "1", agentOf(cutOff)()), "Tell me everything")
    o.status shouldBe OutcomeStatus.Truncated
    o.answer shouldBe None
    o.steps shouldBe 1
  }

  it should "record a tool that failed as called, since the model chose it, and let the run go on" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if hasToolResult(c) => Reply.text("I could not find it.")
      case _                     => Reply.toolCall("lookup")
    }
    val o = outcome(AgentTarget("calc", "1", agentOf(client)()), "What does zzyzx mean?")
    o.status shouldBe OutcomeStatus.Completed
    o.answer shouldBe Some("I could not find it.")
    o.toolCalls.map(_.name) shouldBe Vector("lookup")
  }

  it should "pin name, version, agent and budgets, see no prompt, and key the cache by version and input" in {
    val agent  = agentOf(addThenAnswer())()
    val target = AgentTarget("calc", "1", agent, RunConfig().withBudgets(RunBudgets(maxTokens = Some(500L))))
    target.fingerprint.name shouldBe "calc"
    target.fingerprint.version shouldBe "1"
    target.fingerprint.model shouldBe None
    target.fingerprint.options shouldBe ujson.Obj("agent" -> "calc", "maxSupersteps" -> 1000, "maxTokens" -> 500)
    AgentTarget("calc", "1", agent).fingerprint.options shouldBe ujson.Obj("agent" -> "calc", "maxSupersteps" -> 1000)
    target.promptHash("q") shouldBe None

    target.cacheKey("q") shouldBe target.cacheKey("q")
    target.cacheKey("q") should not be target.cacheKey("r")
    target.cacheKey("q") should not be AgentTarget("calc", "2", agent).cacheKey("q")
    target.cacheKey("q") should not be AgentTarget("calc", "1", agent).cacheKey("q") // another token budget
  }

  // ---- through Eval.run ----

  it should "not cache an agent's outputs by default, so a second run runs the agent again" in {
    val client  = addThenAnswer()
    val target  = AgentTarget("calc", "1", agentOf(client)())
    val options = EvalOptions().withOutputCache(Files.createTempDirectory("agent-cache"))

    Eval.run(questions, target, scorers, options).value.header.cacheHits shouldBe 0
    val second = Eval.run(questions, target, scorers, options).value
    second.header.cacheHits shouldBe 0
    client.callCount shouldBe 8
  }

  it should "replay cached outcomes with cacheOpaqueTargets, scored as the run scored them" in {
    val client  = addThenAnswer()
    val target  = AgentTarget("calc", "1", agentOf(client)())
    val options = EvalOptions().withOutputCache(Files.createTempDirectory("agent-cache")).withCacheOpaqueTargets(true)

    val first  = Eval.run(questions, target, scorers, options).value
    val second = Eval.run(questions, target, scorers, options).value
    client.callCount shouldBe 4
    second.header.cacheHits shouldBe 2
    second.cases.map(_.outputs) shouldBe first.cases.map(_.outputs)
    second.cases.map(_.scores) shouldBe first.cases.map(_.scores)
    second.metrics.map(m => (m.name, m.passRate)) shouldBe Vector(
      ("called_tools.in_order.add", Some(1.0)),
      ("exact_match", Some(1.0))
    )
  }

  it should "record a failed agent run as the case's error and the case as missing" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if c.messages.exists(_.content.contains("2 + 3")) => Reply.failure(ValidationError("model", "down"))
      case c if hasToolResult(c)                               => Reply.text("5")
      case _                                                   => Reply.toolCall("add", """{"a":2,"b":3}""")
    }
    val run = Eval.run(questions, AgentTarget("calc", "1", agentOf(client)()), scorers).value
    val b   = run.cases.find(_.exampleId == ExampleId("b")).get
    b.outputs shouldBe empty
    b.error.get should include("down")
    run.metrics.foreach(_.missing shouldBe 1)
  }
}
