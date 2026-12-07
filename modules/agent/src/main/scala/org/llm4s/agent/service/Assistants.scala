package org.llm4s.agent.service

import org.llm4s.agent.{ Agent, AgentId }
import org.llm4s.agent.graph.{ Checkpoint, GraphRuntime, RunConfig, ThreadId, withLock }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.types.Result

import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable

/**
 * The fixed graph of a versioned assistant (#2448, decision 1 of
 * `docs/superpowers/specs/2026-12-05-versioned-assistants-design.md`): Scala code that builds the agent `agentId` from
 * an [[AssistantConfig]], choosing its system prompt, client and tools from what the configuration names. Every
 * agent it builds must have the id `agentId` and run on one `GraphRuntime` - build each over the same runtime, with
 * `AgentBuilder.withRuntime` - so that every version of an assistant sees, and can continue, the others' threads.
 *
 * `build` refuses a configuration it cannot honour (an unknown model or tool name) with a `Left`: [[Assistants]]
 * builds a version before storing it, so such a configuration never becomes a version.
 */
@Experimental
final class AssistantTemplate private (val agentId: AgentId, build: AssistantConfig => Result[Agent]):

  /** The agent `config` makes, checked to be agent [[agentId]]. */
  private[service] def agent(config: AssistantConfig): Result[Agent] =
    build(config).flatMap { agent =>
      if agent.id == agentId then Right(agent)
      else
        Left(
          ValidationError(
            "template",
            s"the template of agent '${agentId.value}' built agent '${agent.id.value}': it must build its own id"
          )
        )
    }

@Experimental
object AssistantTemplate:

  /** The template of agent `agentId`, whose agents `build` makes. */
  def apply(agentId: AgentId)(build: AssistantConfig => Result[Agent]): AssistantTemplate =
    new AssistantTemplate(agentId, build)

/**
 * Versioned assistants (#2448; `docs/superpowers/specs/2026-12-05-versioned-assistants-design.md`): named
 * configurations of an agent graph, kept in an [[AssistantStore]], where every update is a new version and any version
 * can be made the active one - a rollback - without a deploy. The graphs are the [[AssistantTemplate]]s this was made
 * with, one per agent id.
 *
 * Runs go through the agent this answers: `agent(id)` for a new thread, [[agentFor]] to continue, resume or recover an
 * existing one. The active version is read from the store on each call, so with a shared store an activation made on
 * one instance is what every instance answers from its next call on. Each version's agent is built once and kept:
 * versions never change.
 *
 * '''Threads in flight''' (decision 3). A thread at rest moves to the active version at its next turn. A thread in
 * flight - suspended, or left running by a crash - is continued only by a graph at the version it is in flight at
 * (`GraphRuntime` refuses any other with `GraphError.RestoreRejected`), so [[agentFor]] answers the active version
 * when its graph can take the thread on, and otherwise the newest version that has been active and whose graph can: a
 * version that changed only the model or settings takes over a suspended thread at once, one that changed the prompt
 * or tools once the thread is at rest again. A staged version - added with `activate = false` and never activated -
 * serves no thread until it is activated; it runs only through `agent(id, version)`. The accepted limit: a version
 * that was activated and then rolled back has been active, so it can still finish threads in flight on its graph.
 */
@Experimental
final class Assistants private (store: AssistantStore, templates: Map[AgentId, AssistantTemplate]):

  private val lock = new ReentrantLock()

  /** Each version's agent, built once; versions never change. */
  private val built = mutable.Map.empty[(AssistantId, Int), Agent]

  /** The runtime each template's agents run on: the first one built's, which every later one must share. */
  private val runtimes = mutable.Map.empty[AgentId, GraphRuntime]

  private def templateOf(agentId: AgentId): Result[AssistantTemplate] =
    templates
      .get(agentId)
      .toRight(
        ValidationError(
          "agentId",
          s"no template for agent '${agentId.value}': templates exist for " +
            templates.keys.map(_.value).toVector.sorted.mkString(", ")
        )
      )

  /** `config` built by `agentId`'s template, sharing the runtime of the template's agents built before it. */
  private def buildAgent(agentId: AgentId, config: AssistantConfig): Result[Agent] =
    templateOf(agentId).flatMap(_.agent(config)).flatMap { agent =>
      withLock(lock) {
        runtimes.get(agentId) match
          case Some(runtime) if !(runtime eq agent.runtime) =>
            Left(
              ValidationError(
                "template",
                s"the template of agent '${agentId.value}' built agents on different runtimes: build every version " +
                  "over one GraphRuntime (AgentBuilder.withRuntime), or versions cannot continue each other's threads"
              )
            )
          case _ =>
            runtimes.update(agentId, agent.runtime)
            Right(agent)
      }
    }

  /**
   * Creates assistant `id` over the graph of agent `agentId`, with `config` as its version 1, active. The agent is
   * built first, so a configuration its template refuses is never stored.
   */
  def create(id: AssistantId, agentId: AgentId, config: AssistantConfig): Result[Assistant] =
    for
      agent     <- buildAgent(agentId, config)
      assistant <- store.create(id, agentId, config)
    yield
      // keeps an agent a concurrent agent(id) built and handed out for this version: one Agent per version
      withLock(lock)(built.getOrElseUpdate((id, 1), agent))
      assistant

  /**
   * Adds `config` as assistant `id`'s next version, made active unless `activate` is `false` (a version staged to
   * activate later). The agent is built first, so a configuration the template refuses is never stored.
   */
  def update(id: AssistantId, config: AssistantConfig, activate: Boolean = true): Result[Assistant] =
    for
      current   <- assistant(id)
      agent     <- buildAgent(current.agentId, config)
      assistant <- store.addVersion(id, config, activate)
    yield
      // keeps an agent a concurrent agent(id, version) built and handed out for this version
      withLock(lock)(built.getOrElseUpdate((id, assistant.latestVersion), agent))
      assistant

  /** Makes `version` assistant `id`'s active version: a rollback when it is older than the active one. */
  def activate(id: AssistantId, version: Int): Result[Assistant] = store.activate(id, version)

  /** Assistant `id`; [[AssistantStoreError.NotFound]] when there is none. */
  def assistant(id: AssistantId): Result[Assistant] =
    store.assistant(id).flatMap(_.toRight(AssistantStoreError.NotFound(id)))

  /** Every assistant, by id. */
  def assistants(): Result[Vector[Assistant]] = store.assistants()

  /** Every version of assistant `id`, oldest first. */
  def versions(id: AssistantId): Result[Vector[AssistantVersion]] = store.versions(id)

  /** The agent of assistant `id`'s active version: what a new thread runs on. */
  def agent(id: AssistantId): Result[Agent] =
    assistant(id).flatMap(a => agentOf(a, a.activeVersion))

  /** The agent of `version` of assistant `id`. */
  def agent(id: AssistantId, version: Int): Result[Agent] =
    assistant(id).flatMap(agentOf(_, version))

  private def agentOf(assistant: Assistant, version: Int): Result[Agent] =
    withLock(lock)(built.get((assistant.id, version))) match
      case Some(agent) => Right(agent)
      case None =>
        store
          .version(assistant.id, version)
          .flatMap(_.toRight(AssistantStoreError.NoSuchVersion(assistant.id, version, assistant.latestVersion)))
          .flatMap(v => buildAgent(assistant.agentId, v.config))
          .map { agent =>
            withLock(lock) {
              built.getOrElseUpdate((assistant.id, version), agent)
            }
          }

  /**
   * The agent to run `threadId` on - a turn, a resume or a recover - for assistant `id`: the active version's for a
   * new thread or one its graph can take on, else that of the newest version that has been active
   * ([[AssistantVersion.activatedAt]]) and whose graph can take the thread on (a thread in flight at an older graph
   * version), else the active version's refusal (`GraphError.RestoreRejected`: another graph's thread, or one in
   * flight at a graph version no version that has been active has). `config` is the run's: its tenant must be the
   * thread's.
   *
   * A staged version, never activated, is not considered, whatever its graph: it runs only through
   * `agent(id, version)`. A version that was activated and then rolled back is: it can still finish the threads in
   * flight on its graph. A store failure, or a version its template no longer builds, met while looking for that
   * version is answered as it is, never as `RestoreRejected`: a refusal means every candidate was reached and none
   * can take the thread.
   */
  def agentFor(id: AssistantId, threadId: ThreadId, config: RunConfig = RunConfig()): Result[Agent] =
    for
      current <- assistant(id)
      active  <- agentOf(current, current.activeVersion)
      stored  <- active.runtime.storedCheckpoint(threadId, config)
      chosen <- stored match
        case None => Right(active)
        case Some(checkpoint) =>
          active.canContinue(checkpoint) match
            case Right(_)      => Right(active)
            case Left(refusal) => fallbackFor(current, checkpoint, refusal)
    yield chosen

  /**
   * The newest version of `current` other than its active one that has been active and whose graph can take
   * `checkpoint` on; `refusal`, the active version's, when each such version was reached and none can; and the first
   * store or build failure met on the way, newest first, as it is.
   */
  private def fallbackFor(current: Assistant, checkpoint: Checkpoint, refusal: LLMError): Result[Agent] =
    store
      .versions(current.id)
      .flatMap { all =>
        val candidates = all.filter(v => v.hasBeenActive && v.version != current.activeVersion).sortBy(-_.version)
        candidates.foldLeft[Result[Option[Agent]]](Right(None)) {
          case (Right(None), v) =>
            agentOf(current, v.version).map(agent => Some(agent).filter(_.canContinue(checkpoint).isRight))
          case (settled, _) => settled
        }
      }
      .flatMap(_.toRight(refusal))

@Experimental
object Assistants:

  /**
   * Assistants kept in `store`, over the graphs `templates` build - one template per agent id; a `ValidationError`
   * when there are none or an agent id has two.
   */
  def apply(store: AssistantStore, templates: Seq[AssistantTemplate]): Result[Assistants] =
    val repeated = templates.groupBy(_.agentId).collect { case (id, ts) if ts.size > 1 => id.value }.toVector.sorted
    if templates.isEmpty then Left(ValidationError("templates", "assistants need at least one template"))
    else if repeated.nonEmpty then
      Left(ValidationError("templates", s"agent ids given two templates: ${repeated.mkString(", ")}"))
    else Right(new Assistants(store, templates.map(t => t.agentId -> t).toMap))
