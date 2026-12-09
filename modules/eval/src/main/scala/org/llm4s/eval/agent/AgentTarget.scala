package org.llm4s.eval.agent

import org.llm4s.agent.{ Agent, AgentResult, AgentStatus }
import org.llm4s.agent.graph.{ RunConfig, RunId, ThreadId }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.eval.{ CanonicalJson, CaseContext, Hashing, RunRecord, Target, TargetFingerprint, TargetOutput }
import org.llm4s.llmconnect.model.{ AssistantMessage, UsageSummary }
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
   * Runs `agent` once per case, on the case's input as the query: `Agent.run` on a fresh `ThreadId`, with `config` and
   * a fresh `RunId` each time (one `RunConfig` value would otherwise give every case the same run id). So
   * `AgentResult.messages` is this case's run alone. The thread is forgotten once its outcome is read, whatever it was,
   * so a long dataset does not fill the agent's runtime; a suspended thread is not left to resume.
   *
   * A fresh thread does not isolate memory: a long-term store or semantic memory middleware recalls across threads by
   * tenant, so concurrent cases on one agent can leak into each other. Evaluate an agent with no memory, or give each
   * case a store of its own.
   *
   * The run's `Left` (a provider, tool-loop or middleware failure, or a cancelled run at the case's timeout) is the
   * case's error. A guardrail block, a cut-off answer, a spent step or token budget and a suspension are outcomes,
   * returned as an [[AgentOutcome]] for the scorers to judge. The case meter records `AgentResult.runUsage`, the calls
   * the run committed; a failed run's calls are only in the run meter (`Eval.meter` on the agent's client).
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
      val startedAt = System.nanoTime()
      val result = Try(agent.run(threadId, input, runConfig)).toEither.left
        .map(e => ProcessingError("agent-target", s"the agent threw ${LLMError.describeCause(e)}", Some(e)))
        .flatten
      val latency = FiniteDuration(math.max(0L, System.nanoTime() - startedAt), NANOSECONDS)
      result match {
        case Left(_) => agent.forgetUnnamed(threadId, runConfig)
        case Right(_) =>
          agent
            .forget(threadId, runConfig)
            .left
            .foreach(e =>
              logger.warn(s"llm4s-eval: the thread ${threadId.value} of a case was not forgotten: ${e.message}")
            )
      }
      result.map { r =>
        context.meter.record(r.runUsage)
        TargetOutput(AgentOutcome.of(r), latency, r.runUsage.byModel.keySet)
      }
    }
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
 * A tool call the model made: the tool's name and its arguments. The provider's call id is left out: it differs on
 * every live run, and the record keeps only what a diff should show.
 *
 * @param name      the tool's name
 * @param arguments its arguments, as the model gave them
 */
@Experimental
final case class CalledTool private (name: String, arguments: ujson.Value) {
  def withName(name: String): CalledTool                = copy(name = name)
  def withArguments(arguments: ujson.Value): CalledTool = copy(arguments = arguments)
}

@Experimental
object CalledTool {
  def apply(name: String, arguments: ujson.Value = ujson.Obj()): CalledTool = new CalledTool(name, arguments)
}

/**
 * What an agent target returns for one case, and what the record stores as its output.
 *
 * @param answer    the final answer, when the turn `Completed` (`AgentResult.answer`)
 * @param status    how the turn ended
 * @param toolCalls the tool calls of the run's assistant messages, in order: every call the model made, whether it ran,
 *                  failed, or waits for an approval. Empty for `Blocked`, since a block removes the turn's messages
 * @param steps     the model turns the run committed in its thread (its assistant messages), of any agent a handoff
 *                  moved it to; not a delegated subagent's, which run in threads of their own. 0 for `Blocked`
 * @param usage     `AgentResult.runUsage`: the calls the run committed, subagents included
 */
@Experimental
final case class AgentOutcome private (
  answer: Option[String],
  status: OutcomeStatus,
  toolCalls: Vector[CalledTool],
  steps: Int,
  usage: UsageSummary
) {
  def withAnswer(answer: String): AgentOutcome                   = copy(answer = Some(answer))
  def withAnswer(answer: Option[String]): AgentOutcome           = copy(answer = answer)
  def withStatus(status: OutcomeStatus): AgentOutcome            = copy(status = status)
  def withToolCalls(toolCalls: Vector[CalledTool]): AgentOutcome = copy(toolCalls = toolCalls)
  def withSteps(steps: Int): AgentOutcome                        = copy(steps = steps)
  def withUsage(usage: UsageSummary): AgentOutcome               = copy(usage = usage)
}

@Experimental
object AgentOutcome {

  /** An outcome; the defaults (no tool call, no step, no usage) suit a scorer's own tests. */
  def apply(
    answer: Option[String],
    status: OutcomeStatus,
    toolCalls: Vector[CalledTool] = Vector.empty,
    steps: Int = 0,
    usage: UsageSummary = UsageSummary()
  ): AgentOutcome = new AgentOutcome(answer, status, toolCalls, steps, usage)

  /** The outcome of `result`, a run on a thread of its own. */
  def of(result: AgentResult): AgentOutcome = {
    val turns = result.messages.collect { case m: AssistantMessage => m }.toVector
    new AgentOutcome(
      answer = result.answer,
      status = OutcomeStatus.of(result.status),
      toolCalls = turns.flatMap(_.toolCalls.map(c => CalledTool(c.name, c.arguments))),
      steps = turns.size,
      usage = result.runUsage
    )
  }

  private[eval] def refuse(why: String): Nothing = throw new upickle.core.Abort(s"not an agent outcome: $why")

  private def write(o: AgentOutcome): ujson.Value = ujson.Obj(
    "answer"    -> o.answer.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "status"    -> OutcomeStatus.toJson(o.status),
    "toolCalls" -> ujson.Arr.from(o.toolCalls.map(c => ujson.Obj("name" -> c.name, "arguments" -> c.arguments))),
    "steps"     -> ujson.Num(o.steps.toDouble),
    "usage"     -> RunRecord.usage(o.usage)
  )

  private def read(json: ujson.Value): Either[String, AgentOutcome] = {
    def field(o: ujson.Obj, name: String): Either[String, ujson.Value] = o.value.get(name).toRight(s"no '$name'")
    def call(v: ujson.Value): Either[String, CalledTool] = v match {
      case c: ujson.Obj =>
        for {
          name      <- field(c, "name").flatMap(_.strOpt.toRight("toolCalls: a name is not a string"))
          arguments <- field(c, "arguments")
        } yield CalledTool(name, arguments)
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
      steps <- field(o, "steps").flatMap(
        _.numOpt.filter(n => n.isWhole && n >= 0 && n <= Int.MaxValue).map(_.toInt).toRight("steps: not a count")
      )
      usage <- field(o, "usage").flatMap(RunRecord.readUsage)
    } yield new AgentOutcome(answer, status, tools, steps, usage)
  }

  /**
   * The record's encoding: `{"answer", "status", "steps", "toolCalls": [{"arguments", "name"}], "usage"}`, `answer`
   * `null` when there is none, `status` as [[OutcomeStatus]] writes it, and `usage` field by field as the record's cost
   * writes a usage summary, so the record does not change when core's codec does.
   */
  given ReadWriter[AgentOutcome] =
    readwriter[ujson.Value].bimap[AgentOutcome](write, json => read(json).fold(refuse, identity))
}
