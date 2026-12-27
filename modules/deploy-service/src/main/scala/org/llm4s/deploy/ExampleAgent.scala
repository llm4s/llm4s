package org.llm4s.deploy

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.agent.{ Agent, AgentId }
import org.llm4s.agent.graph.GraphRuntime
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ AgentTool, AgentToolSpec, ToolContent, ToolOutcome, ToolSet }
import org.llm4s.config.Llm4sConfig
import org.llm4s.error.CancelledError
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.llmconnect.model.*
import org.llm4s.metrics.{ Metric, MetricsCollector }
import org.llm4s.model.ModelRegistryService
import org.llm4s.toolapi.Schema
import org.llm4s.types.Result
import upickle.default.ReadWriter

import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * A model that needs no provider, network or key, so the example service runs anywhere, CI included (design 4.60).
 * Each turn is two calls: the first asks for the `pause` tool ([[ExampleAgent.pauseTool]]), the second - after the
 * tool's result - answers `Echo: <the user's last message>`. With a zero `toolDelay` it answers at once. Streamed, the
 * answer comes word by word, so a client of the AG-UI route sees text arrive.
 *
 * A turn that is offered a front end's own tool (RFC 0017; the AG-UI route) asks for the first of those instead, with
 * the least its schema takes as arguments ([[DemoModel.argumentsFor]]), and says its result in the answer:
 * `Echo: <the message> (<tool>: <result>)`.
 *
 * It keeps no state, so any number of runs may share it, and a run recovered on another machine calls it again
 * with the same history and gets the same answer.
 */
final class DemoModel(toolDelay: FiniteDuration) extends LLMClient:

  override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
    val lastUser = conversation.messages.reverseIterator.collectFirst { case u: UserMessage => u.content }
    val echo     = lastUser.getOrElse("")
    def ask(tool: String, arguments: ujson.Value) =
      val call = ToolCall(ToolCallId(s"$tool-${conversation.messages.size}"), tool, arguments)
      completion(AssistantMessage(text = None, toolCalls = Seq(call)))
    val reply = conversation.messages.lastOption match
      case Some(result: ToolMessage) => completion(AssistantMessage(s"Echo: $echo${said(conversation, result)}"))
      case _ =>
        options.tools.find(_.name != ExampleAgent.PauseTool) match
          case Some(tool) => ask(tool.name, DemoModel.argumentsFor(tool.schema.toJsonSchema(false), echo))
          case None if toolDelay > Duration.Zero => ask(ExampleAgent.PauseTool, ujson.Obj())
          case None                              => completion(AssistantMessage(s"Echo: $echo"))
    Right(reply)

  /** What the front end's tool returned, for the answer; nothing for the `pause` tool. */
  private def said(conversation: Conversation, result: ToolMessage): String =
    conversation.messages.reverseIterator
      .collect { case a: AssistantMessage => a.toolCalls }
      .flatten
      .find(_.id == result.toolCallId)
      .filter(_.name != ExampleAgent.PauseTool)
      .fold("")(call => s" (${call.name}: ${result.content})")

  override def streamComplete(conversation: Conversation, options: CompletionOptions)(
    onChunk: StreamedChunk => Unit
  ): Result[Completion] =
    complete(conversation, options).map { completion =>
      completion.message.text.filter(_.nonEmpty).foreach { text =>
        // word by word, each piece with the space before it, so the pieces join back to the text
        "(?=\\s)".r.split(text).foreach(piece => onChunk(StreamedChunk(completion.id, Some(piece))))
      }
      completion.message.toolCalls.foreach(call =>
        onChunk(StreamedChunk(completion.id, None, toolCallDelta = Some(call)))
      )
      completion
    }

  override def contextWindow: Int     = 128000
  override def reserveCompletion: Int = 4096

  private def completion(message: AssistantMessage): Completion =
    Completion(
      id = s"demo-${java.util.UUID.randomUUID()}",
      created = Instant.now(),
      model = ModelName("demo"),
      message = message,
      usage = Some(TokenUsage(promptTokens = 0, completionTokens = 0, totalTokens = 0)),
      finishReason = if (message.toolCalls.nonEmpty) FinishReason.ToolCalls else FinishReason.Stop
    )

object DemoModel:

  /** The most characters of the user's text one argument takes. */
  private[deploy] val MaxArgument: Int = 200

  /**
   * The least `schema` takes: a value for each required property the schema describes, `text` where any string will do.
   * Enough for a demo's tool; a schema that asks more of a value (a pattern, a length, a union, a bound but `minimum`)
   * refuses the call, and the model is told so. `text` is the user's, of any length, and a schema may ask for it
   * hundreds of times, so it is cut to [[MaxArgument]] characters, and the cut never splits a surrogate pair.
   */
  private[deploy] def argumentsFor(schema: ujson.Value, text: String): ujson.Value =
    // never half a surrogate pair
    val cut   = text.take(MaxArgument)
    val value = if cut.lastOption.exists(_.isHighSurrogate) then cut.init else cut
    def valueOf(schema: ujson.Value): ujson.Value =
      val fields = schema.objOpt
      fields.flatMap(_.get("enum")).flatMap(_.arrOpt).flatMap(_.headOption).getOrElse {
        fields.flatMap(_.get("type")).flatMap(_.strOpt) match
          case Some("string")             => ujson.Str(value)
          case Some("number" | "integer") => fields.flatMap(_.get("minimum")).getOrElse(ujson.Num(1))
          case Some("boolean")            => ujson.True
          case Some("array")              => ujson.Arr()
          case Some("object") =>
            val properties = fields.flatMap(_.get("properties")).flatMap(_.objOpt)
            val required   = fields.flatMap(_.get("required")).flatMap(_.arrOpt).fold(Vector.empty)(_.toVector)
            ujson.Obj.from(for
              name <- required.flatMap(_.strOpt)
              sub  <- properties.flatMap(_.get(name))
            yield name -> valueOf(sub))
          case _ => ujson.Null
      }
    valueOf(schema)

/** The example service's agent: one id, the configured model, and the demo model's `pause` tool. */
object ExampleAgent:

  /** The demo model's tool: it waits `toolDelay`, or until its run is cancelled. */
  val PauseTool: String = "pause"

  final case class NoArgs() derives ReadWriter

  /**
   * How many `pause` calls this process is executing now, as `llm4s_demo_tool_calls_active` on `/metrics`: set when a
   * call starts and when it ends, so a client - the exit test (design 4.61) - can tell a tool call has actually started
   * on this instance, which the store records only once it has finished.
   */
  val ActiveCalls: Metric.Gauge =
    Metric.gauge("llm4s.demo.tool.calls.active", "Demo pause tool calls executing in this process now")

  /**
   * A tool that sleeps `delay`; an interrupt - the run's cancellation - ends it early with an error result. Each call
   * moves [[ActiveCalls]] on `metrics` up while it runs.
   */
  def pauseTool(delay: FiniteDuration, metrics: MetricsCollector = MetricsCollector.noop): AgentTool[NoArgs] =
    val active               = new AtomicInteger(0)
    def report(n: Int): Unit = metrics.set(ActiveCalls, Nil, n.toDouble)
    AgentTool(
      AgentToolSpec[NoArgs](PauseTool, "Waits a moment, standing in for real work", Schema.`object`[NoArgs]("pause"))
    ) { (_, _) =>
      report(active.incrementAndGet())
      val slept = CancelledError.catchInterrupt(TimeUnit.NANOSECONDS.sleep(delay.toNanos))
      report(active.decrementAndGet())
      slept match
        case Right(_) => ToolOutcome.success(ToolContent.Json(ujson.Obj("paused" -> delay.toMillis.toDouble)))
        case Left(_) =>
          Thread.currentThread().interrupt()
          ToolOutcome.Error("the pause was interrupted")
    }

  /** The model `config` names: the demo model, or a client for the default provider section. */
  def client(config: AgentServiceConfig): Result[LLMClient] =
    config.model match
      case AgentModel.Demo => Right(new DemoModel(config.toolDelay))
      case AgentModel.Provider =>
        for
          provider <- Llm4sConfig.defaultProvider()
          registry <- Llm4sConfig.modelRegistryService()
          client <- {
            given ModelRegistryService = registry
            LLMConnect.getClient(provider)
          }
        yield client

  /** Why a call of `tool` waits, when [[AgentServiceConfig.approval]] is set: the approval interrupt's message. */
  def approvalReason(tool: String): String = s"The $tool tool waits for your approval"

  /** [[approvalReason]] of the `pause` tool. */
  val ApprovalReason: String = approvalReason(PauseTool)

  /**
   * The agent `id` over `runtime`, calling `client`, with the `pause` tool when the model is the demo one, reporting
   * its calls in progress on `metrics`. With `config.approval`, each tool call waits for a person's approval, a front
   * end's own included.
   *
   * It can offer its model the tools a front end declares (`withClientToolSupport`), which only the AG-UI route gives a
   * run. That is part of the graph's version, so the worker's agent has it too.
   *
   * With `streaming` its model calls stream (`withStreaming`), which only an in-process listener sees: the AG-UI
   * route's text events. The worker's agent does not stream, so queued runs call the model as before; streaming is
   * not part of the graph's version, so a thread either agent started, the other continues.
   */
  def build(
    id: AgentId,
    client: LLMClient,
    runtime: GraphRuntime,
    config: AgentServiceConfig,
    metrics: MetricsCollector = MetricsCollector.noop,
    streaming: Boolean = false
  ): Result[Agent] =
    toolsOf(config, metrics).flatMap(built(id, client, runtime, config, _, streaming))

  /**
   * The worker's agent and the AG-UI route's, which streams ([[build]]), sharing one `pause` tool, so
   * [[ActiveCalls]] counts the calls of both. The worker's streams too with `relayed`: a relay has nothing to bring of a
   * run whose model calls do not.
   */
  def queuedAndStreaming(
    id: AgentId,
    client: LLMClient,
    runtime: GraphRuntime,
    config: AgentServiceConfig,
    metrics: MetricsCollector = MetricsCollector.noop,
    relayed: Boolean = false
  ): Result[(Agent, Agent)] =
    for
      tools     <- toolsOf(config, metrics)
      queued    <- built(id, client, runtime, config, tools, streaming = relayed)
      streaming <- built(id, client, runtime, config, tools, streaming = true)
    yield (queued, streaming)

  private def toolsOf(config: AgentServiceConfig, metrics: MetricsCollector): Result[ToolSet] =
    config.model match
      case AgentModel.Demo     => ToolSet.of(pauseTool(config.toolDelay, metrics))
      case AgentModel.Provider => Right(ToolSet.empty)

  private def built(
    id: AgentId,
    client: LLMClient,
    runtime: GraphRuntime,
    config: AgentServiceConfig,
    tools: ToolSet,
    streaming: Boolean
  ): Result[Agent] =
    val base = Agent
      .builder(id.value, client)
      .withRuntime(runtime)
      .withSystemPrompt("You are the llm4s example agent service's assistant.")
      .withClientToolSupport()
    val builder = if streaming then base.withStreaming() else base
    val approving =
      if config.approval then builder.withMiddleware(new ApprovalMiddleware(r => Some(approvalReason(r.call.name))))
      else builder
    approving.withToolSet(tools).build()
