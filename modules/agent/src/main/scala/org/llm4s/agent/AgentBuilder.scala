package org.llm4s.agent

import org.llm4s.annotation.{ Experimental, Stable }
import org.llm4s.agent.graph.{ BreakpointPhase, GraphRuntime, NodeId, RetentionPolicy }
import org.llm4s.agent.graph.middleware.{
  AgentMiddleware,
  GuardrailMiddleware,
  MiddlewareId,
  MiddlewareStack,
  PermissionMiddleware
}
import org.llm4s.agent.guardrails.{ InputGuardrail, OutputGuardrail }
import org.llm4s.agent.graph.tool.{ AgentTool, ToolArgumentValidator, ToolSet }
import org.llm4s.agent.graph.toolloop.{ LoopAgent, LoopHandoff, ModelStep, OutputFormat, ToolLoop }
import org.llm4s.agent.delegation.{
  AncestorPermissions,
  AncestorRules,
  BackgroundCatalog,
  BackgroundConfig,
  BackgroundTools,
  BoundAgent,
  DelegationConfig,
  DelegationMiddleware,
  DelegationPlan,
  InProcessBackgroundDriver,
  ParentScope,
  SubagentPlan,
  TaskTools,
  TypedAgent
}
import org.llm4s.agent.harness.HarnessProfile
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.CompletionOptions
import org.llm4s.toolapi.{ SchemaDefinition, ToolHintSource, ToolRegistry }
import org.llm4s.trace.Tracing
import org.llm4s.types.Result
import upickle.default.{ ReadWriter, Reader }

import scala.annotation.{ tailrec, varargs }

/**
 * An agent's settings, immutable: every `with*` returns a new builder, and [[build]] compiles it,
 * with every agent reachable through its handoffs, into an [[Agent]]. Start one with
 * [[Agent.builder]].
 *
 * Tools, middleware, prompt and step limit belong to the agent, not to a run: the compiled graph's
 * version covers them, so a thread is only ever continued by the graph it ran on. The runtime and
 * tracing are the root's: a handoff target's are ignored.
 */
@Stable
final class AgentBuilder private (
  private[agent] val id: String,
  client: LLMClient,
  tools: Vector[AgentTool[?]],
  validator: ToolArgumentValidator,
  toolValidators: Map[String, ToolArgumentValidator],
  systemPrompt: Option[String],
  options: CompletionOptions,
  middleware: Vector[AgentMiddleware],
  private val handoffs: Vector[Handoff],
  maxSteps: Int,
  runtime: Option[GraphRuntime],
  tracing: Option[Tracing],
  streaming: Boolean,
  private val interruptBefore: Vector[AgentNode],
  private val interruptAfter: Vector[AgentNode],
  maxPromptSectionTokens: Int,
  output: Option[OutputFormat],
  outputChecks: Vector[ujson.Value => Seq[String]],
  private val harness: Option[HarnessProfile],
  private val subagents: Vector[TypedAgent[?, ?]],
  private val delegation: Option[DelegationConfig],
  private val inherited: AgentBuilder.Inherited,
  inputGuardrails: Vector[InputGuardrail],
  outputGuardrails: Vector[OutputGuardrail],
  private val clientTools: Boolean
):

  private def copy(
    tools: Vector[AgentTool[?]] = tools,
    validator: ToolArgumentValidator = validator,
    toolValidators: Map[String, ToolArgumentValidator] = toolValidators,
    systemPrompt: Option[String] = systemPrompt,
    options: CompletionOptions = options,
    middleware: Vector[AgentMiddleware] = middleware,
    handoffs: Vector[Handoff] = handoffs,
    maxSteps: Int = maxSteps,
    runtime: Option[GraphRuntime] = runtime,
    tracing: Option[Tracing] = tracing,
    streaming: Boolean = streaming,
    interruptBefore: Vector[AgentNode] = interruptBefore,
    interruptAfter: Vector[AgentNode] = interruptAfter,
    maxPromptSectionTokens: Int = maxPromptSectionTokens,
    output: Option[OutputFormat] = output,
    outputChecks: Vector[ujson.Value => Seq[String]] = outputChecks,
    harness: Option[HarnessProfile] = harness,
    subagents: Vector[TypedAgent[?, ?]] = subagents,
    delegation: Option[DelegationConfig] = delegation,
    inherited: AgentBuilder.Inherited = inherited,
    inputGuardrails: Vector[InputGuardrail] = inputGuardrails,
    outputGuardrails: Vector[OutputGuardrail] = outputGuardrails,
    clientTools: Boolean = clientTools
  ): AgentBuilder =
    new AgentBuilder(
      id,
      client,
      tools,
      validator,
      toolValidators,
      systemPrompt,
      options,
      middleware,
      handoffs,
      maxSteps,
      runtime,
      tracing,
      streaming,
      interruptBefore,
      interruptAfter,
      maxPromptSectionTokens,
      output,
      outputChecks,
      harness,
      subagents,
      delegation,
      inherited,
      inputGuardrails,
      outputGuardrails,
      clientTools
    )

  /**
   * Adds the set's tools to the agent's, after any added before, as [[withMiddleware]], [[withHandoffs]] and the
   * guardrails add to theirs: each tool is checked with its set's validator, and the last set's validator also
   * checks the tools a harness or a middleware contributes. [[build]] returns a `Left` naming a tool two calls
   * defined (`tool 'name': duplicate tool name`). Named apart from the Stable [[withTools]] so that MiMa, which
   * skips an `@Experimental` method with every overload of its name, still checks that one (#2835).
   */
  @Experimental
  def withToolSet(tools: ToolSet): AgentBuilder =
    copy(
      tools = this.tools ++ tools.tools,
      validator = tools.validator,
      toolValidators = toolValidators ++ tools.tools.map(t => t.spec.name -> tools.validatorOf(t.spec.name))
    )

  /**
   * Adds the registry's tools to the agent's, after any added before, each adapted with
   * [[org.llm4s.agent.graph.tool.AgentTool.fromToolFunction]]; [[build]] checks them all as one
   * [[org.llm4s.agent.graph.tool.ToolSet]], and returns a `Left` naming a tool two calls defined
   * (`tool 'name': duplicate tool name`). A registry that is also an [[org.llm4s.toolapi.ToolHintSource]]
   * (`MCPToolRegistry`) gives each tool the hints it reports for it; any other tool has `ToolHints.default`.
   */
  def withTools(registry: ToolRegistry): AgentBuilder = {
    val added = AgentBuilder.adapted(registry)
    copy(
      tools = tools ++ added,
      toolValidators = toolValidators ++ added.map(_.spec.name -> ToolArgumentValidator.default)
    )
  }

  /** Sent first on every model call of this agent; never stored in the thread's history. */
  def withSystemPrompt(prompt: String): AgentBuilder = copy(systemPrompt = Some(prompt))

  /** The options every model call of this agent is made with; their `tools` are replaced by the agent's. */
  def withCompletionOptions(options: CompletionOptions): AgentBuilder = copy(options = options)

  /**
   * Appends `middleware` to the agent's stack, in order. The root agent's run-boundary hooks guard
   * the whole family: its `admit` and `beforeAgent` run on every turn's query, before the active agent's own,
   * and its `afterAgent` on every final answer, after the answering agent's own - so a
   * [[org.llm4s.agent.graph.middleware.GuardrailMiddleware]] on the root still applies after a
   * handoff. A handoff target's boundary hooks apply only while it is active, and model and tool
   * wrappers (`wrapModelCall`, `wrapToolCall`) only to the agent they are given to. [[build]] refuses a middleware
   * whose id the agent uses itself (`MiddlewareId.reserved`: `agent-guardrails`, `delegation`, ...).
   */
  @Experimental
  def withMiddleware(middleware: AgentMiddleware*): AgentBuilder = copy(middleware = this.middleware ++ middleware)

  /** Appends `handoffs` to the agent's handoffs, in order. */
  def withHandoffs(handoffs: Handoff*): AgentBuilder = copy(handoffs = this.handoffs ++ handoffs)

  /**
   * Appends `guardrails` to the checks every turn's query goes through before the model sees it, in order; a second
   * call adds to the first. A guardrail that fails ends the turn `AgentStatus.Blocked(name, reason)` and the turn
   * stores nothing; one that transforms the query passes its result to the next. On the root agent they guard the
   * whole family, as a root `GuardrailMiddleware` does: they run on every turn's query, whichever agent is active.
   *
   * They run as the turn is admitted, before anything of it is stored (#2854): a query they refuse is in no
   * checkpoint, event, queue entry or trace, and one they rewrite is stored only as rewritten. So they see the query
   * as submitted, before any middleware's `beforeAgent`; text a `beforeAgent` hook adds is not checked by them.
   *
   * The input and output guardrails set here run as one `GuardrailMiddleware` with the id `agent-guardrails`, innermost
   * in this agent's stack, closest to the model: after every middleware given to [[withMiddleware]] (and a harness's),
   * so its input checks run after their `admit` stages and its output checks before their `afterAgent`s. A middleware
   * that must not see a blocked answer, such as a semantic memory, so works with them as it is. A
   * `GuardrailMiddleware` added with `withMiddleware` still runs, in its own place, outside these, so both apply. For
   * another placement or a constraint on the order, use `withMiddleware(new GuardrailMiddleware(...))`, which is
   * `@Experimental`.
   */
  @varargs
  def withInputGuardrails(guardrails: InputGuardrail*): AgentBuilder =
    copy(inputGuardrails = inputGuardrails ++ guardrails)

  /**
   * Appends `guardrails` to the checks every final answer goes through, in order; a second call adds to the first. A
   * guardrail that fails ends the turn `AgentStatus.Blocked(name, reason)` and the turn - query, tool calls and
   * answer - is not kept; one that transforms the answer passes its result to the next, and the last result is the
   * answer stored. They run as described at [[withInputGuardrails]].
   */
  @varargs
  def withOutputGuardrails(guardrails: OutputGuardrail*): AgentBuilder =
    copy(outputGuardrails = outputGuardrails ++ guardrails)

  /**
   * The response format of this agent's answers (design 4.26): `schema`, rendered strict, replacing any set
   * before - a hand-written `ObjectSchema[O]`, or one derived with `llm4s-schema-derivation`:
   * `withOutput(SchemaOf[Invoice].definition)`. The system prompt states it on every model call, and a call
   * that offers no tools carries it as `responseFormat`, replacing one given with [[withCompletionOptions]]; a
   * call that offers tools carries none, since providers that cannot combine the two would refuse or suppress
   * the tool calls (see `ModelStep.fromClient`). A final answer must be JSON that matches the schema and reads as `O`, and is stored as that JSON
   * alone. An invalid answer is retried once in the same model step, with its problems; a second invalid
   * answer ends the turn with `Left(GraphError.OutputInvalid)`, the turn removed and both calls counted.
   * A rule the schema cannot express is an application check, which shares that retry: [[withOutputCheck]].
   * Read the answer with [[AgentResult.decodeOutput]]. The format belongs to this agent only: a handoff
   * target answers in its own.
   *
   * The schema's root is an object, or a union of objects (#2953): an `anyOf` whose alternatives are all object
   * schemas, as `SchemaOf` derives for a sealed trait or an enum whose cases all have fields, so
   * `withOutput(SchemaOf[Turn].definition)` and `decodeOutput[Turn]` answer with one of several shapes. A union is
   * asked for inside an envelope object, `{"answer": <one alternative>}`, because a strict response format needs an
   * object at its root; the envelope is removed before the answer is checked, so the answer stored, given to
   * [[withOutputCheck]] and the output guardrails, and decoded is the alternative's JSON alone. Only the model's own
   * text shows it: the `TextDelta`s of [[withStreaming]], and the partial answer of a turn cut off at the output
   * limit. See [[org.llm4s.agent.graph.toolloop.OutputFormat]].
   *
   * [[build]] refuses any other root - a string, an array, an `anyOf` with an alternative that is not an object,
   * such as a sealed trait with a `case object` - and says so: make that value a property of an object schema (a case
   * class with the one field) and read the property from the decoded answer. It also refuses a schema with a keyword
   * the tool argument validator cannot check, and a format whose prompt section alone is over
   * [[withMaxPromptSectionTokens]], which the section counts against with the middleware's.
   */
  def withOutput[O: ReadWriter](schema: SchemaDefinition[O]): AgentBuilder =
    copy(output = Some(OutputFormat.of(schema)))

  /**
   * Adds an application check on this agent's structured answers (#2920): a rule the output schema cannot express -
   * an id that must name another element of the same document, a total that must match its lines - checked on the
   * answer read as `O`. `check` returns the answer's problems, worded for the model; empty accepts it.
   *
   * It runs inside [[withOutput]]'s validation, on an answer that already matches the schema and reads as the
   * format's type, and shares its correction: the problems go back to the model exactly as schema errors do, in the
   * same single retry, and a second answer with problems - the schema's or a check's - ends the turn with
   * `Left(GraphError.OutputInvalid)` carrying them, the turn removed and both calls counted. A second call adds a
   * check: each runs, in the order added, and the model is told every problem at once. Like schema errors, at most
   * `OutputFormat.MaxErrors` problems are reported, each cut to `OutputFormat.MaxErrorChars`.
   *
   * `O` is usually the type given to `withOutput`; an answer that does not read as `O` is itself a problem, sent back
   * the same way. The check needs a format to check: [[build]] refuses a check on an agent with no `withOutput`,
   * in either order of the two calls, and `withOutput` replacing the schema keeps the checks. Like the format, the
   * checks belong to this agent only, not to a handoff target.
   *
   * `check` runs on the run's thread inside the model step, once per answer and again when a step is replayed by
   * `recover`: keep it fast, free of side effects and a function of the answer and of state that does not change
   * during a turn. It must not throw: an exception fails the model step as any failure in it does, rather than
   * reaching the model. The compiled graph's version does not cover it, as it does not cover a tool's handler.
   */
  def withOutputCheck[O: Reader](check: O => Seq[String]): AgentBuilder =
    copy(outputChecks = outputChecks :+ OutputFormat.typedCheck(check))

  /**
   * [[withOutputCheck]] on the answer's JSON as the schema validated it, for a check that needs no decoded type or
   * reads fields the type drops.
   */
  def withOutputJsonCheck(check: ujson.Value => Seq[String]): AgentBuilder =
    copy(outputChecks = outputChecks :+ check)

  /**
   * Installs `profile` (design 4.37), replacing any set before: at [[build]], its tools join this agent's, its
   * middleware run outside this agent's own - permissions, summarisation, offload, skills, instructions, todos,
   * outermost first, each when the profile sets it - and its prompt is the system prompt, so [[withSystemPrompt]] is
   * refused beside it (use `PromptMode.Replace` or `Suffix`). On the root agent, its `retention` prunes each thread as each turn is admitted
   * (`RunConfig.withRetention`, unless the run sets its own); a handoff target's is ignored, as its runtime is. `build()` refuses what the profile refuses
   * (see [[org.llm4s.agent.harness.HarnessProfile]]).
   */
  @Experimental
  def withHarness(profile: HarnessProfile): AgentBuilder = copy(harness = Some(profile))

  /**
   * Appends `agents` to the subagents this agent may delegate to (design 4.44), in order. At [[build]] each is bound
   * to this agent's client and runtime, and a `delegation` middleware, innermost in the stack, offers them: the
   * `task` tool for every subagent taking a `TaskRequest`, a `task_<id>` tool for each other one, and a cacheable
   * prompt section listing each subagent's id and description. A call runs the subagent on a child thread of the
   * calling thread and returns only its typed report. [[build]] refuses two subagents with one id, a subagent that does
   * not bind, and a task tool whose name clashes with another tool. Bounded by [[withDelegation]]. Beside a harness
   * (design 4.48) they follow the profile's own subagents, the middleware runs inside the harness's permissions and
   * outside its other middleware, and the profile's `SubagentConfig.delegation` bounds them.
   */
  @Experimental
  def withSubagents(agents: TypedAgent[?, ?]*): AgentBuilder = copy(subagents = subagents ++ agents)

  /**
   * The bounds on this agent's delegated tasks, replacing the defaults; [[build]] refuses a bound that is not positive,
   * and this beside a harness, whose `SubagentConfig.delegation` sets them.
   */
  @Experimental
  def withDelegation(config: DelegationConfig): AgentBuilder = copy(delegation = Some(config))

  /**
   * Lets the agent offer its model the client tools a run is given ([[Agent.withClientTools]], RFC 0017): tools the
   * run's caller declares and runs itself, such as an AG-UI front end's. Without it such a run is refused, unless
   * another agent of its handoff family has it; an agent without it is never offered them, also after a handoff. A
   * client's names, descriptions and schemas reach the model's request without passing the input guardrails, so build
   * an agent with it only when you trust, or have checked, what its clients declare.
   *
   * It adds a node to the agent's graph, so treat it as a change of the agent, not a switch. Adding it leaves threads at
   * rest usable and refuses a suspended one, as any change of the agent does; taking it out again refuses every thread
   * the agent has written since.
   */
  @Experimental
  def withClientToolSupport(): AgentBuilder = copy(clientTools = true)

  /** This builder as a subagent's (design 4.45): its depth, its ancestors' permission rules and its granted tools. */
  private[agent] def inheriting(from: AgentBuilder.Inherited): AgentBuilder = copy(inherited = from)

  /** Model calls per turn, at least 1; at the limit the turn ends `StepLimitReached`. */
  def withMaxSteps(n: Int): AgentBuilder = copy(maxSteps = n)

  /**
   * The most every middleware's prompt sections may add to one model request together, at least 1 and 8192 by
   * default, estimated at four characters a token. A request over it fails the run, naming each section's size.
   */
  @Experimental
  def withMaxPromptSectionTokens(n: Int): AgentBuilder = copy(maxPromptSectionTokens = n)

  /**
   * The runtime the agent's threads live on; by default a new [[org.llm4s.agent.graph.GraphRuntime.inMemory GraphRuntime.inMemory]] per
   * [[build]]. A runtime keeps every thread - a one-shot [[Agent.run]]'s too - until
   * [[Agent.forget]] removes it.
   */
  @Experimental
  def withRuntime(runtime: GraphRuntime): AgentBuilder = copy(runtime = Some(runtime))

  /**
   * Traces each run to `tracing`: its events as `graph.*` and `agent.*` custom events, each model
   * call's usage as `TokenUsageRecorded`, and its end as one `AgentRunEnded`.
   */
  def withTracing(tracing: Tracing): AgentBuilder = copy(tracing = Some(tracing))

  /**
   * Streams the model's answer: each model call uses `streamComplete`, and its text and thinking
   * reach subscribers as live `AgentEvents.TextDelta` and `ThinkingDelta` events. Off by default.
   * It changes nothing stored, so it is not part of the graph's version: a thread runs on with
   * streaming switched on or off.
   */
  @Experimental
  def withStreaming(): AgentBuilder = copy(streaming = true)

  /**
   * Static breakpoints that hold each task of these nodes of this agent before it runs, on every run;
   * added to those set before, and to those a run's `RunConfig.interruptBefore` names. A held task is
   * an interrupt of its own - `Suspension.breakpoints` - continued with
   * `AgentResult.proceed`. Like streaming, breakpoints change nothing stored, so they are not part of
   * the graph's version: a thread held by one agent is continued by one without them. A task continued
   * after an approval or a question is not held before again: the reviewer has just seen it. Java and
   * Kotlin call it with plain arguments: `withInterruptBefore(AgentNode.valueOf("Tool"))`.
   */
  @Experimental
  @varargs
  def withInterruptBefore(nodes: AgentNode*): AgentBuilder = copy(interruptBefore = interruptBefore ++ nodes)

  /**
   * Static breakpoints that hold each task of these nodes of this agent after it ran, on every run: its
   * update is stored, and what follows it waits. A step continued after an approval or a question - a
   * model call after a `wrapModelCall` question, a tool call after an approval or a question, an answer
   * guarded again after an `afterAgent` question - is held after it ran, as the step itself is. Each
   * release replays the held routes in a superstep of its own, which counts against
   * `RunBudgets.maxSupersteps`. See [[withInterruptBefore]].
   */
  @Experimental
  @varargs
  def withInterruptAfter(nodes: AgentNode*): AgentBuilder = copy(interruptAfter = interruptAfter ++ nodes)

  /**
   * Compiles this agent and every agent reachable through handoffs into one graph. Refuses an
   * invalid id, a `maxSteps` below 1, a handoff whose id is invalid or differs from its target's,
   * an id-only handoff ([[Handoff.toId]]) to an id no builder of the family defines, one id
   * defined by two builders with different settings - their handoff targets and subagents compared too - a tool named
   * like a task tool of any agent of the family (task calls are counted by name across handoffs), two agents of the
   * family setting different `DelegationConfig`s (one turn runs under one set of bounds; an agent that sets none takes
   * the family's), and whatever
   * [[org.llm4s.agent.graph.toolloop.ToolLoop.build]] refuses: tool name clashes, invalid tool
   * schemas, keys the loop owns, handoffs to self or twice to one target.
   */
  def build(): Result[Agent] =
    val graphRuntime      = runtime.getOrElse(GraphRuntime.inMemory())
    val backgroundCatalog = new BackgroundCatalog
    val backgroundDriver  = new InProcessBackgroundDriver
    for
      family <- AgentBuilder.family(this)
      _      <- AgentBuilder.idTargetsDefined(family)
      installs <- family.foldLeft[Result[Vector[AgentBuilder.Effective]]](Right(Vector.empty)) { (acc, b) =>
        acc.flatMap(done => b.effective.map(done :+ _))
      }
      // a handoff stays in the turn, so the whole turn runs under one set of bounds (#2089)
      bounds <- AgentBuilder.familyDelegation(family)
      _      <- AgentBuilder.backgroundValidated(family, installs, bounds)
      taskNames = installs.flatMap(e => TaskTools.names(e.subagents)).toSet ++
        bounds.background.fold(Set.empty[String])(_ =>
          installs.flatMap(e => BackgroundTools.startNames(e.subagents.filter(_.backgroundEligible))).toSet
        )
      collisionNames = taskNames ++ bounds.background.fold(Set.empty[String])(_ => BackgroundTools.ReadNames)
      _ <- AgentBuilder.taskNamesUnshared(family, collisionNames)
      compiled <- family.foldLeft[Result[Vector[(LoopAgent, Vector[SubagentPlan])]]](Right(Vector.empty)) {
        // every member's subagents trace to the root's tracing, which traces the whole family's runs (design 4.47)
        (acc, builder) =>
          acc.flatMap(done =>
            builder
              .loopAgent(graphRuntime, tracing, taskNames, bounds, backgroundCatalog, backgroundDriver)
              .map(done :+ _)
          )
      }
      agents = compiled.map(_._1)
      root <- AgentId.of(id)
      // the run's spans, and its content to a tracer that captures it (#2950)
      loop <- ToolLoop.build(
        id,
        AgentBuilder.fingerprint(family),
        root,
        agents,
        tracing,
        family.filter(_.clientTools).map(b => AgentId.unsafe(b.id)).toSet,
        bounds.background.nonEmpty || inherited.backgroundCollection
      )
      installed <- effective
    yield new Agent(
      root,
      loop,
      graphRuntime,
      tracing,
      family.flatMap(b => b.held(loop, b.interruptBefore, BreakpointPhase.Before)).toSet,
      family.flatMap(b => b.held(loop, b.interruptAfter, BreakpointPhase.After)).toSet,
      installed.retention,
      // children are made on the family's thread by whichever agent is active, under the family's one bound
      Option.when(installs.exists(_.subagents.nonEmpty))(bounds.childRetention),
      DelegationPlan(compiled.flatMap(_._2))
    )

  /**
   * The `delegation` middleware offering this agent's subagents, each bound to its client and `graphRuntime`; none
   * without subagents. Refuses a bound that is not positive, two subagents with one id, and a subagent that does not
   * bind.
   */
  private def delegating(
    graphRuntime: GraphRuntime,
    rootTracing: Option[Tracing],
    familyTaskNames: Set[String],
    bounds: DelegationConfig,
    backgroundCatalog: BackgroundCatalog,
    backgroundDriver: InProcessBackgroundDriver
  ): Result[(Option[DelegationMiddleware], Vector[SubagentPlan])] =
    effective.flatMap { installed =>
      // the bounds are checked whether or not any subagent is set, so a bad config never lies latent
      if installed.subagents.isEmpty && (bounds.background.isEmpty || inherited.depth != 0) then
        bounds.validated.map(_ => (None, Vector.empty))
      else
        delegatingWith(
          installed,
          graphRuntime,
          rootTracing,
          familyTaskNames,
          bounds,
          backgroundCatalog,
          backgroundDriver
        )
    }

  private def delegatingWith(
    installed: AgentBuilder.Effective,
    graphRuntime: GraphRuntime,
    rootTracing: Option[Tracing],
    familyTaskNames: Set[String],
    bounds: DelegationConfig,
    backgroundCatalog: BackgroundCatalog,
    backgroundDriver: InProcessBackgroundDriver
  ): Result[(Option[DelegationMiddleware], Vector[SubagentPlan])] =
    val subagents  = installed.subagents
    val ids        = subagents.map(_.id.value)
    val duplicated = ids.diff(ids.distinct).distinct
    for
      config <- bounds.validated
      _ <- Either.cond(
        duplicated.isEmpty,
        (),
        ValidationError("subagents", s"agent '$id': subagent ids defined twice: ${duplicated.mkString(", ")}")
      )
      scope = ParentScope(
        AgentId.unsafe(id),
        client,
        options,
        graphRuntime,
        rootTracing,
        installed.tools,
        installed.middleware,
        inherited.ancestors ++ installed.middleware.collect { case p: PermissionMiddleware =>
          AncestorRules(AgentId.unsafe(id), p.orderedRules)
        },
        inherited.depth + 1,
        config,
        // its tools' and its middleware's, each checked as this agent checks it, to be checked so in a grantee
        (installed.tools ++ installed.middleware.flatMap(_.tools))
          .map(t => t.spec.name -> validatorFor(t.spec.name))
          .toMap,
        backgroundCollection = bounds.background.nonEmpty || inherited.backgroundCollection
      )
      bound <- subagents.foldLeft[Result[Vector[(BoundAgent[?, ?], SubagentPlan)]]](Right(Vector.empty)) {
        (acc, definition) => acc.flatMap(done => definition.bindUnder(scope).map(done :+ _))
      }
    yield
      bound.foreach { case (child, _) => backgroundCatalog.add(AgentId.unsafe(id), child) }
      (
        Some(
          new DelegationMiddleware(
            bound.map(_._1),
            config,
            inherited.depth,
            familyTaskNames,
            maxSteps,
            Some(AgentId.unsafe(id)),
            backgroundCatalog,
            backgroundDriver
          )
        ),
        bound.map(_._2)
      )

  /**
   * The tool names this agent's model is offered, and its middleware ids in stack order, `delegation` included when it
   * has subagents: for its `SubagentPlan` (design 4.45).
   */
  private[agent] def inventory: Result[(Vector[String], Vector[MiddlewareId])] =
    for
      installed <- effective
      // the order the stack runs them in, `runsBefore` and `runsAfter` applied, as the loop resolves it: with the
      // delegation middleware (its task tools' specs included) where `loopAgent` installs it, so a constraint naming
      // it resolves and every middleware's tools are listed in the order the loop offers them
      delegation = Option.when(
        installed.subagents.nonEmpty || (ownDelegation.flatMap(_.background).isDefined && inherited.depth == 0)
      )(new AgentMiddleware {
        val id: MiddlewareId = DelegationMiddleware.Id
        override val tools: Vector[AgentTool[?]] =
          (TaskTools.specs(installed.subagents) ++ ownDelegation
            .flatMap(_.background)
            .fold(Vector.empty[org.llm4s.agent.graph.tool.AgentToolSpec[?]])(_ =>
              BackgroundTools.specs(installed.subagents)
            ))
            .map(AgentBuilder.planned(_))
      })
      stack <- MiddlewareStack.of(installed.withDelegation(delegation)*)
    yield (installed.tools.map(_.spec.name) ++ stack.tools.map(_.spec.name), stack.ordered.map(_.id))

  /** The nodes of `loop` this agent's breakpoints on `nodes` hold in `phase`; its id is checked by `build` first. */
  private def held(loop: ToolLoop, nodes: Vector[AgentNode], phase: BreakpointPhase): Vector[NodeId] =
    nodes.flatMap(loop.breakpointNodes(AgentId.unsafe(id), _, phase))

  /**
   * The middleware this builder was given: those of [[withMiddleware]], then the guardrails of [[withInputGuardrails]]
   * and [[withOutputGuardrails]] as one `GuardrailMiddleware`, innermost. One instance per builder, as `effective`'s.
   */
  private lazy val ownMiddleware: Vector[AgentMiddleware] =
    middleware ++ Option
      .when(inputGuardrails.nonEmpty || outputGuardrails.nonEmpty)(
        new GuardrailMiddleware(inputGuardrails, outputGuardrails, AgentBuilder.GuardrailsId)
      )
      .toVector

  /**
   * The tools, middleware and prompt this agent runs with, its harness's included, and the retention its harness
   * sets; assembled once per builder, so its middleware are one set of instances however often it is built.
   */
  private lazy val effective: Result[AgentBuilder.Effective] =
    // an id the agent uses itself is refused by name, whether or not it installs its own middleware under it (#2795)
    // (the agent's own middleware classes are private to llm4s, so only the library can have passed one in)
    val users = middleware.filterNot(m => m.isInstanceOf[DelegationMiddleware] || m.isInstanceOf[AncestorPermissions])
    val reserved = users.map(_.id).distinct.flatMap { used =>
      MiddlewareId.reserved.get(used).map { purpose =>
        s"agent '$id': middleware id '${used.value}' is reserved for $purpose: give your middleware another id"
      }
    }
    if reserved.nonEmpty then Left(ValidationError("middleware stack", reserved.toList))
    else installed

  /** [[effective]], once the middleware given to this builder are known to use no reserved id. */
  private def installed: Result[AgentBuilder.Effective] =
    // a subagent's: every ancestor's permission rules outermost (design 4.45), then the parent middleware it was granted,
    // outside its harness's and its own; and its granted tools after its own
    // the guard also reads the agent's own permission rules, so a call they deny is denied before an ancestor asks
    def ancestors(own: Vector[AgentMiddleware]): Vector[AgentMiddleware] =
      val ownRules = own.collect { case p: PermissionMiddleware => AncestorRules(AgentId.unsafe(id), p.orderedRules) }
      Option.when(inherited.ancestors.nonEmpty)(new AncestorPermissions(inherited.ancestors, ownRules)).toVector
    harness match
      case None =>
        val stack = ancestors(ownMiddleware) ++ inherited.middleware ++ ownMiddleware
        Right(
          AgentBuilder.Effective(
            tools ++ inherited.tools,
            stack,
            systemPrompt,
            None,
            subagents,
            // innermost, so every middleware's wrapToolCall wraps each task call
            stack.size
          )
        )
      case Some(profile) =>
        if systemPrompt.isDefined then
          Left(
            ValidationError(
              "systemPrompt",
              s"agent '$id': a harness sets the system prompt; use its PromptMode.Replace or Suffix, not withSystemPrompt"
            )
          )
        else if delegation.isDefined then
          Left(
            ValidationError(
              "delegation",
              s"agent '$id': a harness sets the delegation bounds; use its SubagentConfig.withDelegation, not withDelegation"
            )
          )
        else
          profile.assembled.map { h =>
            val allTools = h.tools ++ tools ++ inherited.tools
            // inside the harness's permissions and outside its other middleware (design 4.48)
            val outer = ancestors(h.middleware ++ ownMiddleware) ++ inherited.middleware ++
              h.middleware.takeWhile(_.isInstanceOf[PermissionMiddleware])
            AgentBuilder.Effective(
              allTools,
              ancestors(h.middleware ++ ownMiddleware) ++ inherited.middleware ++ h.middleware ++ ownMiddleware,
              Some(h.systemPrompt),
              Some(h.retention),
              // the general-purpose subagent's grant is computed from this agent's actual tools
              profile.subagents.agents(allTools.map(_.spec.name).toSet) ++ subagents,
              outer.size
            )
          }

  /** The validator that checks tool `name`: a granted tool's, else its own set's, else the agent's. */
  private def validatorFor(name: String): ToolArgumentValidator =
    inherited.validators.getOrElse(name, toolValidators.getOrElse(name, validator))

  private def loopAgent(
    graphRuntime: GraphRuntime,
    rootTracing: Option[Tracing],
    familyTaskNames: Set[String],
    bounds: DelegationConfig,
    backgroundCatalog: BackgroundCatalog,
    backgroundDriver: InProcessBackgroundDriver
  ): Result[(LoopAgent, Vector[SubagentPlan])] =
    for
      agentId <- AgentId.of(id)
      _ <- Either.cond(
        maxSteps >= 1,
        (),
        ValidationError("maxSteps", s"agent '$id': must be at least 1, was $maxSteps")
      )
      // a check with no format would never run: refused, not ignored (#2920)
      _ <- Either.cond(
        outputChecks.isEmpty || output.isDefined,
        (),
        ValidationError(
          "outputCheck",
          s"agent '$id': withOutputCheck needs an output schema to check answers against: add withOutput(schema)"
        )
      )
      checked = output.map(_.withChecks(outputChecks))
      installed <- effective
      delegated <- delegating(graphRuntime, rootTracing, familyTaskNames, bounds, backgroundCatalog, backgroundDriver)
      toolSet   <- ToolSet.of(validator, toolValidators ++ inherited.validators, installed.tools*)
      loopHandoffs <- handoffs.foldLeft[Result[Vector[LoopHandoff]]](Right(Vector.empty)) { (acc, h) =>
        acc.flatMap(done => loopHandoff(h).map(done :+ _))
      }
    yield LoopAgent(agentId, ModelStep.fromClient(client, options, streaming, output.map(_.responseFormat)), toolSet)
      .withSystemPrompt(installed.systemPrompt)
      .withOutput(checked)
      .withMaxSteps(maxSteps)
      .withMaxPromptSectionTokens(maxPromptSectionTokens)
      .withMiddleware(installed.withDelegation(delegated._1))
      .withHandoffs(loopHandoffs) -> delegated._2

  private def loopHandoff(handoff: Handoff): Result[LoopHandoff] =
    if !Handoff.isValidId(handoff.id) then
      Left(ValidationError("handoffs", s"agent '$id': handoff id '${handoff.id}' must match [a-zA-Z0-9_-]{1,52}"))
    else
      handoff.target.filter(_.id != handoff.id) match
        case Some(target) =>
          Left(
            ValidationError(
              "handoffs",
              s"agent '$id': handoff id '${handoff.id}' must be its target's agent id '${target.id}'"
            )
          )
        case None => Right(LoopHandoff(AgentId.unsafe(handoff.id), handoff.transferReason, handoff.preserveContext))

  /**
   * The settings the graph version covers, as canonical JSON: two builders of one id must agree on them. A harness's
   * tools, middleware and prompt are covered as the agent's own; a harness that does not assemble is covered by its
   * presence only, and refused by `build()`.
   */
  /**
   * Whether `other` delegates as this builder does: the same subagent definitions, as instances, in order, the same
   * bounds (an unset bound is the default), and the same harness subagents. The graph version covers only the task
   * tools' specs, so two builders whose subagents differ behind the same specs (prompts, tools, output, failure policy)
   * would otherwise pass as one agent.
   */
  /** The bounds this builder sets: its harness's `SubagentConfig.delegation`, else its own `withDelegation`, else none. */
  private def ownDelegation: Option[DelegationConfig] = harness.map(_.subagents.delegation).orElse(delegation)

  private def delegatesAs(other: AgentBuilder): Boolean =
    subagents.size == other.subagents.size &&
      subagents.lazyZip(other.subagents).forall(_ eq _) &&
      delegation.getOrElse(DelegationConfig.default) == other.delegation.getOrElse(DelegationConfig.default) &&
      harness.map(_.subagents) == other.harness.map(_.subagents)

  private def canonical(background: Option[BackgroundConfig]): ujson.Obj =
    val installed = effective.getOrElse(
      AgentBuilder.Effective(
        tools,
        ownMiddleware,
        systemPrompt,
        None,
        subagents,
        ownMiddleware.size
      )
    )
    val settings = ujson.Obj(
      "id"           -> id,
      "systemPrompt" -> installed.systemPrompt.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "maxSteps"     -> maxSteps,
      "tools" -> ujson.Arr.from(
        installed.tools
          .sortBy(_.spec.name)
          .map(t => ujson.Obj("name" -> t.spec.name, "definition" -> t.spec.toolDefinition))
      ),
      // each middleware's id and contributed tools, so a changed middleware tool schema changes the version
      "middleware" -> ujson.Arr.from(
        installed.middleware.map(m =>
          ujson.Obj(
            "id" -> m.id.value,
            "tools" -> ujson.Arr.from(
              m.tools
                .sortBy(_.spec.name)
                .map(t => ujson.Obj("name" -> t.spec.name, "definition" -> t.spec.toolDefinition.render()))
            )
          )
        )
      ),
      "handoffs" -> ujson.Arr.from(
        handoffs.sortBy(_.id).map(h => ujson.Obj("target" -> h.id, "preserveContext" -> h.preserveContext))
      )
    )
    // only when set, so the version of an agent without a response format is what it was before formats existed
    output.foreach(format => settings("output") = format.schema)
    // only when set, likewise: the task tools the delegation middleware contributes
    if installed.subagents.nonEmpty || background.isDefined then
      settings("subagents") = ujson.Arr.from(
        (TaskTools.specs(installed.subagents) ++ background.fold(
          Vector.empty[org.llm4s.agent.graph.tool.AgentToolSpec[?]]
        )(_ => BackgroundTools.specs(installed.subagents)))
          .map(s => ujson.Obj("name" -> s.name, "definition" -> s.toolDefinition.render()))
      )
    if harness.isDefined && effective.isLeft then settings("harness") = "invalid"
    // only when set, likewise
    if clientTools then settings("clientTools") = true
    settings

object AgentBuilder:

  /**
   * The registry's tools as agent tools, each with the hints a [[org.llm4s.toolapi.ToolHintSource]] registry reports
   * for it (#3080); the tools are listed first, since a registry that discovers them learns their hints doing so.
   */
  private[agent] def adapted(registry: ToolRegistry): Vector[AgentTool[?]] =
    val functions = registry.tools.toVector
    registry match
      case source: ToolHintSource =>
        functions.map(f =>
          source.toolHints(f.name).fold(AgentTool.fromToolFunction(f))(AgentTool.fromToolFunction(f, _))
        )
      case _ => functions.map(AgentTool.fromToolFunction)

  /** The id of the `GuardrailMiddleware` that `withInputGuardrails` and `withOutputGuardrails` install. */
  private[agent] val GuardrailsId: MiddlewareId = MiddlewareId.AgentGuardrails

  private[agent] def apply(id: String, client: LLMClient): AgentBuilder =
    new AgentBuilder(
      id,
      client,
      Vector.empty,
      ToolArgumentValidator.default,
      Map.empty,
      None,
      CompletionOptions(),
      Vector.empty,
      Vector.empty,
      Agent.DefaultMaxSteps,
      None,
      None,
      streaming = false,
      interruptBefore = Vector.empty,
      interruptAfter = Vector.empty,
      maxPromptSectionTokens = LoopAgent.DefaultMaxPromptSectionTokens,
      output = None,
      outputChecks = Vector.empty,
      harness = None,
      subagents = Vector.empty,
      delegation = None,
      inherited = Inherited.root,
      inputGuardrails = Vector.empty,
      outputGuardrails = Vector.empty,
      clientTools = false
    )

  /** A stand-in for a task tool of `spec`, for a plan's inventory only: it is never run. */
  private def planned[A](spec: org.llm4s.agent.graph.tool.AgentToolSpec[A]): AgentTool[A] =
    AgentTool(spec)((_, _) => org.llm4s.agent.graph.tool.ToolOutcome.Error("a plan's stand-in is never run"))

  /**
   * What a subagent's builder inherits from its parent (design 4.45), which only `TypedAgent` sets: how deep it runs,
   * every ancestor's permission rules, outermost first, and the parent's tools and middleware it was granted.
   */
  final private[agent] case class Inherited(
    depth: Int,
    ancestors: Vector[AncestorRules],
    tools: Vector[AgentTool[?]],
    middleware: Vector[AgentMiddleware],
    validators: Map[String, ToolArgumentValidator] = Map.empty,
    backgroundCollection: Boolean = false
  )

  private[agent] object Inherited:
    /** A top-level agent's: depth 0, no ancestors, nothing granted. */
    val root: Inherited = Inherited(0, Vector.empty, Vector.empty, Vector.empty)

  /**
   * What an agent runs with once its harness is installed; `retention` only with a harness. `subagents` are its
   * harness's then its own, bounded by the family's `DelegationConfig`, and their `delegation` middleware goes at `delegationAt` in
   * `middleware`.
   */
  final private case class Effective(
    tools: Vector[AgentTool[?]],
    middleware: Vector[AgentMiddleware],
    systemPrompt: Option[String],
    retention: Option[RetentionPolicy],
    subagents: Vector[TypedAgent[?, ?]],
    delegationAt: Int
  ):
    /** `middleware` with `delegating`, when there is one, at `delegationAt`. */
    def withDelegation(delegating: Option[AgentMiddleware]): Vector[AgentMiddleware] =
      middleware.patch(delegationAt, delegating.toVector, 0)

  /**
   * The root and every builder reachable through handoffs to builders, breadth-first, one per id.
   * A second builder of an id already reached is the same agent when it is the same builder, or has
   * the same settings and its own handoff targets are the same agents in turn - so they are walked
   * too - and is refused otherwise. Builders are immutable, so builder targets form no cycle and
   * the walk ends; each builder instance is walked once.
   */
  private def family(root: AgentBuilder): Result[Vector[AgentBuilder]] =
    @tailrec def walk(
      queue: Vector[AgentBuilder],
      found: Vector[AgentBuilder],
      walked: Vector[AgentBuilder]
    ): Result[Vector[AgentBuilder]] =
      queue match
        case next +: rest if walked.exists(_ eq next) => walk(rest, found, walked)
        case next +: rest =>
          val targets = next.handoffs.flatMap(_.target)
          found.find(_.id == next.id) match
            case None => walk(rest ++ targets, found :+ next, walked :+ next)
            case Some(seen)
                if seen.canonical(seen.ownDelegation.flatMap(_.background)) == next.canonical(
                  next.ownDelegation.flatMap(_.background)
                ) && seen.delegatesAs(next) =>
              walk(rest ++ targets, found, walked :+ next)
            case Some(_) =>
              Left(ValidationError("handoffs", s"agent id '${next.id}' is defined by two different builders"))
        case _ => Right(found)
    walk(Vector(root), Vector.empty, Vector.empty)

  /** Every id-only handoff names an agent some builder of the family defines. */
  /**
   * No agent of the family has an ordinary tool named like a task tool of any agent of it (#2067): the per-turn count
   * counts the family's task calls by name across handoffs, so such a tool's calls would count as tasks.
   */
  private def taskNamesUnshared(family: Vector[AgentBuilder], taskNames: Set[String]): Result[Unit] =
    family
      .foldLeft[Result[Vector[(String, String)]]](Right(Vector.empty)) { (acc, b) =>
        acc.flatMap(found =>
          b.effective.map { e =>
            // the tools the loop offers: the agent's own and its middleware's, not the task tools themselves
            val offered = e.tools ++ e.middleware.filterNot(_.isInstanceOf[DelegationMiddleware]).flatMap(_.tools)
            found ++ offered.map(_.spec.name).filter(taskNames).distinct.map(b.id -> _)
          }
        )
      }
      .flatMap {
        case clashes if clashes.isEmpty => Right(())
        case clashes =>
          Left(
            ValidationError(
              "tools",
              clashes
                .map((agent, name) =>
                  s"agent '$agent' has a tool named '$name', the name of a task tool in its handoff family; rename it"
                )
                .toList
            )
          )
      }

  /**
   * The one `DelegationConfig` a handoff family runs under (#2089): a handoff stays in the turn, so a target with its
   * own bounds would raise `maxDepth` or `maxTasksPerTurn` mid-turn. Every agent that sets bounds must set the same;
   * an agent that sets none takes them, and a family where none does takes the default.
   */
  private def familyDelegation(family: Vector[AgentBuilder]): Result[DelegationConfig] =
    family.flatMap(b => b.ownDelegation.map(b.id -> _)) match
      case (firstId, first) +: rest =>
        rest.find(_._2 != first) match
          case None => Right(first)
          case Some((otherId, other)) =>
            val fields = first.productElementNames
              .zip(first.productIterator.zip(other.productIterator))
              .collect { case (name, (a, b)) if a != b => s"$name ($a vs $b)" }
              .mkString(", ")
            Left(
              ValidationError(
                "delegation",
                s"agents '$firstId' and '$otherId' of one handoff family set different delegation bounds: $fields; " +
                  "a handoff stays in the turn, so the family shares one DelegationConfig"
              )
            )
      case _ => Right(DelegationConfig.default)

  private def backgroundValidated(
    family: Vector[AgentBuilder],
    installs: Vector[Effective],
    bounds: DelegationConfig
  ): Result[Unit] =
    val markers = family.lazyZip(installs).flatMap { (builder, installed) =>
      if builder.inherited.depth == 0 then
        installed.subagents.filter(_.backgroundEligible).map(a => builder.id -> a.id.value)
      else Vector.empty
    }
    val missing = if bounds.background.isEmpty && markers.nonEmpty then
      List(
        s"background-eligible subagents require DelegationConfig.background: ${markers.map((a, s) => s"$a/$s").mkString(", ")}"
      )
    else Nil
    val notify = bounds.background
      .filter(_.notifyParent)
      .map(_ => "notifyParent = true is unsupported until the background wake/run-queue slices")
      .toList
    (missing ++ notify) match
      case Nil      => bounds.validated.map(_ => ())
      case problems => Left(ValidationError("background", problems))

  private def idTargetsDefined(family: Vector[AgentBuilder]): Result[Unit] =
    val ids = family.map(_.id).toSet
    family.flatMap(b => b.handoffs.collect { case h if h.target.isEmpty && !ids(h.id) => b.id -> h.id }).toList match
      case Nil => Right(())
      case missing =>
        Left(
          ValidationError(
            "handoffs",
            missing.map((from, to) =>
              s"agent '$from' hands off to '$to' by id, and no builder in the family defines it"
            )
          )
        )

  /**
   * The graph version of a family: the hex SHA-256 of its agents' settings, sorted by id - each
   * agent's id, system prompt and max steps, its response format's schema when it has one, its tools' names and definitions sorted by name, its
   * middleware ids in registration order with each middleware's contributed tools' names and
   * definitions, and its handoff targets with `preserveContext`. Completion
   * options, streaming, breakpoints and the model client are not part of it: they are rebound when a thread is
   * restored. A thread in flight (suspended, or `Running` after a crash) restores only into the same version; a thread
   * at rest into a changed family too, unless a node it was built with or a key it holds a value for is gone (design
   * §4.29).
   */
  private[agent] def fingerprint(family: Vector[AgentBuilder]): String =
    val background = familyDelegation(family).toOption.flatMap(_.background)
    val canonical  = ujson.Arr.from(family.sortBy(_.id).map(_.canonical(background))).render()
    org.llm4s.util.Hex.sha256(canonical)
