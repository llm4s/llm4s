package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.http.UrlAuthority
import org.llm4s.types.Result

import java.net.URI
import java.util.Locale
import scala.util.Try

/**
 * A remote agent as its card describes it. The card is the other party's text: do not put `name` or `description` in
 * front of a model as if the application had written them.
 *
 * @param url       the agent's JSON-RPC endpoint, checked against [[A2aClientOptions]].
 * @param streaming whether the agent streams its answers.
 */
@Experimental
final case class A2aRemoteAgent private[a2a] (name: String, description: String, url: String, streaming: Boolean)

/** The scheme, host and port of an http or https URL: where a request to it, and any credential in it, goes. */
final private[a2a] case class Origin(scheme: String, host: String, port: Int):

  def isLoopback: Boolean =
    host == "localhost" || host == "[::1]" || {
      val octets = host.split('.')
      octets.length == 4 && octets(0) == "127" && octets.forall(_.toIntOption.exists(n => n >= 0 && n <= 255))
    }

  override def toString: String = s"$scheme://$host:$port"

private[a2a] object Origin:

  /** The origin of an absolute http or https URL that carries no user info. */
  def of(url: String): Option[Origin] =
    for
      uri       <- Try(new URI(url)).toOption
      scheme    <- Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)).filter(s => s == "http" || s == "https")
      authority <- UrlAuthority.of(uri) if authority.userInfo.isEmpty
    yield Origin(
      scheme,
      authority.host.toLowerCase(Locale.ROOT),
      if authority.port >= 0 then authority.port else if scheme == "https" then 443 else 80
    )

private[a2a] object RemoteCard:

  /** Where the card of the agent at `url` is, once `url` is one a credential may be sent to. */
  def location(url: String, options: A2aClientOptions): Result[(String, Origin)] =
    for
      _ <- Either.cond(!url.exists(c => c == '?' || c == '#'), (), invalid("the agent's URL has a query or fragment"))
      origin <- secure("the agent's URL", url, options)
    yield (url.stripSuffix("/") + A2aAgentCard.WellKnownPath, origin)

  /**
   * The agent a card describes, reached at the first interface that speaks JSON-RPC and A2A 1.0 and that the client may
   * call: on `origin`, where the card came from, or one the application allows.
   */
  def read(card: ujson.Value, origin: Origin, options: A2aClientOptions): Result[A2aRemoteAgent] =
    val json    = Json(card, "the agent card")
    val allowed = options.allowedOrigins.flatMap(Origin.of) + origin
    def endpoint(i: Json): Result[String] =
      for
        url    <- i.string("url")
        target <- secure("the agent card's endpoint", url, options)
        _ <- Either.cond(
          allowed(target),
          (),
          invalid(s"the card names an endpoint at $target, and only ${allowed.mkString(", ")} is allowed")
        )
        tenant <- i.optString("tenant")
        _ <- Either.cond(tenant.isEmpty, (), invalid("the card's endpoint is for one tenant, which is not supported"))
      yield url
    for
      name        <- json.string("name")
      description <- json.optString("description")
      interfaces  <- json.objects("supportedInterfaces")
      speaking = interfaces.filter { i =>
        i.optString("protocolBinding").exists(_.contains(A2aAgentCard.ProtocolBinding)) &&
        i.optString("protocolVersion").exists(_.exists(v => v == "1.0" || v.startsWith("1.0.")))
      }
      endpoints = speaking.map(endpoint)
      url <- endpoints
        .find(_.isRight)
        .orElse(endpoints.headOption)
        .getOrElse(Left(invalid("the card has no JSON-RPC interface for A2A 1.0")))
      capabilities <- json.obj("capabilities")
      streaming    <- capabilities.fold[Result[Boolean]](Right(false))(_.boolean("streaming"))
    yield A2aRemoteAgent(name, description.getOrElse(""), url, streaming)

  /** The origin of `url`, refused when a credential sent there could be read on the way. */
  private def secure(what: String, url: String, options: A2aClientOptions): Result[Origin] =
    Origin.of(url) match
      case None => Left(invalid(s"$what is not an absolute http or https URL, or has a user name in it"))
      case Some(origin) if origin.scheme == "http" && !origin.isLoopback && !options.allowInsecureHttp =>
        Left(invalid(s"$what must be https: plain http is allowed only for a loopback host, or with allowInsecureHttp"))
      case Some(origin) => Right(origin)

  private def invalid(problem: String): ValidationError = ValidationError("a2a.agentCard", problem)

/** A JSON object another party sent, `what` in an error. Null is a field that is not set, as in ProtoJSON. */
final private[a2a] class Json(fields: collection.Map[String, ujson.Value], what: String):

  private def read[A](name: String, form: String)(as: ujson.Value => Option[A]): Result[Option[A]] =
    fields.get(name).filterNot(_.isNull) match
      case None => Right(None)
      case Some(value) =>
        as(value).map(Some(_)).toRight(ValidationError("a2a.response", s"$what: '$name' is not $form"))

  def optString(name: String): Result[Option[String]] = read(name, "a string")(_.strOpt).map(_.filter(_.nonEmpty))

  def string(name: String): Result[String] =
    optString(name).flatMap(_.toRight(ValidationError("a2a.response", s"$what: '$name' is missing")))

  /** A flag, false when not set. */
  def boolean(name: String): Result[Boolean] = read(name, "a boolean")(_.boolOpt).map(_.contains(true))

  def int(name: String): Result[Int] =
    read(name, "a whole number")(_.numOpt.filter(_.isValidInt).map(_.toInt))
      .flatMap(_.toRight(ValidationError("a2a.response", s"$what: '$name' is missing")))

  def obj(name: String): Result[Option[Json]] =
    read(name, "an object")(_.objOpt).map(_.map(new Json(_, s"$what's $name")))

  /** A list of objects, empty when not set. */
  def objects(name: String): Result[Vector[Json]] =
    read(name, "a list of objects") { value =>
      val all = value.arrOpt.map(_.toVector.map(_.objOpt))
      all.filter(_.forall(_.isDefined)).map(_.flatten.map(new Json(_, s"$what's $name")))
    }.map(_.getOrElse(Vector.empty))

  def value(name: String): Option[ujson.Value] = fields.get(name).filterNot(_.isNull)

  def has(name: String): Boolean = fields.get(name).exists(!_.isNull)

private[a2a] object Json:
  /** `value`, read as an object without fields when it is something else: what it must have is then missing. */
  def apply(value: ujson.Value, what: String): Json = new Json(value.objOpt.getOrElse(Map.empty), what)
