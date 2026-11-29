package org.llm4s.agent.harness

import org.llm4s.agent.graph.RetentionPolicy
import org.llm4s.agent.graph.middleware.{ AgentMiddleware, PermissionMiddleware, PermissionRule }
import org.llm4s.agent.graph.tool.Operation
import org.llm4s.agent.graph.tool.AgentTool
import org.llm4s.annotation.Experimental
import org.llm4s.context.ConversationTokenCounter
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.concurrent.duration.{ Duration, FiniteDuration }
import scala.util.Try

/** Which of a [[HarnessProfile]]'s tools - the file tools and `execute` - the agent gets. */
@Experimental
enum ToolSelection:

  /** Every one: the seven file tools, and `execute` when the profile has a sandbox. */
  case All

  /** Only these, by name; each must be one of the profile's tools. */
  case Only(names: Set[String])

  /** All but these, by name; each must be one of the profile's tools. */
  case Except(names: Set[String])

/** Where a [[HarnessProfile]]'s system prompt comes from. */
@Experimental
enum PromptMode:

  /** The profile's prompt, [[HarnessProfile.defaultPrompt]]. */
  case Default

  /** `text` instead of the profile's prompt; it must not be blank. */
  case Replace(text: String)

  /** The profile's prompt, then `text`. */
  case Suffix(text: String)

/** The settings of a harness's [[TodoMiddleware]]; see its parameters. */
@Experimental
final case class TodoConfig private (maxTodos: Int, maxTodoChars: Int):
  def withMaxTodos(n: Int): TodoConfig     = TodoConfig(n, maxTodoChars)
  def withMaxTodoChars(n: Int): TodoConfig = TodoConfig(maxTodos, n)

@Experimental
object TodoConfig:
  def apply(
    maxTodos: Int = TodoMiddleware.DefaultMaxTodos,
    maxTodoChars: Int = TodoMiddleware.DefaultMaxTodoChars
  ): TodoConfig = new TodoConfig(maxTodos, maxTodoChars)

/**
 * The settings of a harness's [[SummarizationMiddleware]]; see its parameters. `compressor` `None` is
 * `SummaryCompressor.digest` over core's `cl100k_base` counter, which makes no model call; give a
 * `SummaryCompressor.model(client)` for a summary the model writes.
 */
@Experimental
final case class SummarizationConfig private (
  trigger: SummaryTrigger,
  keepRecent: Int,
  maxSummaryTokens: Int,
  compressor: Option[SummaryCompressor]
):
  def withTrigger(t: SummaryTrigger): SummarizationConfig =
    SummarizationConfig(t, keepRecent, maxSummaryTokens, compressor)
  def withKeepRecent(n: Int): SummarizationConfig       = SummarizationConfig(trigger, n, maxSummaryTokens, compressor)
  def withMaxSummaryTokens(n: Int): SummarizationConfig = SummarizationConfig(trigger, keepRecent, n, compressor)
  def withCompressor(c: SummaryCompressor): SummarizationConfig =
    SummarizationConfig(trigger, keepRecent, maxSummaryTokens, Some(c))
  def withCompressor(c: Option[SummaryCompressor]): SummarizationConfig =
    SummarizationConfig(trigger, keepRecent, maxSummaryTokens, c)

@Experimental
object SummarizationConfig:

  /** The default trigger's bound: a request over this many estimated tokens is summarised. Set it below your model's window. */
  val DefaultTriggerTokens: Int = 100000

  def apply(
    trigger: SummaryTrigger = SummaryTrigger.Tokens(DefaultTriggerTokens),
    keepRecent: Int = SummarizationMiddleware.DefaultKeepRecent,
    maxSummaryTokens: Int = SummarizationMiddleware.DefaultMaxSummaryTokens,
    compressor: Option[SummaryCompressor] = None
  ): SummarizationConfig = new SummarizationConfig(trigger, keepRecent, maxSummaryTokens, compressor)

/** The settings of a harness's [[ToolOutputOffload]]; see its parameters. */
@Experimental
final case class OffloadConfig private (thresholdTokens: Int, maxResultBytes: Long, maxTotalBytes: Long):
  def withThresholdTokens(n: Int): OffloadConfig = OffloadConfig(n, maxResultBytes, maxTotalBytes)
  def withMaxResultBytes(n: Long): OffloadConfig = OffloadConfig(thresholdTokens, n, maxTotalBytes)
  def withMaxTotalBytes(n: Long): OffloadConfig  = OffloadConfig(thresholdTokens, maxResultBytes, n)

@Experimental
object OffloadConfig:
  def apply(
    thresholdTokens: Int = ToolOutputOffload.DefaultThresholdTokens,
    maxResultBytes: Long = ToolOutputOffload.DefaultMaxResultBytes,
    maxTotalBytes: Long = ToolOutputOffload.DefaultMaxTotalBytes
  ): OffloadConfig = new OffloadConfig(thresholdTokens, maxResultBytes, maxTotalBytes)

/** The settings of a harness's [[SkillsMiddleware]], which reads through the profile's backend; see its parameters. */
@Experimental
final case class SkillsConfig private (
  sources: Vector[VPath],
  maxSkills: Int,
  maxDescriptionChars: Int,
  maxSectionTokens: Int,
  maxScanned: Int,
  maxCachedRuns: Int
):
  def withSources(s: Vector[VPath]): SkillsConfig =
    SkillsConfig(s, maxSkills, maxDescriptionChars, maxSectionTokens, maxScanned, maxCachedRuns)
  def withMaxSkills(n: Int): SkillsConfig =
    SkillsConfig(sources, n, maxDescriptionChars, maxSectionTokens, maxScanned, maxCachedRuns)
  def withMaxDescriptionChars(n: Int): SkillsConfig =
    SkillsConfig(sources, maxSkills, n, maxSectionTokens, maxScanned, maxCachedRuns)
  def withMaxSectionTokens(n: Int): SkillsConfig =
    SkillsConfig(sources, maxSkills, maxDescriptionChars, n, maxScanned, maxCachedRuns)
  def withMaxScanned(n: Int): SkillsConfig =
    SkillsConfig(sources, maxSkills, maxDescriptionChars, maxSectionTokens, n, maxCachedRuns)
  def withMaxCachedRuns(n: Int): SkillsConfig =
    SkillsConfig(sources, maxSkills, maxDescriptionChars, maxSectionTokens, maxScanned, n)

@Experimental
object SkillsConfig:

  /** `/skills`: where the preset looks for skills. */
  val DefaultSource: VPath = VPath("/skills").toOption.get

  def apply(
    sources: Vector[VPath] = Vector(DefaultSource),
    maxSkills: Int = SkillsMiddleware.DefaultMaxSkills,
    maxDescriptionChars: Int = SkillsMiddleware.DefaultMaxDescriptionChars,
    maxSectionTokens: Int = SkillsMiddleware.DefaultMaxSectionTokens,
    maxScanned: Int = SkillsMiddleware.DefaultMaxScanned,
    maxCachedRuns: Int = SkillsMiddleware.DefaultMaxCachedRuns
  ): SkillsConfig =
    new SkillsConfig(sources, maxSkills, maxDescriptionChars, maxSectionTokens, maxScanned, maxCachedRuns)

/**
 * The settings of a harness's [[InstructionMemoryMiddleware]], which reads through the profile's backend; see its
 * parameters.
 */
@Experimental
final case class InstructionsConfig private (
  paths: Vector[VPath],
  maxFileTokens: Int,
  maxTotalTokens: Int,
  maxCachedRuns: Int
):
  def withPaths(p: Vector[VPath]): InstructionsConfig =
    InstructionsConfig(p, maxFileTokens, maxTotalTokens, maxCachedRuns)
  def withMaxFileTokens(n: Int): InstructionsConfig  = InstructionsConfig(paths, n, maxTotalTokens, maxCachedRuns)
  def withMaxTotalTokens(n: Int): InstructionsConfig = InstructionsConfig(paths, maxFileTokens, n, maxCachedRuns)
  def withMaxCachedRuns(n: Int): InstructionsConfig  = InstructionsConfig(paths, maxFileTokens, maxTotalTokens, n)

@Experimental
object InstructionsConfig:

  /** `/AGENTS.md`: the instruction file the preset reads. */
  val DefaultPath: VPath = VPath("/AGENTS.md").toOption.get

  def apply(
    paths: Vector[VPath] = Vector(DefaultPath),
    maxFileTokens: Int = InstructionMemoryMiddleware.DefaultMaxFileTokens,
    maxTotalTokens: Int = InstructionMemoryMiddleware.DefaultMaxTotalTokens,
    maxCachedRuns: Int = InstructionMemoryMiddleware.DefaultMaxCachedRuns
  ): InstructionsConfig = new InstructionsConfig(paths, maxFileTokens, maxTotalTokens, maxCachedRuns)

/**
 * A harness for an agent (design §4.37): file tools over a backend, optionally `execute` over a sandbox, and the
 * middleware that plan, manage context, load skills and instructions and check permissions - assembled in a fixed
 * order by `AgentBuilder.withHarness`. Start from [[HarnessProfile.deepAgents]], or from `HarnessProfile()` (the file
 * tools alone), and change it with the `with*` setters; [[org.llm4s.config.HarnessConfigLoader]] loads the preset's settings from
 * `llm4s.agent.harness`.
 *
 * `build()` installs, outermost first and before the builder's own middleware: a `PermissionMiddleware` over
 * `permissions` (none when they are empty, since a `PermissionMiddleware` denies every call no rule matches), then
 * summarisation, offload, skills, instructions and todos, each when set. When the agent has subagents - the
 * profile's `subagents`, then the builder's own - their `delegation` middleware runs inside the permissions and outside
 * the rest, so a permission rule decides each `task` call: with rules, `task` needs an `Invoke` rule. The selected
 * file tools run over `backend`, or over a `CompositeBackend` that also mounts `OffloadBackend` at
 * `/large_tool_results` when `offload` is set; skills and instructions read through the same backend. `execute` is added only when `sandbox` is set. Each tool of the
 * profile that declares no timeout is bounded by `toolTimeout`. The system prompt follows `systemPrompt`. After each
 * turn, as it is admitted, the root agent prunes the thread to `retention` (`RunConfig.withRetention`), which bounds
 * the full-snapshot checkpoints it keeps.
 *
 * `build()` refuses an invalid setting (a limit a component refuses, a blank `PromptMode.Replace`), a tool name the
 * selection does not know, `execute` selected without a sandbox, and `withSystemPrompt` beside a harness: set the
 * prompt through `systemPrompt`.
 *
 * @param backend where the file tools, skills and instructions read and write
 * @param sandbox where `execute` runs commands; `None` adds no `execute` tool
 * @param tools which of the file tools and `execute` the agent gets
 * @param todos the plan (`write_todos`); `None` for none
 * @param summarization summarisation of older messages; `None` for none
 * @param offload offload of large tool results; `None` for none
 * @param skills Agent Skills; `None` for none
 * @param instructions instruction memory (`AGENTS.md`); `None` for none
 * @param systemPrompt the system prompt
 * @param permissions permission rules, first match wins; empty for no permission checks
 * @param toolTimeout the bound on each run of a profile tool that declares none
 * @param retention what a thread keeps of its checkpoints and events, applied as each turn is admitted
 * @param subagents the subagents offered through the `task` tools, and their bounds; [[SubagentConfig.none]] for none
 */
@Experimental
final case class HarnessProfile private (
  backend: FileBackend,
  sandbox: Option[SandboxBackend],
  tools: ToolSelection,
  todos: Option[TodoConfig],
  summarization: Option[SummarizationConfig],
  offload: Option[OffloadConfig],
  skills: Option[SkillsConfig],
  instructions: Option[InstructionsConfig],
  systemPrompt: PromptMode,
  permissions: Vector[PermissionRule],
  toolTimeout: Option[FiniteDuration],
  retention: RetentionPolicy,
  subagents: SubagentConfig
):
  def withBackend(b: FileBackend): HarnessProfile                       = copy(backend = b)
  def withSandbox(s: SandboxBackend): HarnessProfile                    = copy(sandbox = Some(s))
  def withSandbox(s: Option[SandboxBackend]): HarnessProfile            = copy(sandbox = s)
  def withTools(t: ToolSelection): HarnessProfile                       = copy(tools = t)
  def withTodos(c: TodoConfig): HarnessProfile                          = copy(todos = Some(c))
  def withTodos(c: Option[TodoConfig]): HarnessProfile                  = copy(todos = c)
  def withSummarization(c: SummarizationConfig): HarnessProfile         = copy(summarization = Some(c))
  def withSummarization(c: Option[SummarizationConfig]): HarnessProfile = copy(summarization = c)
  def withOffload(c: OffloadConfig): HarnessProfile                     = copy(offload = Some(c))
  def withOffload(c: Option[OffloadConfig]): HarnessProfile             = copy(offload = c)
  def withSkills(c: SkillsConfig): HarnessProfile                       = withSkills(Some(c))
  def withSkills(c: Option[SkillsConfig]): HarnessProfile               = standingFilesFollow(copy(skills = c))
  def withInstructions(c: InstructionsConfig): HarnessProfile           = withInstructions(Some(c))
  def withInstructions(c: Option[InstructionsConfig]): HarnessProfile   = standingFilesFollow(copy(instructions = c))

  /**
   * `next`, with the preset's permission rules regenerated for its instruction paths and skill sources when this
   * profile's rules are exactly the preset's for its own ([[HarnessProfile.presetPermissions]]), so moving the
   * instructions or skills of `deepAgents` or a loaded profile moves the approval that guards them (#3268). Rules
   * set with `withPermissions` are anything else, and are kept as they are.
   */
  private def standingFilesFollow(next: HarnessProfile): HarnessProfile =
    if permissions.nonEmpty && permissions == HarnessProfile.presetPermissions(instructions, skills) then
      next.copy(permissions = HarnessProfile.presetPermissions(next.instructions, next.skills))
    else next
  def withSystemPrompt(m: PromptMode): HarnessProfile                = copy(systemPrompt = m)
  def withPermissions(rules: Vector[PermissionRule]): HarnessProfile = copy(permissions = rules)
  def withToolTimeout(t: FiniteDuration): HarnessProfile             = copy(toolTimeout = Some(t))
  def withToolTimeout(t: Option[FiniteDuration]): HarnessProfile     = copy(toolTimeout = t)
  def withRetention(r: RetentionPolicy): HarnessProfile              = copy(retention = r)
  def withSubagents(c: SubagentConfig): HarnessProfile               = copy(subagents = c)

  /** The names of the tools this profile can give: the file tools, and `execute` when it has a sandbox. */
  def toolNames: Vector[String] = FileTools.Names ++ sandbox.map(_ => ExecuteTool.Name)

  /** The tools, middleware, prompt and retention this profile installs, each checked; see the class's Scaladoc. */
  private[llm4s] def assembled: Result[Harness] =
    for
      selected   <- selection(sandboxLater = false)
      prompt     <- promptText
      _          <- timeoutValid
      _          <- delegationValid
      files      <- filesBackend
      middleware <- middlewareOver(files)
    yield
      val chosen = (FileTools(files) ++ sandbox.map(s => guardedExecute(ExecuteTool(s), files)))
        .filter(t => selected(t.spec.name))
      Harness(chosen.map(bounded), middleware, prompt, retention)

  /**
   * `execute`, kept from changing the standing files unasked when this profile's rules ask approval for their writes
   * ([[StandingFilesGuard]], #3327): with the preset's rules - or [[HarnessProfile.standingFileRules]] kept in front of
   * your own - a command that changes them has them put back. Rules that do not guard them leave `execute` as it is.
   */
  private def guardedExecute[A](execute: org.llm4s.agent.graph.tool.AgentTool[A], files: FileBackend) =
    val paths   = instructions.toVector.flatMap(_.paths)
    val sources = skills.toVector.flatMap(_.sources)
    val guarded = HarnessProfile.standingFileRules(paths, sources)
    if guarded.nonEmpty && guarded.forall(permissions.contains) then StandingFilesGuard(execute, files, paths, sources)
    else execute

  /**
   * The checks [[assembled]] makes, for a profile whose sandbox is set later in code: `execute` selected without one is
   * not yet a problem. What `HarnessConfigLoader` checks at the app edge.
   */
  private[llm4s] def checkedBeforeSandbox: Result[Unit] =
    for
      _     <- selection(sandboxLater = true)
      _     <- promptText
      _     <- timeoutValid
      _     <- delegationValid
      files <- filesBackend
      _     <- middlewareOver(files)
    yield ()

  private def bounded[A](tool: AgentTool[A]): AgentTool[A] =
    toolTimeout.fold(tool)(AgentTool.withDefaultTimeout(tool, _))

  /**
   * The selected tool names. A name that is not a harness tool is refused, and so is `execute` selected by `Only`
   * without a sandbox - unless `sandboxLater`, for a profile loaded from configuration whose sandbox is set in code.
   * `Except` naming `execute` without a sandbox excludes a tool that is not there, which is harmless.
   */
  private def selection(sandboxLater: Boolean): Result[Set[String]] =
    val known = toolNames.toSet
    val (named, chosen) = tools match
      case ToolSelection.All           => (Set.empty[String], known)
      case ToolSelection.Only(names)   => (names, names)
      case ToolSelection.Except(names) => (names, known -- names)
    val executeWithout = tools match
      case ToolSelection.Only(names) if sandbox.isEmpty && !sandboxLater && names(ExecuteTool.Name) =>
        Some(s"'${ExecuteTool.Name}' needs a sandbox: set one with withSandbox")
      case _ => None
    val unknown = (named - ExecuteTool.Name)
      .diff(known)
      .toVector
      .sorted
      .map(n => s"'$n' is not a harness tool; the harness tools are ${toolNames.mkString(", ")}")
    (executeWithout.toVector ++ unknown).toList match
      case Nil      => Right(chosen)
      case problems => Left(ValidationError("harness.tools", problems))

  private def promptText: Result[String] =
    systemPrompt match
      case PromptMode.Default => Right(HarnessProfile.defaultPrompt(this))
      case PromptMode.Replace(text) =>
        if text.trim.isEmpty then
          Left(ValidationError("harness.systemPrompt", "a replacement prompt must not be blank"))
        else Right(text)
      case PromptMode.Suffix(text) =>
        Right(
          if text.trim.isEmpty then HarnessProfile.defaultPrompt(this)
          else s"${HarnessProfile.defaultPrompt(this)}\n\n$text"
        )

  private def timeoutValid: Result[Unit] =
    toolTimeout.filter(_ <= Duration.Zero) match
      case Some(t) => Left(ValidationError("harness.toolTimeout", s"must be positive, was $t"))
      case None    => Right(())

  private def delegationValid: Result[Unit] =
    subagents.delegation.validated.left
      .map(e => ValidationError("harness.subagents", e.message))
      .map(_ => ())

  /** The backend the file tools, skills and instructions use: `backend`, with the offloaded results mounted when offloading. */
  private def filesBackend: Result[FileBackend] =
    if offload.isEmpty then Right(backend)
    else CompositeBackend(backend, ToolOutputOffload.Mount -> OffloadBackend)

  private def middlewareOver(files: FileBackend): Result[Vector[AgentMiddleware]] =
    val parts: Vector[Result[Option[AgentMiddleware]]] = Vector(
      HarnessProfile.checked("permissions")(Option.when(permissions.nonEmpty)(new PermissionMiddleware(permissions))),
      summarization.fold(Right(None))(c =>
        c.compressor
          .fold(ConversationTokenCounter.cl100k().map(SummaryCompressor.digest))(Right(_))
          .flatMap(compressor =>
            HarnessProfile.checked("summarization")(
              Some(new SummarizationMiddleware(c.trigger, c.keepRecent, compressor, c.maxSummaryTokens))
            )
          )
      ),
      HarnessProfile.checked("offload")(
        offload.map(c => new ToolOutputOffload(c.thresholdTokens, c.maxResultBytes, c.maxTotalBytes))
      ),
      HarnessProfile.checked("skills")(
        skills.map(c =>
          new SkillsMiddleware(
            c.sources,
            files,
            c.maxSkills,
            c.maxDescriptionChars,
            c.maxSectionTokens,
            c.maxScanned,
            c.maxCachedRuns
          )
        )
      ),
      HarnessProfile.checked("instructions")(
        instructions.map(c =>
          new InstructionMemoryMiddleware(c.paths, files, c.maxFileTokens, c.maxTotalTokens, c.maxCachedRuns)
        )
      ),
      HarnessProfile.checked("todos")(todos.map(c => new TodoMiddleware(c.maxTodos, c.maxTodoChars)))
    )
    parts.collect { case Left(e) => e }.toList match
      case Nil    => Right(parts.collect { case Right(Some(m)) => m })
      case errors => Left(ValidationError("harness", errors.map(_.message)))

/** What a [[HarnessProfile]] installs on an agent, assembled and checked. */
final private[llm4s] case class Harness(
  tools: Vector[AgentTool[?]],
  middleware: Vector[AgentMiddleware],
  systemPrompt: String,
  retention: RetentionPolicy
)

@Experimental
object HarnessProfile:

  /** How many checkpoints a thread keeps by default: every checkpoint is a full snapshot of its state (rule 6). */
  val DefaultRetainedCheckpoints: Int = 20

  /** The default retention: the latest [[DefaultRetainedCheckpoints]] checkpoints. */
  def defaultRetention: RetentionPolicy = RetentionPolicy(maxCheckpoints = Some(DefaultRetainedCheckpoints))

  /** A profile; every argument defaults to the minimal profile's: the file tools over a new `StateFileBackend`. */
  def apply(
    backend: FileBackend = StateFileBackend(),
    sandbox: Option[SandboxBackend] = None,
    tools: ToolSelection = ToolSelection.All,
    todos: Option[TodoConfig] = None,
    summarization: Option[SummarizationConfig] = None,
    offload: Option[OffloadConfig] = None,
    skills: Option[SkillsConfig] = None,
    instructions: Option[InstructionsConfig] = None,
    systemPrompt: PromptMode = PromptMode.Default,
    permissions: Vector[PermissionRule] = Vector.empty,
    toolTimeout: Option[FiniteDuration] = None,
    retention: RetentionPolicy = defaultRetention,
    subagents: SubagentConfig = SubagentConfig.none
  ): HarnessProfile =
    new HarnessProfile(
      backend,
      sandbox,
      tools,
      todos,
      summarization,
      offload,
      skills,
      instructions,
      systemPrompt,
      permissions,
      toolTimeout,
      retention,
      subagents
    )

  /**
   * The opinionated preset: the file tools over a new `StateFileBackend`, todos, summarisation (with the model-free
   * digest compressor), offload of large results, skills under `/skills` and instructions in `/AGENTS.md`, each at
   * its component's defaults, with the default prompt, and the general-purpose subagent
   * ([[SubagentConfig.deepAgents]]), offered through the `task` tool. Each call has its own backend.
   *
   * Its permission rules are [[standingFileRules]] for those paths: a write or delete of `/AGENTS.md` or anything
   * under `/skills` asks for approval, since what is written there becomes part of the system prompt from the next
   * run - a prompt injection in a tool result could otherwise make itself a standing instruction (#3268) - and every
   * other call is allowed. `withPermissions` replaces them; keep [[standingFileRules]] in front of your own rules, or
   * serve the instructions and skills from a read-only `StaticFileBackend`.
   *
   * The rules see the file tools; `execute` is guarded apart (#3327). With a sandbox (`withSandbox`), a command whose
   * file system is the one the standing files are read from (a backend over the sandbox's directory) could change
   * them without asking (`echo ... > AGENTS.md`), so the harness reads them before and after each command and puts
   * back any it changed, telling the model to use a file tool ([[StandingFilesGuard]]). The guard holds while these
   * rules (or [[standingFileRules]] kept in front of your own) are the profile's.
   */
  def deepAgents: HarnessProfile =
    val skills       = SkillsConfig()
    val instructions = InstructionsConfig()
    HarnessProfile(
      todos = Some(TodoConfig()),
      summarization = Some(SummarizationConfig()),
      offload = Some(OffloadConfig()),
      skills = Some(skills),
      instructions = Some(instructions),
      permissions = presetPermissions(Some(instructions), Some(skills)),
      subagents = SubagentConfig.deepAgents
    )

  /**
   * Rules that ask approval for a `Write` or `Delete` of each instruction file in `instructionPaths` and of anything
   * under each skill source in `skillSources` (#3268). They decide only those operations on those paths, so put them
   * first and follow them with the rules for everything else: a `PermissionMiddleware` denies a call no rule matches.
   */
  def standingFileRules(instructionPaths: Seq[VPath], skillSources: Seq[VPath]): Vector[PermissionRule] =
    val targets = instructionPaths.map(_.value) ++
      skillSources.map(s => if s == VPath.root then "/**" else s"${s.value}/**")
    for
      target    <- targets.distinct.toVector
      operation <- Vector(Operation.Write, Operation.Delete)
    yield PermissionRule.ask(operation, target)

  /**
   * The preset's rules for the instructions and skills it turns on: [[standingFileRules]] for their paths, then allow
   * everything; none when neither is on, so nothing needs guarding (`HarnessConfigLoader` uses it too).
   */
  private[llm4s] def presetPermissions(
    instructions: Option[InstructionsConfig],
    skills: Option[SkillsConfig]
  ): Vector[PermissionRule] =
    if instructions.isEmpty && skills.isEmpty then Vector.empty
    else standingFileRules(instructions.toSeq.flatMap(_.paths), skills.toSeq.flatMap(_.sources)) ++ allowEverything

  /** A rule allowing every operation on every target: what a profile without rules allows, as rules. */
  private val allowEverything: Vector[PermissionRule] =
    Operation.values.toVector.map(PermissionRule.allow(_, "**"))

  /**
   * The prompt `PromptMode.Default` gives `profile`: how to plan, act and verify, manage context and use tools safely,
   * with a part for each of the file tools, the plan, context management, `execute` and subagents that the profile
   * turns on.
   * Its parts are fixed text, so its size is bounded by them.
   */
  def defaultPrompt(profile: HarnessProfile): String =
    val selected = profile.selection(sandboxLater = false).getOrElse(Set.empty)
    val files    = FileTools.Names.exists(selected)
    val parts = Vector(
      Some(Prompt.Intro),
      Some(Prompt.work(profile.todos.isDefined)),
      Option.when(files)(Prompt.files(selected)),
      Option.when(profile.summarization.isDefined || profile.offload.isDefined)(
        Prompt.context(
          profile.summarization.isDefined,
          selected(FileTools.WriteFile),
          profile.offload.isDefined && selected(FileTools.ReadFile)
        )
      ),
      Option.when(profile.sandbox.isDefined && selected(ExecuteTool.Name))(Prompt.Execute),
      Option.when(profile.subagents.offersAny)(Prompt.Delegation),
      Some(Prompt.Safety)
    )
    parts.flatten.mkString("\n\n")

  /** Builds a component, a setting it refuses (a `require`) becoming a `ValidationError` naming the profile field. */
  private def checked[A](field: String)(build: => A): Result[A] =
    Try(build).toEither.left.map(e => ValidationError(s"harness.$field", e.getMessage))

  /** The default prompt's parts. */
  private object Prompt:
    val Intro: String =
      "You are an agent that completes tasks by working step by step with the tools you are given."

    def work(todos: Boolean): String =
      val plan =
        if todos then
          "Plan: for a task of more than a few steps, write a plan with write_todos first, keep one item in_progress " +
            "at a time, and mark each done as soon as it is finished."
        else "Plan: for a task of more than a few steps, decide the steps before you start."
      s"""How to work:
         |- $plan
         |- Act: take one step at a time, and read the result of each tool call before the next.
         |- Verify: check your work before you answer - read back what you wrote, run what you can - and say what you could not check.""".stripMargin

    /** The file guidance, naming only the `selected` file tools. */
    def files(selected: String => Boolean): String =
      def listed(names: Vector[String]): String =
        if names.size <= 1 then names.mkString else s"${names.init.mkString(", ")} and ${names.last}"
      val finders  = Vector(FileTools.Ls, FileTools.Glob, FileTools.Grep).filter(selected)
      val read     = selected(FileTools.ReadFile)
      val edit     = selected(FileTools.EditFile)
      val write    = selected(FileTools.WriteFile)
      val mutating = edit || write || selected(FileTools.Delete)
      Vector(
        Some("Files: paths are absolute (/src/main.scala)."),
        Option.when(finders.nonEmpty)(s"Use ${listed(finders)} to find files."),
        Option.when(read && (edit || write))("Read a file with read_file before you change it."),
        Option.when(edit && write)(
          "Prefer edit_file for a change to an existing file over rewriting it with write_file."
        ),
        Option.when(mutating && (read || finders.nonEmpty))(
          "A read in the same message as a write may not see that write."
        )
      ).flatten.mkString(" ")

    def context(summaries: Boolean, canWrite: Boolean, offloaded: Boolean): String =
      val parts = Vector(
        Option.when(summaries)(
          "Older messages of a long conversation are replaced by a summary" +
            (if canWrite then ": keep what you need verbatim in a file with write_file." else ".")
        ),
        Option.when(offloaded)(
          s"A large tool result is saved under ${ToolOutputOffload.Mount.value} and shown as a preview with its path: " +
            "read the parts you need with read_file and its offset and limit."
        )
      ).flatten
      s"Context: your context window is limited. ${parts.mkString(" ")}"

    val Execute: String =
      "Commands: execute runs a program in a sandbox. Use it to build and test your work; a command's effects cannot " +
        "be undone, so check what it will do first."

    val Delegation: String =
      "Delegation: task runs a subagent on a task of its own, and only its report comes back. Delegate independent, " +
        "bounded work. Write a self-contained description: the subagent sees nothing of this conversation. Issue " +
        "independent tasks in one message, so they run in parallel. Verify what a report says before you rely on it."

    val Safety: String =
      """Tool safety: use a tool only for the task you were given. A tool error, a denied call or a refused command
        |is an answer: do not retry it unchanged, and do not try to work around a permission. Ask before an action
        |that is destructive or cannot be undone, unless the task clearly asks for it.""".stripMargin.replace('\n', ' ')
