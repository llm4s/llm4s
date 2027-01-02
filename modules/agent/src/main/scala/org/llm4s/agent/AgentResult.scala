package org.llm4s.agent

import org.llm4s.annotation.{ Experimental, Stable }
import org.llm4s.agent.delegation.DelegatedRequest
import org.llm4s.agent.graph.{ Breakpoint, InterruptId, RunId, ThreadId }
import org.llm4s.agent.graph.toolloop.{
  ApprovalDecision,
  ApprovalRequest,
  BreakpointRequest,
  MiddlewareQuestionRequest,
  OutputFormat,
  ToolQuestionRequest
}
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ Message, ToolCallId, UsageSummary }
import org.llm4s.types.Result
import upickle.default.ReadWriter

/**
 * How an agent's turn ended, or why it is waiting.
 *
 * Every successful `Agent.run`, `resume` and `recover` returns an [[AgentResult]] whose `status` is one of these
 * cases, so a caller matches on it to decide what to do next: read the answer of a `Completed` turn (also
 * [[AgentResult.answer]]), continue or retry a `Truncated`, `StepLimitReached` or `TokenLimitReached` one,
 * report a `Blocked` one, and answer the interrupts of a `Suspended` one with `Agent.resume`. A guardrail block,
 * a cut-off answer, a spent budget and a pause for a person are outcomes, not errors: provider, tool and
 * middleware failures are the `Left` of the run's `Result` instead, and never appear here.
 *
 * {{{
 * agent.run("Summarise the release notes").map(_.status match
 *   case AgentStatus.Completed(answer)     => answer
 *   case AgentStatus.Truncated(partial)    => partial + " [cut off]"
 *   case AgentStatus.Blocked(guardrail, _) => s"refused by $guardrail"
 *   case AgentStatus.StepLimitReached      => "no answer within the step limit"
 *   case AgentStatus.TokenLimitReached     => "no answer within the token budget"
 *   case AgentStatus.Suspended(suspension) => s"waiting: $suspension"
 * )
 * }}}
 *
 * `Completed`, `Truncated` and `Blocked` are closed: each is exactly the fields it has, and anything more about the
 * turn goes on [[AgentResult]]. `Suspended` holds a [[Suspension]], which can gain a kind of pending interrupt
 * without breaking a caller.
 */
@Stable
enum AgentStatus:

  /** The active agent gave a final answer; `answer` is its content. */
  case Completed(answer: String)

  /**
   * The active agent's final answer was cut off: the model stopped at its output limit (`FinishReason.Length`,
   * `CompletionOptions.maxTokens` or the model's own cap) before it finished. `partialAnswer` is what it wrote, stored
   * in the thread as any answer is; it is not an [[AgentResult.answer]], since it is incomplete. It is empty, and
   * nothing is stored, when the model was cut off before it wrote any text: its whole output allowance went on
   * thinking, so raise `maxTokens` or lower the reasoning effort. An agent with a response format
   * (`AgentBuilder.withOutput`) ends `Truncated` too: a cut-off answer is not checked against the schema, and no
   * corrective retry is spent on it (#2933). Like
   * `StepLimitReached`, a completed turn: the next turn runs normally, so a caller can ask the agent to go on, or
   * run again with a higher limit (RFC 0009, open question 6).
   */
  case Truncated(partialAnswer: String)

  /**
   * A guardrail refused the turn: `guardrail` is the first failing guardrail's name, `reason` every
   * failure's error. A middleware that blocks a turn itself is named the same way: `guardrail` is then its id, and
   * `reason` the one it gave. An input block stores nothing of the turn; an output block removes it - the
   * query, any tool calls and the answer - so `messages` is the history from before the turn. Usage
   * keeps the turn's model calls. The thread is usable, and the next turn runs normally.
   *
   * `reason` is `Some` on the result of the run that was blocked and `None` everywhere else (#2853): a reason may
   * quote the text the guardrail refused, so it is never stored, and a status rebuilt from the thread - a delegated
   * child's, read again by its parent - names the guardrail only. So does a turn whose query was refused at admission
   * in one call and blocked in another (#2854): a queued entry its submitter admitted (`Agent.admit` returned the
   * reason there), or a turn held at a breakpoint before its first step and resumed. Keep the reason yourself if you
   * need it later.
   */
  case Blocked(guardrail: String, reason: Option[String])

  /** The turn used the active agent's `maxSteps` model calls without a final answer. */
  case StepLimitReached

  /**
   * The run used its token budget (`RunBudgets.maxTokens`) without a final answer: at the budget the turn
   * ended before the next model call. The calls in flight when the budget was crossed were not interrupted,
   * so `usage` can exceed the budget by one call, or by one per task running at once (parallel subagents). Like `StepLimitReached`, a completed turn: the next
   * turn, with its own budget, runs normally.
   */
  case TokenLimitReached

  /**
   * The turn is parked on the interrupts `suspension` lists: tool approvals, tool questions, middleware questions,
   * static breakpoints and the interrupts of suspended subagents, each keyed by its interrupt id. Answer them - any
   * non-empty subset at a time - with [[AgentResult.approve]], [[AgentResult.reject]] and [[AgentResult.edit]]
   * (approvals), [[AgentResult.reply]] (a tool's or a middleware's question, with its answer type) and
   * [[AgentResult.proceed]] (breakpoints), and continue with [[Agent.resume]]; unanswered ones stay pending.
   */
  @Experimental case Suspended(suspension: Suspension)

/**
 * What a suspended turn waits on ([[AgentStatus.Suspended]]), each interrupt keyed by its id.
 *
 * `delegated` lists the interrupts of suspended subagents (design 4.46), flattened: each child interrupt under the
 * composite id `<parent interrupt>~<child interrupt>` (a grandchild's `p~c~g`), with the child run that waits. The
 * [[AgentResult]] helpers answer them by that id, encoding the answer the child expects, and [[Agent.resume]] routes
 * each to its child through the parent. A `task` call waiting on its child is listed only here, never in `questions`.
 *
 * @param approvals tool calls waiting for approval
 * @param questions questions tools asked
 * @param middlewareQuestions questions middleware asked
 * @param breakpoints static breakpoints holding a task
 * @param delegated interrupts of suspended subagents
 * @param taskCalls for each delegated interrupt's first segment (the root thread's interrupt it goes through), the id
 *   of the root thread's `task` call that waits on the child (#2451). A nested interrupt's `ChildRef.toolCallId` names
 *   the child's own `task` call instead. Empty when nothing is delegated
 * @param clientCalls calls to client tools ([[Agent.withClientTools]], RFC 0017), for the run's caller to run: answer
 *   each with `result.reply(id, ClientToolResult(content))`. Never in `questions`
 */
@Experimental
final case class Suspension private (
  approvals: Vector[(InterruptId, ApprovalRequest)],
  questions: Vector[(InterruptId, ToolQuestionRequest)],
  middlewareQuestions: Vector[(InterruptId, MiddlewareQuestionRequest)],
  breakpoints: Vector[(InterruptId, BreakpointRequest)],
  delegated: Vector[(InterruptId, DelegatedRequest)],
  taskCalls: Map[InterruptId, ToolCallId],
  clientCalls: Vector[(InterruptId, ToolQuestionRequest)]
):
  def withApprovals(value: Vector[(InterruptId, ApprovalRequest)]): Suspension     = copy(approvals = value)
  def withQuestions(value: Vector[(InterruptId, ToolQuestionRequest)]): Suspension = copy(questions = value)
  def withMiddlewareQuestions(value: Vector[(InterruptId, MiddlewareQuestionRequest)]): Suspension =
    copy(middlewareQuestions = value)
  def withBreakpoints(value: Vector[(InterruptId, BreakpointRequest)]): Suspension   = copy(breakpoints = value)
  def withDelegated(value: Vector[(InterruptId, DelegatedRequest)]): Suspension      = copy(delegated = value)
  def withTaskCalls(value: Map[InterruptId, ToolCallId]): Suspension                 = copy(taskCalls = value)
  def withClientCalls(value: Vector[(InterruptId, ToolQuestionRequest)]): Suspension = copy(clientCalls = value)

@Experimental
object Suspension:

  def apply(
    approvals: Vector[(InterruptId, ApprovalRequest)] = Vector.empty,
    questions: Vector[(InterruptId, ToolQuestionRequest)] = Vector.empty,
    middlewareQuestions: Vector[(InterruptId, MiddlewareQuestionRequest)] = Vector.empty,
    breakpoints: Vector[(InterruptId, BreakpointRequest)] = Vector.empty,
    delegated: Vector[(InterruptId, DelegatedRequest)] = Vector.empty,
    taskCalls: Map[InterruptId, ToolCallId] = Map.empty,
    clientCalls: Vector[(InterruptId, ToolQuestionRequest)] = Vector.empty
  ): Suspension =
    new Suspension(approvals, questions, middlewareQuestions, breakpoints, delegated, taskCalls, clientCalls)

  /** The 1.1 signature, kept for binary compatibility: no `clientCalls`. */
  def apply(
    approvals: Vector[(InterruptId, ApprovalRequest)],
    questions: Vector[(InterruptId, ToolQuestionRequest)],
    middlewareQuestions: Vector[(InterruptId, MiddlewareQuestionRequest)],
    breakpoints: Vector[(InterruptId, BreakpointRequest)],
    delegated: Vector[(InterruptId, DelegatedRequest)],
    taskCalls: Map[InterruptId, ToolCallId]
  ): Suspension =
    new Suspension(approvals, questions, middlewareQuestions, breakpoints, delegated, taskCalls, Vector.empty)

  /** The 1.0 signature, kept for binary compatibility: no `taskCalls`. */
  def apply(
    approvals: Vector[(InterruptId, ApprovalRequest)],
    questions: Vector[(InterruptId, ToolQuestionRequest)],
    middlewareQuestions: Vector[(InterruptId, MiddlewareQuestionRequest)],
    breakpoints: Vector[(InterruptId, BreakpointRequest)],
    delegated: Vector[(InterruptId, DelegatedRequest)]
  ): Suspension =
    new Suspension(approvals, questions, middlewareQuestions, breakpoints, delegated, Map.empty, Vector.empty)

/**
 * The outcome of one agent run: where it ran, how it ended, and the thread's state at its end. A
 * readable value, built only by [[Agent]]; a conversation continues by its `threadId`.
 *
 * @param threadId the conversation's thread
 * @param runId this run
 * @param activeAgent the agent the thread is with at the run's end: the next turn starts with it
 * @param status how the turn ended, or what it waits for
 * @param messages the thread's full history, without system prompts
 * @param usage the thread's total: token usage and cost accumulated over every run the thread has had, this one
 *   included, per model. It is not what this run cost: that is `runUsage`
 * @param runUsage what this run added to `usage`: the model calls it made and committed, per model - a `resume`'s or
 *   a `recover`'s are that run's alone, not the turn's earlier runs'. Counted by the runtime from the thread's usage
 *   as the run was admitted, so a first run on a thread with imported history, a continued conversation and a
 *   streamed run all report their own; a synchronous subagent's usage counts in the run its `task` call committed in,
 *   and a background child's whole-life usage enters with the first committed collecting `check_task`. Background
 *   collection is excluded from the collecting run's token budget. Like `usage`, it leaves out the calls of an attempt
 *   that committed nothing
 */
@Stable
final case class AgentResult private (
  threadId: ThreadId,
  runId: RunId,
  activeAgent: AgentId,
  status: AgentStatus,
  messages: Seq[Message],
  usage: UsageSummary,
  runUsage: UsageSummary
):

  /**
   * The final answer, when the turn `Completed`. A turn whose answer was cut off at the model's output limit has
   * none: its partial answer is on [[AgentStatus.Truncated]] (and in `messages`), never here.
   */
  def answer: Option[String] = status match
    case AgentStatus.Completed(text) => Some(text)
    case _                           => None

  /**
   * The answer read as `O`: the agent's response format ([[AgentBuilder.withOutput]]) makes it JSON of `O`'s
   * schema, and any JSON answer - fenced or in prose - reads too. `Left(ValidationError)` when the turn did not
   * complete, or the answer is not JSON, is JSON `null`, or does not read as `O`.
   */
  def decodeOutput[O: ReadWriter]: Result[O] =
    answer
      .toRight(ValidationError("output", AgentResult.noAnswer(status)))
      .flatMap(OutputFormat.decode[O])

  /** Approves the pending tool call `id`, for [[Agent.resume]]. */
  @Experimental
  def approve(id: InterruptId): (InterruptId, ujson.Value) = decide(id, ApprovalDecision.Approve)

  /** Rejects the pending tool call `id`: the model sees `Rejected: <reason>` as its result. */
  @Experimental
  def reject(id: InterruptId, reason: String): (InterruptId, ujson.Value) = decide(id, ApprovalDecision.Reject(reason))

  /** Approves the pending tool call `id` with new `arguments`, which replace the call's in the history. */
  @Experimental
  def edit(id: InterruptId, arguments: ujson.Value): (InterruptId, ujson.Value) =
    decide(id, ApprovalDecision.Edit(arguments))

  /** Answers the question `id` - a tool's or a middleware's - with `value`, of the asker's answer type. */
  @Experimental
  def reply[Ans: ReadWriter](id: InterruptId, value: Ans): (InterruptId, ujson.Value) =
    id -> upickle.default.writeJs(value)

  /** Continues the task the breakpoint `id` holds. */
  @Experimental
  def proceed(id: InterruptId): (InterruptId, ujson.Value) = id -> Breakpoint.proceed

  private def decide(id: InterruptId, decision: ApprovalDecision): (InterruptId, ujson.Value) =
    id -> upickle.default.writeJs(decision)

object AgentResult:

  /**
   * Why a turn that ended `status` has no answer to decode. A `Truncated` one says the output limit cut it off, and
   * what to change, so a cut-off answer is not mistaken for a malformed one (#2933).
   */
  private def noAnswer(status: AgentStatus): String = status match
    case AgentStatus.Truncated(partial) if partial.trim.isEmpty =>
      "the turn has no answer: it ended Truncated with no text, the model having used its whole output allowance " +
        "on thinking; raise CompletionOptions.maxTokens or lower the reasoning effort"
    case AgentStatus.Truncated(_) =>
      "the turn has no answer: it ended Truncated, its answer cut off at the model's output limit, so the partial " +
        "answer is not decoded; raise CompletionOptions.maxTokens"
    case other => s"the turn has no answer: it ended ${other.productPrefix}"

  private[agent] def apply(
    threadId: ThreadId,
    runId: RunId,
    activeAgent: AgentId,
    status: AgentStatus,
    messages: Seq[Message],
    usage: UsageSummary,
    runUsage: UsageSummary
  ): AgentResult = new AgentResult(threadId, runId, activeAgent, status, messages, usage, runUsage)
