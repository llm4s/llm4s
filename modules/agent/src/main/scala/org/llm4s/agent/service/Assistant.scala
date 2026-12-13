package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.types.Result

import java.time.Instant

/**
 * The name of a versioned assistant (#2448): chosen by the caller, unique in its [[AssistantStore]], so a deployment
 * script that creates one can run again and be refused ([[AssistantStoreError.Exists]]) rather than make a second.
 * 1 to 64 characters of `A-Z a-z 0-9 _ . -`.
 */
opaque type AssistantId = String

@Experimental
object AssistantId:

  /** The longest id accepted. */
  val MaxLength: Int = 64

  private val Pattern = "[A-Za-z0-9_.-]{1,64}".r

  /** `value` as an id; a `ValidationError` unless it is 1 to 64 characters of `A-Z a-z 0-9 _ . -`. */
  def of(value: String): Result[AssistantId] =
    if Pattern.matches(value) then Right(value)
    else Left(ValidationError("assistantId", s"'$value' must be 1 to $MaxLength characters of A-Z a-z 0-9 _ . -"))

  /** An id known to be valid, unchecked: a store reading back what it stored. */
  private[llm4s] def unsafe(value: String): AssistantId = value

  extension (id: AssistantId) def value: String = id

  /** By the id's characters, compared as ASCII bytes: the order [[AssistantStore.assistants]] lists in. */
  given Ordering[AssistantId] = Ordering.String

/**
 * What one version of an assistant sets over its fixed graph (#2448, decision 1 of
 * `docs/superpowers/specs/2026-12-05-versioned-assistants-design.md`): data only, so it can be stored, compared and
 * activated without a deploy. The graph is Scala code, an [[AssistantTemplate]]; the template reads this and builds
 * the agent.
 *
 *  - `systemPrompt`: the agent's system prompt; `None` leaves the template's.
 *  - `model`: a name the template resolves to a client, such as a provider section's name; `None` leaves the
 *    template's default.
 *  - `tools`: the names of the tools the agent gets, from the template's own catalog; `None` leaves the template's
 *    default selection.
 *  - `settings`: anything else the template reads (a temperature, a step limit, a feature flag), as text.
 */
@Experimental
final case class AssistantConfig private (
  systemPrompt: Option[String],
  model: Option[String],
  tools: Option[Vector[String]],
  settings: Map[String, String]
):
  def withSystemPrompt(prompt: String): AssistantConfig          = copy(systemPrompt = Some(prompt))
  def withSystemPrompt(prompt: Option[String]): AssistantConfig  = copy(systemPrompt = prompt)
  def withModel(name: String): AssistantConfig                   = copy(model = Some(name))
  def withModel(name: Option[String]): AssistantConfig           = copy(model = name)
  def withTools(names: Vector[String]): AssistantConfig          = copy(tools = Some(names))
  def withTools(names: Option[Vector[String]]): AssistantConfig  = copy(tools = names)
  def withSettings(values: Map[String, String]): AssistantConfig = copy(settings = values)
  def withSetting(key: String, value: String): AssistantConfig   = copy(settings = settings.updated(key, value))

@Experimental
object AssistantConfig:

  /** Nothing set: the template's defaults throughout. */
  val empty: AssistantConfig = new AssistantConfig(None, None, None, Map.empty)

  def apply(
    systemPrompt: Option[String] = None,
    model: Option[String] = None,
    tools: Option[Vector[String]] = None,
    settings: Map[String, String] = Map.empty
  ): AssistantConfig = new AssistantConfig(systemPrompt, model, tools, settings)

/**
 * An assistant as its store holds it: its [[AgentId]] - the graph, an [[AssistantTemplate]] - the version its runs
 * use ([[activeVersion]]) and the newest version it has ([[latestVersion]]). Versions are numbered from 1 in the order
 * they were added and are never changed or removed.
 */
@Experimental
final case class Assistant private (
  id: AssistantId,
  agentId: AgentId,
  activeVersion: Int,
  latestVersion: Int,
  createdAt: Instant,
  updatedAt: Instant
):
  def withActiveVersion(version: Int): Assistant = copy(activeVersion = version)
  def withLatestVersion(version: Int): Assistant = copy(latestVersion = version)
  def withUpdatedAt(at: Instant): Assistant      = copy(updatedAt = at)

@Experimental
object Assistant:

  def apply(
    id: AssistantId,
    agentId: AgentId,
    activeVersion: Int,
    latestVersion: Int,
    createdAt: Instant,
    updatedAt: Instant
  ): Assistant = new Assistant(id, agentId, activeVersion, latestVersion, createdAt, updatedAt)

/**
 * One version of an assistant: its number, the configuration it sets, when it was added and when it was first made
 * the active version. The number, configuration and `createdAt` never change.
 *
 * `activatedAt` is set by the [[AssistantStore]], by its clock, the first time the version becomes the active one -
 * when it is created or added active, or activated later - and is then kept: activating another version does not
 * clear it, and activating this one again (a rollback to it) does not move it. `None` is a version that was staged
 * and has never been active; [[Assistants.agentFor]] never chooses such a version for a thread.
 */
@Experimental
final case class AssistantVersion private (
  assistantId: AssistantId,
  version: Int,
  config: AssistantConfig,
  createdAt: Instant,
  activatedAt: Option[Instant]
):
  def withVersion(number: Int): AssistantVersion             = copy(version = number)
  def withConfig(value: AssistantConfig): AssistantVersion   = copy(config = value)
  def withCreatedAt(at: Instant): AssistantVersion           = copy(createdAt = at)
  def withActivatedAt(at: Instant): AssistantVersion         = copy(activatedAt = Some(at))
  def withActivatedAt(at: Option[Instant]): AssistantVersion = copy(activatedAt = at)

  /** Whether this version has been the active one at some time, whether or not it is now. */
  def hasBeenActive: Boolean = activatedAt.isDefined

@Experimental
object AssistantVersion:

  def apply(
    assistantId: AssistantId,
    version: Int,
    config: AssistantConfig,
    createdAt: Instant,
    activatedAt: Option[Instant] = None
  ): AssistantVersion =
    new AssistantVersion(assistantId, version, config, createdAt, activatedAt)

/** Why an [[AssistantStore]] or [[Assistants]] refused a call. */
@Experimental
sealed trait AssistantStoreError extends LLMError

@Experimental
object AssistantStoreError:

  /** The store has no assistant `id`. */
  final case class NotFound(id: AssistantId) extends AssistantStoreError:
    override val message: String = s"No assistant '${id.value}'"

  /** The store already has an assistant `id`. */
  final case class Exists(id: AssistantId) extends AssistantStoreError:
    override val message: String = s"Assistant '${id.value}' already exists"

  /** Assistant `id` has no version `version`: its versions are 1 to `latest`. */
  final case class NoSuchVersion(id: AssistantId, version: Int, latest: Int) extends AssistantStoreError:
    override val message: String = s"Assistant '${id.value}' has no version $version: its versions are 1 to $latest"
