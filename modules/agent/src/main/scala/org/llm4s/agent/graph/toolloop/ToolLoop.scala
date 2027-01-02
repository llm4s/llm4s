package org.llm4s.agent.graph.toolloop

import org.llm4s.toolapi.IdempotencyKey
import org.llm4s.annotation.Experimental
import org.llm4s.agent.{ AgentId, AgentNode, AgentTraceSpans }
import org.llm4s.agent.delegation.{
  ChildRef,
  CountedUpdate,
  DelegatedQuestion,
  DelegationKeys,
  TimedOutChild,
  TimedOutUpdate
}
import org.llm4s.agent.events
import org.llm4s.agent.events.{ AgentEvents, GuardrailBlock, GuardrailPhase, ToolExecutionOutcome }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.{
  AdmissionContext,
  GuardrailBlocked,
  GuardrailUnavailable,
  MiddlewareAsked,
  MiddlewareId,
  MiddlewareStack,
  ModelContext,
  ModelRequest,
  ModelResponse,
  Placement,
  PromptSection,
  ToolCallRequest
}
import org.llm4s.agent.graph.tool.{
  ClientTool,
  ClientToolSpec,
  AgentTool,
  AgentToolSpec,
  CallTimeout,
  LockKey,
  ToolArgumentValidator,
  ToolContent,
  ToolContext,
  ToolErrors,
  ToolOutcome,
  ToolQuestion,
  ToolResource,
  ToolSet
}
import org.llm4s.error.{ CancelledError, LLMError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.types.ProviderModelTypes.ProviderId
import upickle.default.ReadWriter

import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.concurrent.duration.{ Duration, DurationLong, FiniteDuration }
import scala.util.chaining.scalaUtilChainingOps
import scala.util.{ Failure, Success, Try }

/** Who asked for an approval: the tool itself, or a middleware's tool wrapper. All resume at the same approval node. */
@Experimental
enum ApprovalSource derives ReadWriter:
  case Tool
  case Middleware(id: MiddlewareId)

/**
 * The question an approval interrupt asks: one tool call, from one assistant message, with the
 * call's [[org.llm4s.toolapi.IdempotencyKey]], which the call keeps when it is approved or edited.
 * `answered` carries the answers middleware questions of the call were given before it asked, so its
 * chain runs again with them once it is approved.
 */
@Experimental
final case class ApprovalRequest private (
  assistantMessageId: String,
  call: ToolCall,
  reason: String,
  source: ApprovalSource,
  idempotencyKey: IdempotencyKey,
  answered: Vector[GivenAnswer] = Vector.empty
) derives ReadWriter:
  def withAssistantMessageId(id: String): ApprovalRequest =
    ApprovalRequest(id, call, reason, source, idempotencyKey, answered)
  def withCall(c: ToolCall): ApprovalRequest =
    ApprovalRequest(assistantMessageId, c, reason, source, idempotencyKey, answered)
  def withReason(r: String): ApprovalRequest =
    ApprovalRequest(assistantMessageId, call, r, source, idempotencyKey, answered)
  def withSource(s: ApprovalSource): ApprovalRequest =
    ApprovalRequest(assistantMessageId, call, reason, s, idempotencyKey, answered)
  def withIdempotencyKey(k: IdempotencyKey): ApprovalRequest =
    ApprovalRequest(assistantMessageId, call, reason, source, k, answered)
  def withAnswered(a: Vector[GivenAnswer]): ApprovalRequest =
    ApprovalRequest(assistantMessageId, call, reason, source, idempotencyKey, a)

@Experimental
object ApprovalRequest:
  def apply(
    assistantMessageId: String,
    call: ToolCall,
    reason: String,
    source: ApprovalSource,
    idempotencyKey: IdempotencyKey,
    answered: Vector[GivenAnswer] = Vector.empty
  ): ApprovalRequest = new ApprovalRequest(assistantMessageId, call, reason, source, idempotencyKey, answered)

/** A reviewer's answer. `Edit` runs the call with new arguments, recording them in the assistant message first. */
@Experimental
enum ApprovalDecision derives ReadWriter:
  case Approve
  case Edit(arguments: ujson.Value)
  case Reject(reason: String)

/**
 * One model-issued tool call, scheduled as its own task, with the
 * [[org.llm4s.toolapi.IdempotencyKey]] the model step derived for it. The key is recorded with
 * the call rather than derived again where it runs, because `recover` runs the call at a new
 * checkpoint: every run of the call reads the same key from here.
 */
@Experimental
final case class ToolTask private (assistantMessageId: String, call: ToolCall, idempotencyKey: IdempotencyKey)
    derives ReadWriter:
  def withAssistantMessageId(value: String): ToolTask     = copy(assistantMessageId = value)
  def withCall(value: ToolCall): ToolTask                 = copy(call = value)
  def withIdempotencyKey(value: IdempotencyKey): ToolTask = copy(idempotencyKey = value)

@Experimental
object ToolTask:
  def apply(assistantMessageId: String, call: ToolCall, idempotencyKey: IdempotencyKey): ToolTask =
    new ToolTask(assistantMessageId, call, idempotencyKey)

/**
 * One batch's lock schedule (`AgentToolSpec.withLocks`), stored in [[ToolLoop.queue]]: the locks each call
 * was scheduled with, by call id and rendered (`LockKey.render`, which `LockKey(_)` reads back), and the
 * calls still to run, in call order. The batch keeps the order its schedule gives, whatever the lock
 * functions say by the time a later round, a resume or a recover runs.
 */
final private[agent] case class LockSchedule(
  locks: Map[String, Vector[String]],
  waiting: Vector[ToolTask],
  refused: Set[String] = Set.empty
) derives ReadWriter:

  /** The locks call `callId` was scheduled with; none if it is not in the schedule. */
  def locksOf(callId: ToolCallId): Set[LockKey] = locks.getOrElse(callId.asString, Vector.empty).map(LockKey(_)).toSet

  def withWaiting(w: Vector[ToolTask]): LockSchedule = copy(waiting = w)

  /** Whether the schedule says anything a run must keep to: a call holds a lock, or was refused. */
  def needsRecording: Boolean = locks.values.exists(_.nonEmpty) || refused.nonEmpty

private[agent] object LockSchedule:
  val empty: LockSchedule = LockSchedule(Map.empty, Vector.empty)

  /**
   * The schedule of calls with these locks, none waiting yet; `refused` are the calls of a locking tool
   * whose arguments were refused, so scheduled without locks.
   */
  def of(locks: Map[ToolCallId, Set[LockKey]], refused: Set[ToolCallId]): LockSchedule =
    LockSchedule(
      locks.map((id, keys) => id.asString -> keys.map(_.render).toVector.sorted),
      Vector.empty,
      refused.map(_.asString)
    )

/**
 * The question a tool's `Ask` interrupt carries: the call that asked, from one assistant message,
 * the question encoded with the tool's declared question codec, the call's
 * [[org.llm4s.toolapi.IdempotencyKey]], and whether the call was approved before it asked -
 * `resume` sees the same `ToolContext.approved` and `ToolContext.idempotencyKey`. Find it with
 * [[ToolLoop.questions]], read its question as the tool's type with [[ToolLoop.question]], and
 * answer it with [[ToolLoop.answer]].
 */
@Experimental
final case class ToolQuestionRequest private (
  assistantMessageId: String,
  call: ToolCall,
  question: ujson.Value,
  idempotencyKey: IdempotencyKey,
  approved: Boolean = false,
  answered: Vector[GivenAnswer] = Vector.empty,
  /** The phase of the call that asked: `None` for `execute`, else the asking resume's key (design §4.24). */
  phase: Option[IdempotencyKey] = None,
  /**
   * The JSON Schema of the answer, when the asking tool declared one (RFC 0016), rendered when it asked: it describes
   * the answer for whoever gives it, and checks nothing. Do not mutate it.
   */
  answerSchema: Option[ujson.Obj] = None
) derives ReadWriter:
  def withAssistantMessageId(id: String): ToolQuestionRequest =
    ToolQuestionRequest(id, call, question, idempotencyKey, approved, answered, phase, answerSchema)
  def withCall(c: ToolCall): ToolQuestionRequest =
    ToolQuestionRequest(assistantMessageId, c, question, idempotencyKey, approved, answered, phase, answerSchema)
  def withQuestion(q: ujson.Value): ToolQuestionRequest =
    ToolQuestionRequest(assistantMessageId, call, q, idempotencyKey, approved, answered, phase, answerSchema)
  def withIdempotencyKey(k: IdempotencyKey): ToolQuestionRequest =
    ToolQuestionRequest(assistantMessageId, call, question, k, approved, answered, phase, answerSchema)
  def withApproved(a: Boolean): ToolQuestionRequest =
    ToolQuestionRequest(assistantMessageId, call, question, idempotencyKey, a, answered, phase, answerSchema)
  def withAnswered(a: Vector[GivenAnswer]): ToolQuestionRequest =
    ToolQuestionRequest(assistantMessageId, call, question, idempotencyKey, approved, a, phase, answerSchema)
  def withPhase(p: Option[IdempotencyKey]): ToolQuestionRequest =
    ToolQuestionRequest(assistantMessageId, call, question, idempotencyKey, approved, answered, p, answerSchema)
  def withAnswerSchema(schema: ujson.Obj): ToolQuestionRequest = withAnswerSchema(Some(schema))
  def withAnswerSchema(schema: Option[ujson.Obj]): ToolQuestionRequest =
    ToolQuestionRequest(assistantMessageId, call, question, idempotencyKey, approved, answered, phase, schema)

@Experimental
object ToolQuestionRequest:
  // The defaults stay bare: `apply$default$6` and `$7` keep the erased types (`Vector<Nothing$>`, `None$`) that callers
  // compiled against 1.0 and 1.1 link to, which an ascription would change (RFC 0016).
  def apply(
    assistantMessageId: String,
    call: ToolCall,
    question: ujson.Value,
    idempotencyKey: IdempotencyKey,
    approved: Boolean = false,
    answered: Vector[GivenAnswer] = Vector.empty,
    phase: Option[IdempotencyKey] = None,
    answerSchema: Option[ujson.Obj] = None
  ): ToolQuestionRequest =
    new ToolQuestionRequest(assistantMessageId, call, question, idempotencyKey, approved, answered, phase, answerSchema)

  /** The `apply` of 1.0 and 1.1, kept for code compiled against them. */
  def apply(
    assistantMessageId: String,
    call: ToolCall,
    question: ujson.Value,
    idempotencyKey: IdempotencyKey,
    approved: Boolean,
    answered: Vector[GivenAnswer],
    phase: Option[IdempotencyKey]
  ): ToolQuestionRequest =
    new ToolQuestionRequest(assistantMessageId, call, question, idempotencyKey, approved, answered, phase, None)

/** The hook a middleware asked its question from. */
@Experimental
enum MiddlewareHook derives ReadWriter:
  case BeforeAgent, WrapModelCall, WrapToolCall, AfterAgent

/**
 * The answer a middleware question was given: kept while the hook's stack runs again, so that the
 * middleware - `middleware` of agent `agent`'s stack - finds it with `AgentMiddleware.Asking.answered`.
 */
@Experimental
final case class GivenAnswer private (
  agent: AgentId,
  middleware: MiddlewareId,
  question: ujson.Value,
  answer: ujson.Value
) derives ReadWriter:
  def withAgent(a: AgentId): GivenAnswer           = GivenAnswer(a, middleware, question, answer)
  def withMiddleware(m: MiddlewareId): GivenAnswer = GivenAnswer(agent, m, question, answer)
  def withQuestion(q: ujson.Value): GivenAnswer    = GivenAnswer(agent, middleware, q, answer)
  def withAnswer(a: ujson.Value): GivenAnswer      = GivenAnswer(agent, middleware, question, a)

@Experimental
object GivenAnswer:
  def apply(agent: AgentId, middleware: MiddlewareId, question: ujson.Value, answer: ujson.Value): GivenAnswer =
    new GivenAnswer(agent, middleware, question, answer)

/**
 * The question a middleware interrupt asks ([[org.llm4s.agent.graph.middleware.AgentMiddleware.Asking]]):
 * `middleware` of agent `agent`'s stack asked `question`, encoded with its declared question codec, from
 * `hook`. Read it as the middleware's type with [[ToolLoop.middlewareQuestion]]; answer it with the
 * middleware's answer type.
 *
 * The rest is what the hook runs again with once answered: the turn's `input` (`BeforeAgent`; `None` for a handoff
 * target's hook asked at the handoff, #3312, which runs again on the stored query and goes on into the target); the tool
 * `call` and whether it was `approved` (`WrapToolCall`); and the answers other questions of the same
 * hook run were `answered` with.
 */
@Experimental
final case class MiddlewareQuestionRequest private (
  agent: AgentId,
  middleware: MiddlewareId,
  hook: MiddlewareHook,
  question: ujson.Value,
  input: Option[AgentInput] = None,
  call: Option[ToolTask] = None,
  approved: Boolean = false,
  answered: Vector[GivenAnswer] = Vector.empty
) derives ReadWriter:
  def withAgent(a: AgentId): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(a, middleware, hook, question, input, call, approved, answered)
  def withMiddleware(m: MiddlewareId): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(agent, m, hook, question, input, call, approved, answered)
  def withHook(h: MiddlewareHook): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(agent, middleware, h, question, input, call, approved, answered)
  def withQuestion(q: ujson.Value): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(agent, middleware, hook, q, input, call, approved, answered)
  def withInput(i: AgentInput): MiddlewareQuestionRequest = withInput(Some(i))
  def withInput(i: Option[AgentInput]): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(agent, middleware, hook, question, i, call, approved, answered)
  def withCall(c: ToolTask): MiddlewareQuestionRequest = withCall(Some(c))
  def withCall(c: Option[ToolTask]): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(agent, middleware, hook, question, input, c, approved, answered)
  def withApproved(a: Boolean): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(agent, middleware, hook, question, input, call, a, answered)
  def withAnswered(a: Vector[GivenAnswer]): MiddlewareQuestionRequest =
    MiddlewareQuestionRequest(agent, middleware, hook, question, input, call, approved, a)

@Experimental
object MiddlewareQuestionRequest:
  def apply(
    agent: AgentId,
    middleware: MiddlewareId,
    hook: MiddlewareHook,
    question: ujson.Value,
    input: Option[AgentInput] = None,
    call: Option[ToolTask] = None,
    approved: Boolean = false,
    answered: Vector[GivenAnswer] = Vector.empty
  ): MiddlewareQuestionRequest =
    new MiddlewareQuestionRequest(agent, middleware, hook, question, input, call, approved, answered)

/**
 * A task a static breakpoint holds, as an agent reports it: its `node` (`<agent>/model`,
 * `<agent>/call-tool`, `<agent>/finish`; after it ran, also the approval, question and middleware-question
 * nodes that continue those steps; or any other a run's `RunConfig` names), the `phase`, and - for a tool
 * call held before it runs - the `call`. Answer it with `org.llm4s.agent.graph.Breakpoint.proceed`.
 */
@Experimental
final case class BreakpointRequest private (node: NodeId, phase: BreakpointPhase, call: Option[ToolCall]):
  def withNode(n: NodeId): BreakpointRequest           = BreakpointRequest(n, phase, call)
  def withPhase(p: BreakpointPhase): BreakpointRequest = BreakpointRequest(node, p, call)
  def withCall(c: ToolCall): BreakpointRequest         = withCall(Some(c))
  def withCall(c: Option[ToolCall]): BreakpointRequest = BreakpointRequest(node, phase, c)

@Experimental
object BreakpointRequest:
  def apply(node: NodeId, phase: BreakpointPhase, call: Option[ToolCall] = None): BreakpointRequest =
    new BreakpointRequest(node, phase, call)

/**
 * The result the loop wrote for one call, waiting for the batch barrier: the parts the call's
 * `ToolMessage` will carry, or, for an error, its message as one text part.
 */
final private[agent] case class ToolResult(
  assistantMessageId: String,
  toolCallId: ToolCallId,
  parts: Vector[ContentPart],
  isError: Boolean
) derives ReadWriter

/**
 * One invocation of an agent's model: the task's [[org.llm4s.agent.graph.RunContext RunContext]], the agent, and this
 * attempt's number (from 1).
 *
 * When a middleware's `afterAgent` guards the answer ([[org.llm4s.agent.graph.middleware.AgentMiddleware.guardsAnswer]]),
 * `textDelta` holds the text instead of sending it (#3231): the loop sends it once the call returns with tool calls,
 * and otherwise - the text is the turn's answer - drops it, sending the answer as stored only once every `afterAgent`
 * has passed it. A blocked or rewritten answer is so never seen by a listener as the model wrote it.
 */
@Experimental
final class ModelCall private[toolloop] (val context: RunContext, val agent: AgentId, val attempt: Int, hold: Boolean):
  private val held = java.util.concurrent.ConcurrentLinkedQueue[String]()

  def textDelta(text: String): Unit =
    if hold then held.add(text)
    else AgentEvents.TextDelta.progress(context, events.TextDelta(attempt, text))
  def thinkingDelta(text: String): Unit =
    AgentEvents.ThinkingDelta.progress(context, events.ThinkingDelta(attempt, text))

  /** Sends the text `textDelta` held, in order: the call returned tool calls, so it is not the turn's answer. */
  private[toolloop] def release(): Unit =
    Iterator.continually(held.poll()).takeWhile(_ != null).foreach { text =>
      AgentEvents.TextDelta.progress(context, events.TextDelta(attempt, text))
    }

/** The model call: the conversation so far, and the tools on offer, to the model's completion. */
@Experimental
trait ModelStep:
  def next(messages: Vector[Message], tools: ToolSet, call: ModelCall): Result[Completion]

  /**
   * The response format a call offering `tools` is sent with, if any: counted in the usage estimate of a completion
   * that reports none (#2084). `None` by default; [[ModelStep.fromClient]] gives its own.
   */
  def responseFormat(tools: ToolSet): Option[ResponseFormat] = None

  /**
   * The canonical id of the provider this step calls, when it is known: recorded on each `ModelCallCompleted`, for
   * tracing's `gen_ai.provider.name` (#2275). `None` by default; [[ModelStep.fromClient]] gives its client's.
   */
  def providerId: Option[ProviderId] = None

  /**
   * Whether this step streams its answer through [[ModelCall.textDelta]]. When a middleware guards the answer (#3231),
   * the loop then sends the final answer, as stored, as one `TextDelta` once every `afterAgent` has passed it, in
   * place of the deltas it held. `false` by default; [[ModelStep.fromClient]] gives its `streaming`.
   */
  def streams: Boolean = false

@Experimental
object ModelStep:

  /**
   * Calls `client` with `options`, its `tools` replaced by the loop's
   * [[org.llm4s.agent.graph.tool.ToolSet.toolFunctions]]. With `streaming`, it calls
   * `streamComplete`, sending each chunk's text as a `TextDelta` and its thinking as a
   * `ThinkingDelta`, and returns the accumulated completion; otherwise `complete`.
   *
   * `output`, an agent's response format (design 4.26), replaces `options`' `responseFormat`: it is sent on
   * a request that offers no tools, and no format is sent on one that does. A format on a tool-calling request
   * conflicts with tool use for several providers - Gemini refuses a JSON response type with function
   * declarations, and Anthropic's fallback tells the model to answer only in JSON - so the loop never sends
   * one there; the prompt states the schema and the model step validates the answer either way.
   */
  def fromClient(
    client: LLMClient,
    options: CompletionOptions = CompletionOptions(),
    streaming: Boolean = false,
    output: Option[ResponseFormat] = None
  ): ModelStep = new ModelStep:
    override def providerId: Option[ProviderId] = client.providerId
    override def streams: Boolean               = streaming

    override def responseFormat(tools: ToolSet): Option[ResponseFormat] =
      if output.isEmpty then options.responseFormat else output.filter(_ => tools.toolFunctions.isEmpty)

    def next(messages: Vector[Message], tools: ToolSet, call: ModelCall): Result[Completion] =
      val withTools = options.withTools(tools.toolFunctions).withResponseFormat(responseFormat(tools))
      def send(conversation: Vector[Message]): Result[Completion] =
        if !streaming then client.complete(Conversation(conversation), withTools)
        else
          client.streamComplete(
            Conversation(conversation),
            withTools
          )(chunk =>
            chunk.thinkingDelta.filter(_.nonEmpty).foreach(call.thinkingDelta)
            chunk.contentDelta.filter(_.nonEmpty).foreach(call.textDelta)
          )
      // A provider whose tool results take text only refuses tool media before sending anything (#3141): send it
      // again with that media in a user turn, so the thread - and `recover` - is never wedged by it.
      send(messages) match
        case Left(error) if ToolMedia.refusesToolMedia(error) =>
          val lifted = ToolMedia.asUserTurns(messages)
          if lifted == messages then Left(error) else send(lifted)
        case other => other

/**
 * The model/tool loop of an agent family as one graph - the Stage 0 proof of runtime-owned tool
 * results and resumable approval ((#1269)), running [[org.llm4s.agent.graph.tool.AgentTool]]s
 * ((#1278)), for every [[LoopAgent]] of a family ((#1328)). Each agent's nodes are prefixed with
 * its id; `input` is the one shared entry:
 *
 * {{{
 * input -> <id>/model --fan-out, one task per call--> <id>/call-tool --(join "<id>/tool-batch")--> <id>/collect -> <id>/model
 *              \                                          \--suspend--> <id>/approval  --/
 *               \--final answer--> <id>/finish             \--suspend--> <id>/ask/<tool> --/
 * }}}
 *
 *  - A turn takes an [[AgentInput]]. On a new thread `input` imports its `history` - no system
 *    message, and a valid conversation - and makes the root the active agent; on an existing thread
 *    a `history` is refused. It then runs the root's `beforeAgent` stack on the query - as its admission left it
 *    (#2854): `Agent` runs every owner's `admit` stack before the turn is stored, and `input` runs any the input
 *    does not record, and blocks a turn whose query an admission refused - and, when
 *    another agent is active, that agent's stack on the result, appends the user message, resets
 *    [[LoopKeys.turn]] and routes to the active agent's model. A `Left` from either stack, or a
 *    blank query, blocks the run without the query or a model call; a new thread still keeps its
 *    imported history and the root as its active agent. The turn's [[TurnOutput]] is its outcome
 *    and the active agent.
 *  - `<id>/model` counts the turn's steps: at the agent's `maxSteps` it ends the turn with
 *    [[TurnOutcome.StepLimitReached]] without calling the model. It counts the run's tokens too -
 *    the thread's usage since the run was admitted, plus the task's own - and at the run's
 *    `RunBudgets.maxTokens` ends the turn with [[TurnOutcome.TokenLimitReached]], also without
 *    calling the model; the call in flight when the budget is crossed is never interrupted, so a run
 *    can overshoot it by one call per task running at once. Otherwise it sends the agent's system prompt, then the history;
 *    the prompt is never stored.
 *  - The middleware stack (#1279) runs at the run's boundaries and around each call: `input` runs
 *    every `beforeAgent` on the user's text, `model` runs `ModelStep.next` inside every
 *    `wrapModelCall`, and `finish` runs every `afterAgent` (in reverse) on the final answer,
 *    replacing the stored answer's content when it changes. The root's boundary hooks guard the
 *    whole family: `input` runs the root's `beforeAgent` stack, then the active agent's, and
 *    `<id>/finish` of a handoff target runs its own `afterAgent` stack, then the root's. At a handoff the
 *    source's model step runs the target's admission and then its `beforeAgent` stack on the stored query
 *    (#3245, #3312), unless the target is the root or the agent the turn started with. A `Left`
 *    from either hook, a blank query from `beforeAgent` and a blank answer from `afterAgent`
 *    *block* the run (design 4.13): it ends as a finished failure, `RunResult.Failed`, carrying
 *    that error, and the thread stays usable; a cancellation is not a Block, nor a guardrail that
 *    could not decide (`GuardrailUnavailable`): either fails the run, recoverable. An input Block
 *    commits only a new thread's seed - its imported history and the root as active agent - and an
 *    output Block retracts the blocked turn: every key the turn wrote, a middleware's or a tool's,
 *    returns to its value before the turn (recorded in [[TurnState.priorValues]]), the turn is
 *    removed from the history, and the agent and transfer the turn started with are restored; only
 *    usage is kept (design §4.22). `wrapModelCall` and `wrapToolCall` stay per agent. A middleware's
 *    `tools` join the loop's [[org.llm4s.agent.graph.tool.ToolSet]], and its `writes` are the keys
 *    every one of its hooks may update: the boundary hooks' updates commit with the input and the
 *    finish, a model wrapper's with the model step, a tool wrapper's with a `Success`. Before each
 *    model step every middleware's `promptSections` join the agent's system prompt, never stored.
 *    Every provider call is counted in the thread's usage, whichever response the wrappers keep.
 *  - Each call is its own task. Its tool is looked up, its raw arguments validated against the
 *    tool's `argumentSchema`, decoded and checked by the tool's `validateDecoded` - any failure is an
 *    error result the model sees, before any middleware or the tool runs. Then the middleware
 *    stack's `wrapToolCall` chain, the first middleware outermost, with the tool at its centre.
 *  - A `NeedsApproval`, from a wrapper or the tool, suspends the call with an [[ApprovalRequest]]
 *    naming its [[ApprovalSource]], and resumes at the agent's `approval` node. `Approve` and `Edit`
 *    check the arguments again (an edit's are new) and run the whole chain again with
 *    `ToolContext.approved`, so a deny rule still refuses an edit; a second `NeedsApproval` from an
 *    approved call is an error result. A tool's `Ask` suspends with a [[ToolQuestionRequest]] at
 *    that tool's `ask/<name>` node, which runs the tool's `resume` with the decoded answer inside the
 *    same chain, with the approval the call asked with.
 *  - A middleware extending `AgentMiddleware.Asking` asks a typed question (#1704): from `beforeAgent` (the
 *    `input` node, or a handoff target's at the handoff), `wrapModelCall` (`<id>/model`), `afterAgent` (`<id>/finish`)
 *    or `wrapToolCall` (each call). The asking task suspends, storing nothing but the usage of model calls a wrapper
 *    made before asking - and, for a target's hook at a handoff, the handoff itself (#3312) - at
 *    `<id>/asked/<middleware>/<hook>` with a [[MiddlewareQuestionRequest]]; once answered, it runs again with
 *    every answer given so far, so the hook's stack runs again from the outermost middleware and the asking one
 *    continues ([[GivenAnswer]]).
 *  - The loop, not the tool, records exactly one [[ToolResult]] per call - for success, failure,
 *    denial, rejection and unknown tools alike, however often a wrapper ran the tool; the results key
 *    refuses a second one. A tool's thrown exception is that call's error result. `Fatal`, an update
 *    to a key neither the tool nor any middleware declares, and a question it does not declare fail the run with
 *    `GraphError.ToolFailed`; a throwing wrapper fails it with `GraphError.MiddlewareFailed`. Either
 *    leaves the checkpoint `Running`, so `recover` re-runs only that call.
 *  - A call whose locks (`AgentToolSpec.withLocks`) conflict with an earlier call's waits in [[ToolLoop.queue]]:
 *    the model step fans out only the calls no earlier call conflicts with, and `collect`, when the barrier
 *    releases, fans out the next round from the queue, so conflicting calls run in successive supersteps in call
 *    order, each seeing what the earlier committed (two supersteps per further round).
 *  - `collect` runs only when the barrier releases; once the queue is empty, it checks every call of the batch
 *    has exactly one result, and appends the `ToolMessage`s in call order. The model never sees a partial batch.
 *    A call cut short by cancellation, a `Fatal` or a crash records no result, so the batch stays
 *    open and the thread waits for `recover`, which re-runs only that call (design 4.4, 5.3).
 *  - Every call carries an [[org.llm4s.toolapi.IdempotencyKey]], derived by the model step
 *    from where it ran on the thread (checkpoint, superstep, task) and the call's id, and recorded
 *    with the call: each run of the call - a retrying wrapper, approval, an answered question,
 *    `recover` - sees the same key in `ToolContext.idempotencyKey`, and a call of another model
 *    request a new one, even when the provider reuses its id and the run its `RunId`.
 *  - The model node re-checks the history with `Message.validateConversation` before every call,
 *    and refuses to send a request - as every `wrapModelCall` left it - in which a tool call lacks
 *    exactly one result straight after its message ([[ToolResultRule]]); a model message whose call
 *    ids repeat or are blank is refused before it is stored, as a blank answer is, and imported
 *    `history` must keep the same rule.
 *  - Each [[LoopHandoff]] is offered to the agent's model as a stand-in tool `handoff_to_<target>`
 *    ([[HandoffTools]]), which call-tool never runs. When a handoff is an assistant message's only
 *    call, `<id>/model` stores the message and `ToolMessage("Transferred to <target>")`, makes the
 *    target the active agent and routes to `<target>/model`; the next turn starts there too. A
 *    handoff with other calls, or two handoffs (to one target or to several), is refused: every
 *    call gets an error result and the same agent is asked again. Both cost the step the model call
 *    took. The turn's steps are shared by every agent: each model node checks its own agent's
 *    `maxSteps` against the turn's count so far, so a target with a lower limit than its source can
 *    end the turn with [[TurnOutcome.StepLimitReached]] before its first call. The handoff call's
 *    `reason` argument is offered to the model but neither validated nor used for routing; the tool
 *    name alone picks the target. Each transfer is recorded in [[LoopKeys.transfer]]. With
 *    `preserveContext = false` the target is sent the last user message before the transfer, then
 *    the transfer's assistant message onwards; the history itself is untouched. A non-root agent
 *    with no recorded transfer to it fails the call rather than being sent the full history.
 */
@Experimental
final class ToolLoop private (
  val graph: CompiledGraph[AgentInput, TurnOutput],
  approval: ResumeRef[ApprovalRequest, ApprovalDecision],
  approvalNodes: Set[NodeId],
  askNodes: Set[NodeId],
  delegationNodes: Set[NodeId],
  askedNodes: Set[NodeId],
  callToolNodes: Set[NodeId],
  continuations: Map[(AgentId, AgentNode), Set[NodeId]],
  modelNodes: Set[NodeId],
  root: AgentId,
  stacks: Map[AgentId, MiddlewareStack],
  toolSets: Map[AgentId, ToolSet],
  compensating: Boolean,
  /** What each agent's model is offered: its tools, its middleware's and its handoff stand-ins. */
  offeredSets: Map[AgentId, ToolSet],
  /** The `ask-client` node of each agent that can offer client tools (RFC 0017). */
  clientNodes: Map[AgentId, NodeId]
):

  /**
   * Whether a run may offer `specs` (RFC 0017): an agent of the family must be able to, and no tool may share a name
   * with another of them or with anything any agent of the family offers - a handoff would make it shadow that - or
   * have a schema keyword an offering agent's validator does not support. The names known are the built agents': a
   * tool only a `wrapModelCall` middleware adds to a request is not among them. `lenient` lets such a keyword through:
   * the validator checks what it supports of the schema and leaves the rest.
   */
  private[agent] def offerable(specs: Vector[ClientToolSpec], lenient: Boolean = false): Result[Unit] =
    if specs.isEmpty then Right(())
    else
      val names = specs.map(_.name)
      val noSupport =
        Option.when(clientNodes.isEmpty)("no agent of the family is built withClientToolSupport()").toVector
      val duplicates =
        names.distinct.filter(n => names.count(_ == n) > 1).map(n => s"client tool '$n': duplicate tool name")
      val family = offeredSets.toVector.sortBy(_._1.value)
      val taken =
        for
          name       <- names.distinct
          (agent, _) <- family.filter((_, offered) => offered.get(name).isDefined)
        yield s"client tool '$name': agent '${agent.value}' has a tool of that name"
      val unsupported =
        for
          spec       <- if lenient then Vector.empty else specs
          (_, tools) <- family.filter((agent, _) => clientNodes.contains(agent))
          path       <- tools.validator.unsupported(spec.parameters)
        yield s"client tool '${spec.name}': unsupported schema keyword at ${ClientToolSpec.shownPath(path)}"
      // a client decides how many there are, so the error lists the first few
      val listed   = 10
      val problems = (noSupport ++ duplicates ++ taken ++ unsupported).distinct
      val more     = Option.when(problems.size > listed)(s"and ${problems.size - listed} more")
      if problems.isEmpty then Right(())
      else Left(ValidationError("client tools", (problems.take(listed) ++ more).toList))

  /**
   * Whether a call to `name` is one a client tool takes (RFC 0017): the family can offer them, and no agent of it
   * offers a tool of that name - a client tool never shares one. So a call is told without the request that declared
   * the tool; a name the model made up reads as one too, and its call ends in an error, never with the client.
   */
  private[agent] def isClientCall(name: String): Boolean =
    clientNodes.nonEmpty && !offeredSets.valuesIterator.exists(_.get(name).isDefined)

  /** Whether a tool of the family declares a compensation, so the graph keeps the compensation journal (#2454). */
  private[agent] def compensates: Boolean = compensating

  /** Agent `agent`'s tool `name`, as its calls run: a middleware's tools included. */
  private[agent] def toolOf(agent: AgentId, name: String): Option[AgentTool[?]] =
    toolSets.get(agent).flatMap(_.get(name))

  /** Whether the family has a handoff target, whose admission depends on which agent a thread is with. */
  private[agent] def hasTargets: Boolean = stacks.size > 1

  /**
   * Runs the admission stage on `input`'s query before the turn is stored (#2854): the root's `admit` stack, then -
   * when the thread is with another agent - `active`'s, each on the query the one before returned. Only the stacks
   * `input` does not record as run are run, so an input admitted before - by a queue's submitter - is not admitted
   * twice, and one already refused is returned as it is.
   *
   * The result's input is what the turn is started with: the query as the stages left it and a record of the
   * admission, or, for a refused query, no query and the refusing guardrail's name; `refused` is then the block,
   * reason and all, for the caller. A `Left` that is not a block - a stage's failure, a question, a blank query
   * returned - refuses the turn: nothing is started. `active` is read before the thread is claimed, so it may be out
   * of date; an agent it missed is admitted by the input step.
   */
  private[agent] def admit(
    input: AgentInput,
    active: Option[AgentId],
    threadId: ThreadId,
    config: RunConfig
  ): Result[ToolLoop.Admitted] =
    val owners = (root +: active.filter(_ != root).toVector).filter(id => stacks.contains(id) && !input.admittedBy(id))
    // text hidden in `media` would reach the model without passing admission or the guardrails, which see the query
    if AgentInput.textInMedia(input) then Left(AgentInput.textInMediaError)
    else if input.refusedBy.isDefined || owners.isEmpty then Right(ToolLoop.Admitted(input, None))
    else
      val ledger = new AdmissionContext.Collected
      // the query, then every imported user message's text, through each stack in turn (#3235): history a new thread
      // imports is admitted as the query is, rewritten as the stages rewrite it, and refused as they refuse it
      val passed = owners.foldLeft[Result[(String, Vector[Message])]](Right(input.query -> input.history)) {
        (acc, owner) =>
          acc.flatMap { (text, history) =>
            val context = AdmissionContext.before(threadId, owner, config.tenantId, config.principal, ledger)
            val stack   = stacks(owner)
            stack.admit(text, context).flatMap(query => ToolLoop.admitHistory(stack, history, context).map(query -> _))
          }
      }
      val prior = input.admission.getOrElse(Admission(Vector.empty))
      def record(refusedBy: Option[String]) =
        Admission(prior.agents ++ owners, prior.usage.merge(ledger.usage), prior.calls ++ ledger.calls, refusedBy)
      passed match
        case Right((query, _)) if query.trim.isEmpty =>
          Left(ValidationError("query", "admit returned a blank query"))
        case Right((query, history)) =>
          Right(ToolLoop.Admitted(input.withQuery(query).withHistory(history).withAdmission(record(None)), None))
        case Left(blocked: GuardrailBlocked) =>
          // nothing of the query or the history goes on: the turn it starts holds who refused it, and what the
          // stages counted
          val refused = input
            .withQuery("")
            .withHistory(Vector.empty)
            .withMedia(Vector.empty)
            .withAdmission(record(Some(blocked.guardrail)))
          Right(ToolLoop.Admitted(refused, Some(blocked)))
        case Left(error) => Left(error)

  /**
   * Whether a task of `node` may be cut by a boundary stop (Stage 5 W3, design 4.57): an agent's model call, whose
   * result is not yet anything the thread keeps - at its model node or at a `wrapModelCall` question node, where a
   * model call resumed after a middleware question runs. Every other node - a tool call above all - runs to its end.
   */
  private[agent] def cuttable(node: NodeId): Boolean = modelNodes.contains(node)

  /**
   * The nodes a breakpoint on `node` of agent `agent` holds in `phase`. Before, only the node itself: a
   * task continued after an approval or a question was just reviewed. After, every node whose task does
   * what the node does - so a step continued after a review is held after it ran, as the step is: `Model`
   * adds the agent's `wrapModelCall` question nodes; `Tool` its approval, tool-question and `wrapToolCall`
   * question nodes, which record a call's result; `Finish` its `afterAgent` question nodes and, for a
   * handoff target, the root's, where a root middleware's question about the target's answer continues.
   */
  private[agent] def breakpointNodes(agent: AgentId, node: AgentNode, phase: BreakpointPhase): Set[NodeId] =
    val own = node match
      case AgentNode.Model  => ToolLoop.modelNode(agent)
      case AgentNode.Tool   => ToolLoop.callToolNode(agent)
      case AgentNode.Finish => ToolLoop.finishNode(agent)
    phase match
      case BreakpointPhase.Before => Set(own)
      case BreakpointPhase.After  => continuations.getOrElse((agent, node), Set.empty) + own

  /** The approval requests a suspended run is waiting on, at any agent's approval node. */
  def requests(suspended: RunResult.Suspended): Result[Vector[(InterruptId, ApprovalRequest)]] =
    pending[ApprovalRequest](suspended, approvalNodes.contains)

  /**
   * The tool questions a suspended run is waiting on; read each one's question with [[ToolLoop.question]]. A `task`
   * call waiting on its suspended child is not one of them: see [[delegatedQuestions]].
   */
  def questions(suspended: RunResult.Suspended): Result[Vector[(InterruptId, ToolQuestionRequest)]] =
    pending[ToolQuestionRequest](suspended, node => askNodes.contains(node) && !delegationNodes.contains(node))

  /** The client-tool calls a suspended run is waiting on (RFC 0017): answered with a `ClientToolResult`. */
  private[agent] def clientCalls(
    suspended: RunResult.Suspended
  ): Result[Vector[(InterruptId, ToolQuestionRequest)]] =
    val nodes = clientNodes.values.toSet
    pending[ToolQuestionRequest](suspended, nodes.contains)

  /**
   * The `task` calls a suspended run is waiting on because their children suspended (design 4.46): each one's question
   * is an `org.llm4s.agent.delegation.DelegatedQuestion`.
   */
  def delegatedQuestions(suspended: RunResult.Suspended): Result[Vector[(InterruptId, ToolQuestionRequest)]] =
    pending[ToolQuestionRequest](suspended, delegationNodes.contains)

  /**
   * The middleware questions a suspended run is waiting on; read each one's question with
   * [[ToolLoop.middlewareQuestion]].
   */
  def middlewareQuestions(suspended: RunResult.Suspended): Result[Vector[(InterruptId, MiddlewareQuestionRequest)]] =
    pending[MiddlewareQuestionRequest](suspended, askedNodes.contains)

  /** The tasks static breakpoints hold, in the order they were held; a tool call held before it runs names its call. */
  def breakpoints(suspended: RunResult.Suspended): Result[Vector[(InterruptId, BreakpointRequest)]] =
    suspended.interrupts.foldLeft[Result[Vector[(InterruptId, BreakpointRequest)]]](Right(Vector.empty)) { (acc, i) =>
      i.breakpoint.fold(acc) { phase =>
        val call =
          if phase == BreakpointPhase.Before && callToolNodes.contains(i.resumeNode) then
            Try(upickle.default.read[ToolTask](i.question)).toResult.map(task => Some(task.call))
          else Right(None)
        acc.flatMap(found => call.map(c => found :+ (i.id -> BreakpointRequest(i.resumeNode, phase, c))))
      }
    }

  /**
   * Answers for [[org.llm4s.agent.graph.GraphRuntime.resume GraphRuntime.resume]] or [[org.llm4s.agent.graph.CompiledGraph.resume CompiledGraph.resume]]. Every agent's approval node
   * takes the same answer codec, so a decision encodes the same whichever agent asked.
   */
  def answers(decisions: (InterruptId, ApprovalDecision)*): Map[InterruptId, ujson.Value] =
    decisions.map((id, decision) => id -> approval.answer(decision)).toMap

  /**
   * One question's answer, of the asking tool's answer type, to merge with [[answers]] into one
   * resume map. An answer that does not decode as the tool's type becomes that call's error result.
   */
  def answer[Ans: ReadWriter](id: InterruptId, answer: Ans): (InterruptId, ujson.Value) =
    id -> upickle.default.writeJs(answer)

  private def pending[Q: ReadWriter](
    suspended: RunResult.Suspended,
    at: NodeId => Boolean
  ): Result[Vector[(InterruptId, Q)]] =
    suspended.interrupts
      .filter(i => i.breakpoint.isEmpty && at(i.resumeNode))
      .foldLeft[Result[Vector[(InterruptId, Q)]]](Right(Vector.empty)) { (acc, i) =>
        acc.flatMap(found => Try(upickle.default.read[Q](i.question)).toResult.map(r => found :+ (i.id -> r)))
      }

@Experimental
object ToolLoop:

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[ToolLoop])

  /** Whether the model stopped at its output limit, so the reply is incomplete (`FinishReason.Length`). */
  private def cutOff(completion: Completion): Boolean = completion.finishReason == FinishReason.Length

  /**
   * What is logged for a final answer cut off at the output limit (#2933): the output and thinking token counts when
   * the provider reported them, and - for a reply with no text at all - that the allowance went on thinking. Never
   * the answer's content.
   */
  private[toolloop] def cutOffWarning(agent: AgentId, completion: Completion): String =
    val counts = completion.usage.fold("") { usage =>
      val thinking = usage.thinkingTokens.fold("")(n => s", $n of them thinking")
      s" after ${usage.totalOutputTokens} output tokens$thinking"
    }
    val advice =
      if completion.content.trim.nonEmpty then
        "the turn ends Truncated with the partial answer, which is not checked against a response format; " +
          "raise CompletionOptions.maxTokens for a complete one"
      else
        "it has no text: the model used its whole output allowance on thinking, so the turn ends Truncated with " +
          "an empty partial answer; raise CompletionOptions.maxTokens or lower the reasoning effort"
    s"Agent '${agent.value}': the model's answer was cut off at its output limit$counts (FinishReason.Length); $advice"

  /**
   * A turn's input after admission ([[ToolLoop.admit]]), and the block that refused its query, if one did: the
   * reason, which the input does not hold.
   */
  final private[agent] case class Admitted(input: AgentInput, refused: Option[GuardrailBlocked])

  /**
   * `history` through `stack`'s `admit` stages (#3235): each imported user message's text parts, each on its own, as
   * a query is; a part the stages rewrite is stored as rewritten. Assistant messages and tool results are kept as
   * they are - they are the earlier turns' model and tool output, not caller input. A stage's `Left` refuses the
   * whole import, and a text part the stages return blank is a `ValidationError`.
   */
  private[agent] def admitHistory(
    stack: MiddlewareStack,
    history: Vector[Message],
    context: AdmissionContext
  ): Result[Vector[Message]] =
    history.foldLeft[Result[Vector[Message]]](Right(Vector.empty)) { (acc, message) =>
      acc.flatMap { admitted =>
        message match
          case user: UserMessage =>
            user.parts.toVector
              .foldLeft[Result[Vector[ContentPart]]](Right(Vector.empty)) { (parts, part) =>
                parts.flatMap { done =>
                  part match
                    case ContentPart.Text(text) if text.trim.nonEmpty =>
                      stack.admit(text, context).flatMap { next =>
                        if next.trim.isEmpty then Left(ValidationError("history", "admit returned a blank message"))
                        else Right(done :+ ContentPart.Text(next))
                      }
                    case other => Right(done :+ other)
                }
              }
              .map(parts => admitted :+ user.withParts(parts))
          case other => Right(admitted :+ other)
      }
    }

  /** How a turn that completed with `output` settled, as its terminal checkpoint records it (design 4.41). */
  private[agent] def settled(output: TurnOutput): RunOutcome = output.outcome match
    case TurnOutcome.Completed         => RunOutcome.Answered
    case TurnOutcome.StepLimitReached  => RunOutcome.StepLimitReached
    case TurnOutcome.TokenLimitReached => RunOutcome.TokenLimitReached
    case TurnOutcome.Truncated         => RunOutcome.Truncated

  /**
   * The error result of an approval whose edited arguments take a lock the proposed arguments' locks do
   * not cover (`AgentToolSpec.withLocks`): the call was scheduled with those locks, so it does not run.
   */
  val EditTakesLocks: String =
    "Edit refused: the edited arguments take locks the call was not scheduled with; the call did not run"

  /**
   * The error result of a call of a locking tool whose arguments are admitted now but were refused when its
   * batch was scheduled, so it was scheduled without locks: it does not run.
   */
  val RefusedWhenScheduled: String =
    "Refused: the call's arguments were refused when its batch was scheduled; the call did not run"

  /**
   * The error result of a call whose locks now are not covered by those its batch was scheduled with (a lock,
   * validation or resource function that answers differently than when the batch was scheduled): it does
   * not run.
   */
  val LocksChanged: String =
    "Refused: the call's locks are not those its batch was scheduled with; the call did not run"

  /** The tool a durable `ToolExecuted` names for a call to a tool the agent does not have. */
  val UnknownTool: String = "<unknown>"

  /** The id of the message that model task `taskId` stores, which its calls name as their `assistantMessageId`. */
  private[agent] def assistantMessageId(taskId: String): String = s"$taskId/assistant"

  /** A pending question, decoded as the asking tool's question type `Q`. */
  def question[Q: ReadWriter](request: ToolQuestionRequest): Result[Q] =
    Try(upickle.default.read[Q](request.question)).toResult

  /** A pending middleware question, decoded as the asking middleware's question type `Q`. */
  def middlewareQuestion[Q: ReadWriter](request: MiddlewareQuestionRequest): Result[Q] =
    Try(upickle.default.read[Q](request.question)).toResult

  /** Agent `agent`'s model node: a task per model call. */
  def modelNode(agent: AgentId): NodeId = NodeId(s"${agent.value}/model")

  /** Agent `agent`'s tool-call node: a task per tool call, so a breakpoint holds each call on its own. */
  def callToolNode(agent: AgentId): NodeId = NodeId(s"${agent.value}/call-tool")

  /** Agent `agent`'s finish node: the turn's final answer, before its `afterAgent` hooks run. */
  def finishNode(agent: AgentId): NodeId = NodeId(s"${agent.value}/finish")

  /**
   * The results recorded for the current batch, at most one per call; removed when the batch is collected.
   *
   * Version 2 (#1913): a result carries `parts`; version 1's `content` string migrates to one text part.
   */
  private[agent] val results: StateKey[Vector[ToolResult], ToolResult] =
    StateKey[Vector[ToolResult], ToolResult]("tool-results", Vector.empty) { (recorded, result) =>
      if recorded.exists(r => r.assistantMessageId == result.assistantMessageId && r.toolCallId == result.toolCallId)
      then Left(ValidationError("tool-results", s"tool call '${result.toolCallId}' already has a result"))
      else Right(recorded :+ withinBatchBound(recorded, result))
    }
      .withStateVersion(SchemaVersion(2)(1 -> (json => Try(ujson.Arr.from(json.arr.map(textToParts))).toResult)))
      .withUpdateVersion(SchemaVersion(2)(1 -> (json => Try(textToParts(json)).toResult)))

  /**
   * `result`, with its inline media evicted (see [[Messages.MaxInlineBytes]]) as far as the batch's results would
   * otherwise hold more than the thread's bound: each result is bounded on its own when its tool runs, but the calls
   * of one batch run concurrently on one snapshot, so only the key can bound them together. Total, so no run fails.
   */
  private def withinBatchBound(recorded: Vector[ToolResult], result: ToolResult): ToolResult =
    val excess = (recorded :+ result).map(r => ContentPart.inlineBytes(r.parts)).sum - Messages.MaxInlineBytes
    if excess <= 0 then result
    else result.copy(parts = InlineMediaEviction.evict(result.parts, excess, Messages.MaxInlineBytes)._1)

  // a version-1 ToolResult's `content` string, as the one text part version 2 holds
  private def textToParts(result: ujson.Value): ujson.Value =
    val upgraded = ujson.copy(result)
    upgraded.obj.remove("content").foreach { text =>
      upgraded("parts") = upickle.default.writeJs(Vector[ContentPart](ContentPart.Text(text.str)))
    }
    upgraded

  /**
   * The current batch's lock schedule (`AgentToolSpec.withLocks`): the locks each call was scheduled
   * with, and the calls still to run. Removed when the batch is collected; each update replaces it.
   * Registered only for an agent with a tool that declares locks.
   */
  private[agent] val queue: StateKey[LockSchedule, LockSchedule] =
    StateKey.replace[LockSchedule]("tool-queue", LockSchedule.empty)

  /**
   * The loop for a family of `agents`, a new thread starting with `root`. Refuses an empty family,
   * a root outside it, a duplicate id, and any agent whose tools - its own and its middleware's -
   * do not form a valid set or declare a key the loop owns.
   */
  def build(id: String, version: String, root: AgentId, agents: Vector[LoopAgent]): Result[ToolLoop] =
    build(id, version, root, agents, None)

  /**
   * [[build]] for an agent traced to `tracing` (#2950), which emits the run's spans: each model attempt then runs
   * under its `chat` span ([[org.llm4s.trace.TraceScope]]), so a traced client's events join the run's trace, and -
   * when `tracing` captures content ([[org.llm4s.trace.Tracing.capturesContent]]) - each tool call's arguments and
   * result are traced to it under the call's `execute_tool` span. `None` sets no scope and traces no content.
   */
  def build(
    id: String,
    version: String,
    root: AgentId,
    agents: Vector[LoopAgent],
    tracing: Option[org.llm4s.trace.Tracing]
  ): Result[ToolLoop] = build(id, version, root, agents, tracing, Set.empty)

  /** [[build]], the agents in `offering` able to offer a run's client tools (RFC 0017). */
  private[agent] def build(
    id: String,
    version: String,
    root: AgentId,
    agents: Vector[LoopAgent],
    tracing: Option[org.llm4s.trace.Tracing],
    offering: Set[AgentId],
    backgroundCollection: Boolean = false
  ): Result[ToolLoop] =
    for
      _ <- familyValid(root, agents)
      prepared <- agents.foldLeft[Result[Vector[Prepared]]](Right(Vector.empty)) { (acc, agent) =>
        acc.flatMap(done => prepare(agent).map(done :+ _))
      }
      _    <- boundaryPlacements(root, prepared)
      loop <- assemble(id, version, root, prepared, tracing, offering, backgroundCollection)
    yield loop

  /**
   * The root agent's `beforeAgent` runs before the active agent's own and its `afterAgent` after, so the root's
   * middleware run outside every other agent's at the boundary, whatever their order: a handoff target's middleware
   * whose [[org.llm4s.agent.graph.middleware.Placement.OutsideAtBoundary]] names one of the root's is refused.
   */
  private def boundaryPlacements(root: AgentId, prepared: Vector[Prepared]): Result[Unit] =
    val rootStack = prepared.filter(_.agent.id == root).flatMap(_.stack.ordered)
    val problems =
      for
        target <- prepared.filter(_.agent.id != root)
        inner  <- target.stack.ordered
        outer  <- rootStack
        reason <- inner.placement(outer).collect { case p: Placement.OutsideAtBoundary => p.reason }.toVector
      yield s"agent '${target.agent.id.value}': middleware '${inner.id.value}' must run outside '${outer.id.value}' " +
        s"($reason), but the root agent '${root.value}' has '${outer.id.value}', whose boundary hooks run outside " +
        "every agent's own: put both on the same agent"
    if problems.isEmpty then Right(()) else Left(ValidationError("middleware stack", problems.toList))

  /**
   * An agent with its middleware stacked and its tools joined with the middleware's, checked. `tools`
   * are the ones call-tool may run; `offered` adds the handoff stand-ins, for the model only.
   */
  final private case class Prepared(agent: LoopAgent, tools: ToolSet, offered: ToolSet, stack: MiddlewareStack)

  private def familyValid(root: AgentId, agents: Vector[LoopAgent]): Result[Unit] =
    val ids = agents.map(_.id)
    val problems =
      Option.when(agents.isEmpty)("a family needs at least one agent").toVector ++
        Option.when(agents.nonEmpty && !ids.contains(root))(s"the root agent '${root.value}' is not in the family") ++
        ids.distinct.filter(i => ids.count(_ == i) > 1).map(i => s"duplicate agent id '${i.value}'") ++
        agents
          .filter(_.maxPromptSectionTokens < 1)
          .map(a =>
            s"agent '${a.id.value}': maxPromptSectionTokens must be at least 1, was ${a.maxPromptSectionTokens}"
          ) ++
        agents.flatMap(handoffProblems(_, ids.toSet))
    if problems.isEmpty then Right(()) else Left(ValidationError("tool loop", problems.toList))

  /**
   * A handoff must target another agent of the family, and an agent hands off to each target at
   * most once.
   */
  private def handoffProblems(agent: LoopAgent, family: Set[AgentId]): Vector[String] =
    val targets = agent.handoffs.map(_.target)
    targets.distinct.flatMap { target =>
      Option.when(target == agent.id)(s"agent '${agent.id.value}' hands off to itself") ++
        Option.when(!family.contains(target))(
          s"agent '${agent.id.value}' hands off to '${target.value}', which is not in the family"
        ) ++
        Option.when(targets.count(_ == target) > 1)(
          s"agent '${agent.id.value}' has more than one handoff to '${target.value}'"
        )
    }

  private def prepare(agent: LoopAgent): Result[Prepared] =
    for
      stack <- MiddlewareStack.of(agent.middleware*)
      // a middleware's tools join the user's, checked as one set: a name clash or invalid schema is refused
      toolSet <- ToolSet.of(agent.tools.validator, agent.tools.byTool, (agent.tools.tools ++ stack.tools)*)
      _       <- ownedKeysUntouched(agent.id, toolSet, stack)
      _       <- handoffNamesFree(agent.id, toolSet, agent.handoffs)
      offered <- ToolSet.of(toolSet.validator, toolSet.byTool, (toolSet.tools ++ HandoffTools.tools(agent.handoffs))*)
      _       <- outputUsable(agent, toolSet.validator)
    yield Prepared(agent, toolSet, offered, stack)

  /**
   * The agent's response format, if any, has an object schema the validator checks fully, and a prompt section
   * within the agent's prompt section budget on its own.
   */
  private def outputUsable(agent: LoopAgent, validator: ToolArgumentValidator): Result[Unit] =
    agent.output.map(_.problems(validator, agent.maxPromptSectionTokens)).filter(_.nonEmpty) match
      case None => Right(())
      case Some(problems) =>
        Left(
          ValidationError("output", s"agent '${agent.id.value}': response format refused: ${problems.mkString("; ")}")
        )

  /** A handoff's stand-in tool may not share a name with one of the agent's tools, or a middleware's. */
  private def handoffNamesFree(agent: AgentId, tools: ToolSet, handoffs: Vector[LoopHandoff]): Result[Unit] =
    handoffs.map(h => HandoffTools.toolName(h.target)).filter(tools.get(_).isDefined).toList match
      case Nil => Right(())
      case clashing =>
        Left(
          ValidationError(
            "tool loop",
            clashing.map(n => s"agent '${agent.value}': handoff tool '$n' clashes with a tool of the same name")
          )
        )

  /** The loop alone writes its keys: a tool or middleware writing one could break one result per call, or a turn. */
  private def ownedKeysUntouched(agent: AgentId, tools: ToolSet, stack: MiddlewareStack): Result[Unit] =
    val owned =
      Set(
        results.id,
        queue.id,
        Messages.key.id,
        LoopKeys.usage.id,
        LoopKeys.activeAgent.id,
        LoopKeys.turn.id,
        LoopKeys.transfer.id,
        DelegationKeys.priorUsage.id,
        DelegationKeys.input.id,
        DelegationKeys.counted.id,
        DelegationKeys.timedOut.id,
        DelegationKeys.grant.id,
        Compensations.journal.id,
        DelegationKeys.collected.id,
        DelegationKeys.backgroundTokens.id
      )
    def touches(keys: Set[StateKey[?, ?]]) = keys.exists(k => owned.contains(k.id))
    val clause =
      "declares a key the loop owns ('tool-results', 'tool-queue', 'messages', 'usage', 'active-agent', 'turn' or 'transfer')"
    val byTools =
      tools.tools.filter(t => touches(t.writes)).map(t => s"agent '${agent.value}': tool '${t.spec.name}' $clause")
    val byMiddleware =
      stack.ordered
        .filter(m => touches(m.writes))
        .map(m => s"agent '${agent.value}': middleware '${m.id.value}' $clause")
    (byTools ++ byMiddleware).toList match
      case Nil      => Right(())
      case problems => Left(ValidationError("tool loop", problems))

  /** What the whole family's tools and middleware may write: what the input and the finish write, and restore. */
  final private case class Family(writes: Set[StateKey[?, ?]]):
    val byId: Map[StateKeyId, StateKey[?, ?]] = writes.map(k => k.id -> k).toMap

  /** One agent's node handles, issued before any node is implemented so that agents can route to each other. */
  final private class AgentNodes(
    val prepared: Prepared,
    val model: NodeRef[Unit],
    val finish: NodeRef[Unit],
    val collect: NodeRef[Unit],
    val callTool: NodeRef[ToolTask],
    val approval: ResumeRef[ApprovalRequest, ApprovalDecision],
    val batch: DynamicJoin,
    val askRefs: Map[String, ResumeRef[ToolQuestionRequest, ujson.Value]],
    /** Where every client call waits for its result, when this agent can offer client tools (RFC 0017). */
    val askClient: Option[ResumeRef[ToolQuestionRequest, ujson.Value]],
    val askedRefs: Map[(MiddlewareId, MiddlewareHook), AskedRef[?]],
    familyLocks: Boolean,
    familyCompensates: Boolean,
    backgroundCollection: Boolean
  ):
    def agent: LoopAgent             = prepared.agent
    def tools: ToolSet               = prepared.tools
    def offered: ToolSet             = prepared.offered
    def stack: MiddlewareStack       = prepared.stack
    def asking: Vector[AgentTool[?]] = tools.tools.filter(_.spec.question.isDefined)

    /**
     * [[ToolLoop.queue]], when a tool of any agent of the family declares locks; otherwise the key is not
     * part of the graph. Adopting locks adds the key, which a thread checkpointed before reads as an empty
     * schedule; dropping every lock removes it, which refuses a thread whose stored schedule still holds
     * queued calls rather than stranding them (design §4.29). It is decided for the family, not per agent,
     * so every agent reads a stored schedule whenever the graph has the key: an agent rebuilt without its
     * locks still drains a batch scheduled with them while another agent keeps the key.
     */
    def queueKey: Option[StateKey[LockSchedule, LockSchedule]] = Option.when(familyLocks)(queue)

    /**
     * [[Compensations.journal]], when a tool of any agent of the family declares a compensation (#2454); otherwise the
     * key is not part of the graph, which stays as it was before compensations. Decided for the family, as
     * [[queueKey]] is.
     */
    def journalKey: Option[StateKey[Vector[CompensationRecord], CompensationUpdate]] =
      Option.when(familyCompensates)(Compensations.journal)

    /** What the model node, and a model wrapper's question node, may write. */
    def modelWrites: Set[StateKey[?, ?]] = ToolLoop.modelWrites ++ stack.writes ++ queueKey

    /** What the call-tool, approval and ask nodes may write: any tool's keys; each call is checked against its own tool's. */
    def callWrites: Set[StateKey[?, ?]] =
      tools.tools.flatMap(_.writes).toSet ++ stack.writes ++ Set(
        results,
        Messages.key,
        LoopKeys.usage,
        DelegationKeys.counted,
        DelegationKeys.timedOut
      ) ++ journalKey ++ Option.when(backgroundCollection)(DelegationKeys.backgroundTokens)

    /** The keys this agent's tools and middleware may write: what an output Block may have to restore. */
    def harnessWrites: Set[StateKey[?, ?]] = tools.tools.flatMap(_.writes).toSet ++ stack.writes

  /**
   * The resume node of one middleware question, for one hook, with the middleware's answer codec: the
   * kernel decodes an answer with it, refusing one that does not decode, and the node encodes it again
   * for the stack.
   */
  final private class AskedRef[A](val ref: ResumeRef[MiddlewareQuestionRequest, A], answerCodec: ReadWriter[A]):
    def answerJson(answer: A): ujson.Value = upickle.default.writeJs(answer)(using answerCodec)
    def suspend(request: MiddlewareQuestionRequest, update: StateUpdate = StateUpdate.empty): NodeResult =
      NodeResult.Suspend(update, request, ref)

  /**
   * The loop keys each step writes, before the middleware keys: the model's and the finish's, also when a
   * middleware question runs them again. The input and the finish add every key of the family - the input runs the
   * root's stack and the active agent's, and the finish restores whatever any agent's tools or middleware wrote in
   * a blocked turn - and the model its own agent's middleware keys.
   */
  private val modelWrites: Set[StateKey[?, ?]] =
    Set(Messages.key, LoopKeys.usage, LoopKeys.turn, LoopKeys.activeAgent, LoopKeys.transfer)
  private val finishWrites: Set[StateKey[?, ?]] =
    Set(Messages.key, LoopKeys.usage, LoopKeys.turn, LoopKeys.activeAgent, LoopKeys.transfer)
  private val inputWrites: Set[StateKey[?, ?]] =
    Set(Messages.key, LoopKeys.usage, LoopKeys.activeAgent, LoopKeys.turn, DelegationKeys.counted)

  private def declare(
    b: GraphBuilder,
    prepared: Prepared,
    familyLocks: Boolean,
    familyCompensates: Boolean,
    offersClientTools: Boolean,
    backgroundCollection: Boolean
  ): AgentNodes =
    val prefix  = s"${prepared.agent.id.value}/"
    val collect = b.declare[Unit](s"${prefix}collect")
    val askRefs = prepared.tools.tools
      .filter(_.spec.question.isDefined)
      .map(t => t.spec.name -> b.declareResume[ToolQuestionRequest, ujson.Value](s"${prefix}ask/${t.spec.name}"))
      .toMap
    // one node for every client call, so the graph never depends on what a client declares; no tool name has a slash,
    // so it cannot be an `ask/<tool>` node's
    val askClient =
      Option.when(offersClientTools)(b.declareResume[ToolQuestionRequest, ujson.Value](s"${prefix}ask-client"))
    // one resume node per asking middleware and hook, so each answer is decoded with that middleware's codec
    val askedRefs = prepared.stack.ordered.flatMap { m =>
      m.declaredQuestion.toVector.flatMap { case codecs: ToolQuestion[?, ans] =>
        MiddlewareHook.values.toVector.map { hook =>
          val nodeId = s"${prefix}asked/${m.id.value}/${hookName(hook)}"
          (m.id, hook) -> AskedRef[ans](
            b.declareResume[MiddlewareQuestionRequest, ans](nodeId)(using summon, codecs.answerCodec),
            codecs.answerCodec
          )
        }
      }
    }.toMap
    AgentNodes(
      prepared,
      model = b.declare[Unit](s"${prefix}model"),
      finish = b.declare[Unit](s"${prefix}finish"),
      collect = collect,
      callTool = b.declare[ToolTask](s"${prefix}call-tool"),
      approval = b.declareResume[ApprovalRequest, ApprovalDecision](s"${prefix}approval"),
      batch = b.dynamicJoin(s"${prefix}tool-batch", collect),
      askRefs = askRefs,
      askClient = askClient,
      askedRefs = askedRefs,
      familyLocks = familyLocks,
      familyCompensates = familyCompensates,
      backgroundCollection = backgroundCollection
    )

  private def hookName(hook: MiddlewareHook): String =
    val name = hook.toString
    s"${name.head.toLower}${name.tail}"

  /** What one agent's nodes run, for its middleware questions' resume nodes to run again with the answers given. */
  final private class AgentSteps(
    val model: (ThreadState, RunContext, Vector[GivenAnswer]) => NodeResult,
    val finish: (ThreadState, RunContext, Vector[GivenAnswer]) => NodeResult,
    val arrived: (ThreadState, RunContext, Vector[GivenAnswer]) => NodeResult,
    val pipeline: Pipeline
  )

  /** `context` with the answers `owner`'s middleware were given: a stack sees only its own agent's. */
  private def answering(owner: AgentId, context: RunContext, answers: Vector[GivenAnswer]): RunContext =
    context.withAnswers(
      answers.filter(_.agent == owner).map(g => g.middleware.value -> (g.question, g.answer)).toMap
    )

  /** The context of `owner`'s hooks: its answers, the task's snapshot, and the task's usage. */
  private def hookContext(
    owner: AgentId,
    context: RunContext,
    answers: Vector[GivenAnswer],
    state: ThreadState
  ): ModelContext =
    ModelContext(answering(owner, context, answers), state, owner)

  /**
   * Threads `text` through each owner's stack in order, each seeing the answers its own middleware were given; a
   * `Left` names the owner whose stack returned it, and a `Right` combines every update. Each hook's update is
   * checked against its own middleware's `writes` as the hook returns: an undeclared write is the outer `Left`,
   * whatever the hooks did after it, and fails the run rather than blocking or suspending it.
   */
  private def threaded(
    owners: Vector[AgentNodes],
    text: String,
    context: RunContext,
    answers: Vector[GivenAnswer],
    state: ThreadState
  )(
    hook: (MiddlewareStack, String, ModelContext, MiddlewareStack.WriteCheck) => Result[MiddlewareStack.Hooked]
  ): Either[ValidationError, Either[(AgentNodes, LLMError), (String, StateUpdate)]] =
    val check = MiddlewareStack.WriteCheck()
    val outcome =
      owners.foldLeft[Either[(AgentNodes, LLMError), (String, StateUpdate)]](Right(text -> StateUpdate.empty)) {
        (acc, owner) =>
          acc.flatMap { (t, update) =>
            hook(owner.stack, t, hookContext(owner.agent.id, context, answers, state), check).left
              .map(owner -> _)
              .map(h => h.text -> update.combine(h.update))
          }
      }
    check.failure.toLeft(outcome)

  /**
   * A tool task's `result` with the usage the task recorded committed with it: the model calls of a tool that
   * calls a model, and a child run's roll-up, which the child runner adds once, with the call's result (design 4.42).
   */
  private def withUsage(context: RunContext)(result: NodeResult): NodeResult = result match
    case NodeResult.Continue(command) =>
      NodeResult.Continue(command.withUpdate(command.update.combine(usageOf(context)).combine(countedOf(context))))
    // a suspended call may run again when answered, reattaching a child it ran: the children counted here are recorded,
    // so the child runner does not count them again
    case NodeResult.Suspend(update, question, resumeAt) =>
      NodeResult.Suspend(update.combine(usageOf(context)).combine(countedOf(context)), question, resumeAt)
    case other => other

  /** The child threads whose roll-ups the task counted, as its update to `DelegationKeys.counted`; nothing if none. */
  private def countedOf(context: RunContext): StateUpdate =
    val ids = context.usage.countedChildren
    if ids.isEmpty then StateUpdate.empty else StateUpdate.update(DelegationKeys.counted, CountedUpdate.Add(ids))

  /** The usage the task recorded, as its update to [[LoopKeys.usage]]; nothing when it recorded none. */
  private def usageOf(context: RunContext): StateUpdate =
    if context.usage.isEmpty then StateUpdate.empty
    else
      val update    = StateUpdate.update(LoopKeys.usage, context.usage.summary)
      val collected = context.usage.backgroundTokens
      if collected == 0L then update
      else update.combine(StateUpdate.update(DelegationKeys.backgroundTokens, collected))

  /**
   * The step limit of an agent whose `maxSteps` is `maxSteps` on a thread in `state`: `maxSteps`, or on a child thread
   * the cap its delegation granted, if lower (design 4.45). The cap is the child's whole life: it is compared with the
   * turn's steps, which a recovered child keeps.
   */
  private[agent] def stepLimit(maxSteps: Int, state: ThreadState): Int =
    state.get(DelegationKeys.grant).toOption.flatten.flatMap(_.stepCap).fold(maxSteps)(_.min(maxSteps))

  /** What a model step's call returns when a call of the step was refused at the token budget (#2084). */
  private case object TokenLimitStop extends LLMError:
    def message: String = "a model call was refused at the run's token budget"

  /**
   * Input and output tokens spent since admission, including this task's uncommitted calls. A background
   * collection commits its tokens with the usage it reports, so later steps can exclude them from the budget
   * even after a checkpoint restore. Both counters are cumulative and must use the same admission snapshot.
   */
  private[agent] def runTokens(state: ThreadState, context: RunContext): Result[Long] =
    def tokens(usage: UsageSummary): Long = usage.inputTokens + usage.outputTokens
    def chargeable(snapshot: ThreadState): Result[Long] =
      for
        total <- snapshot.get(LoopKeys.usage)
        collected <-
          if snapshot.isSet(DelegationKeys.backgroundTokens) then snapshot.get(DelegationKeys.backgroundTokens)
          else Right(0L)
      yield tokens(total) - collected
    for
      now   <- chargeable(state)
      start <- context.admitted.fold[Result[Long]](Right(0L))(chargeable)
    yield now - start + tokens(context.usage.budgetSummary)

  /** The fingerprint of `key`'s stored value in `state`: its encoded form's SHA-256, or `None` with no entry. */
  private def fingerprint(key: StateKey[?, ?], state: ThreadState): Option[String] =
    if state.isSet(key) then state.get(key).toOption.map(v => Sha256.hex(upickle.default.write(key.encode(v))))
    else None

  /**
   * `prior` with each of `keys` recorded for an output Block, unless the turn recorded it already: its value in
   * `state` - the snapshot the step read, before any write of this superstep - and, as the value the turn last
   * left, its fingerprint there.
   */
  private def remembered(
    prior: Map[String, PriorValue],
    keys: Iterable[StateKey[?, ?]],
    state: ThreadState
  ): Map[String, PriorValue] =
    keys.foldLeft(prior) { (recorded, key) =>
      if recorded.contains(key.id.value) then recorded
      else
        val value = if state.isSet(key) then state.get(key).toOption.map(key.encode) else None
        recorded + (key.id.value -> PriorValue(value, fingerprint(key, state)))
    }

  /**
   * `prior` with the fingerprint of each of `keys` that the turn recorded set to its value in `state`: what the
   * turn's own writes left there. A step calls it with the state its own writes produced, or - for a batch's
   * tools, which commit concurrently - with the snapshot after the batch, so a later write by anyone else, such as
   * `updateState` while the turn waits for review, no longer matches.
   */
  private def written(
    prior: Map[String, PriorValue],
    keys: Iterable[StateKey[?, ?]],
    state: ThreadState
  ): Map[String, PriorValue] =
    keys.foldLeft(prior) { (recorded, key) =>
      recorded
        .get(key.id.value)
        .fold(recorded)(p => recorded.updated(key.id.value, p.copy(written = fingerprint(key, state))))
    }

  /** The keys an update writes. */
  private def keysOf(update: StateUpdate): Vector[StateKey[?, ?]] = update.operations.map(_.key).distinct

  /**
   * The restore of every key a blocked turn recorded in `prior` that still holds what the turn left there: each to
   * its value before the turn, decoded with its codec, or its entry removed when it had none. A key someone else
   * wrote since - its fingerprint in `state` no longer the one the turn recorded - keeps that newer value: a Block
   * undoes the turn's own writes, never another's.
   */
  private def restored(
    prior: Map[String, PriorValue],
    restorable: Map[StateKeyId, StateKey[?, ?]],
    state: ThreadState
  ): Result[StateUpdate] =
    def one[A](key: StateKey[A, ?], value: Option[VersionedJson]): Result[StateUpdate] =
      value.fold[Result[Option[A]]](Right(None))(json => key.decode(json).map(Some(_))).map(StateUpdate.restore(key, _))
    prior.toVector.sortBy(_._1).foldLeft[Result[StateUpdate]](Right(StateUpdate.empty)) { case (acc, (id, recorded)) =>
      for
        done <- acc
        key <- restorable
          .get(StateKeyId(id))
          .toRight(ValidationError("tool loop", s"the turn recorded '$id', which no tool or middleware writes"))
        next <-
          if fingerprint(key, state) == recorded.written then one(key, recorded.value) else Right(StateUpdate.empty)
      yield done.combine(next)
    }

  /** The separator between the parts of a system prompt. */
  private val PromptSeparator = "\n\n"

  /**
   * The system prompt of one request: the agent's, then every middleware's sections - cacheable ones first, each
   * group in stack order - joined by blank lines. Refused when two sections share an id, when there are more than
   * [[LoopAgent.MaxPromptSections]], or when what the sections add to the prompt as sent - their text and the
   * separators between them - is over `budget` estimated tokens (four characters a token), naming every section's
   * size: a configuration error, never truncated.
   */
  private def systemPrompt(
    prompt: Option[String],
    sections: Vector[(MiddlewareId, PromptSection)],
    budget: Int
  ): Result[Option[String]] =
    def tokens(chars: Long): Long = PromptSection.estimatedTokens(chars)
    def each = sections
      .map((owner, section) => s"${owner.value}/${section.id}: ${tokens(section.text.length.toLong)}")
      .mkString(", ")
    lazy val duplicates = sections.groupBy(_._2.id).toVector.sortBy(_._1).collect {
      case (id, uses) if uses.size > 1 =>
        s"prompt section id '$id' is used more than once in one request, by middleware ${uses.map(u => s"'${u._1.value}'").distinct.mkString(", ")}"
    }
    // what the sections add to the prompt as sent - their text and a separator before each - computed from the
    // lengths, so a request over the limits is refused before anything of it is built
    lazy val added = tokens(
      sections.map(_._2.text.length.toLong).sum +
        PromptSeparator.length.toLong * (if prompt.isDefined then sections.size else (sections.size - 1).max(0))
    )
    if sections.size > LoopAgent.MaxPromptSections then
      Left(
        ValidationError(
          "prompt sections",
          s"the request has ${sections.size} prompt sections, over the limit of ${LoopAgent.MaxPromptSections}"
        )
      )
    else if duplicates.nonEmpty then Left(ValidationError("prompt sections", duplicates.toList))
    else if added > budget then
      Left(
        ValidationError(
          "prompt sections",
          s"the request's prompt sections add $added estimated tokens to the prompt sent, separators included, over the agent's maxPromptSectionTokens of $budget ($each)"
        )
      )
    else
      val (cacheable, rest) = sections.map(_._2).partition(_.cacheable)
      val parts             = prompt.toVector ++ (cacheable ++ rest).map(_.text)
      Right(Option.when(parts.nonEmpty)(parts.mkString(PromptSeparator)))

  /**
   * Suspends the asking task at the resume node of `owner`'s middleware that asked, for `hook`. Nothing of
   * the step is committed - only `update`, the usage of model calls the hooks made before the question - and the
   * task runs again from the start once answered. A question from a middleware the stack does not hold
   * as asking - one asked through another middleware's instance - fails the run.
   */
  private def askedSuspend(
    owner: AgentNodes,
    asked: MiddlewareAsked,
    hook: MiddlewareHook,
    answers: Vector[GivenAnswer],
    input: Option[AgentInput],
    update: StateUpdate
  ): NodeResult =
    owner.askedRefs.get((asked.middleware, hook)) match
      case Some(ref) =>
        ref.suspend(
          MiddlewareQuestionRequest(
            owner.agent.id,
            asked.middleware,
            hook,
            asked.question,
            input,
            None,
            false,
            answers
          ),
          update
        )
      case None =>
        NodeResult.Fail(
          ValidationError(
            "middleware question",
            s"middleware '${asked.middleware.value}' asked a question, and agent '${owner.agent.id.value}' has no asking middleware of that id"
          )
        )

  private def assemble(
    id: String,
    version: String,
    root: AgentId,
    prepared: Vector[Prepared],
    tracing: Option[org.llm4s.trace.Tracing],
    offering: Set[AgentId],
    backgroundCollection: Boolean
  ): Result[ToolLoop] =
    val messages = Messages.key
    val b        = GraphBuilder(id, version)
    // the runtime's key on a child thread (design 4.42): written only by the child runner, never by a node
    b.stateKey(DelegationKeys.priorUsage)
    b.stateKey(DelegationKeys.input)
    b.stateKey(DelegationKeys.timedOut)
    b.stateKey(DelegationKeys.grant)
    if backgroundCollection then
      b.stateKey(DelegationKeys.collected)
      b.stateKey(DelegationKeys.backgroundTokens)
    val locking = prepared.exists(_.tools.tools.exists(_.spec.locksOf.isDefined))
    // whether any agent's tool declares a compensation: the journal is then part of the graph (#2454)
    val compensating = prepared.exists(_.tools.tools.exists(_.spec.compensation.isDefined))
    val agents = prepared
      .map(p => p.agent.id -> declare(b, p, locking, compensating, offering(p.agent.id), backgroundCollection))
      .toMap
    val journalWrites: Set[StateKey[?, ?]] = if compensating then Set(Compensations.journal) else Set.empty
    // A turn's input clears the journal, so that it holds the latest turn's calls only - on every path that commits,
    // an input Block included: a turn refused at its input must not leave the turn before it to be compensated in
    // its place. The key is removed, not emptied, so the thread restores into a family without it again. Nothing is
    // written to a thread that holds no journal, nor by a graph without the key.
    def journalReset(state: ThreadState): StateUpdate =
      if compensating then Compensations.cleared(state) else StateUpdate.empty
    // whether a transfer keeps the context, by (source, target)
    val preserves = prepared.flatMap(p => p.agent.handoffs.map(h => (p.agent.id, h.target) -> h.preserveContext)).toMap
    // every key a tool or middleware of the family may write: the input and the finish write them all
    val family = Family(agents.values.flatMap(_.harnessWrites).toSet)
    val steps =
      prepared.map(p => p.agent.id -> implement(b, agents(p.agent.id), agents, root, preserves, family, tracing)).toMap

    // The turn's query was admitted before the turn was stored when its input records so (#2854): the step then counts
    // what the admission stages counted, and blocks the turn in the name of the stage that refused it, with no
    // query to run anything on. An owner whose admission the input does not record - the turn was stored before the
    // agent saw it, or the thread changed agent since - is admitted here, before any beforeAgent.
    //
    // An input Block (an admission's refusal, a beforeAgent `Left`, or a blank query) stores nothing of the turn: the
    // run ends as a finished failure, committing only a new thread's seed - its imported history and the root as active
    // agent - and the usage of the hooks' own model calls. A middleware question stores nothing else either: the input runs
    // again, with the answers, once it is answered. The hooks' updates commit with the input, so the turn's first
    // model call sees them, and the turn records each key's value before them, for an output Block to restore.
    def inputStep(in: AgentInput, state: ThreadState, context: RunContext, answers: Vector[GivenAnswer]): NodeResult =
      val taskId = context.position.taskId.value
      val outcome = for
        active   <- state.get(LoopKeys.activeAgent)
        history  <- state.get(messages)
        transfer <- state.get(LoopKeys.transfer)
        start <- active match
          case None =>
            imported(in.history, history, taskId).map(seed => root -> seed.update(LoopKeys.activeAgent, root))
          case Some(current) =>
            if in.history.nonEmpty then Left(ValidationError("history", "history is imported only into a new thread"))
            else Right(current -> Command.empty)
        (agentId, seeded) = start
        nodes <- agents
          .get(agentId)
          .toRight(ValidationError("tool loop", s"the thread's agent '${agentId.value}' is not in this loop"))
      yield
        // the root's boundary hooks guard the whole family; the active agent's own run inside them
        val owners = if agentId == root then Vector(nodes) else Vector(agents(root), nodes)
        // once: when the step runs again with a middleware's answers, the first run has committed them
        if answers.isEmpty then
          in.admission.foreach(a => hookContext(root, context, answers, state).countAdmitted(a.usage, a.calls))
        def blocked(error: LLMError) =
          boundary(
            error,
            seeded.update.combine(usageOf(context)).combine(journalReset(state)),
            context,
            GuardrailPhase.Input
          )
        // the stacks the input does not record as admitted, each on the query the one before returned
        def admitted: Either[LLMError, String] =
          owners.filterNot(o => in.admittedBy(o.agent.id)).foldLeft[Either[LLMError, String]](Right(in.query)) {
            (query, owner) =>
              query.flatMap { text =>
                val hook = hookContext(owner.agent.id, context, answers, state)
                owner.stack.admit(text, AdmissionContext.within(hook, owner.agent.id))
              }
          }
        // a stored or queued input is checked here too: every text that reaches the model is one the stages saw
        Either
          .cond(!AgentInput.textInMedia(in), (), AgentInput.textInMediaError)
          .flatMap(_ => in.refusedBy.map(GuardrailBlocked(_, None)).toLeft(()))
          .flatMap(_ => admitted) match
          case Left(error) => blocked(error)
          case Right(query) if query.trim.isEmpty =>
            blocked(ValidationError("query", "admit returned a blank query"))
          case Right(query) =>
            // what a middleware question keeps to run the step again with: the query as admitted, by every owner,
            // so no stage runs twice; what the stages counted before the turn was stored is committed by then
            val prior = in.admission.getOrElse(Admission(Vector.empty))
            val kept = in
              .withQuery(query)
              .withAdmission(prior.withAgents((prior.agents ++ owners.map(_.agent.id)).distinct))
            beforeAgentStep(kept, owners, nodes, agentId, seeded, transfer, state, context, answers)
      outcome.fold(NodeResult.Fail(_), identity)

    // The admitted query through every owner's beforeAgent, then the turn's first route.
    def beforeAgentStep(
      in: AgentInput,
      owners: Vector[AgentNodes],
      nodes: AgentNodes,
      agentId: AgentId,
      seeded: Command,
      transfer: Option[Transfer],
      state: ThreadState,
      context: RunContext,
      answers: Vector[GivenAnswer]
    ): NodeResult =
      val taskId = context.position.taskId.value
      threaded(owners, in.query, context, answers, state)(_.beforeAgent(_, _, _)) match
        case Left(undeclared) => NodeResult.Fail(undeclared)
        case Right(Left((owner, asked: MiddlewareAsked))) =>
          askedSuspend(owner, asked, MiddlewareHook.BeforeAgent, answers, Some(in), usageOf(context))
        case Right(Left((_, error))) =>
          boundary(
            error,
            seeded.update.combine(usageOf(context)).combine(journalReset(state)),
            context,
            GuardrailPhase.Input
          )
        case Right(Right((transformed, _))) if transformed.trim.isEmpty =>
          // stored, a blank query would fail every model call and every recover after it
          boundary(
            ValidationError("query", "beforeAgent returned a blank query"),
            seeded.update.combine(usageOf(context)).combine(journalReset(state)),
            context,
            GuardrailPhase.Input
          )
        case Right(Right((transformed, hooks))) =>
          // the hooks' keys as they were, and as the hooks leave them: an output Block restores only the latter
          state.applyUpdate(hooks) match
            case Left(failed) => NodeResult.Fail(failed)
            case Right(after) =>
              val keys  = keysOf(hooks)
              val prior = written(remembered(Map.empty, keys, state), keys, after)
              NodeResult.Continue(
                // and no call of it recorded for compensation: the journal holds the latest turn's calls (#2454)
                Command(
                  seeded.update.combine(hooks).combine(usageOf(context)).combine(journalReset(state)),
                  seeded.routes
                )
                  // a new turn: no child of it has been counted yet
                  .update(DelegationKeys.counted, CountedUpdate.Reset)
                  .update(
                    messages,
                    MessageUpdate.Append(StoredMessage(s"$taskId/user", UserMessage(userParts(transformed, in.media))))
                  )
                  .update(LoopKeys.turn, TurnState(0, None, Some(agentId), transfer, prior))
                  .goto(nodes.model)
              )

    // the query's text, then the media sent with it (#3153); an all-media turn has no text part
    def userParts(text: String, media: Vector[ContentPart]): Vector[ContentPart] =
      (if text.trim.isEmpty then Vector.empty else Vector(ContentPart.Text(text))) ++ media

    val input = b.node[AgentInput]("input", writes = inputWrites ++ family.writes ++ journalWrites) {
      (in, state, context) => inputStep(in, state, context, Vector.empty)
    }

    /** A middleware question's resume node: the asking task's step again, with every answer given so far. */
    def implementAsked[A](owner: AgentNodes, hook: MiddlewareHook, asked: AskedRef[A]): Unit =
      val writes = hook match
        // a handoff target's hooks asked at the handoff retract the turn from here, the transfer included (#3312)
        case MiddlewareHook.BeforeAgent   => inputWrites ++ family.writes ++ journalWrites + LoopKeys.transfer
        case MiddlewareHook.WrapModelCall =>
          // the model step again: with a response format, it may retract the turn, as the finish does
          owner.modelWrites ++
            (if owner.agent.output.isDefined || owner.agent.handoffs.nonEmpty then family.writes else Set.empty)
        case MiddlewareHook.WrapToolCall => owner.callWrites
        case MiddlewareHook.AfterAgent   => finishWrites ++ family.writes
      b.implement(asked.ref.node, writes = writes) { (resumed, state, context) =>
        val request = resumed.question
        val answers = request.answered :+
          GivenAnswer(owner.agent.id, request.middleware, request.question, asked.answerJson(resumed.answer))
        def missing(what: String) =
          NodeResult.Fail(ValidationError("middleware question", s"the question holds no $what to run again"))
        hook match
          // no input: a handoff target's hooks asked at the handoff (#3312), which run again on the stored query
          case MiddlewareHook.BeforeAgent =>
            request.input.fold(steps(owner.agent.id).arrived(state, context, answers))(
              inputStep(_, state, context, answers)
            )
          case MiddlewareHook.WrapModelCall => steps(owner.agent.id).model(state, context, answers)
          case MiddlewareHook.WrapToolCall =>
            request.call.fold(missing("tool call")) { task =>
              // a tool call again: the usage its task records commits with its result, as the call-tool node's does
              val pipeline = steps(owner.agent.id).pipeline
              val knowing  = pipeline.reviewed(task.call, context)
              withUsage(context)(
                pipeline.resumed(state, task.call, knowing)(
                  pipeline.reasked(task, request.approved, state, knowing, answers)
                )
              )
            }
          // the answer is the active agent's: a root middleware asks about a handoff target's answer too
          case MiddlewareHook.AfterAgent =>
            state
              .get(LoopKeys.activeAgent)
              .fold(NodeResult.Fail(_), active => steps(active.getOrElse(root)).finish(state, context, answers))
      }
    agents.values.foreach(owner =>
      owner.askedRefs.foreach { case ((_, hook), asked) => implementAsked(owner, hook, asked) }
    )

    b.compile(input) { state =>
      for
        turn    <- state.get(LoopKeys.turn)
        active  <- state.get(LoopKeys.activeAgent)
        outcome <- turn.outcome.toRight(ValidationError("tool loop", "the run ended without an outcome"))
      yield TurnOutput(outcome, active.getOrElse(root))
    }.map(_.withOutcome(ToolLoop.settled).withProceedOnlyBreakpoints)
      .map { graph =>
        val all = agents.values.toVector
        def asked(owner: AgentNodes, hook: MiddlewareHook): Set[NodeId] =
          owner.askedRefs.collect { case ((_, h), ref) if h == hook => ref.ref.node.id }.toSet
        // the nodes that continue each agent's model, tool and finish steps after a review
        val continuations = all.flatMap { owner =>
          val agent = owner.agent.id
          val rootsAfterAgent =
            if agent == root then Set.empty[NodeId] else asked(agents(root), MiddlewareHook.AfterAgent)
          Vector(
            (agent, AgentNode.Model) -> asked(owner, MiddlewareHook.WrapModelCall),
            (agent, AgentNode.Tool) -> (asked(owner, MiddlewareHook.WrapToolCall) ++
              owner.askRefs.values.map(_.node.id) ++ owner.askClient.map(_.node.id) + owner.approval.node.id),
            (agent, AgentNode.Finish) -> (asked(owner, MiddlewareHook.AfterAgent) ++ rootsAfterAgent)
          )
        }.toMap
        new ToolLoop(
          graph,
          agents(root).approval,
          all.map(_.approval.node.id).toSet,
          all.flatMap(_.askRefs.values.map(_.node.id)).toSet,
          all
            .flatMap { owner =>
              owner.asking.filter(t => DelegatedQuestion.asks(t.spec)).flatMap(t => owner.askRefs.get(t.spec.name))
            }
            .map(_.node.id)
            .toSet,
          all.flatMap(_.askedRefs.values.map(_.ref.node.id)).toSet,
          all.map(_.callTool.id).toSet,
          continuations,
          // every node that runs a model call: each agent's model node and its `wrapModelCall` question nodes,
          // where a model call resumed after a middleware question runs
          prepared.map(p => ToolLoop.modelNode(p.agent.id)).toSet ++
            all.flatMap(owner => asked(owner, MiddlewareHook.WrapModelCall)),
          root,
          prepared.map(p => p.agent.id -> p.stack).toMap,
          prepared.map(p => p.agent.id -> p.tools).toMap,
          compensating,
          prepared.map(p => p.agent.id -> p.offered).toMap,
          all.flatMap(owner => owner.askClient.map(owner.agent.id -> _.node.id)).toMap
        )
      }

  /**
   * The appends that seed a new thread with `history`, each message's id derived from the input
   * task. Refused when the thread already has messages, when `history` holds a system message -
   * prompts belong to agents - or when it is not a valid conversation.
   */
  private def imported(history: Vector[Message], stored: Vector[StoredMessage], taskId: String): Result[Command] =
    if history.isEmpty then Right(Command.empty)
    else if stored.nonEmpty then Left(ValidationError("history", "history is imported only into a new thread"))
    else if history.exists { case _: SystemMessage => true; case _ => false } then
      Left(ValidationError("history", "system messages are not imported; prompts belong to agents"))
    else
      Message.validateConversation(history.toList).flatMap(_ => ToolResultRule.check(history)).map { _ =>
        history.zipWithIndex.foldLeft(Command.empty) { case (command, (message, i)) =>
          command.update(Messages.key, MessageUpdate.Append(StoredMessage(s"$taskId/history/$i", message)))
        }
      }

  /** Implements one agent's nodes on the shared builder; returns their steps, for its middleware questions. */
  private def implement(
    b: GraphBuilder,
    nodes: AgentNodes,
    family: Map[AgentId, AgentNodes],
    root: AgentId,
    preserves: Map[(AgentId, AgentId), Boolean],
    harness: Family,
    tracing: Option[org.llm4s.trace.Tracing]
  ): AgentSteps =
    // the run's spans exist only when the agent traces its runs; tool content only to a tracer that records it
    val content  = tracing.filter(_.capturesContent)
    val messages = Messages.key
    val agent    = nodes.agent
    val tools    = nodes.tools
    val stack    = nodes.stack
    // this agent's afterAgent stack, then - for a handoff target - the root's, which guards the whole family
    val boundaryOwners = if agent.id == root then Vector(nodes) else Vector(nodes, family(root))
    // a streamed answer is held until finish has run every afterAgent on it when one of them guards it (#3231)
    val holdAnswer = boundaryOwners.exists(_.stack.ordered.exists(_.guardsAnswer))
    // the batch's lock schedule, as the model step recorded it: none for an agent without locks
    def scheduledWith(state: ThreadState): LockSchedule =
      nodes.queueKey.flatMap(key => state.get(key).toOption).getOrElse(LockSchedule.empty)

    val pipeline =
      Pipeline(
        agent.id,
        agent.maxSteps,
        tools,
        stack,
        nodes.approval,
        nodes.askRefs,
        nodes.askClient,
        nodes.askedRefs,
        scheduledWith,
        content
      )
    val callWrites = nodes.callWrites

    b.implement(nodes.callTool, writes = callWrites) { (task, state, context) =>
      withUsage(context) {
        pipeline.resolve(task.call.name, context) match
          case None       => pipeline.error(task, s"Unknown tool '${task.call.name}'", context)
          case Some(tool) => pipeline.admit(tool, task, state, context)
      }
    }

    b.implement(nodes.approval.node, writes = callWrites) { (resumed, state, context) =>
      val knowing = pipeline.reviewed(resumed.question.call, context)
      withUsage(context)(pipeline.resumed(state, resumed.question.call, knowing)(approval(resumed, state, knowing)))
    }

    def approval(resumed: Resumed[ApprovalRequest, ApprovalDecision], state: ThreadState, context: RunContext) =
      val request = resumed.question
      val task    = ToolTask(request.assistantMessageId, request.call, request.idempotencyKey)
      resumed.answer match
        case ApprovalDecision.Approve        => pipeline.approved(task, request.call, state, context, request.answered)
        case ApprovalDecision.Reject(reason) => pipeline.rejected(task, reason, context)
        // the call was scheduled with its proposed locks: an edit that would take a lock they do not cover
        // could run it out of order with a call of its batch that has committed or runs beside it, so it is
        // refused, the call unrun and its stored arguments unchanged
        case ApprovalDecision.Edit(arguments)
            if !pipeline.locksCovered(request.call, arguments, scheduledWith(state)) =>
          pipeline.error(task, ToolLoop.EditTakesLocks, context)
        case ApprovalDecision.Edit(arguments) =>
          val edit = StateUpdate.update(
            messages,
            MessageUpdate.EditToolCall(request.assistantMessageId, request.call.id, arguments)
          )
          pipeline.approved(task, request.call.withArguments(arguments), state, context, request.answered) match
            case NodeResult.Continue(command) =>
              NodeResult.Continue(command.withUpdate(edit.combine(command.update)))
            case NodeResult.Suspend(update, q, resume) => NodeResult.Suspend(edit.combine(update), q, resume)
            case failed                                => failed

    nodes.asking.foreach { tool =>
      b.implement(nodes.askRefs(tool.spec.name).node, writes = callWrites) { (resumed, state, context) =>
        withUsage(context)(
          pipeline.resumed(state, resumed.question.call, context)(
            pipeline.answered(tool, resumed.question, resumed.answer, state, context)
          )
        )
      }
    }

    // a client's answer needs no more than the stored call, so the request that brings it need not repeat the tool
    nodes.askClient.foreach { ref =>
      b.implement(ref.node, writes = callWrites) { (resumed, state, context) =>
        val tool    = ClientTool.named(resumed.question.call.name)
        val knowing = context.withClientTool(tool)
        withUsage(context)(
          pipeline.resumed(state, resumed.question.call, knowing)(
            pipeline.answered(tool, resumed.question, resumed.answer, state, knowing)
          )
        )
      }
    }

    // this agent's handoff tool names, to their targets' nodes
    val handoffs: Map[String, AgentNodes] =
      agent.handoffs.map(h => HandoffTools.toolName(h.target) -> family(h.target)).toMap

    /** What a tool of this agent may write, by name: the keys a batch calling it may change. */
    def batchWrites(calls: Vector[ToolCall]): Set[StateKey[?, ?]] =
      calls.flatMap(c => tools.get(c.name).toVector.flatMap(_.writes)).toSet ++ stack.writes

    /**
     * The model's answer stored with the wrappers' `update` and the step's usage, and routed: to finish, to its
     * tool calls, or to a handoff. The turn records the value before this step of each key the step's wrappers
     * write and, for a batch, of each key its tools and tool wrappers may write - here, in the one model task,
     * from the snapshot its batch also reads - for an output Block to restore.
     */
    def stored(
      turn: TurnState,
      completion: Completion,
      update: StateUpdate,
      state: ThreadState,
      after: ThreadState,
      context: RunContext
    ): NodeResult =
      val assistant = completion.message
      val taskId    = context.position.taskId.value
      val stored    = StoredMessage(ToolLoop.assistantMessageId(taskId), assistant)
      def appended(
        batch: Set[StateKey[?, ?]],
        hooked: Map[String, PriorValue] => Map[String, PriorValue] = identity
      ) =
        val prior =
          hooked(written(remembered(turn.priorValues, keysOf(update) ++ batch, state), keysOf(update), after))
        Command(update.combine(usageOf(context)), Nil)
          .update(messages, MessageUpdate.Append(stored))
          .update(
            LoopKeys.turn,
            turn
              .withSteps(turn.steps + 1)
              .withPriorValues(prior)
              .withCut(completion.finishReason == FinishReason.Length)
          )
      val calls = assistant.toolCalls.toVector
      def toolMessage(call: ToolCall, content: String) =
        MessageUpdate.Append(StoredMessage(s"$taskId/tool/${call.id}", ToolMessage(content, call.id)))
      calls.filter(c => handoffs.contains(c.name)) match
        case none if none.isEmpty =>
          if calls.isEmpty then NodeResult.Continue(appended(Set.empty).goto(nodes.finish))
          else
            NodeResult.Continue {
              // the batch is scheduled once, with the locks its calls have now: they are recorded, so a later
              // round, a resume or a recover - even under a rebuilt agent whose lock functions changed - keeps
              // this order; a call whose locks conflict with an earlier call's waits for collect to run it
              val tasks        = calls.map(issued(stored.id, _, context))
              val schedule     = pipeline.schedule(tasks)
              val (now, later) = pipeline.scheduled(tasks, schedule)
              val batch        = appended(batchWrites(calls))
              // a batch with no lock records nothing: collect then finds no schedule, and nothing waits
              nodes.queueKey
                .filter(_ => schedule.needsRecording)
                .fold(batch)(key => batch.update(key, schedule.withWaiting(later)))
                .fanOut(nodes.batch, nodes.callTool, now)
            }
        case Vector(transfer) if calls.size == 1 =>
          val target = handoffs(transfer.name)
          // built once the target's admission and beforeAgent hooks have run, so the usage it commits counts their
          // model calls (a judge's), and the target's model step is checked against the budget with them; `hooked`
          // adds the keys the target's hooks wrote to what the turn records for an output Block to restore
          def handedOff(hooked: Map[String, PriorValue] => Map[String, PriorValue]) = appended(Set.empty, hooked)
            .update(messages, toolMessage(transfer, HandoffTools.transferred(target.agent.id)))
            .update(LoopKeys.activeAgent, target.agent.id)
            .update(LoopKeys.transfer, Some(Transfer(agent.id, target.agent.id, stored.id)))
            .goto(target.model)
          // a judge's call refused at the token budget: the guardrail never ran, so the turn ends at its limit,
          // as a model call refused there does, not Blocked (#3245)
          def atLimit = NodeResult.Continue(
            Command(usageOf(context), Nil).update(
              LoopKeys.turn,
              turn.withOutcome(Some(TurnOutcome.TokenLimitReached)).withPriorValues(Map.empty)
            )
          )
          def refused(error: LLMError) =
            state
              .get(messages)
              .flatMap(retraction(_, turn, state, context))
              .fold(NodeResult.Fail(_), boundary(error, _, context, GuardrailPhase.Input))
          def handed() = AgentEvents.HandedOff.emit(context, events.HandedOff(agent.id.value, target.agent.id.value))
          // the target's admission stages run on the turn's query before its model sees it (#3245)
          targetAdmission(target, turn, state, context) match
            case Left(_) if context.usage.refused => atLimit
            case Left(error)                      => refused(error)
            case Right(rewritten)                 =>
              // the handoff, with the query as the target's admission left it, or as its hooks then rewrote it
              def admitted(
                hooked: Map[String, PriorValue] => Map[String, PriorValue],
                hooks: StateUpdate,
                query: Option[(String, String)]
              ) =
                val command = handedOff(hooked)
                val all     = command.withUpdate(command.update.combine(hooks))
                query.orElse(rewritten).fold(all)((id, text) => requeried(all, id, text, state))
              if !arrives(target.agent.id, turn) then
                handed()
                NodeResult.Continue(admitted(identity, StateUpdate.empty, None))
              else
                // then its beforeAgent hooks, on the thread as the handoff leaves it (#3312) - but for the step's usage,
                // which the context still holds uncommitted: a hook's accounted call counts each token once
                val handoff = admitted(identity, StateUpdate.empty, None).update
                state.applyUpdate(new StateUpdate(handoff.operations.filterNot(_.key == LoopKeys.usage))) match
                  case Left(failed) => NodeResult.Fail(failed)
                  case Right(handoffState) =>
                    arrival(target, handoffState, context, Vector.empty)(
                      // a question commits the handoff: the answer runs the target's hooks again, then its model
                      asked = (owner, question) =>
                        handed()
                        val handoff = admitted(identity, StateUpdate.empty, None).update
                        askedSuspend(owner, question, MiddlewareHook.BeforeAgent, Vector.empty, None, handoff)
                      ,
                      atLimit = atLimit,
                      refused = refused,
                      passed = (hooks, hooked, query) =>
                        handed()
                        NodeResult.Continue(admitted(hooked, hooks, query))
                    )
        case _ =>
          // a handoff with other calls, or several: nothing runs, every call gets the rule as its error
          // cut, for a tool that bounds its errors (the task tools, design 4.44), as every recorded error is
          def error(call: ToolCall) =
            ujson
              .Obj("error" -> ToolErrors.recorded(nodes.tools.get(call.name), HandoffTools.MixedBatch, isError = true))
              .render()
          calls.filterNot(c => handoffs.contains(c.name)).foreach(c => pipeline.refusedInBatch(c, error(c), context))
          NodeResult.Continue(
            calls
              .foldLeft(appended(Set.empty))((command, c) => command.update(messages, toolMessage(c, error(c))))
              .goto(nodes.model)
          )

    /**
     * The target's admission stages on the turn's query, at a handoff (#3245): the input step admitted the query for
     * the root and the agent the turn started with only, so a target's input guardrails would otherwise first see a
     * query on the next turn. `Right(None)` when they pass it unchanged, or the target already admitted it (the root,
     * or the agent the turn started with); `Right(Some((id, text)))` when they rewrite it, the stored user message to
     * replace; a `Left` refuses it, and the handoff then retracts the turn as an output Block does. The target's
     * `beforeAgent` hooks run after it ([[arrival]], #3312), as at the start of a turn.
     */
    def targetAdmission(
      target: AgentNodes,
      turn: TurnState,
      state: ThreadState,
      context: RunContext
    ): Result[Option[(String, String)]] =
      if !arrives(target.agent.id, turn) then Right(None)
      else
        state.get(messages).flatMap { history =>
          history.reverseIterator
            .collectFirst { case StoredMessage(id, user: UserMessage) => id -> user.content }
            .fold[Result[Option[(String, String)]]](Right(None)) { (id, query) =>
              val hook = hookContext(target.agent.id, context, Vector.empty, state)
              target.stack.admit(query, AdmissionContext.within(hook, target.agent.id)).flatMap { text =>
                if text.trim.isEmpty then Left(ValidationError("query", "admit returned a blank query"))
                else Right(Option.when(text != query)(id -> text))
              }
            }
        }

    /**
     * Whether a handoff to `target` runs its admission and `beforeAgent` hooks on the turn's query: not when it is the
     * root or the agent the turn started with, whose stacks the input step already ran on it.
     */
    def arrives(target: AgentId, turn: TurnState): Boolean =
      target != root && !turn.startAgent.contains(target)

    /** `command` with the stored user message `id` given `text`: its images and documents stay, in order. */
    def requeried(command: Command, id: String, text: String, state: ThreadState): Command =
      val media = state
        .get(messages)
        .toOption
        .flatMap(_.find(_.id == id))
        .collect { case StoredMessage(_, um: UserMessage) => um.parts.filter(ContentPart.isMedia).toVector }
        .getOrElse(Vector.empty)
      command.update(
        messages,
        MessageUpdate.Replace(id, StoredMessage(id, UserMessage(ContentPart.Text(text) +: media)))
      )

    /**
     * A handoff target's `beforeAgent` hooks on the turn's stored query, at the handoff (#3312): after its admission
     * stages, as at the start of a turn, and before its model's first step. `handed` is the thread as the handoff
     * leaves it - the source's answer and the transfer stored, the target active - which is what the hooks read.
     *
     * A question (`asked`) suspends the turn with the handoff committed: once answered, the target's hooks run again,
     * with the answers, from the question's resume node, and then its model. A `Left` or a blank query is `refused`,
     * retracting the turn, the handoff included, as the target's admission refusing it does; one from a hook's own
     * model call refused at the token budget ends the turn at its limit (`atLimit`). Otherwise `passed` gets the
     * hooks' update, what to add to the turn's prior values for an output Block to restore their keys, and the
     * stored message to rewrite when the hooks changed its text.
     */
    def arrival(target: AgentNodes, handed: ThreadState, context: RunContext, answers: Vector[GivenAnswer])(
      asked: (AgentNodes, MiddlewareAsked) => NodeResult,
      atLimit: => NodeResult,
      refused: LLMError => NodeResult,
      passed: (StateUpdate, Map[String, PriorValue] => Map[String, PriorValue], Option[(String, String)]) => NodeResult
    ): NodeResult =
      handed.get(messages) match
        case Left(failed) => NodeResult.Fail(failed)
        case Right(history) =>
          history.reverseIterator.collectFirst { case StoredMessage(id, user: UserMessage) => id -> user.content } match
            case None => passed(StateUpdate.empty, identity, None)
            case Some((id, query)) =>
              threaded(Vector(target), query, context, answers, handed)(_.beforeAgent(_, _, _)) match
                case Left(undeclared)                                => NodeResult.Fail(undeclared)
                case Right(Left((owner, question: MiddlewareAsked))) => asked(owner, question)
                case Right(Left(_)) if context.usage.refused         => atLimit
                case Right(Left((_, error)))                         => refused(error)
                case Right(Right((text, _))) if text.trim.isEmpty =>
                  refused(ValidationError("query", "beforeAgent returned a blank query"))
                case Right(Right((text, hooks))) =>
                  handed.applyUpdate(hooks) match
                    case Left(failed) => NodeResult.Fail(failed)
                    case Right(after) =>
                      val keys = keysOf(hooks)
                      passed(
                        hooks,
                        prior => written(remembered(prior, keys, handed), keys, after),
                        Option.when(text != query)(id -> text)
                      )

    /**
     * The target's hooks again once a question they asked at the handoff is answered (#3312): the handoff is
     * stored, so a refusal retracts the turn from the thread as it now is, and a pass goes on to the target's model.
     */
    def arrived(state: ThreadState, context: RunContext, answers: Vector[GivenAnswer]): NodeResult =
      state.get(LoopKeys.turn) match
        case Left(failed) => NodeResult.Fail(failed)
        case Right(turn) =>
          def refused(error: LLMError) =
            state
              .get(messages)
              .flatMap(retraction(_, turn, state, context))
              .fold(NodeResult.Fail(_), boundary(error, _, context, GuardrailPhase.Input))
          arrival(nodes, state, context, answers)(
            asked = (owner, question) =>
              askedSuspend(owner, question, MiddlewareHook.BeforeAgent, answers, None, usageOf(context)),
            atLimit = NodeResult.Continue(
              Command(usageOf(context), Nil).update(
                LoopKeys.turn,
                turn.withOutcome(Some(TurnOutcome.TokenLimitReached)).withPriorValues(Map.empty)
              )
            ),
            refused = refused,
            passed = (hooks, hooked, query) =>
              val command = Command(hooks.combine(usageOf(context)), Nil)
                .update(LoopKeys.turn, turn.withPriorValues(hooked(turn.priorValues)))
                .goto(nodes.model)
              NodeResult.Continue(query.fold(command)((id, text) => requeried(command, id, text, state)))
          )

    /**
     * What a Block that ends the turn commits: every key the turn wrote back to its value before the turn
     * (design §4.22), the turn's messages removed, the agent and transfer the turn started with restored, and the
     * task's usage kept. An output Block and a response format's second invalid answer (design 4.26) both commit
     * it. A prior value that does not decode is `Left`, which fails the run rather than leave the blocked turn's
     * value in place.
     */
    def retraction(
      history: Vector[StoredMessage],
      turn: TurnState,
      state: ThreadState,
      context: RunContext
    ): Result[StateUpdate] =
      val removeTurn = history.reverseIterator
        .collectFirst { case StoredMessage(id, _: UserMessage) => id }
        .fold(StateUpdate.empty)(id => StateUpdate.update(messages, MessageUpdate.RemoveTurn(id)))
      val rolledBack = turn.startAgent.fold(removeTurn)(agentId =>
        removeTurn
          .combine(StateUpdate.update(LoopKeys.activeAgent, agentId))
          .combine(StateUpdate.update(LoopKeys.transfer, turn.startTransfer))
      )
      restored(turn.priorValues, harness.byId, state).map(
        _.combine(rolledBack)
          .combine(StateUpdate.update(LoopKeys.turn, turn.withPriorValues(Map.empty)))
          .combine(usageOf(context))
      )

    /**
     * One model step. Every middleware's prompt sections join the agent's system prompt, from the snapshot; the
     * request runs through every `wrapModelCall`, and every provider call `next` makes is counted in the task's
     * usage and announced with `ModelCallCompleted`, whichever response the wrappers return.
     */
    def modelStep(state: ThreadState, context: RunContext, answers: Vector[GivenAnswer]): NodeResult =
      // at a limit the turn ends here: no route, so the run completes without calling the model
      def ended(turn: TurnState, outcome: TurnOutcome): Result[NodeResult] =
        Right(
          NodeResult.Continue(
            Command.empty.update(LoopKeys.turn, turn.withOutcome(Some(outcome)).withPriorValues(Map.empty))
          )
        )
      val outcome = state.get(LoopKeys.turn).flatMap { turn =>
        if turn.steps >= ToolLoop.stepLimit(agent.maxSteps, state) then ended(turn, TurnOutcome.StepLimitReached)
        else
          context.config.budgets.maxTokens match
            case None => modelCall(turn, state, context, answers)
            case Some(budget) =>
              runTokens(state, context).flatMap { used =>
                if used >= budget then ended(turn, TurnOutcome.TokenLimitReached)
                else modelCall(turn, state, context, answers)
              }
      }
      outcome.fold(NodeResult.Fail(_), identity)

    /** One model call of the step, once neither the step limit nor the token budget ended the turn. */
    def modelCall(
      turn: TurnState,
      state: ThreadState,
      context: RunContext,
      answers: Vector[GivenAnswer]
    ): Result[NodeResult] =
      val hooks = hookContext(agent.id, context, answers, state)
      // a call refused at the token budget ends the turn as the step check does, keeping the usage of the calls made
      // before it (#2084)
      def limitReached: NodeResult =
        NodeResult.Continue(
          Command(usageOf(context), Nil)
            .update(LoopKeys.turn, turn.withOutcome(Some(TurnOutcome.TokenLimitReached)).withPriorValues(Map.empty))
        )
      val prepared = for
        history  <- state.get(messages)
        _        <- Message.validateConversation(history.map(_.message).toList)
        transfer <- state.get(LoopKeys.transfer)
        view     <- sent(agent.id, history, transfer, root, preserves)
        sections <- stack.promptSections(hooks)
        // the response format's section is the loop's own, counted against the same budget as every other
        system <- systemPrompt(
          agent.systemPrompt,
          sections ++ agent.output.map(OutputFormat.Owner -> _.section),
          agent.maxPromptSectionTokens
        )
      yield
        val request = ModelRequest(
          view,
          // the run's client tools after the agent's own, when this agent can offer them (RFC 0017)
          if nodes.askClient.isDefined then nodes.offered.offering(context.clientTools) else nodes.offered,
          system
        )
        val attempts = AtomicInteger(0)
        // every wrapper's update is checked as it returns, so one in a discarded response fails the run too
        val check = MiddlewareStack.WriteCheck()
        // one request through every wrapper; each provider call is counted in the task's usage as it returns
        def call(req: ModelRequest): Result[ModelResponse] =
          val result = stack.wrapModelCall(req, hooks, check) { r =>
            // every call is checked against the token budget, also a wrapper's second one (#2084)
            hooks.admitted {
              val (called, took) =
                ModelContext.timed(callModel(agent.model, agent.id, context, attempts, holdAnswer, tracing)(r))
              called.map { (completion, attempt) =>
                hooks.recordCall(
                  completion,
                  attempt,
                  r.sentMessages,
                  ModelContext.definitions(r.tools.toolFunctions, agent.model.responseFormat(r.tools)),
                  agent.model.providerId,
                  took
                )
                ModelResponse(completion)
              }
            }
          }
          // an undeclared write fails the step whatever the wrappers returned; otherwise a call refused at the
          // token budget ends the turn, whatever they returned (#2084)
          check.failure match
            case Some(undeclared)              => Left(undeclared)
            case None if context.usage.refused => Left(ToolLoop.TokenLimitStop)
            case None                          => result
        // an answer (no tool calls) checked against the response format; None when there is nothing to check
        // An answer cut off at the output limit is incomplete, not malformed (#2933): it is not checked, so no
        // corrective call - which the same limit would cut off again - is spent on it, and the turn ends Truncated.
        def checked(response: ModelResponse): Option[Either[Vector[String], ujson.Value]] =
          agent.output
            .filter(_ => response.completion.message.toolCalls.isEmpty && !ToolLoop.cutOff(response.completion))
            .map(_.check(response.completion.message.content, tools.validator))
        // A cut-off reply with no text and no tool call - every output token went to thinking - ends the turn
        // Truncated here, with nothing of it stored: a blank assistant message is not a valid one, and there is no
        // answer for afterAgent to guard. The call is counted, as one refused at the token budget is.
        def cutBlank(response: ModelResponse): Option[NodeResult] =
          val completion = response.completion
          Option.when(
            ToolLoop.cutOff(completion) && completion.message.toolCalls.isEmpty && completion.content.trim.isEmpty
          ) {
            NodeResult.Continue(
              Command(usageOf(context), Nil).update(
                LoopKeys.turn,
                turn.withOutcome(Some(TurnOutcome.Truncated)).withPriorValues(Map.empty).withCut(false)
              )
            )
          }
        // a blank answer without tool calls is refused before it is stored, so the history stays valid
        // and recover asks the model again; so are calls whose ids could not each be given one result.
        // A validated answer is stored as its JSON alone.
        def accepted(response: ModelResponse, answer: Option[ujson.Value]): NodeResult =
          val completion = answer.fold(response.completion) { json =>
            val content = ujson.write(json)
            response.completion.withMessage(response.completion.message.withContent(content))
          }
          (
            for
              update <- Right(response.update)
              _      <- completion.message.validate
              _      <- ToolResultRule.callIdsUsable(completion.message)
              // the wrappers' keys as they leave them, for an output Block to tell the turn's writes from another's
              after <- state.applyUpdate(update)
            yield stored(turn, completion, update, state, after, context)
          ).fold(NodeResult.Fail(_), identity)
        def answered(result: Result[ModelResponse])(invalid: (ModelResponse, Vector[String]) => NodeResult) =
          result match
            // a call refused at the token budget ends the turn as the step check does, whatever the wrappers
            // returned; the calls made before it are counted (#2084)
            case Left(ToolLoop.TokenLimitStop) => limitReached
            // nothing of the step is stored while the question waits - it runs again once answered - but
            // the model calls a wrapper made before asking were made, and are counted
            case Left(asked: MiddlewareAsked) =>
              askedSuspend(nodes, asked, MiddlewareHook.WrapModelCall, answers, None, usageOf(context))
            case Left(error) => NodeResult.Fail(error)
            case Right(response) =>
              if ToolLoop.cutOff(response.completion) && response.completion.message.toolCalls.isEmpty then
                ToolLoop.logger.warn(ToolLoop.cutOffWarning(agent.id, response.completion))
              checked(response) match
                case None                 => cutBlank(response).getOrElse(accepted(response, None))
                case Some(Right(json))    => accepted(response, Some(json))
                case Some(Left(problems)) => invalid(response, problems)
        answered(call(request)) { (first, problems) =>
          // one corrective retry in this task (design 4.26): the request again, with the invalid answer and its
          // problems, neither of them stored; every wrapper sees it as a request of its own, and the rejected
          // response's update is discarded with it
          val corrective = request.withMessages(
            request.messages :+ AssistantMessage(OutputFormat.echoed(first.completion.message.content)) :+
              UserMessage(OutputFormat.correction(problems))
          )
          // a second invalid answer ends the turn through the Block path, so the task's usage and events commit
          // with a Failed checkpoint and the turn is retracted, as an output Block retracts it
          answered(call(corrective)) { (_, invalid) =>
            retraction(history, turn, state, context)
              .fold(NodeResult.Fail(_), NodeResult.Block(_, GraphError.OutputInvalid(invalid)))
          }
        }
      // a prompt-section hook's accounted call may be refused too, failing the step's preparation
      prepared.left.flatMap(error => if context.usage.refused then Right(limitReached) else Left(error))

    // a response format's second invalid answer retracts the turn from here, restoring any key the turn wrote
    // and so does a handoff its target's admission refuses (#3245)
    val formatWrites = if agent.output.isDefined || agent.handoffs.nonEmpty then harness.writes else Set.empty
    b.implement(nodes.model, writes = nodes.modelWrites ++ formatWrites)((_, state, context) =>
      modelStep(state, context, Vector.empty)
    )

    // the final answer, through every afterAgent; a changed answer replaces the stored message's content, and the
    // hooks' updates commit with it. An output Block (an afterAgent `Left`, or a blank answer) ends the run as a
    // finished failure and retracts the blocked turn: every key the turn wrote returns to its value before the
    // turn (design §4.22), the turn's messages are removed, and the agent and transfer the turn started with are
    // restored - only the usage of its model calls is kept. A middleware question stores nothing but that usage,
    // and the answer is guarded again, with the answers, once it is answered.
    // the answer the model call held (#3231), as every afterAgent passed it: one TextDelta of the finish task
    def sendHeld(answer: String, context: RunContext): Unit =
      if holdAnswer && agent.model.streams then AgentEvents.TextDelta.progress(context, events.TextDelta(1, answer))

    def finishStep(state: ThreadState, context: RunContext, answers: Vector[GivenAnswer]): NodeResult =
      val outcome = for
        history <- state.get(messages)
        turn    <- state.get(LoopKeys.turn)
        last <- history.lastOption
          .collect { case StoredMessage(id, a: AssistantMessage) if a.toolCalls.isEmpty => id -> a }
          .toRight(ValidationError("tool loop", "finish found no final assistant message"))
      yield
        val (answerId, assistant) = last
        def blocked(error: LLMError) =
          retraction(history, turn, state, context)
            .fold(NodeResult.Fail(_), boundary(error, _, context, GuardrailPhase.Output))
        // an answer cut off at the output limit is not a final answer (RFC 0009, open question 6)
        val outcome = if turn.cut then TurnOutcome.Truncated else TurnOutcome.Completed
        val ended   = turn.withOutcome(Some(outcome)).withPriorValues(Map.empty).withCut(false)
        def completed(update: StateUpdate) =
          Command(update.combine(usageOf(context)), Nil).update(LoopKeys.turn, ended)
        threaded(boundaryOwners, assistant.content, context, answers, state)(_.afterAgent(_, _, _)) match
          case Left(undeclared) => NodeResult.Fail(undeclared)
          case Right(Left((owner, asked: MiddlewareAsked))) =>
            askedSuspend(owner, asked, MiddlewareHook.AfterAgent, answers, None, usageOf(context))
          case Right(Left((_, error))) => blocked(error)
          case Right(Right((changed, _))) if changed.trim.isEmpty =>
            blocked(ValidationError("tool loop", "afterAgent returned a blank answer"))
          case Right(Right((changed, update))) if changed == assistant.content =>
            sendHeld(changed, context)
            NodeResult.Continue(completed(update))
          case Right(Right((changed, update))) =>
            sendHeld(changed, context)
            val replaced = StoredMessage(answerId, assistant.withContent(changed))
            NodeResult.Continue(completed(update).update(messages, MessageUpdate.Replace(answerId, replaced)))
      outcome.fold(NodeResult.Fail(_), identity)

    b.implement(nodes.finish, writes = finishWrites ++ harness.writes)((_, state, context) =>
      finishStep(state, context, Vector.empty)
    )

    // the batch's next round of locked calls, while any wait in the queue; then every result, in call order
    def nextRound(schedule: LockSchedule): Command =
      val (now, later) = pipeline.scheduled(schedule.waiting, schedule)
      Command.empty.update(queue, schedule.withWaiting(later)).fanOut(nodes.batch, nodes.callTool, now)

    // every result, appended in call order, once no call waits in the queue
    def collected(state: ThreadState, context: RunContext): Result[Command] =
      for
        turn     <- state.get(LoopKeys.turn)
        history  <- state.get(messages)
        recorded <- state.get(results)
        source <- history.reverseIterator
          .collectFirst { case StoredMessage(id, a: AssistantMessage) if a.toolCalls.nonEmpty => id -> a }
          .toRight(ValidationError("tool-batch", "no assistant message with tool calls"))
        (sourceId, assistant) = source
        ordered <- assistant.toolCalls.toVector.foldLeft[Result[Vector[ToolResult]]](Right(Vector.empty)) {
          (acc, call) =>
            acc.flatMap { found =>
              recorded.filter(r => r.assistantMessageId == sourceId && r.toolCallId == call.id) match
                case Vector(one) => Right(found :+ one)
                case none if none.isEmpty =>
                  Left(ValidationError("tool-batch", s"tool call '${call.id}' has no result"))
                case _ => Left(ValidationError("tool-batch", s"tool call '${call.id}' has more than one result"))
            }
        }
        _ <- Either.cond(
          recorded.size == ordered.size,
          (),
          ValidationError("tool-batch", "results recorded for calls outside the batch")
        )
      yield
        val toolMessages = ordered.map { r =>
          val parts =
            if r.isError then Vector(ContentPart.Text(ujson.Obj("error" -> ContentPart.text(r.parts)).render()))
            else r.parts
          StoredMessage(s"${context.position.taskId.value}/tool/${r.toolCallId}", ToolMessage(parts, r.toolCallId))
        }
        // what the batch's tools left in the keys they may write, now committed: an output Block restores a key only
        // while it still holds what the turn left there
        val left = turn.withPriorValues(written(turn.priorValues, batchWrites(assistant.toolCalls.toVector), state))
        toolMessages
          .foldLeft(Command.empty)((command, m) => command.update(messages, MessageUpdate.Append(m)))
          .remove(results)
          .update(LoopKeys.turn, left)
          .goto(nodes.model)

    b.implement(nodes.collect, writes = Set(messages, results, LoopKeys.turn) ++ nodes.queueKey) {
      (_, state, context) =>
        NodeResult.fromResult(
          nodes.queueKey.fold(collected(state, context)) { key =>
            state
              .get(key)
              .flatMap(schedule =>
                if schedule.waiting.nonEmpty then Right(nextRound(schedule))
                else collected(state, context).map(_.remove(key))
              )
          }
        )
    }

    AgentSteps(modelStep, finishStep, arrived, pipeline)

  /**
   * What `agent`'s model is sent of `history`, computed at each call and never stored. All of it,
   * unless the recorded [[Transfer]] to `agent` did not preserve context: then the last user message
   * before the transfer's assistant message, followed by that message onwards, so the request starts
   * with the user's question. A non-root agent with no transfer to it recorded, or a transfer whose
   * message or (source, target) pair is unknown, is refused rather than sent the full history.
   */
  private def sent(
    agent: AgentId,
    history: Vector[StoredMessage],
    transfer: Option[Transfer],
    root: AgentId,
    preserves: Map[(AgentId, AgentId), Boolean]
  ): Result[Vector[Message]] =
    val all                  = history.map(_.message)
    def refused(why: String) = Left(ValidationError("handoff", s"agent '${agent.value}' $why"))
    transfer.filter(_.target == agent) match
      case None =>
        if agent == root then Right(all) else refused("is active, but no transfer to it is recorded")
      case Some(t) =>
        preserves.get((t.source, t.target)) match
          case None       => refused(s"has no handoff from '${t.source.value}' in this loop")
          case Some(true) => Right(all)
          case Some(false) =>
            history.indexWhere(_.id == t.messageId) match
              case -1 => refused(s"was transferred to by message '${t.messageId}', which is not in the history")
              case at =>
                val question = all.take(at).reverseIterator.collectFirst { case u: UserMessage => u }
                Right(question.toVector ++ all.drop(at))

  /**
   * A run-boundary failure (a `beforeAgent` or `afterAgent` `Left`): a guardrail's Block, which ends the run as a
   * finished failure and commits `update` first (design 4.13). A cancellation is not a Block, nor is a guardrail that
   * could not decide (`GuardrailUnavailable`, #3247): each fails the run, leaving the checkpoint `Running` for
   * `recover`, and an output one retracts nothing. A guardrail's block is reported as a durable
   * `GuardrailBlocked` naming the guardrail and `phase`, never its reason; the Block commits it with the task.
   */
  private def boundary(error: LLMError, update: StateUpdate, context: RunContext, phase: GuardrailPhase): NodeResult =
    error match
      case cancelled: CancelledError         => NodeResult.Fail(cancelled)
      case unavailable: GuardrailUnavailable => NodeResult.Fail(unavailable)
      case other =>
        other match
          case blocked: GuardrailBlocked =>
            AgentEvents.GuardrailBlocked.emit(context, GuardrailBlock(blocked.guardrail, phase))
          case _ => ()
        NodeResult.Block(update, other)

  /**
   * The model wrappers' innermost function: `model.next`, guarded, since the stack guards only its
   * hooks. Each invocation is an attempt, numbered from 1 by `attempts` (one counter per model task),
   * announced live with `ModelCallStarted` and returned with its completion, for the caller to count. It refuses to call the model while the thread is
   * interrupted, returning `Left(CancelledError)`, so a wrapper that retries never calls a cancelled
   * model again. It refuses a request - as every wrapper left it - in which a tool call lacks
   * exactly one result straight after its message ([[ToolResultRule]]), so no provider is sent a
   * dangling call, whatever a wrapper did. A NonFatal throw is `Left`; a thrown cancellation - a
   * bare `InterruptedException` too - restores the interrupt flag and is `Left(CancelledError)`.
   * Either way it is the model's failure, not a wrapper's.
   */
  private def callModel(
    model: ModelStep,
    agent: AgentId,
    context: RunContext,
    attempts: AtomicInteger,
    holdAnswer: Boolean,
    tracing: Option[org.llm4s.trace.Tracing]
  )(
    request: ModelRequest
  ): Result[(Completion, Int)] =
    if Thread.currentThread().isInterrupted then Left(CancelledError("model"))
    else
      ToolResultRule.check(request.messages).flatMap { _ =>
        val n = attempts.incrementAndGet()
        AgentEvents.ModelCallStarted.progress(context, events.ModelCallStarted(agent.value, n))
        val call = ModelCall(context, agent, n, holdAnswer)
        // under the attempt's `chat` span (#2950), when the agent traces its runs and so emits that span: a traced client
        // places its event - the call's content - inside it, without the usage the `chat` span already reports wherever
        // the agent's tracer reaches; a part of the client's tracer it does not reach keeps the usage (#3438). The span
        // comes from the attempt's ModelCallCompleted, which only a completion has: a failed call's error goes under the
        // run's own span. An agent that does not trace sets no scope, and a traced client's events stay its own
        def next() = model.next(request.sentMessages, request.tools, call)
        val placed = for
          run    <- context.runSpan
          tracer <- tracing
        yield (AgentTraceSpans.modelCall(run, context.position.taskId.value, n), run, tracer)
        val result =
          attempt(placed.fold(next()) { (span, run, tracer) =>
            org.llm4s.trace.TraceScope.deferred(
              span,
              run,
              AgentTraceSpans.pendingKey(context.position.threadId, context.position.runId),
              tracer
            )(next())
          }) match
            case Right(result) => result
            case Left(thrown) =>
              CancelledError.fromThrowable(thrown, "model") match
                case Some(cancellation) =>
                  Thread.currentThread().interrupt()
                  Left(cancellation)
                case None => Failure[Completion](thrown).toResult
        // a held answer is sent by finish once afterAgent passes it (#3231); text beside tool calls is not the answer
        result.foreach(completion => if completion.message.toolCalls.nonEmpty then call.release())
        result.map(_ -> n)
      }

  /**
   * The task for `call` of the assistant message `messageId`, with its idempotency key: derived from
   * where this model call ran on the thread - checkpoint, superstep, task - and the call's id
   * (design §5.3), so a call of another model request gets a new key even when the provider reuses
   * its id and the run reuses a [[org.llm4s.agent.graph.RunId]].
   */
  private def issued(messageId: String, call: ToolCall, context: RunContext): ToolTask =
    val at = context.position
    // the model task's identity, lineage included, so the same work issues the same keys (design §4.24)
    ToolTask(messageId, call, IdempotencyKeys.ofCall(at.threadId, context.taskKey, call))

  /**
   * Runs `body`, returning what it throws as `Left`: a NonFatal exception, or a bare
   * `InterruptedException`, which `Try` alone rethrows (its flag is clear, so the caller restores it).
   */
  private def attempt[A](body: => A): Either[Throwable, A] =
    CancelledError.catchInterrupt(Try(body)) match
      case Right(Success(value))  => Right(value)
      case Right(Failure(thrown)) => Left(thrown)
      case Left(interrupted)      => Left(interrupted)

  /** Why a call's arguments were not admitted: a refusal the model sees, or a cancellation. */
  private enum Refusal:
    case Invalid(message: String)
    case Cancelled(cancellation: CancelledError)

  /** The call pipeline (design #1278, "The call pipeline"; #1279): one call's checks, chain, tool and outcome. */
  final private class Pipeline(
    agent: AgentId,
    maxSteps: Int,
    tools: ToolSet,
    stack: MiddlewareStack,
    approval: ResumeRef[ApprovalRequest, ApprovalDecision],
    askRefs: Map[String, ResumeRef[ToolQuestionRequest, ujson.Value]],
    askClient: Option[ResumeRef[ToolQuestionRequest, ujson.Value]],
    askedRefs: Map[(MiddlewareId, MiddlewareHook), AskedRef[?]],
    scheduleOf: ThreadState => LockSchedule,
    content: Option[org.llm4s.trace.Tracing]
  ):

    /**
     * The tool a call to `name` runs: the agent's, else the run's client tool of that name when the agent can offer
     * them (RFC 0017). Locks, writes and compensations are looked up in `tools` alone: a client tool has none.
     */
    def resolve(name: String, context: RunContext): Option[AgentTool[?]] =
      tools.get(name).orElse(askClient.flatMap(_ => context.clientTools.get(name)))

    /**
     * `context` for a call that waited on an approval or a middleware question (RFC 0017). Only a call whose tool was
     * known, and whose arguments passed its schema, reaches the middleware that raises one, and the agent's own tools
     * cannot have changed since - they are part of the graph version. So one that names no tool now was a client
     * tool's, which the request that brings the review - often another person's - need not repeat. The client's schema
     * went with the request that declared it, so arguments a reviewer edits are checked only when theirs repeats it.
     */
    def reviewed(call: ToolCall, context: RunContext): RunContext =
      if askClient.isEmpty || resolve(call.name, context).isDefined then context
      else context.withClientTool(ClientTool.named(call.name))

    /**
     * `context` with the model calls the turn may still make (design 4.45): the active agent's step limit, a child's
     * granted cap included, less the turn's steps at the snapshot `state`.
     */
    private def stepped(context: RunContext, state: ThreadState): RunContext =
      context.withRemainingSteps(
        state.get(LoopKeys.turn).toOption.map(turn => ToolLoop.stepLimit(maxSteps, state) - turn.steps)
      )

    /** An error result, refused before the middleware chain ran, so of zero duration. */
    def error(task: ToolTask, message: String, context: RunContext): NodeResult =
      record(task, message, isError = true, context, outcomeOfError(message), Duration.Zero)

    /** A reviewer's rejection at approval: the model sees `Rejected: <reason>`. */
    def rejected(task: ToolTask, reason: String, context: RunContext): NodeResult =
      record(task, s"Rejected: $reason", isError = true, context, ToolExecutionOutcome.Rejected, Duration.Zero)

    private def outcomeOfError(message: String): ToolExecutionOutcome =
      if message.startsWith("Denied:") then ToolExecutionOutcome.Denied else ToolExecutionOutcome.Errored

    /** Restores the interrupt flag, so the runtime cancels the task and it records nothing. */
    private def cancelled(error: CancelledError): NodeResult =
      Thread.currentThread().interrupt()
      NodeResult.Fail(error)

    /**
     * Records the call's result, announcing it with [[announce]]. Every result the loop records
     * passes through here, bar a `Success`, which keeps the tool's update (see [[outcome]]); the
     * errors a mixed handoff batch gives its calls are announced by [[refusedInBatch]].
     */
    private def record(
      task: ToolTask,
      content: String,
      isError: Boolean,
      context: RunContext,
      outcome: ToolExecutionOutcome,
      duration: FiniteDuration,
      ran: Option[ToolCall] = None
    ): NodeResult =
      // a tool that bounds its errors (the task tools, design 4.44) has every error recorded for it cut to fit
      val stored = ToolErrors.recorded(tools.get(task.call.name), content, isError)
      announce(task.call, task.idempotencyKey, stored, isError, context, outcome, duration, ran)
      NodeResult.Continue(
        Command.empty
          .update(
            results,
            ToolResult(task.assistantMessageId, task.call.id, Vector(ContentPart.Text(stored)), isError)
          )
      )

    /**
     * Sends a call's result live as `ToolCallResult` - with the call's own name and content - and its
     * outcome durably as `ToolExecuted`.
     */
    private def announce(
      call: ToolCall,
      key: IdempotencyKey,
      content: String,
      isError: Boolean,
      context: RunContext,
      outcome: ToolExecutionOutcome,
      duration: FiniteDuration,
      ran: Option[ToolCall] = None
    ): Unit =
      AgentEvents.ToolCallResult.progress(context, events.ToolCallResult(call.id, content, isError))
      // the call as it ran: a reviewer's edit replaced its arguments
      traceContent(ran.getOrElse(call), key, content, isError, context, duration)
      executed(call, key, context, outcome, duration)

    /**
     * The call's arguments and result as a [[org.llm4s.trace.TraceEvent.ToolExecuted]] (#2950), placed under the run's
     * `execute_tool` span for the call, when the agent traces content: never stored, as durable events hold no
     * content. A tracing failure is logged, never the call's.
     */
    private def traceContent(
      call: ToolCall,
      key: IdempotencyKey,
      result: String,
      isError: Boolean,
      context: RunContext,
      duration: FiniteDuration
    ): Unit =
      for
        tracing <- this.content
        run     <- context.runSpan
      do
        val parent = AgentTraceSpans.toolCall(run, key)
        val at     = java.time.Instant.now()
        val event = org.llm4s.trace.TraceEvent.ToolExecuted(
          call.name,
          call.arguments.render(),
          result,
          duration,
          !isError,
          at,
          Some(
            org.llm4s.trace
              .TraceSpan(AgentTraceSpans.toolContent(parent), Some(parent), at.minusNanos(duration.toNanos))
          ),
          // the run's content: a part of the tracer that does not capture content withholds it (#3459)
          agentContent = true
        )
        Try(tracing.traceEvent(event)).toEither
          .flatMap(_.left.map(e => new RuntimeException(e.message)))
          .left
          .foreach(e =>
            ToolLoop.logger.warn(s"Tracing the content of tool call ${call.id.asString} failed: ${e.getMessage}")
          )

    /**
     * A call of a mixed handoff batch, which runs nothing and gives every call `error` as its result:
     * announced as an `Errored` call of zero duration, as an unknown tool is.
     */
    def refusedInBatch(call: ToolCall, error: String, context: RunContext): Unit =
      // refused in the model step that issued it: the key that step gives the call (`issued`)
      val key = IdempotencyKeys.ofCall(context.position.threadId, context.taskKey, call)
      announce(call, key, error, isError = true, context, ToolExecutionOutcome.Errored, Duration.Zero)

    /**
     * The call's outcome, content-free: committed with the task, so stored once per committed call.
     * The tool is named only when the agent has it - a name the model invented is content, and is
     * recorded as [[ToolLoop.UnknownTool]].
     */
    private def executed(
      call: ToolCall,
      key: IdempotencyKey,
      context: RunContext,
      outcome: ToolExecutionOutcome,
      duration: FiniteDuration
    ): Unit =
      val tool = if resolve(call.name, context).isDefined then call.name else ToolLoop.UnknownTool
      AgentEvents.ToolExecuted.emit(
        context,
        events.ToolExecuted(agent.value, call.id, tool, duration, outcome, Some(key))
      )

    /** Announces the call live, runs the middleware chain around `innermost`, and times it. */
    private def timed(
      tool: AgentTool[?],
      call: ToolCall,
      resources: Vector[ToolResource],
      toolContext: ToolContext,
      context: RunContext
    )(innermost: () => ToolOutcome): (MiddlewareStack.ToolChainResult, FiniteDuration) =
      AgentEvents.ToolCallStarted.progress(context, events.ToolCallStarted(call.id, tool.spec.name, call.arguments))
      val started = System.nanoTime()
      val chain   = stack.wrapToolCall(ToolCallRequest(tool.spec, call, resources), toolContext)(innermost)
      (chain, (System.nanoTime() - started).nanos)

    private def suspend(
      task: ToolTask,
      call: ToolCall,
      reason: String,
      source: ApprovalSource,
      answers: Vector[GivenAnswer]
    ): NodeResult =
      NodeResult.Suspend(
        StateUpdate.empty,
        ApprovalRequest(task.assistantMessageId, call, reason, source, task.idempotencyKey, answers),
        approval
      )

    /** A new call: steps 2-4, then the middleware chain around the tool. */
    def admit[A](tool: AgentTool[A], task: ToolTask, state: ThreadState, context: RunContext): NodeResult =
      checked(tool, task, task.call, context) match
        case Left(refused)            => refused
        case Right((args, resources)) => execute(tool, task, task.call, args, resources, state, context)

    /**
     * An approved call, as approved or with edited arguments: checked again, then run through the
     * whole chain with `approved = true`, so every wrapper - a deny rule too - sees it again, with the
     * answers its middleware questions were given before it asked.
     */
    def approved(
      task: ToolTask,
      call: ToolCall,
      state: ThreadState,
      context: RunContext,
      answers: Vector[GivenAnswer]
    ): NodeResult =
      rerun(task, call, approved = true, state, context, answers)

    /**
     * A call whose middleware question was answered: checked again, then run through the whole chain
     * with the approval it asked with and every answer given so far.
     */
    def reasked(
      task: ToolTask,
      approved: Boolean,
      state: ThreadState,
      context: RunContext,
      answers: Vector[GivenAnswer]
    ): NodeResult =
      rerun(task, task.call, approved, state, context, answers)

    private def rerun(
      task: ToolTask,
      call: ToolCall,
      approved: Boolean,
      state: ThreadState,
      context: RunContext,
      answers: Vector[GivenAnswer]
    ): NodeResult =
      resolve(call.name, context) match
        case None => error(task, s"Unknown tool '${call.name}'", context)
        case Some(tool) =>
          checked(tool, task, call, context) match
            case Left(refused) => refused
            case Right((args, resources)) =>
              execute(tool, task, call, args, resources, state, context, approved, answers)

    /** An answered question: decodes the stored call, question and answer, and resumes the tool. */
    def answered[A](
      tool: AgentTool[A],
      request: ToolQuestionRequest,
      answer: ujson.Value,
      state: ThreadState,
      context: RunContext
    ): NodeResult =
      val task = ToolTask(request.assistantMessageId, request.call, request.idempotencyKey)
      val name = tool.spec.name
      tool.spec.question match
        case Some(declared: ToolQuestion[q, ans]) =>
          val decoded = for
            args <- decode(tool, request.call).left.map(m => s"Invalid arguments for '$name': $m")
            question <- read(request.question)(using declared.questionCodec).left
              .map(m => s"Invalid question for '$name': $m")
            reply <- read(answer)(using declared.answerCodec).left.map(m => s"Invalid answer for '$name': $m")
          yield (args, question, reply)
          decoded match
            case Left(message) => error(task, message, context)
            case Right((args, question, reply)) =>
              resourcesOf(tool, task, args, context) match
                case Left(refused) => refused
                case Right(resources) =>
                  outsideSchedule(tool, task, request.call, args, state, context).getOrElse {
                    // an answered resume is a phase of the call of its own: its effects never replay `execute`'s
                    val phase =
                      IdempotencyKeys.ofResume(
                        request.idempotencyKey,
                        request.phase,
                        // recorded with the continuation when the answer was applied; a resume without one is
                        // never the same phase as another
                        context.resumeDigest.getOrElse(s"unrecorded:${java.util.UUID.randomUUID()}")
                      )
                    val toolContext = ToolContext.resuming(
                      stepped(answering(agent, context, request.answered), state),
                      request.call.id,
                      request.idempotencyKey,
                      state,
                      request.approved,
                      phase
                    )
                    val (ran, took) = timed(tool, request.call, resources, toolContext, context)(
                      innermost(tool.spec, toolContext.timeout)(
                        AgentTool.resumeWith(tool, args, question, reply, toolContext)
                      )
                    )
                    afterTimeout(toolContext.timeout, state, name, request.call.id, context)(
                      outcome(
                        tool,
                        task,
                        request.call,
                        request.approved,
                        ran,
                        context,
                        took,
                        request.answered,
                        resumed = true,
                        phase = Some(phase)
                      )
                    )
                  }
        case _ => error(task, s"Tool '$name' does not take answers", context)

    /**
     * Steps 2-4 as the call's task result: an error result, or a cancellation, when [[admission]] refuses
     * the call; otherwise its decoded arguments and resources.
     */
    private def checked[A](
      tool: AgentTool[A],
      task: ToolTask,
      call: ToolCall,
      context: RunContext
    ): Either[NodeResult, (A, Vector[ToolResource])] =
      admission(tool, call).left.map {
        case Refusal.Invalid(message)        => invalid(tool, task, message, context)
        case Refusal.Cancelled(cancellation) => cancelled(cancellation)
      }

    /**
     * Whether `call` is admitted, as pure data: validate the raw arguments, decode them, run the tool's
     * own check, then compute the resources it touches, in that order. The one definition both the run of a
     * call ([[checked]]) and its scheduling ([[locksOf]]) use, so a call scheduling admits is a call the run
     * admits, and the reverse. The validator, the check and the resource function are caller code: a throw
     * is a refusal, unless it is a cancellation.
     */
    private def admission[A](tool: AgentTool[A], call: ToolCall): Either[Refusal, (A, Vector[ToolResource])] =
      def code[T](run: => T): Either[Refusal, T] =
        Try(run).toEither.left.map { thrown =>
          CancelledError
            .fromThrowable(thrown, s"tool ${tool.spec.name}")
            .fold[Refusal](Refusal.Invalid(describe(thrown)))(Refusal.Cancelled(_))
        }
      val validator = tools.validatorOf(tool.spec.name)
      for
        schema <- code(tool match
          case client: ClientTool => client.checked(validator)
          case _                  => tool.spec.argumentSchema
        )
        violations <- code(validator.validate(schema, argumentsOf(tool, call)))
        _          <- Either.cond(violations.isEmpty, (), Refusal.Invalid(violations.mkString("; ")))
        args       <- decode(tool, call).left.map(Refusal.Invalid(_))
        check      <- code(tool.spec.validateDecoded(args))
        _          <- check.left.map(e => Refusal.Invalid(e.message))
        resources  <- code(tool.spec.resourcesOf(args))
      yield (args, resources)

    /** The resources a call with decoded `args` touches, from its tool's `withResources`. */
    private def resourcesOf[A](
      tool: AgentTool[A],
      task: ToolTask,
      args: A,
      context: RunContext
    ): Either[NodeResult, Vector[ToolResource]] =
      callerCode(tool, task, context)(tool.spec.resourcesOf(args))

    private def invalid(tool: AgentTool[?], task: ToolTask, message: String, context: RunContext): NodeResult =
      error(task, s"Invalid arguments for '${tool.spec.name}': $message", context)

    /**
     * The validator, the tool's check and its resource function are caller code: a throw refuses the
     * call rather than failing the run, unless it is a cancellation, which cancels the task as a
     * throwing tool's does.
     */
    private def callerCode[T](tool: AgentTool[?], task: ToolTask, context: RunContext)(
      run: => T
    ): Either[NodeResult, T] =
      Try(run).toEither.left.map { thrown =>
        CancelledError
          .fromThrowable(thrown, s"tool ${tool.spec.name}")
          .fold(invalid(tool, task, describe(thrown), context))(cancelled)
      }

    /**
     * Splits `tasks`, calls of one batch not yet run, in call order, into those that run now and those
     * that wait: a call waits while an earlier call of `tasks` holds a lock conflicting with one of its
     * own. The first always runs, so every round makes progress and a batch of `n` calls takes at most
     * `n` rounds. A call that fails its argument checks holds no lock (it is refused, touching nothing);
     * one whose lock function throws holds the root lock, which conflicts with every lock.
     */
    def scheduled(tasks: Vector[ToolTask], schedule: LockSchedule): (Vector[ToolTask], Vector[ToolTask]) =
      val locks                                      = tasks.map(t => schedule.locksOf(t.call.id))
      def conflict(a: Set[LockKey], b: Set[LockKey]) = a.exists(x => b.exists(_.conflictsWith(x)))
      tasks.indices.toVector.partitionMap { i =>
        if (0 until i).exists(j => conflict(locks(i), locks(j))) then Right(tasks(i)) else Left(tasks(i))
      }

    /** The locks of each of a batch's calls, computed once, when the model step schedules it. */
    def schedule(tasks: Vector[ToolTask]): LockSchedule =
      val admitted = tasks.map(t => t -> tools.get(t.call.name).flatMap(scheduledLocks(_, t.call)))
      LockSchedule.of(
        admitted.map((t, locks) => t.call.id -> locks.getOrElse(Set.empty)).toMap,
        admitted.collect {
          case (t, None) if tools.get(t.call.name).exists(_.spec.locksOf.isDefined) => t.call.id
        }.toSet
      )

    /**
     * Whether `call` with its arguments replaced by `edited` takes only locks that those it was scheduled
     * with (in `schedule`; none if it is not there) cover: each edited lock has a scheduled one as a
     * prefix, so every call that conflicts with the edited call conflicted with the scheduled one, and
     * the batch's order still holds.
     */
    def locksCovered(call: ToolCall, edited: ujson.Value, schedule: LockSchedule): Boolean =
      tools.get(call.name).forall { tool =>
        val proposed = schedule.locksOf(call.id)
        locksOf(tool, call.withArguments(edited)).forall(k => proposed.exists(p => k.segments.startsWith(p.segments)))
      }

    /**
     * The locks `call` holds: none unless [[admission]] admits it - the same checks, in the same order, it
     * will be run behind, so no caller code runs before the validation boundary - because a refused call
     * touches nothing and must not take a round of its own. A lock function that throws gives the root lock;
     * a cancellation keeps the interrupt flag set, so the run is still cancelled.
     */
    private def locksOf[A](tool: AgentTool[A], call: ToolCall): Set[LockKey] =
      scheduledLocks(tool, call).getOrElse(Set.empty)

    /** [[locksOf]], or `None` when the tool declares locks and [[admission]] refuses the call. */
    private def scheduledLocks[A](tool: AgentTool[A], call: ToolCall): Option[Set[LockKey]] =
      tool.spec.locksOf.fold(Some(Set.empty[LockKey])) { locks =>
        admission(tool, call) match
          case Left(Refusal.Cancelled(_)) =>
            Thread.currentThread().interrupt()
            None
          case Left(_)          => None
          case Right((args, _)) => Some(Try(locks(args)).getOrElse(Set(LockKey(""))))
      }

    /**
     * The batch's schedule holds whatever the call does now: a call of a locking tool runs only if it was
     * admitted when its batch was scheduled, and its locks now are covered by those it was scheduled with
     * (each has a scheduled one as a prefix). Otherwise - a validator, resource or lock function that
     * answers differently now, after a recover or a redeploy, or an edit - it does not run: running it
     * could put it beside a call it conflicts with, on one snapshot. `None` lets it run.
     */
    private def outsideSchedule[A](
      tool: AgentTool[A],
      task: ToolTask,
      call: ToolCall,
      args: A,
      state: ThreadState,
      context: RunContext
    ): Option[NodeResult] =
      tool.spec.locksOf.flatMap { locks =>
        val schedule = scheduleOf(state)
        if schedule.refused(call.id.asString) then Some(error(task, ToolLoop.RefusedWhenScheduled, context))
        else
          val scheduled = schedule.locksOf(call.id)
          val now       = Try(locks(args)).getOrElse(Set(LockKey("")))
          Option.unless(now.forall(k => scheduled.exists(p => k.segments.startsWith(p.segments))))(
            error(task, ToolLoop.LocksChanged, context)
          )
      }

    private def decode[A](tool: AgentTool[A], call: ToolCall): Either[String, A] =
      read(argumentsOf(tool, call))(using tool.spec.codec)

    /**
     * The call's arguments as the tool sees them. As core's `ToolFunction.execute` does, `null` for a
     * tool that requires nothing is the empty object; for a tool with required fields it stays `null`
     * and fails validation.
     */
    private def argumentsOf(tool: AgentTool[?], call: ToolCall): ujson.Value =
      call.arguments match
        case ujson.Null =>
          tool.spec.argumentSchema match
            case schema: ujson.Obj
                if schema.value.get("type").contains(ujson.Str("object")) &&
                  schema.value.get("required").forall { case ujson.Arr(names) => names.isEmpty; case _ => false } =>
              ujson.Obj()
            case _ => ujson.Null
        case other => other

    /** Decodes `json`, describing a failure by the JSON path it happened at and its cause. */
    private def read[T: ReadWriter](json: ujson.Value): Either[String, T] =
      Try(upickle.default.read[T](json)).toEither.left.map {
        case traced: upickle.core.TraceVisitor.TraceException =>
          s"${traced.jsonPath}: ${Option(traced.getCause).fold("does not decode")(describe)}"
        case other => describe(other)
      }

    private def describe(thrown: Throwable): String = Option(thrown.getMessage).getOrElse(thrown.toString)

    private def execute[A](
      tool: AgentTool[A],
      task: ToolTask,
      call: ToolCall,
      args: A,
      resources: Vector[ToolResource],
      state: ThreadState,
      context: RunContext,
      approved: Boolean = false,
      answers: Vector[GivenAnswer] = Vector.empty
    ): NodeResult =
      outsideSchedule(tool, task, call, args, state, context).getOrElse {
        val toolContext =
          ToolContext(
            stepped(answering(agent, context, answers), state),
            call.id,
            task.idempotencyKey,
            state,
            approved
          )
        val (ran, took) =
          timed(tool, call, resources, toolContext, context)(
            innermost(tool.spec, toolContext.timeout)(tool.execute(args, toolContext))
          )
        afterTimeout(toolContext.timeout, state, tool.spec.name, call.id, context)(
          outcome(tool, task, call, approved, ran, context, took, answers)
        )
      }

    /**
     * The call's task `result`, as [[outcome]] mapped it, with what a timed-out run of the call left settled or recorded
     * (#2098). The child that run left `Running` - this run's ([[CallTimeout.reached]]), or, when no run here reached a
     * child, the one the call's suspension recorded (`DelegationKeys.timedOut`) - is settled `Failed("timed-out")` when
     * the task commits the call's result (a continuation: a success or an error), since the call then never runs again,
     * and the run that settled it announced to nested subscribers; the record is cleared with it. A suspension records
     * the child for the resumed call; a run that reached the child again clears the record, so the child is reattached,
     * not settled. A task that fails commits nothing, so nothing is settled or recorded. A settlement that fails (a
     * child still busy) fails the task instead, as a `Fatal` outcome does, so `recover` runs the call again.
     */
    private def afterTimeout(
      timeout: CallTimeout,
      state: ThreadState,
      name: String,
      callId: ToolCallId,
      context: RunContext
    )(result: NodeResult): NodeResult =
      val recorded = state.get(DelegationKeys.timedOut).toOption.flatMap(_.get(callId.asString))
      val pending  = timeout.reached.getOrElse(recorded)
      def record(next: Option[TimedOutChild]): StateUpdate =
        if next == recorded then StateUpdate.empty
        else
          StateUpdate.update(
            DelegationKeys.timedOut,
            next.fold(TimedOutUpdate.Cleared(callId.asString))(TimedOutUpdate.Pending(callId.asString, _))
          )
      result match
        case NodeResult.Continue(command) =>
          pending.fold(Right(()))(settleTimedOut(_, callId, context)) match
            case Right(_) => NodeResult.Continue(command.withUpdate(command.update.combine(record(None))))
            case Left(error) =>
              NodeResult.Fail(GraphError.ToolFailed(ToolName(name), callId, error))
        case NodeResult.Suspend(update, question, resumeAt) =>
          NodeResult.Suspend(update.combine(record(pending)), question, resumeAt)
        case other => other

    /**
     * A resumed call's task `result` (#2105): one that commits without a run of the call deciding its recorded child -
     * a rejection, or an approved, edited or answered call refused before it runs - settles the child the call's
     * suspension recorded (`DelegationKeys.timedOut`) and clears the record, as [[afterTimeout]] does for a call that
     * ran, since the call never runs again. A result whose run already settled, cleared or recorded the child, and one
     * that commits nothing, are returned as they are.
     */
    def resumed(state: ThreadState, call: ToolCall, context: RunContext)(result: NodeResult): NodeResult =
      result match
        case NodeResult.Continue(command)
            if !command.update.operations.exists(_.key.id == DelegationKeys.timedOut.id) =>
          afterTimeout(new CallTimeout, state, call.name, call.id, context)(result)
        case other => other

    /** Settles `child`, which the call's own timeout left `Running` ([[afterTimeout]]), and announces the run that did. */
    private def settleTimedOut(child: TimedOutChild, callId: ToolCallId, context: RunContext): Result[Unit] =
      val message = s"timed-out: its call '$callId' timed out, and never runs again"
      def announce(runId: RunId): Unit =
        val ref =
          ChildRef(ThreadId(child.thread), runId, AgentId.unsafe(child.agent), Some(callId), child.depth)
        val started = events.SubagentEvents.TaskStarted
        context.childStarted(ref, started.name, started.version, started.encode(events.TaskStarted(ref)))
        context.nested(StreamEvent.Nested(ref, StreamEvent.LiveGap(0)))
      context.settleChild(ThreadId(child.thread), RunOutcome.Failed("timed-out", message), message) match
        case Right(settledBy) => Right(settledBy.foreach(announce))
        case Left(busy: GraphError.ThreadBusy) =>
          busy.holder match
            case GraphError.BusyHolder.Run(holder) => announce(holder)
            case _                                 => ()
          Left(busy)
        case Left(other) => Left(other)

    /**
     * The chain's innermost function, for one chain invocation: the tool's `execute` or `resume`,
     * [[guarded]]. It refuses to start the tool while the thread is interrupted, returning
     * `Fatal(CancelledError)` - so a tool that reported its cancellation as an `Error` is not run
     * again by a wrapper that retries. Once it has produced `Fatal(CancelledError)`, every later
     * call - a wrapper retrying - returns that same outcome without running the tool again. A tool
     * with a timeout runs [[bounded]].
     */
    private def innermost(spec: AgentToolSpec[?], timeout: CallTimeout)(run: => ToolOutcome): () => ToolOutcome =
      val name          = spec.name
      val cancelledWith = new AtomicReference[Option[ToolOutcome]](None)
      () =>
        cancelledWith.get.getOrElse {
          val result =
            if Thread.currentThread().isInterrupted then ToolOutcome.Fatal(CancelledError(s"tool $name"))
            else spec.timeout.fold(guarded(name)(run))(bounded(name, _, timeout)(run))
          result match
            case ToolOutcome.Fatal(_: CancelledError) => cancelledWith.set(Some(result))
            case _                                    => ()
          result
        }

    /**
     * One run of a tool with a timeout: [[guarded]], on a forked thread raced against `limit` in an Ox
     * scope. Past the limit Ox interrupts the fork and joins it - a tool that ignores its interrupt
     * holds the call until it returns - and discards whatever it returns, so a late `Success` updates
     * nothing; the call's outcome is an error the model sees. A cancellation of the task while it
     * waits interrupts and joins the fork too, and is `Fatal(CancelledError)` with the flag restored,
     * as for an untimed tool.
     *
     * Past the limit the call's [[CallTimeout]] is marked timed out before the fork is interrupted, so the tool can tell
     * its own timeout from a cancel of its task (#2098); each run starts unmarked.
     */
    private def bounded(name: String, limit: FiniteDuration, timeout: CallTimeout)(run: => ToolOutcome): ToolOutcome =
      guarded(name)(
        ox.supervised {
          timeout.reset()
          val fork = ox.forkCancellable(guarded(name)(run))
          ox.timeoutOption(limit)(fork.join()).getOrElse {
            // marked before the fork is interrupted, then the fork is joined: its tool reads the mark as it stops
            timeout.markTimedOut()
            fork.cancel(): Unit
            ToolOutcome.Error(s"Tool '$name' timed out after ${limit.toMillis} ms")
          }
        }
      )

    /**
     * Guards the tool so that wrappers see a throwing tool as an outcome. A thrown NonFatal exception
     * is an error result; a thrown cancellation (a bare `InterruptedException`, an interrupt wrapped
     * in another exception, or one thrown with the flag set) restores the interrupt flag at once and
     * is `Fatal(CancelledError)`.
     */
    private def guarded(name: String)(run: => ToolOutcome): ToolOutcome =
      attempt(run) match
        case Right(result) => result
        case Left(thrown) =>
          CancelledError.fromThrowable(thrown, s"tool $name") match
            case Some(cancellation) =>
              Thread.currentThread().interrupt()
              ToolOutcome.Fatal(cancellation)
            case None => ToolOutcome.Error(s"Tool '$name' failed: ${describe(thrown)}")

    /**
     * Step 6: maps what the chain returned. `Fatal(CancelledError)` restores the interrupt flag, so
     * the runtime cancels the task and it records nothing; a wrapper's `MiddlewareFailed` fails the
     * run as itself, any other `Fatal` as `ToolFailed`. A `NeedsApproval` or an `Ask` is attributed to
     * the tool or to the wrapper that raised it, and carries `answers` - the middleware questions' answers
     * so far - so the chain runs again with them. `resumed` is true when the tool is continuing after a question.
     */
    private def outcome[A](
      tool: AgentTool[A],
      task: ToolTask,
      call: ToolCall,
      approved: Boolean,
      chain: MiddlewareStack.ToolChainResult,
      context: RunContext,
      took: FiniteDuration,
      answers: Vector[GivenAnswer],
      resumed: Boolean = false,
      phase: Option[IdempotencyKey] = None
    ): NodeResult =
      val name = tool.spec.name
      def failRun(error: LLMError): NodeResult =
        NodeResult.Fail(GraphError.ToolFailed(ToolName(name), call.id, error))
      chain.outcome match
        case ToolOutcome.Success(success) =>
          val allowed = tool.writes ++ stack.writes
          val undeclared =
            success.update.operations.map(_.key.id).filterNot(k => allowed.exists(_.id == k)).map(_.value).distinct
          if undeclared.isEmpty then
            // a tool that bounds its messages (the task tools, design 4.44) has its final result checked too: a wrapper
            // outside it may have replaced the result it checked
            resultParts(name, success.content).flatMap(parts => ToolErrors.overBound(tool, parts).toLeft(parts)) match
              case Left(problem) =>
                record(task, problem, isError = true, context, ToolExecutionOutcome.Errored, took, Some(call))
              case Right(parts) =>
                // live only, and the text view only: media is not put on the event bus
                AgentEvents.ToolCallResult
                  .progress(context, events.ToolCallResult(call.id, ContentPart.text(parts), isError = false))
                traceContent(call, task.idempotencyKey, ContentPart.text(parts), isError = false, context, took)
                executed(task.call, task.idempotencyKey, context, ToolExecutionOutcome.Succeeded, took)
                // a tool that declares a compensation has the call recorded with its result, in one commit (#2454)
                val compensable = Compensations
                  .recorded(agent, tool, call.id, task.idempotencyKey, argumentsOf(tool, call), success.content)
                NodeResult.Continue(
                  Command(success.update, Nil)
                    .update(results, ToolResult(task.assistantMessageId, call.id, parts, isError = false))
                    .pipe(c => compensable.fold(c)(c.update(Compensations.journal, _)))
                )
          else
            failRun(
              ValidationError(
                "tool update",
                s"tool '$name' updated ${undeclared.map(k => s"'$k'").mkString(", ")}, which neither it nor any middleware declares"
              )
            )
        case ToolOutcome.Error(message) =>
          record(task, message, isError = true, context, outcomeOfError(message), took, Some(call))
        case ToolOutcome.NeedsApproval(reason) =>
          val (asker, source) = chain.raisedBy match
            case None     => (s"Tool '$name'", ApprovalSource.Tool)
            case Some(id) => (s"Middleware '${id.value}'", ApprovalSource.Middleware(id))
          // approving would run `execute` again and lose the answer
          def errored(message: String) =
            record(task, message, isError = true, context, ToolExecutionOutcome.Errored, took)
          if resumed then errored(s"$asker asked for approval after a question: $reason")
          else if approved then errored(s"$asker asked for approval again: $reason")
          else
            // a suspending task commits its events with its pending write
            executed(task.call, task.idempotencyKey, context, ToolExecutionOutcome.NeedsApproval, took)
            suspend(task, call, reason, source, answers)
        case ToolOutcome.Ask(question) if chain.raisedBy.isDefined =>
          middlewareAsked(task, call, approved, chain.raisedBy.get, question, context, took, answers, resumed)(failRun)
        case ToolOutcome.Ask(question) =>
          val askRef = tool match
            case _: ClientTool => askClient
            case _             => askRefs.get(name)
          (tool.spec.question, askRef) match
            case (Some(declared: ToolQuestion[q, ?]), Some(ref)) =>
              // a question of another type than the declared one fails to encode: a tool bug, like an undeclared one
              Try(upickle.default.writeJs(question.asInstanceOf[q])(using declared.questionCodec)).toResult match
                case Right(json) =>
                  executed(task.call, task.idempotencyKey, context, ToolExecutionOutcome.Asked, took)
                  NodeResult.Suspend(
                    StateUpdate.empty,
                    ToolQuestionRequest(
                      task.assistantMessageId,
                      call,
                      json,
                      task.idempotencyKey,
                      approved,
                      answers,
                      phase,
                      // as `AgentToolSpec.argumentSchema` renders a tool's arguments
                      declared.answerSchema.map(_.toJsonSchema(strict = false)).collect { case schema: ujson.Obj =>
                        schema
                      }
                    ),
                    ref
                  )
                case Left(e) =>
                  failRun(
                    ValidationError("tool question", s"tool '$name' asked a question of another type: ${e.message}")
                  )
            case _ => failRun(ValidationError("tool question", s"tool '$name' asked a question it does not declare"))
        case ToolOutcome.Fatal(cancellation: CancelledError)        => cancelled(cancellation)
        case ToolOutcome.Fatal(failed: GraphError.MiddlewareFailed) => NodeResult.Fail(failed)
        case ToolOutcome.Fatal(error)                               => failRun(error)

    /**
     * A wrapper's question about the call: suspends at the asking middleware's tool-call resume node with
     * the call, as approved or edited, so the chain runs again once it is answered. A question the
     * middleware does not declare, or of another type, fails the run as a tool's does; one while the tool
     * continues after its own question is the call's error result, because running the chain again would
     * lose the tool's answer.
     */
    private def middlewareAsked(
      task: ToolTask,
      call: ToolCall,
      approved: Boolean,
      asker: MiddlewareId,
      question: Any,
      context: RunContext,
      took: FiniteDuration,
      answers: Vector[GivenAnswer],
      resumed: Boolean
    )(failRun: LLMError => NodeResult): NodeResult =
      val declared = stack.ordered.find(_.id == asker).flatMap(_.declaredQuestion)
      (declared, askedRefs.get((asker, MiddlewareHook.WrapToolCall))) match
        case (Some(codecs: ToolQuestion[q, ?]), Some(ref)) =>
          if resumed then
            record(
              task,
              s"Middleware '${asker.value}' asked a question after a tool question",
              isError = true,
              context,
              ToolExecutionOutcome.Errored,
              took
            )
          else
            Try(upickle.default.writeJs(question.asInstanceOf[q])(using codecs.questionCodec)).toResult match
              case Right(json) =>
                // a suspending task commits its events with its pending write
                executed(task.call, task.idempotencyKey, context, ToolExecutionOutcome.Asked, took)
                ref.suspend(
                  MiddlewareQuestionRequest(
                    agent,
                    asker,
                    MiddlewareHook.WrapToolCall,
                    json,
                    None,
                    Some(ToolTask(task.assistantMessageId, call, task.idempotencyKey)),
                    approved,
                    answers
                  )
                )
              case Left(e) =>
                failRun(
                  ValidationError(
                    "middleware question",
                    s"middleware '${asker.value}' asked a question of another type: ${e.message}"
                  )
                )
        case _ =>
          failRun(
            ValidationError("middleware question", s"middleware '${asker.value}' asked a question it does not declare")
          )

    /**
     * The parts a `Success` puts in the call's `ToolMessage`, or why it cannot: decided when the tool
     * runs, so a refusal is the call's error result, never a failed update. `Parts` are kept as they
     * are unless they have no content, or more inline bytes in total than one part may carry - every
     * checkpoint copies them.
     */
    private def resultParts(name: String, content: ToolContent): Either[String, Vector[ContentPart]] =
      content match
        case ToolContent.Json(value)                                => Right(Vector(ContentPart.Text(rendered(value))))
        case ToolContent.Parts(parts) if !Message.hasContent(parts) => Left(s"Tool '$name' returned no content")
        case ToolContent.Parts(parts) if ContentPart.inlineBytes(parts) > ContentPart.MaxInlineBytes =>
          Left(
            s"Tool '$name' returned ${ContentPart.inlineBytes(parts)} inline bytes, more than the bound of " +
              s"${ContentPart.MaxInlineBytes}; return larger media as a Url or a ProviderFile"
          )
        case ToolContent.Parts(parts) => Right(parts)

    /**
     * A string result is the string itself, not a quoted JSON string - except a blank one, which a
     * `ToolMessage` refuses, so it is recorded in its quoted JSON form.
     */
    private def rendered(content: ujson.Value): String = ToolErrors.storedText(content)
