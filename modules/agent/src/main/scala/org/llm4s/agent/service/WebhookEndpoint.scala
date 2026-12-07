package org.llm4s.agent.service

import com.typesafe.config.{ Config, ConfigObject, ConfigValueType }
import org.llm4s.agent.graph.TenantId
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ ConfigurationError, LLMError, ValidationError }
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.asKey
import org.llm4s.types.Result

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Paths }
import java.util.{ Base64, Locale }
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * Where a webhook is sent and what signs it (#2447, run-completion webhooks design, Decision 5): an absolute `https`
 * URL the operator chose, and one or more signing secrets. Each secret is a Standard Webhooks secret - the base64 of 24
 * to 64 random bytes, optionally prefixed `whsec_` - and every delivery carries one signature per secret, so a secret
 * is rotated by adding the new one, updating the receiver, then removing the old one.
 *
 * `allowPrivateAddresses` lets the URL use `http` and skips the dispatcher's address check before each attempt: for a
 * receiver inside the operator's own network. A URL carrying user-info is refused, since it would put a credential in
 * the URL. Neither the secrets nor the URL's path and query are printed: a webhook URL can itself be a capability.
 */
@Experimental
final case class WebhookEndpoint private (url: URI, secrets: Vector[Secret], allowPrivateAddresses: Boolean):

  /** This endpoint with `secret` added after its others: the first step of a rotation. */
  def withSecret(secret: Secret): Result[WebhookEndpoint] = withSecrets(secrets :+ secret)

  /** This endpoint with `secrets` in place of its own; at least one, each 24 to 64 bytes. */
  def withSecrets(secrets: Vector[Secret]): Result[WebhookEndpoint] =
    WebhookEndpoint.of(url.toString, secrets, allowPrivateAddresses)

  /** This endpoint with `allowPrivateAddresses` set to `allow`; an `http` URL needs it. */
  def withAllowPrivateAddresses(allow: Boolean): Result[WebhookEndpoint] =
    WebhookEndpoint.of(url.toString, secrets, allow)

  override def toString: String =
    val port = if url.getPort >= 0 then s":${url.getPort}" else ""
    s"WebhookEndpoint(${url.getScheme}://${url.getHost}$port/..., ${secrets.size} secret(s), " +
      s"allowPrivateAddresses = $allowPrivateAddresses)"

@Experimental
object WebhookEndpoint:

  /** An endpoint at `url` signed with `secret`; see the class doc for what is refused. */
  def of(url: String, secret: Secret, allowPrivateAddresses: Boolean = false): Result[WebhookEndpoint] =
    of(url, Vector(secret), allowPrivateAddresses)

  /** An endpoint at `url` signed with each of `secrets`, in order; at least one. */
  def of(url: String, secrets: Vector[Secret], allowPrivateAddresses: Boolean): Result[WebhookEndpoint] =
    for
      uri <- checkedUrl(url, allowPrivateAddresses)
      _   <- Either.cond(secrets.nonEmpty, (), ValidationError("secrets", "an endpoint needs at least one secret"))
      _ <- secrets.zipWithIndex
        .collectFirst(Function.unlift { (s, i) =>
          WebhookSigning.key(s).left.toOption.map(e => ValidationError("secrets", s"secret ${i + 1}: ${e.message}"))
        })
        .toLeft(())
    yield new WebhookEndpoint(uri, secrets, allowPrivateAddresses)

  /** `url` parsed, when it is absolute `https` (or `http` with private addresses allowed), with a host and no user-info. */
  private def checkedUrl(url: String, allowPrivateAddresses: Boolean): Result[URI] =
    // the URL is never echoed: it can be a capability
    def refused(reason: String) = Left(ValidationError("url", reason))
    Try(new URI(url)).toOption.filter(_.isAbsolute) match
      case None => refused("the endpoint URL is not an absolute URL")
      case Some(uri) =>
        val scheme = uri.getScheme.toLowerCase(Locale.ROOT)
        if scheme != "https" && !(scheme == "http" && allowPrivateAddresses) then
          refused("the endpoint URL must be https (http only for an endpoint that allows private addresses)")
        else if uri.getRawUserInfo != null then refused("the endpoint URL must not carry user-info")
        else if uri.getHost == null || uri.getHost.isEmpty then refused("the endpoint URL has no host")
        else Right(uri)

/**
 * Resolves the endpoint a submission names (#2447, run-completion webhooks design, Decisions 1 and 6): asked with the
 * submission's tenant, so a tenant names only its own endpoints, and by the dispatcher before every attempt, so a
 * changed URL or secret applies to the next attempt. `None` is a name it does not know; the dispatcher retries such a
 * delivery, as the configuration may be rolling out. An application whose tenants register their own endpoints
 * implements it over its own table.
 *
 * '''DNS rebinding.''' A resolver over URLs that tenants registered is not protected against DNS rebinding by the
 * dispatcher's address check (the client resolves the name again to connect), so such an application must restrict
 * the hosts it accepts itself, for example to an allowlist, until [[https://github.com/llm4s/llm4s/issues/3712 #3712]]
 * closes the gap. The endpoints of [[WebhookEndpoints.from]] are the operator's, so the gap is accepted for them.
 */
@Experimental
trait WebhookEndpoints:
  def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]]

@Experimental
object WebhookEndpoints:

  /** The configuration path [[from]] reads. */
  val Path: String = "llm4s.agent.webhooks.endpoints"

  /** `endpoints`, the same for every tenant. */
  def of(endpoints: Map[WebhookName, WebhookEndpoint]): WebhookEndpoints = new Fixed(endpoints)

  /**
   * The endpoints under `llm4s.agent.webhooks.endpoints` in `config`, the same for every tenant; none when the block is
   * absent. Each is a block named by its [[WebhookName]] (quote a name holding `.` or `:`):
   *
   * {{{
   * llm4s.agent.webhooks.endpoints {
   *   orders {
   *     url = "https://hooks.example.com/llm4s"
   *     secrets = [ ${?ORDERS_WEBHOOK_SECRET} ]       # whsec_..., one per line while rotating
   *     secretFiles = [ "/run/secrets/orders-webhook" ] # each read once, now
   *     allowPrivateAddresses = false
   *   }
   * }
   * }}}
   *
   * An endpoint needs a `url` and at least one secret, inline or from a file. An unknown key, an invalid name, URL or
   * secret, or a file that cannot be read is a `ConfigurationError` naming the key; never the secret.
   */
  def from(config: Config): Result[WebhookEndpoints] =
    if !config.hasPath(Path) then Right(of(Map.empty))
    else
      Try(config.getObject(Path)).toEither.left
        .map[LLMError](_ => ConfigurationError(s"$Path must be a block of endpoints", List(Path)))
        .flatMap { block =>
          block.keySet.asScala.toVector.sorted
            .foldLeft[Result[Map[WebhookName, WebhookEndpoint]]](Right(Map.empty)) { (read, key) =>
              read.flatMap(m => endpointAt(block, key).map(m + _))
            }
            .map(of)
        }

  private val Keys = Set("url", "secrets", "secretFiles", "allowPrivateAddresses")

  private def endpointAt(block: ConfigObject, key: String): Result[(WebhookName, WebhookEndpoint)] =
    val path                              = s"$Path.$key"
    def invalid(reason: String): LLMError = ConfigurationError(s"$path: $reason", List(path))
    def read[A](field: String)(get: => A): Result[A] =
      Try(get).toEither.left.map(e => ConfigurationError(s"$path.$field: ${e.getMessage}", List(s"$path.$field")))
    for
      name <- WebhookName.of(key).left.map(e => invalid(s"'$key' is not a webhook name: ${e.message}"))
      c <- block.get(key) match
        case o: ConfigObject if o.valueType == ConfigValueType.OBJECT => Right(o.toConfig)
        case _ => Left(invalid("must be a block with a url and secrets"))
      unknown = c.root.keySet.asScala.toVector.sorted.filterNot(Keys.contains)
      _ <- Either.cond(
        unknown.isEmpty,
        (),
        invalid(s"unknown key(s) ${unknown.mkString(", ")}; an endpoint takes ${Keys.toVector.sorted.mkString(", ")}")
      )
      url <-
        if c.hasPath("url") then read("url")(c.getString("url"))
        else Left(ConfigurationError(s"$path.url is missing", List(s"$path.url")))
      inline <-
        if c.hasPath("secrets") then read("secrets")(c.getStringList("secrets").asScala.toVector)
        else Right(Vector.empty)
      files <-
        if c.hasPath("secretFiles") then read("secretFiles")(c.getStringList("secretFiles").asScala.toVector)
        else Right(Vector.empty)
      fromFiles <- files.zipWithIndex.foldLeft[Result[Vector[Secret]]](Right(Vector.empty)) { case (read, (file, i)) =>
        read.flatMap(got => secretFile(file, i).left.map(reason => invalid(s"secretFiles: $reason")).map(got :+ _))
      }
      allow <-
        if c.hasPath("allowPrivateAddresses") then read("allowPrivateAddresses")(c.getBoolean("allowPrivateAddresses"))
        else Right(false)
      endpoint <- WebhookEndpoint
        .of(url, inline.map(Secret(_)) ++ fromFiles, allow)
        .left
        .map(e => invalid(e.message))
    yield name -> endpoint

  /**
   * The secret in `file`, the `index`th entry of `secretFiles`. An entry with the shape of a secret - `whsec_`, or
   * base64 of 24 to 64 bytes naming no file - is refused without echoing it: a `${?VAR}` meant for `secrets` would
   * otherwise reach the error as a path. A real path can have that shape too, so the message names both readings.
   */
  private def secretFile(file: String, index: Int): Either[String, Secret] =
    val path      = Try(Paths.get(file)).toOption
    val missing   = path.forall(p => !Try(Files.exists(p)).getOrElse(false))
    val secretish = WebhookSigning.key(Secret.unregistered(file)).isRight
    if file.startsWith(WebhookSigning.Prefix) || (secretish && missing) then
      Left(s"entry ${index + 1} names no file and has the shape of a secret; if it is one, put it under secrets")
    else
      path match
        case None    => Left(s"entry ${index + 1} is not a path")
        case Some(p) => ApiKeyProvider.file(p).current().left.map(_.message).map(key => Secret(key.asKey))

  final private class Fixed(endpoints: Map[WebhookName, WebhookEndpoint]) extends WebhookEndpoints:
    def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]] =
      Right(endpoints.get(name))
    override def toString: String = s"WebhookEndpoints(${endpoints.keys.map(_.value).toVector.sorted.mkString(", ")})"

/**
 * Standard Webhooks' symmetric signature (#2447, Decision 5): HMAC-SHA-256 over `<id>.<timestamp>.<body>`, base64,
 * as `v1,<signature>`, one per secret, space separated, in the `webhook-signature` header. A secret is the base64 of 24
 * to 64 bytes, optionally prefixed `whsec_`. Errors never hold the secret.
 */
private[llm4s] object WebhookSigning:

  val Prefix: String   = "whsec_"
  val MinKeyBytes: Int = 24
  val MaxKeyBytes: Int = 64

  /** The key bytes of `secret`, when it is 24 to 64 bytes of base64. */
  def key(secret: Secret): Result[Array[Byte]] =
    Try(Base64.getDecoder.decode(secret.reveal.stripPrefix(Prefix))).toOption match
      case None =>
        Left(ValidationError("secret", s"is not base64; a webhook secret is $Prefix then the base64 of its bytes"))
      case Some(bytes) if bytes.length < MinKeyBytes || bytes.length > MaxKeyBytes =>
        Left(
          ValidationError("secret", s"holds ${bytes.length} bytes; a webhook secret is $MinKeyBytes to $MaxKeyBytes")
        )
      case Some(bytes) => Right(bytes)

  /** `v1,<signature>` of `body` sent as message `id` at `timestamp` (seconds since the epoch), under `secret`. */
  def sign(id: String, timestamp: Long, body: String, secret: Secret): Result[String] =
    key(secret).map { k =>
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(new SecretKeySpec(k, "HmacSHA256"))
      val signature = mac.doFinal(s"$id.$timestamp.$body".getBytes(StandardCharsets.UTF_8))
      s"v1,${Base64.getEncoder.encodeToString(signature)}"
    }

  /** The `webhook-signature` header: one signature per secret, in order, space separated. */
  def header(id: String, timestamp: Long, body: String, secrets: Vector[Secret]): Result[String] =
    secrets
      .foldLeft[Result[Vector[String]]](Right(Vector.empty))((got, s) =>
        got.flatMap(v => sign(id, timestamp, body, s).map(v :+ _))
      )
      .map(_.mkString(" "))
