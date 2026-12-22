package org.llm4s.deploy

import org.llm4s.agent.graph.tool.{ ToolArgumentValidator, ToolContent, ToolOutcome }
import org.llm4s.llmconnect.model.*
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.toolapi.{ Schema, ToolFunction }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/** The demo model and its `pause` tool (design 4.60). */
class ExampleAgentSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  private val options = CompletionOptions()

  "DemoModel" should "ask for the pause tool on a new turn, then echo the user's message after its result" in {
    val model = new DemoModel(1.second)
    val first = model.complete(Conversation(Seq(SystemMessage("s"), UserMessage("hello"))), options).toOption.get
    first.toolCalls.map(_.name) shouldBe List(ExampleAgent.PauseTool)
    first.content shouldBe ""

    val call   = first.toolCalls.head
    val answer = Conversation(Seq(UserMessage("hello"), first.message, ToolMessage("""{"paused":1000}""", call.id)))
    val second = model.complete(answer, options).toOption.get
    second.toolCalls shouldBe empty
    second.content shouldBe "Echo: hello"
  }

  it should "answer at once with no tool delay, and stream the same completion" in {
    val model  = new DemoModel(Duration.Zero)
    val chunks = new AtomicReference[Vector[StreamedChunk]](Vector.empty)
    val reply  = model.streamComplete(Conversation(Seq(UserMessage("hi"))), options)(c => chunks.updateAndGet(_ :+ c))
    reply.map(_.content) shouldBe Right("Echo: hi")
    model.complete(Conversation(Seq.empty), options).map(_.content) shouldBe Right("Echo: ")
    model.contextWindow should be > model.reserveCompletion
  }

  it should "call the front end's tool instead of pausing, with arguments its schema takes, then say its result" in {
    val schema = ujson.Obj(
      "type" -> "object",
      "properties" -> ujson.Obj(
        "current" -> ujson.Obj("type" -> "string"),
        "shade"   -> ujson.Obj("type" -> "string", "enum" -> ujson.Arr("dark", "light")),
        "count"   -> ujson.Obj("type" -> "integer", "minimum" -> 2),
        "on"      -> ujson.Obj("type" -> "boolean"),
        "tags"    -> ujson.Obj("type" -> "array"),
        "box" -> ujson.Obj(
          "type"       -> "object",
          "properties" -> ujson.Obj("w" -> ujson.Obj("type" -> "number")),
          "required"   -> ujson.Arr("w")
        ),
        "extra" -> ujson.Obj("type" -> "string")
      ),
      "required" -> ujson.Arr("current", "shade", "count", "on", "tags", "box")
    )
    def tool(name: String) =
      ToolFunction[ujson.Value](name, "d", Schema.raw(schema), _ => Right(ujson.Null))
    for (delay <- Seq(1.second, Duration.Zero)) {
      val model   = new DemoModel(delay)
      val offered = CompletionOptions(tools = Seq(tool(ExampleAgent.PauseTool), tool("pick_color"), tool("other")))
      val asked   = model.complete(Conversation(Seq(UserMessage("paint it"))), offered).toOption.get
      asked.toolCalls.map(_.name) shouldBe List("pick_color")
      val arguments = asked.toolCalls.head.arguments
      arguments shouldBe ujson.Obj(
        "current" -> "paint it",
        "shade"   -> "dark",
        "count"   -> 2,
        "on"      -> true,
        "tags"    -> ujson.Arr(),
        "box"     -> ujson.Obj("w" -> 1)
      )
      ToolArgumentValidator.default.validate(schema, arguments) shouldBe empty

      val history = Seq(UserMessage("paint it"), asked.message, ToolMessage("blue", asked.toolCalls.head.id))
      model.complete(Conversation(history), offered).map(_.content) shouldBe Right("Echo: paint it (pick_color: blue)")
    }
  }

  it should "put no more than 200 characters of the message in each argument" in {
    val names = (1 to 600).map(i => s"p$i")
    val schema = ujson.Obj(
      "type"       -> "object",
      "properties" -> ujson.Obj.from(names.map(_ -> ujson.Obj("type" -> "string"))),
      "required"   -> ujson.Arr.from(names)
    )
    val arguments = DemoModel.argumentsFor(schema, "x" * 100000).obj
    arguments should have size 600
    arguments.values.map(_.str.length).toSet shouldBe Set(200)
    // and never half of a character the cut falls in
    val emoji = DemoModel.argumentsFor(schema, "a" * 199 + "\uD83D\uDE00").obj.values.head.str
    emoji shouldBe "a" * 199
  }

  "the pause tool" should "wait its delay, and end early with an error when interrupted" in {
    val tool = ExampleAgent.pauseTool(10.millis)
    tool.execute(ExampleAgent.NoArgs(), null) match {
      case ToolOutcome.Success(result) => result.content shouldBe ToolContent.Json(ujson.Obj("paused" -> 10.0))
      case other                       => fail(s"unexpected $other")
    }

    val slow = ExampleAgent.pauseTool(1.minute)
    Thread.currentThread().interrupt()
    slow.execute(ExampleAgent.NoArgs(), null) shouldBe ToolOutcome.Error("the pause was interrupted")
    Thread.interrupted() shouldBe true
  }

  it should "report its calls in progress while they run" in {
    val seen = new java.util.concurrent.ConcurrentLinkedQueue[Double]()
    val metrics = new org.llm4s.metrics.MetricsCollector {
      override def observeRequest(
        provider: String,
        model: String,
        outcome: org.llm4s.metrics.Outcome,
        duration: FiniteDuration
      ): Unit = ()
      override def addTokens(provider: String, model: String, inputTokens: Long, outputTokens: Long): Unit = ()
      override def recordCost(provider: String, model: String, costUsd: Double): Unit                      = ()
      override def set(metric: org.llm4s.metrics.Metric.Gauge, labelValues: Seq[String], value: Double): Unit =
        if (metric == ExampleAgent.ActiveCalls) seen.add(value): Unit
    }
    ExampleAgent.pauseTool(1.millis, metrics).execute(ExampleAgent.NoArgs(), null) shouldBe a[ToolOutcome.Success]
    seen.toArray.toVector shouldBe Vector(1.0, 0.0)
  }

  "client" should "build the demo model, and load the default provider for the provider model" in {
    ExampleAgent.client(AgentServiceConfig.default).map(_.getClass) shouldBe Right(classOf[DemoModel])
    // whether a default provider is configured here or not, the answer is a Result, never a throw
    noException should be thrownBy ExampleAgent.client(AgentServiceConfig.default.copy(model = AgentModel.Provider))
  }
}
