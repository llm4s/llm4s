package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental

/**
 * One way a client can authenticate, as an agent card declares it under a name ([[A2aAgentCard.securitySchemes]]).
 *
 * The card says what a client must present; it does not check it. The server that receives the request does, before it
 * calls [[A2aServer.handle]]. Anyone can read the card, so a description never holds a credential.
 *
 * These are A2A 1.0's five kinds of scheme.
 */
@Experimental
enum A2aSecurityScheme:

  /** An API key, sent as the header, query parameter or cookie `name`. */
  case ApiKey(location: A2aApiKeyLocation, name: String, description: Option[String] = None)

  /**
   * HTTP authentication: `scheme` is the word before the credential in the `Authorization` header, for example
   * `Bearer`. `bearerFormat` tells a reader how the token is made, for example `JWT`.
   */
  case HttpAuth(scheme: String, bearerFormat: Option[String] = None, description: Option[String] = None)

  /** OAuth 2.0 with one `flow`. `metadataUrl` is the authorization server's metadata document (RFC 8414). */
  case OAuth2(flow: A2aOAuthFlow, metadataUrl: Option[String] = None, description: Option[String] = None)

  /** OpenID Connect: `url` is the provider's discovery document. */
  case OpenIdConnect(url: String, description: Option[String] = None)

  /** Mutual TLS: the client presents a certificate. */
  case MutualTls(description: Option[String] = None)

  private[a2a] def toJson: ujson.Obj = this match
    case ApiKey(location, name, d) =>
      ujson.Obj("apiKeySecurityScheme" -> described(d)("location" -> location.wire, "name" -> name))
    case HttpAuth(scheme, bearerFormat, d) =>
      val json = described(d)("scheme" -> scheme)
      bearerFormat.foreach(f => json("bearerFormat") = f)
      ujson.Obj("httpAuthSecurityScheme" -> json)
    case OAuth2(flow, metadataUrl, d) =>
      val json = described(d)("flows" -> flow.toJson)
      metadataUrl.foreach(u => json("oauth2MetadataUrl") = u)
      ujson.Obj("oauth2SecurityScheme" -> json)
    case OpenIdConnect(url, d) => ujson.Obj("openIdConnectSecurityScheme" -> described(d)("openIdConnectUrl" -> url))
    case MutualTls(d)          => ujson.Obj("mtlsSecurityScheme" -> described(d)())

  /** The fields that must not be blank, by their name on the card. */
  private[a2a] def texts: Vector[(String, String)] = this match
    case ApiKey(_, name, _)     => Vector("name" -> name)
    case HttpAuth(scheme, _, _) => Vector("scheme" -> scheme)
    case _                      => Vector.empty

  /** The fields that must be URLs, by their name on the card. */
  private[a2a] def urls: Vector[(String, String)] = this match
    case OAuth2(flow, metadataUrl, _) => flow.urls ++ metadataUrl.map("oauth2MetadataUrl" -> _)
    case OpenIdConnect(url, _)        => Vector("openIdConnectUrl" -> url)
    case _                            => Vector.empty

  private def described(description: Option[String])(fields: (String, ujson.Value)*): ujson.Obj =
    ujson.Obj.from(description.map(d => "description" -> ujson.Str(d)) ++ fields)

/** Where a client puts an API key. */
@Experimental
enum A2aApiKeyLocation:
  case Header, Query, Cookie

  private[a2a] def wire: String = this match
    case Header => "header"
    case Query  => "query"
    case Cookie => "cookie"

/**
 * How a client gets an OAuth 2.0 token. `scopes` are the scopes a client can ask for, each with a short description.
 *
 * A2A 1.0 deprecates the implicit and password flows, so they are not here.
 */
@Experimental
enum A2aOAuthFlow:

  /**
   * The authorization code flow, for a client that acts for a user. `pkceRequired` says that the authorization server
   * refuses a client without PKCE (RFC 7636).
   */
  case AuthorizationCode(
    authorizationUrl: String,
    tokenUrl: String,
    scopes: Map[String, String] = Map.empty,
    pkceRequired: Boolean = false,
    refreshUrl: Option[String] = None
  )

  /** The client credentials flow, for a client that acts for itself. */
  case ClientCredentials(tokenUrl: String, scopes: Map[String, String] = Map.empty, refreshUrl: Option[String] = None)

  /** The device code flow (RFC 8628), for a client without a browser. */
  case DeviceCode(
    deviceAuthorizationUrl: String,
    tokenUrl: String,
    scopes: Map[String, String] = Map.empty,
    refreshUrl: Option[String] = None
  )

  def scopes: Map[String, String]

  private[a2a] def toJson: ujson.Obj =
    val json = ujson.Obj.from(urls.map((field, url) => field -> ujson.Str(url)))
    json("scopes") = ujson.Obj.from(scopes.toVector.sortBy(_._1).map((scope, d) => scope -> ujson.Str(d)))
    this match
      case code: AuthorizationCode =>
        if code.pkceRequired then json("pkceRequired") = true
        ujson.Obj("authorizationCode" -> json)
      case _: ClientCredentials => ujson.Obj("clientCredentials" -> json)
      case _: DeviceCode        => ujson.Obj("deviceCode" -> json)

  /** The flow's URLs, by their name on the card. */
  private[a2a] def urls: Vector[(String, String)] = this match
    case AuthorizationCode(authorizationUrl, tokenUrl, _, _, refreshUrl) =>
      Vector("authorizationUrl" -> authorizationUrl, "tokenUrl" -> tokenUrl) ++ refreshUrl.map("refreshUrl" -> _)
    case ClientCredentials(tokenUrl, _, refreshUrl) =>
      Vector("tokenUrl" -> tokenUrl) ++ refreshUrl.map("refreshUrl" -> _)
    case DeviceCode(deviceAuthorizationUrl, tokenUrl, _, refreshUrl) =>
      Vector("deviceAuthorizationUrl" -> deviceAuthorizationUrl, "tokenUrl" -> tokenUrl) ++
        refreshUrl.map("refreshUrl" -> _)

/**
 * What a client must present to call the agent: every scheme named here together, each with the scopes it needs. A card
 * lists these as alternatives ([[A2aAgentCard.securityRequirements]]), and a client satisfies one of them.
 *
 * {{{
 * A2aSecurityRequirement("oauth", Vector("orders:read")).and("mtls") // a token and a certificate
 * }}}
 */
@Experimental
final case class A2aSecurityRequirement private (schemes: Map[String, Vector[String]]):

  /** Also requires `scheme`; for one already named here, the scopes of both. */
  def and(scheme: String, scopes: Vector[String] = Vector.empty): A2aSecurityRequirement =
    copy(schemes = schemes.updated(scheme, (schemes.getOrElse(scheme, Vector.empty) ++ scopes).distinct))

  private[a2a] def toJson: ujson.Obj =
    val named = schemes.toVector
      .sortBy(_._1)
      .map((scheme, scopes) => scheme -> ujson.Obj("list" -> ujson.Arr.from(scopes.map(ujson.Str(_)))))
    ujson.Obj("schemes" -> ujson.Obj.from(named))

@Experimental
object A2aSecurityRequirement:

  /** Requires `scheme`, a name in [[A2aAgentCard.securitySchemes]], with `scopes`. */
  def apply(scheme: String, scopes: Vector[String] = Vector.empty): A2aSecurityRequirement =
    new A2aSecurityRequirement(Map(scheme -> scopes))
