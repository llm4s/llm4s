package org.llm4s.javaapi

import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.agent.{ AgentResult, AgentStatus }
import org.llm4s.agent.delegation.{ ChildInterrupt, DelegatedRequest }
import org.llm4s.agent.graph.{ BreakpointPhase => GraphPhase, InterruptId }
import org.llm4s.agent.graph.toolloop.{
  ApprovalRequest,
  BreakpointRequest,
  MiddlewareQuestionRequest,
  ToolQuestionRequest
}
import org.llm4s.config.Llm4sConfig
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.{ EmbeddingClient, LLMConnect, LlmClientOptions }
import org.llm4s.llmconnect.config.{ EmbeddingProviderConfig, ModelDimensionRegistry, ProviderConfig }
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  Completion,
  Message,
  ModelUsage,
  ServiceTier,
  SystemMessage,
  ThinkingBlock,
  TokenUsage,
  ToolCall,
  ToolCallId,
  ToolMessage,
  UsageSummary,
  UserMessage
}
import org.llm4s.metrics.MetricsCollector
import org.llm4s.reliability.{ CircuitBreakerConfig, ReliabilityConfig, ReliableClient, RetryPolicy }
import org.llm4s.types.Result

import java.util.{ Optional, OptionalInt }
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/**
 * Not part of the API: what the facade's classes share - building a client, reading core's Scala
 * values into the facade's Java value types, and wrapping a `Result` in an [[LlmResult]].
 *
 * These lived on the facade types' own companions as `private[javaapi]` factories, which Scala 3 emits as `public
 * static` methods of the types themselves (#1666). Here they are out of a Java caller's way: every method takes a
 * Scala or core type, and no facade signature names this object.
 */
private[llm4s] object FacadeInternals {

  /** `result` as Java callers read it. */
  def result[A](result: Result[A]): LlmResult[A] = new LlmResult(FacadeToken.INSTANCE, result)

  /**
   * What `Llm4s`'s embedding factories do: the client for the provider and config `loaded` selected - or why there is
   * none. Its dimensions are the ones the provider module declares for the model, and empty for a model it does not
   * list: the embed call itself needs none, and a reply's vectors say how long they are (#1781).
   */
  def embeddingClient(loaded: Result[EmbeddingProviderConfig]): Result[JEmbeddingClient] =
    for {
      config   <- loaded
      registry <- Llm4sConfig.modelRegistryService()
      client   <- EmbeddingClient.from(config)(using registry)
    } yield new JEmbeddingClient(
      FacadeToken.INSTANCE,
      client,
      config.model.asString,
      declaredDimensions(config.providerId.asString, config.model.asString)
    )

  /**
   * The dimensions `provider`'s module declares for `model`. The provider is the one the config loaded, so the only
   * refusal left is an unlisted model, which is not a failure here.
   */
  private def declaredDimensions(provider: String, model: String): OptionalInt =
    ModelDimensionRegistry
      .dimension(ProviderId(provider), ModelName(model))
      .fold(_ => OptionalInt.empty(), OptionalInt.of)

  /**
   * What both public `Llm4s.createClient` overloads do: the client for `config`, reporting every call to `metrics` (a
   * null `metrics` records nothing; a null `config` is a failed result). With `reliability`, which a client builder or
   * the Spring Boot starter gives (#4502), the client is wrapped in a [[org.llm4s.reliability.ReliableClient
   * ReliableClient]] that reports its retries to `metrics` too.
   */
  def createClient(
    config: ProviderConfig,
    metrics: MetricsCollector,
    reliability: Option[ReliabilityConfig] = None
  ): LlmResult[JLlmClient] =
    if (config == null) LlmResult.failure(ValidationError.required("config"))
    else {
      val collector = Option(metrics).getOrElse(MetricsCollector.noop)
      result(
        for {
          registry <- Llm4sConfig.modelRegistryService()
          client   <- LLMConnect.getClient(config, LlmClientOptions(metrics = collector))(using registry)
        } yield Llm4s.wrapClient(
          reliability.fold(client)(ReliableClient(client, config.providerId.asString, _).withMetrics(collector))
        )
      )
    }

  /**
   * The retries, circuit breaker and deadline a client was given, each `null` when not set, or the first value out of
   * range. One that is not set does not apply, so a client given none of them is not wrapped at all (#4502).
   */
  def reliability(
    retry: JRetry,
    circuitBreaker: JCircuitBreaker,
    deadline: java.time.Duration
  ): Result[Option[ReliabilityConfig]] =
    for {
      policy <- Option(retry).fold[Result[RetryPolicy]](Right(RetryPolicy.noRetry))(_.policy)
      breaker <- Option(circuitBreaker).fold[Result[CircuitBreakerConfig]](Right(CircuitBreakerConfig.disabled))(
        _.config
      )
      within <- ClientBuilds.positive("deadline", deadline)
    } yield Option.when(retry != null || circuitBreaker != null || within.isDefined)(
      ReliabilityConfig(retryPolicy = policy, circuitBreaker = breaker, deadline = within)
    )

  /** `agentResult` as Java and Kotlin callers read it. */
  def agentResult(agentResult: AgentResult): JAgentResult =
    new JAgentResult(
      agentResult.threadId.value,
      agentResult.runId.value,
      agentResult.activeAgent.value,
      agentStatus(agentResult.status),
      java.util.List.copyOf(agentResult.messages.map(message).asJava),
      usageSummary(agentResult.usage),
      usageSummary(agentResult.runUsage)
    )

  /** `status` as Java and Kotlin callers read it; a `Suspended` one's interrupts via [[pending]]. */
  def agentStatus(status: AgentStatus): JAgentStatus = status match {
    case AgentStatus.Completed(answer) =>
      new JAgentStatus(
        AgentStatusKind.COMPLETED,
        Optional.ofNullable(answer),
        Optional.empty,
        Optional.empty,
        Optional.empty,
        none
      )
    case AgentStatus.Truncated(partial) =>
      new JAgentStatus(
        AgentStatusKind.TRUNCATED,
        Optional.empty,
        Optional.ofNullable(partial),
        Optional.empty,
        Optional.empty,
        none
      )
    case AgentStatus.Blocked(guardrail, reason) =>
      new JAgentStatus(
        AgentStatusKind.BLOCKED,
        Optional.empty,
        Optional.empty,
        Optional.ofNullable(guardrail),
        // present on the result of the run that was blocked; a reason is never stored (#2853)
        Optional.ofNullable(reason.orNull),
        none
      )
    case AgentStatus.StepLimitReached =>
      new JAgentStatus(
        AgentStatusKind.STEP_LIMIT_REACHED,
        Optional.empty,
        Optional.empty,
        Optional.empty,
        Optional.empty,
        none
      )
    case AgentStatus.TokenLimitReached =>
      new JAgentStatus(
        AgentStatusKind.TOKEN_LIMIT_REACHED,
        Optional.empty,
        Optional.empty,
        Optional.empty,
        Optional.empty,
        none
      )
    case suspended: AgentStatus.Suspended =>
      new JAgentStatus(
        AgentStatusKind.SUSPENDED,
        Optional.empty,
        Optional.empty,
        Optional.empty,
        Optional.empty,
        pending(suspended)
      )
  }

  private def none: java.util.List[PendingInterrupt] = java.util.List.of()

  /**
   * The interrupts `status` waits for: a `Suspended` turn's approvals, then its tool questions, its middleware
   * questions, its breakpoints and its subagents' interrupts (each as its kind in the child, under its composite id),
   * each in the order the turn lists them; none for any other status. An
   * unmodifiable `java.util.List`.
   */
  def pending(status: AgentStatus): java.util.List[PendingInterrupt] = status match {
    case AgentStatus.Suspended(suspension) =>
      val all = suspension.approvals.map((id, request) => approval(id, request)) ++
        suspension.questions.map((id, request) => question(id, request)) ++
        suspension.middlewareQuestions.map((id, request) => middlewareQuestion(id, request)) ++
        suspension.breakpoints.map((id, request) => breakpoint(id, request)) ++
        suspension.delegated.map((id, request) => delegatedInterrupt(id, request))
      java.util.List.copyOf(all.asJava)
    case _ => none
  }

  /**
   * A subagent's interrupt (design 4.46), as the kind of interrupt it is in the child, under its composite id: answered
   * by that id with the same `Answer` helpers.
   */
  private def delegatedInterrupt(id: InterruptId, request: DelegatedRequest): PendingInterrupt =
    request.request match {
      case ChildInterrupt.Approval(_, r)           => approval(id, r)
      case ChildInterrupt.Question(_, r)           => question(id, r)
      case ChildInterrupt.MiddlewareQuestion(_, r) => middlewareQuestion(id, r)
      case ChildInterrupt.Breakpoint(_, r)         => breakpoint(id, r)
      case ChildInterrupt.Delegated(_, nested)     => delegatedInterrupt(id, nested)
    }

  private def approval(id: InterruptId, request: ApprovalRequest): PendingInterrupt =
    interrupt(id, InterruptKind.APPROVAL, Some(request.call), Option(request.reason), None, None)

  private def question(id: InterruptId, request: ToolQuestionRequest): PendingInterrupt =
    interrupt(id, InterruptKind.QUESTION, Some(request.call), Option(request.question).map(_.render()), None, None)

  private def middlewareQuestion(id: InterruptId, request: MiddlewareQuestionRequest): PendingInterrupt =
    interrupt(
      id,
      InterruptKind.MIDDLEWARE_QUESTION,
      request.call.map(_.call),
      Option(request.question).map(_.render()),
      Some(request.middleware.value),
      None
    )

  private def breakpoint(id: InterruptId, request: BreakpointRequest): PendingInterrupt = {
    val phase = request.phase match {
      case GraphPhase.Before => BreakpointPhase.BEFORE
      case GraphPhase.After  => BreakpointPhase.AFTER
    }
    interrupt(id, InterruptKind.BREAKPOINT, request.call, None, None, Some(request.node.value -> phase))
  }

  private def interrupt(
    id: InterruptId,
    kind: InterruptKind,
    call: Option[ToolCall],
    detail: Option[String],
    middleware: Option[String],
    held: Option[(String, BreakpointPhase)]
  ): PendingInterrupt =
    new PendingInterrupt(
      id.value,
      kind,
      call.map(_.name).orNull,
      call.map(_.arguments.render()).orNull,
      detail.orNull,
      middleware.orNull,
      held.map(_._1).orNull,
      held.map(_._2).orNull
    )

  /**
   * `history` - a conversation passed in from Java, built with `JMessage.user` and `JMessage.assistant` or taken from a
   * `JAgentResult`'s `messages()` - as llm4s messages, copied first so a list another thread changes cannot make the
   * check and the call disagree. A `null` list or element, or a tool call whose arguments are not JSON, is a
   * `ValidationError` naming `history[i]`; so is a `SYSTEM` message, refused with `systemRefusal`, since each caller
   * sends its own system prompt.
   */
  def history(history: java.util.List[JMessage], systemRefusal: String): Result[Seq[Message]] =
    if (history == null) Left(ValidationError.required("history"))
    else
      history.asScala.toVector.zipWithIndex.foldLeft[Result[Vector[Message]]](Right(Vector.empty)) {
        case (acc, (m, i)) => acc.flatMap(ms => historyMessage(m, i, systemRefusal).map(ms :+ _))
      }

  private def historyMessage(message: JMessage, index: Int, systemRefusal: String): Result[Message] =
    if (message == null) Left(ValidationError.invalid(s"history[$index]", "must not be null"))
    else
      message.role match {
        case JMessageRole.USER => Right(UserMessage(message.content))
        case JMessageRole.ASSISTANT =>
          message.toolCalls.asScala.toVector
            .foldLeft[Result[Vector[ToolCall]]](Right(Vector.empty)) { (acc, call) =>
              acc.flatMap(calls =>
                scala.util
                  .Try(ujson.read(call.argumentsJson))
                  .toOption
                  .toRight(ValidationError.invalid(s"history[$index]", s"tool call ${call.id} has invalid JSON"))
                  .map(args => calls :+ ToolCall(ToolCallId(call.id), call.name, args))
              )
            }
            .map(calls => AssistantMessage(text = Option(message.content).filter(_.nonEmpty), toolCalls = calls))
        case JMessageRole.TOOL   => Right(ToolMessage(message.content, ToolCallId(message.toolCallId.orElse(""))))
        case JMessageRole.SYSTEM => Left(ValidationError.invalid(s"history[$index]", systemRefusal))
      }

  /** `message` as Java and Kotlin callers read it: a user or tool message's text view (its text parts, joined). */
  def message(message: Message): JMessage = message match {
    case user: UserMessage      => plain(JMessageRole.USER, user.content)
    case SystemMessage(content) => plain(JMessageRole.SYSTEM, content)
    case assistant: AssistantMessage =>
      new JMessage(
        JMessageRole.ASSISTANT,
        text(assistant.content),
        java.util.List.copyOf(assistant.toolCalls.map(toolCall).asJava),
        Optional.empty,
        ThinkingBlock.text(assistant.thinking).toJava
      )
    case tool: ToolMessage =>
      new JMessage(
        JMessageRole.TOOL,
        text(tool.content),
        java.util.List.of(),
        Optional.ofNullable(tool.toolCallId.asString),
        Optional.empty
      )
  }

  private def plain(role: JMessageRole, content: String): JMessage =
    new JMessage(role, text(content), java.util.List.of(), Optional.empty, Optional.empty)

  /** `content`, with a `null` - which a Scala message can hold - read as empty, as `JMessage.content` promises. */
  private def text(content: String): String = Option(content).getOrElse("")

  /** `call` as Java and Kotlin callers read it. */
  def toolCall(call: ToolCall): JToolCall = new JToolCall(call.id.asString, call.name, call.arguments.render())

  /** `usage` as Java and Kotlin callers read it. */
  def usageSummary(usage: UsageSummary): JUsageSummary = {
    val byModel =
      new java.util.TreeMap[String, JModelUsage](usage.byModel.map((m, u) => m.asString -> modelUsage(u)).asJava)
    new JUsageSummary(
      usage.requestCount,
      usage.inputTokens,
      usage.outputTokens,
      usage.thinkingTokens,
      usage.totalCost.bigDecimal,
      java.util.Collections.unmodifiableMap(byModel),
      usage.cachedTokens,
      usage.cacheCreationTokens
    )
  }

  /** `usage` as Java and Kotlin callers read it. */
  def modelUsage(usage: ModelUsage): JModelUsage =
    new JModelUsage(
      usage.requestCount,
      usage.inputTokens,
      usage.outputTokens,
      usage.thinkingTokens,
      usage.totalCost.bigDecimal,
      usage.cachedTokens,
      usage.cacheCreationTokens
    )

  /** `completion` as Java and Kotlin callers read it. */
  def completion(completion: Completion): JCompletion =
    new JCompletion(
      completion.id,
      Option(completion.content).getOrElse(""),
      completion.model.asString,
      java.util.List.copyOf(completion.toolCalls.map(toolCall).asJava),
      completion.usage.map(tokenUsage).toJava,
      completion.estimatedCost.map(_.bigDecimal).toJava,
      completion.thinking.toJava,
      completion.servedTier.map(tierName).toJava
    )

  /** A served tier as `JCompletion.servedTier` names it: a [[JServiceTier]]'s lower-case name, or the provider's raw. */
  def tierName(tier: ServiceTier): String = tier match {
    case ServiceTier.Auto       => "auto"
    case ServiceTier.Default    => "default"
    case ServiceTier.Flex       => "flex"
    case ServiceTier.Priority   => "priority"
    case ServiceTier.Fast       => "fast"
    case ServiceTier.Other(raw) => raw
  }

  /** `usage` as Java and Kotlin callers read it: a count the provider did not report is zero. */
  def tokenUsage(usage: TokenUsage): JTokenUsage =
    new JTokenUsage(
      usage.promptTokens,
      usage.completionTokens,
      usage.totalTokens,
      usage.thinkingTokens.getOrElse(0),
      usage.cachedTokens.getOrElse(0),
      usage.cacheCreationTokens.getOrElse(0)
    )
}
