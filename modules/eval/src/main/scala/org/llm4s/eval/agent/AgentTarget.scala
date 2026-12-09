package org.llm4s.eval.agent

import org.llm4s.agent.{ Agent, AgentResult, AgentRun, AgentStatus }
import org.llm4s.agent.delegation.ChildRef
import org.llm4s.agent.events.{ AgentEvents, ToolExecuted, ToolExecutionOutcome }
import org.llm4s.agent.graph.{ RunConfig, RunId, StreamEvent, ThreadId }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ProcessingError }
import org.llm4s.eval.{ CanonicalJson, CaseContext, Hashing, Target, TargetFingerprint, TargetOutput }
import org.llm4s.llmconnect.model.{ AssistantMessage, ToolCallId, UsageSummary }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import upickle.default.{ ReadWriter, readwriter }

import scala.concurrent.duration.{ FiniteDuration, NANOSECONDS }
import scala.util.Try

/**
 * An agent as an evaluation target (docs/design/llm4s-eval.md, "Targets"). Needs `llm4s-agent` on the classpath, which
 * `llm4s-eval` declares optional.
 */
@Experimental
object AgentTarget {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Runs `agent` once per case, on the case's input as the query, on a fresh `ThreadId`, with `config` and a fresh
   * `RunId` each time (one `RunConfig` value would otherwise give every case the same run id). So
   * `AgentResult.messages` is this case's run alone. The turn is streamed with its delegated children's events
   * (`Agent.stream(..., nested = true)`), which is how the outcome learns whether each tool call succeeded and which
   * tools a delegated subagent called: a child's messages stay in its own thread. The thread, its children included,
   * is forgotten once its outcome is read, whatever it was, so a long dataset does not fill the agent's runtime; a
   * suspended thread is not left to resume.
   *
   * A fresh thread does not isolate memory: a long-term store or semantic memory middleware recalls across threads by
   * tenant, so concurrent cases on one agent can leak into each other. Evaluate an agent with no memory, or give each
   * case a store of its own.
   *
   * The run's `Left` (a provider, tool-loop or middleware failure, or a cancelled run at the case's timeout) is the
   * case's error, and so is a run whose stream dropped events (a `LiveGap`), since a dropped child event could hide a
   * call a check must see. A guardrail block, a cut-off answer, a spent step or token budget and a suspension are
   * outcomes, returned as an [[AgentOutcome]] for the scorers to judge. The case meter records `AgentResult.runUsage`,
   * the calls the run committed; a failed run's calls are only in the run meter (`Eval.meter` on the agent's client).
   *
   * llm4s cannot see the agent's model or system prompt, so the target is not cached unless
   * `EvalOptions.cacheOpaqueTargets` is set; then bump `version` whenever the agent changes.
   *
   * @param name    the target's name in the record
   * @param version the agent's version, which the caller bumps when its prompt, tools or model change
   * @param agent   the agent to run
   * @param config  the run's tenant, budgets and the like; its `runId` is replaced per case
   */
  def apply(
    name: String,
    version: String,
    agent: Agent,
    config: RunConfig = RunConfig()
  ): Target[String, AgentOutcome] =
    new AgentRunTarget(name, version, agent, config)

  final private class AgentRunTarget(name: String, version: String, agent: Agent, config: RunConfig)
      extends Target[String, AgentOutcome] {

    private val options: ujson.Obj = {
      val o = ujson.Obj("agent" -> agent.id.value, "maxSupersteps" -> config.budgets.maxSupersteps)
      config.budgets.maxTokens.foreach(n => o("maxTokens") = ujson.Num(n.toDouble))
      o
    }

    val fingerprint: TargetFingerprint = TargetFingerprint(name, version, None, options)

    def cacheKey(input: String): String =
      Hashing.sha256Hex(
        ujson.Obj(
          "kind"    -> "agent",
          "name"    -> name,
          "version" -> version,
          "options" -> options,
          "input"   -> CanonicalJson.writeJs(input)
        )
      )

    def promptHash(input: String): Option[String] = None

    def run(input: String, context: CaseContext): Result[TargetOutput[AgentOutcome]] = {
      val threadId  = ThreadId(java.util.UUID.randomUUID().toString)
      val runConfig = config.withRunId(RunId.random())
      val seen      = new Seen
      val startedAt = System.nanoTime()
      val result = Try(agent.stream(threadId, input, runConfig, Nil, true)(seen.record)).toEither.left
        .map(e => ProcessingError("agent-target", s"the agent threw ${LLMError.describeCause(e)}", Some(e)))
        .flatten
        .flatMap(awaitTurn)
      val latency = FiniteDuration(math.max(0L, System.nanoTime() - startedAt), NANOSECONDS)
      forget(threadId, runConfig)
      for {
        r <- result
        _ <- Either.cond(
          !seen.lost,
          (),
          ProcessingError(
            "agent-target",
            "the run's event stream dropped events (a LiveGap), so its tool calls, a subagent's included, are not known"
          )
        )
      } yield {
        context.meter.record(r.runUsage)
        TargetOutput(AgentOutcome.from(r, agent.id.value, seen), latency, r.runUsage.byModel.keySet)
      }
    }

    /** `run.await()`, and on a cancellation the turn's end, as a blocking `Agent.run` waits for it. */
    private def awaitTurn(run: AgentRun): Result[AgentResult] =
      run.await() match {
        case cancelled @ Left(_: CancelledError) =>
          if (run.cancelAndAwaitEnd()) run.awaitEnded().fold(_ => cancelled, Right(_)) else cancelled
        case other => other
      }

    /**
     * Forgets the case's thread and its children, with the interrupt flag cleared, as `Agent.forgetUnnamed` does, so a
     * case cancelled at its timeout still removes its thread; the flag is set again after.
     */
    private def forget(threadId: ThreadId, runConfig: RunConfig): Unit = {
      val interrupted = Thread.interrupted()
      val forgot      = Try(agent.forget(threadId, runConfig)).toEither
      if (interrupted) Thread.currentThread().interrupt()
      forgot.fold(e => Left(LLMError.describeCause(e)), _.left.map(_.message)).left.foreach { why =>
        logger.warn(s"llm4s-eval: the thread ${threadId.value} of a case was not forgotten: $why")
      }
    }
  }

  /**
   * What the turn's stream reported, read by the listener's thread and, after `await`, the case's: each root tool call's
   * result by its id, each delegated child's executed calls (with the arguments its live `ToolCallStarted` gave), and
   * whether any event was dropped.
   */
  final private[agent] class Seen {
    private val lock                                                = new Object
    private var root: Map[ToolCallId, ToolExecuted]                 = Map.empty
    private var childArgs: Map[(ThreadId, ToolCallId), ujson.Value] = Map.empty
    private var children: Vector[(ChildRef, ToolExecuted)]          = Vector.empty
    private var gap: Boolean                                        = false

    def record(event: StreamEvent): Unit = lock.synchronized(visit(event, None))

    private def visit(event: StreamEvent, child: Option[ChildRef]): Unit = event match {
      case StreamEvent.Nested(ref, inner) => visit(inner, Some(ref))
      case StreamEvent.LiveGap(_)         => gap = true
      case AgentEvents.ToolExecuted(t) =>
        child match {
          case None => root = root.updated(t.toolCallId, t)
          case Some(ref) =>
            val at = children.indexWhere { case (r, e) => r.threadId == ref.threadId && e.toolCallId == t.toolCallId }
            children = if (at < 0) children :+ (ref -> t) else children.updated(at, ref -> t)
        }
      case AgentEvents.ToolCallStarted(s) =>
        child.foreach(ref => childArgs = childArgs.updated((ref.threadId, s.toolCallId), s.arguments))
      case _ => ()
    }

    def lost: Boolean = lock.synchronized(gap)

    def result(id: ToolCallId): Option[ToolExecuted] = lock.synchronized(root.get(id))

    def delegated: Vector[CalledTool] = lock.synchronized {
      children.map { case (ref, t) =>
        CalledTool(
          t.tool,
          childArgs.getOrElse((ref.threadId, t.toolCallId), ujson.Null),
          ref.agent.value,
          ref.depth,
          succeeded(t.outcome)
        )
      }
    }
  }

  /** Whether a tool's recorded outcome is a success: `None` while it waits for an approval or an answer. */
  private[agent] def succeeded(outcome: ToolExecutionOutcome): Option[Boolean] = outcome match {
    case ToolExecutionOutcome.Succeeded                                                             => Some(true)
    case ToolExecutionOutcome.Errored | ToolExecutionOutcome.Denied | ToolExecutionOutcome.Rejected => Some(false)
    case ToolExecutionOutcome.NeedsApproval | ToolExecutionOutcome.Asked                            => None
  }
}

/**
 * How an agent's turn ended, as a run record stores it: `AgentStatus` without its payloads. `Blocked` keeps the
 * guardrail's name and never its reason, which may quote what it refused (#2853); `Suspended` drops the pending
 * interrupts.
 *
 * Written as the case's name (`"Completed"`, `"StepLimitReached"`), and `Blocked` as `{"blocked": "<guardrail>"}`; part
 * of run-record format 1.
 */
@Experimental
enum OutcomeStatus {

  /** The agent gave a final answer. */
  case Completed

  /** The final answer was cut off at the model's output limit. */
  case Truncated

  /** The turn used the agent's `maxSteps` model calls without a final answer. */
  case StepLimitReached

  /** The run used its token budget without a final answer. */
  case TokenLimitReached

  /** The turn is waiting on approvals, questions or breakpoints. */
  case Suspended

  /** A guardrail, or a middleware, named `guardrail` refused the turn. */
  case Blocked(guardrail: String)
}

@Experimental
object OutcomeStatus {

  /** `status` without its payloads. */
  def of(status: AgentStatus): OutcomeStatus = status match {
    case AgentStatus.Completed(_)      => Completed
    case AgentStatus.Truncated(_)      => Truncated
    case AgentStatus.StepLimitReached  => StepLimitReached
    case AgentStatus.TokenLimitReached => TokenLimitReached
    case AgentStatus.Suspended(_)      => Suspended
    case AgentStatus.Blocked(name, _)  => Blocked(name)
  }

  /** The status for a person: its case's name, and `Blocked(<guardrail>)`. */
  def label(status: OutcomeStatus): String = status match {
    case Blocked(guardrail) => s"Blocked($guardrail)"
    case other              => other.toString
  }

  private val byName: Map[String, OutcomeStatus] =
    Seq(Completed, Truncated, StepLimitReached, TokenLimitReached, Suspended).map(s => s.toString -> s).toMap

  private[eval] def toJson(status: OutcomeStatus): ujson.Value = status match {
    case Blocked(guardrail) => ujson.Obj("blocked" -> guardrail)
    case other              => ujson.Str(other.toString)
  }

  private[eval] def fromJson(json: ujson.Value): Either[String, OutcomeStatus] = json match {
    case ujson.Str(name) => byName.get(name).toRight(s"unknown status '$name'")
    case ujson.Obj(fields) if fields.keySet == Set("blocked") =>
      fields("blocked").strOpt.map(Blocked(_)).toRight("blocked: not a string")
    case other => Left(s"not a status: ${other.render()}")
  }

  /** The record's encoding: the case's name as a string; `Blocked` as `{"blocked": "<guardrail>"}`. */
  given ReadWriter[OutcomeStatus] =
    readwriter[ujson.Value].bimap[OutcomeStatus](toJson, json => fromJson(json).fold(AgentOutcome.refuse, identity))
}

/**
 * A tool call the agent made: the tool's name and arguments, which agent called it, at which depth of delegation, and
 * whether it succeeded. The provider's call id is left out: it differs on every live run, and the record keeps only
 * what a diff should show.
 *
 * @param name      the tool's name
 * @param arguments its arguments, as the model gave them; `null` for a delegated call whose arguments the stream did
 *                  not carry
 * @param agent     the id of the agent that called it: the root agent, one a handoff moved the turn to, or a subagent
 * @param depth     0 for a call in the run's own thread; 1 for a subagent's, 2 for a subagent's subagent, and so on
 * @param succeeded `Some(true)` when the tool returned a success; `Some(false)` when it failed: an error result, a
 *                  failed argument check, an unknown tool, a denial or a rejection; `None` when it has no result: it
 *                  waits for an approval or an answer, never ran (the turn ended first, or it was a handoff), or the
 *                  outcome was built without one
 */
@Experimental
final case class CalledTool private (
  name: String,
  arguments: ujson.Value,
  agent: String,
  depth: Int,
  succeeded: Option[Boolean]
) {
  def withName(name: String): CalledTool                    = copy(name = name)
  def withArguments(arguments: ujson.Value): CalledTool     = copy(arguments = arguments)
  def withAgent(agent: String): CalledTool                  = copy(agent = agent)
  def withDepth(depth: Int): CalledTool                     = copy(depth = depth)
  def withSucceeded(succeeded: Boolean): CalledTool         = copy(succeeded = Some(succeeded))
  def withSucceeded(succeeded: Option[Boolean]): CalledTool = copy(succeeded = succeeded)
}

@Experimental
object CalledTool {

  /** A call; the defaults (no arguments, the root agent `agent`, a success) suit a scorer's own tests. */
  def apply(
    name: String,
    arguments: ujson.Value = ujson.Obj(),
    agent: String = "agent",
    depth: Int = 0,
    succeeded: Option[Boolean] = Some(true)
  ): CalledTool = new CalledTool(name, arguments, agent, depth, succeeded)
}

/**
 * The tokens a run used, as `AgentResult.runUsage` counts them, subagents included. The cost and the per-model split
 * are in the record's `cost` section, which the case meter feeds.
 *
 * @param input    input tokens
 * @param output   output tokens
 * @param thinking thinking tokens (0 when the provider reports none)
 */
@Experimental
final case class AgentTokens private (input: Long, output: Long, thinking: Long) {
  def withInput(input: Long): AgentTokens       = copy(input = input)
  def withOutput(output: Long): AgentTokens     = copy(output = output)
  def withThinking(thinking: Long): AgentTokens = copy(thinking = thinking)
}

@Experimental
object AgentTokens {
  def apply(input: Long = 0L, output: Long = 0L, thinking: Long = 0L): AgentTokens =
    new AgentTokens(input, output, thinking)

  /** The token counts of `usage`. */
  def of(usage: UsageSummary): AgentTokens =
    new AgentTokens(usage.inputTokens, usage.outputTokens, usage.thinkingTokens)
}

/**
 * What an agent target returns for one case, and what the record stores as its output.
 *
 * @param answer    the final answer, when the turn `Completed` (`AgentResult.answer`)
 * @param status    how the turn ended
 * @param toolCalls the run's own calls (depth 0), in the order of its assistant messages: every call the model made,
 *                  whether it ran, failed, or waits for an approval; then each delegated subagent's calls (depth 1 and
 *                  more), in the order they ran. A block removes the turn's messages, so for `Blocked` there are no
 *                  calls of depth 0
 * @param steps     the model turns the run committed in its own thread (its assistant messages), of any agent a handoff
 *                  moved it to; not a delegated subagent's. 0 for `Blocked`
 * @param tokens    the tokens of `AgentResult.runUsage`: the calls the run committed, subagents included
 */
@Experimental
final case class AgentOutcome private (
  answer: Option[String],
  status: OutcomeStatus,
  toolCalls: Vector[CalledTool],
  steps: Int,
  tokens: AgentTokens
) {
  def withAnswer(answer: String): AgentOutcome                   = copy(answer = Some(answer))
  def withAnswer(answer: Option[String]): AgentOutcome           = copy(answer = answer)
  def withStatus(status: OutcomeStatus): AgentOutcome            = copy(status = status)
  def withToolCalls(toolCalls: Vector[CalledTool]): AgentOutcome = copy(toolCalls = toolCalls)
  def withSteps(steps: Int): AgentOutcome                        = copy(steps = steps)
  def withTokens(tokens: AgentTokens): AgentOutcome              = copy(tokens = tokens)
}

@Experimental
object AgentOutcome {

  /** An outcome; the defaults (no tool call, no step, no token) suit a scorer's own tests. */
  def apply(
    answer: Option[String],
    status: OutcomeStatus,
    toolCalls: Vector[CalledTool] = Vector.empty,
    steps: Int = 0,
    tokens: AgentTokens = AgentTokens()
  ): AgentOutcome = new AgentOutcome(answer, status, toolCalls, steps, tokens)

  /** The outcome of `result`, a run on a thread of its own by agent `root`, with what its stream reported. */
  private[agent] def from(result: AgentResult, root: String, seen: AgentTarget.Seen): AgentOutcome = {
    val turns = result.messages.collect { case m: AssistantMessage => m }.toVector
    val own = turns.flatMap(_.toolCalls.map { c =>
      val ran = seen.result(c.id)
      CalledTool(c.name, c.arguments, ran.fold(root)(_.agent), 0, ran.flatMap(t => AgentTarget.succeeded(t.outcome)))
    })
    new AgentOutcome(
      answer = result.answer,
      status = OutcomeStatus.of(result.status),
      toolCalls = own ++ seen.delegated,
      steps = turns.size,
      tokens = AgentTokens.of(result.runUsage)
    )
  }

  private[eval] def refuse(why: String): Nothing = throw new upickle.core.Abort(s"not an agent outcome: $why")

  private def write(o: AgentOutcome): ujson.Value = ujson.Obj(
    "answer" -> o.answer.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "status" -> OutcomeStatus.toJson(o.status),
    "toolCalls" -> ujson.Arr.from(o.toolCalls.map { c =>
      ujson.Obj(
        "name"      -> c.name,
        "arguments" -> c.arguments,
        "agent"     -> c.agent,
        "depth"     -> ujson.Num(c.depth.toDouble),
        "succeeded" -> c.succeeded.fold[ujson.Value](ujson.Null)(ujson.Bool(_))
      )
    }),
    "steps" -> ujson.Num(o.steps.toDouble),
    "tokens" -> ujson.Obj(
      "input"    -> ujson.Num(o.tokens.input.toDouble),
      "output"   -> ujson.Num(o.tokens.output.toDouble),
      "thinking" -> ujson.Num(o.tokens.thinking.toDouble)
    )
  )

  private def read(json: ujson.Value): Either[String, AgentOutcome] = {
    def field(o: ujson.Obj, name: String): Either[String, ujson.Value] = o.value.get(name).toRight(s"no '$name'")
    def count(v: ujson.Value, at: String): Either[String, Long] =
      v.numOpt.filter(n => n.isWhole && n >= 0 && n <= 9.007199254740992e15).map(_.toLong).toRight(s"$at: not a count")
    def call(v: ujson.Value): Either[String, CalledTool] = v match {
      case c: ujson.Obj =>
        for {
          name      <- field(c, "name").flatMap(_.strOpt.toRight("toolCalls: a name is not a string"))
          arguments <- field(c, "arguments")
          agent     <- field(c, "agent").flatMap(_.strOpt.toRight("toolCalls: an agent is not a string"))
          depth     <- field(c, "depth").flatMap(count(_, "toolCalls: depth")).filterOrElse(_ <= Int.MaxValue, "depth")
          succeeded <- field(c, "succeeded").flatMap {
            case ujson.Null => Right(None)
            case b          => b.boolOpt.map(Some(_)).toRight("toolCalls: succeeded is not a boolean")
          }
        } yield CalledTool(name, arguments, agent, depth.toInt, succeeded)
      case _ => Left("toolCalls: a call is not an object")
    }
    for {
      o <- json.objOpt.map(ujson.Obj(_)).toRight("not an object")
      answer <- field(o, "answer").flatMap {
        case ujson.Null => Right(None)
        case v          => v.strOpt.map(Some(_)).toRight("answer: not a string")
      }
      status <- field(o, "status").flatMap(OutcomeStatus.fromJson)
      calls  <- field(o, "toolCalls").flatMap(_.arrOpt.toRight("toolCalls: not an array"))
      tools <- calls.foldLeft[Either[String, Vector[CalledTool]]](Right(Vector.empty))((acc, v) =>
        acc.flatMap(cs => call(v).map(cs :+ _))
      )
      steps    <- field(o, "steps").flatMap(count(_, "steps")).filterOrElse(_ <= Int.MaxValue, "steps: too large")
      tokens   <- field(o, "tokens").flatMap(_.objOpt.map(ujson.Obj(_)).toRight("tokens: not an object"))
      input    <- field(tokens, "input").flatMap(count(_, "tokens.input"))
      output   <- field(tokens, "output").flatMap(count(_, "tokens.output"))
      thinking <- field(tokens, "thinking").flatMap(count(_, "tokens.thinking"))
    } yield new AgentOutcome(answer, status, tools, steps.toInt, AgentTokens(input, output, thinking))
  }

  /**
   * The record's encoding: `{"answer", "status", "steps", "tokens": {"input", "output", "thinking"}, "toolCalls":
   * [{"agent", "arguments", "depth", "name", "succeeded"}]}`, `answer` and `succeeded` `null` when there is none, and
   * `status` as [[OutcomeStatus]] writes it. Cost and the per-model split are not here: they are in the record's `cost`.
   */
  given ReadWriter[AgentOutcome] =
    readwriter[ujson.Value].bimap[AgentOutcome](write, json => read(json).fold(refuse, identity))
}
