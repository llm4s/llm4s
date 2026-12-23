package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.http.UrlAuthority
import org.llm4s.types.Result

/**
 * One skill an agent card advertises: what the agent can be asked to do. `id` is unique within the card; `tags` and
 * `examples` help a calling agent choose it.
 */
@Experimental
final case class A2aSkill private (
  id: String,
  name: String,
  description: String,
  tags: Vector[String],
  examples: Vector[String]
):
  def withName(value: String): A2aSkill             = copy(name = value)
  def withDescription(value: String): A2aSkill      = copy(description = value)
  def withTags(value: Vector[String]): A2aSkill     = copy(tags = value)
  def withExamples(value: Vector[String]): A2aSkill = copy(examples = value)
  private[a2a] def toJson: ujson.Obj =
    val json = ujson.Obj(
      "id"          -> id,
      "name"        -> name,
      "description" -> description,
      "tags"        -> ujson.Arr.from(tags.map(ujson.Str(_)))
    )
    if examples.nonEmpty then json("examples") = ujson.Arr.from(examples.map(ujson.Str(_)))
    json

@Experimental
object A2aSkill:
  def apply(
    id: String,
    name: String,
    description: String,
    tags: Vector[String] = Vector.empty,
    examples: Vector[String] = Vector.empty
  ): A2aSkill = new A2aSkill(id, name, description, tags, examples)

/** The organisation that provides the agent, as an agent card names it. */
@Experimental
final case class A2aProvider private (organization: String, url: String):
  def withOrganization(value: String): A2aProvider = copy(organization = value)
  def withUrl(value: String): A2aProvider          = copy(url = value)

@Experimental
object A2aProvider:
  def apply(organization: String, url: String): A2aProvider = new A2aProvider(organization, url)

/**
 * The A2A agent card of an llm4s agent: who it is, where its JSON-RPC endpoint is and what it can do. A server
 * serves [[toJson]] at `/.well-known/agent-card.json` ([[A2aAgentCard.WellKnownPath]]).
 *
 * The card advertises one interface, `url` over the JSON-RPC binding at protocol version 1.0, streaming, and no push
 * notifications or extended card, because the adapter supports exactly that. Input modes are text and JSON (a data
 * part), output modes text and JSON (the data part of an input-required status).
 */
@Experimental
final case class A2aAgentCard private (
  name: String,
  description: String,
  url: String,
  version: String,
  skills: Vector[A2aSkill],
  provider: Option[A2aProvider],
  documentationUrl: Option[String],
  iconUrl: Option[String]
):
  def withName(value: String): A2aAgentCard                     = copy(name = value)
  def withDescription(value: String): A2aAgentCard              = copy(description = value)
  def withUrl(value: String): A2aAgentCard                      = copy(url = value)
  def withVersion(value: String): A2aAgentCard                  = copy(version = value)
  def withSkills(value: Vector[A2aSkill]): A2aAgentCard         = copy(skills = value)
  def withProvider(value: A2aProvider): A2aAgentCard            = copy(provider = Some(value))
  def withProvider(value: Option[A2aProvider]): A2aAgentCard    = copy(provider = value)
  def withDocumentationUrl(value: String): A2aAgentCard         = copy(documentationUrl = Some(value))
  def withDocumentationUrl(value: Option[String]): A2aAgentCard = copy(documentationUrl = value)
  def withIconUrl(value: String): A2aAgentCard                  = copy(iconUrl = Some(value))
  def withIconUrl(value: Option[String]): A2aAgentCard          = copy(iconUrl = value)

  /** The card as A2A 1.0 JSON. */
  def toJson: ujson.Obj =
    val json = ujson.Obj(
      "name"        -> name,
      "description" -> description,
      "supportedInterfaces" -> ujson.Arr(
        ujson.Obj(
          "url"             -> url,
          "protocolBinding" -> A2aAgentCard.ProtocolBinding,
          "protocolVersion" -> A2aAgentCard.ProtocolVersion
        )
      ),
      "version" -> version,
      "capabilities" -> ujson.Obj(
        "streaming"         -> true,
        "pushNotifications" -> false,
        "extendedAgentCard" -> false
      ),
      "defaultInputModes"  -> ujson.Arr(A2aAgentCard.TextMode, A2aAgentCard.JsonMode),
      "defaultOutputModes" -> ujson.Arr(A2aAgentCard.TextMode, A2aAgentCard.JsonMode),
      "skills"             -> ujson.Arr.from(skills.map(_.toJson))
    )
    provider.foreach(p => json("provider") = ujson.Obj("organization" -> p.organization, "url" -> p.url))
    documentationUrl.foreach(u => json("documentationUrl") = u)
    iconUrl.foreach(u => json("iconUrl") = u)
    json

  /**
   * The card, or every problem that keeps it from being served: a blank field, a URL that is not absolute http or
   * https, a skill id used twice.
   */
  def validated: Result[A2aAgentCard] =
    val urls = (Seq("url" -> url) ++ documentationUrl.map("documentationUrl" -> _) ++ iconUrl.map("iconUrl" -> _) ++
      provider.map(p => "provider.url" -> p.url)).filterNot((_, u) => A2aAgentCard.isHttpUrl(u))
    val problems = Vector(
      Option.when(name.trim.isEmpty)("name is blank"),
      Option.when(description.trim.isEmpty)("description is blank"),
      Option.when(version.trim.isEmpty)("version is blank")
    ).flatten ++
      urls.map((field, u) => s"$field '$u' is not an absolute http or https URL") ++
      skills.groupBy(_.id).collect { case (id, s) if s.size > 1 => s"skill id '$id' is used ${s.size} times" } ++
      skills.collect {
        case s if s.id.trim.isEmpty || s.name.trim.isEmpty => s"a skill has a blank id or name"
      }.distinct
    if problems.isEmpty then Right(this) else Left(ValidationError("a2a.agentCard", problems.mkString("; ")))

@Experimental
object A2aAgentCard:

  /** Where a server serves the card, relative to its origin. */
  val WellKnownPath: String = "/.well-known/agent-card.json"

  /** The A2A protocol version the adapter speaks. */
  val ProtocolVersion: String = "1.0"

  /** The protocol binding the adapter implements. */
  val ProtocolBinding: String = "JSONRPC"

  private[a2a] val TextMode = "text/plain"
  private[a2a] val JsonMode = "application/json"

  def apply(
    name: String,
    description: String,
    url: String,
    version: String = "1.0.0",
    skills: Vector[A2aSkill] = Vector.empty,
    provider: Option[A2aProvider] = None,
    documentationUrl: Option[String] = None,
    iconUrl: Option[String] = None
  ): A2aAgentCard = new A2aAgentCard(name, description, url, version, skills, provider, documentationUrl, iconUrl)

  /** The host is read with [[org.llm4s.http.UrlAuthority]]: `URI.getHost` is `null` for a name with an underscore. */
  private def isHttpUrl(value: String): Boolean =
    scala.util
      .Try(java.net.URI.create(value))
      .toOption
      .exists(u =>
        Option(u.getScheme).exists(s => s.equalsIgnoreCase("http") || s.equalsIgnoreCase("https")) &&
          UrlAuthority.of(u).isDefined
      )
