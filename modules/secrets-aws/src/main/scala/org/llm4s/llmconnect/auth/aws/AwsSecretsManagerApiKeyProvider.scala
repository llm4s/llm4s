package org.llm4s.llmconnect.auth.aws

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ AuthenticationError, ConfigurationError, NotFoundError, RateLimitError, ServiceError }
import org.llm4s.http.{ HttpResponse, Llm4sHttpClient }
import org.llm4s.llmconnect.auth.{ ApiKeyProvider, SingleFlightCache }
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.ApiKey
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.util.Redaction

import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.{ Clock, Instant }
import scala.util.Try

/**
 * An [[org.llm4s.llmconnect.auth.ApiKeyProvider ApiKeyProvider]] that reads the API key from AWS Secrets Manager
 * (#2479) with its `GetSecretValue` action, for a deployment that cannot run the Secrets Store CSI driver or External
 * Secrets Operator to write the key to a file (`apiKeyFile`).
 *
 * The key is read on the first `current()`, then reused for [[AwsSecretsManagerSettings.refreshInterval]], then read
 * again, so a key rotated in Secrets Manager is sent from the first request after the interval. By default the last
 * key is not served after its interval, even when the read that would replace it fails, since a rotated-out key may
 * already be revoked; [[AwsSecretsManagerSettings.withStaleOnError]] serves it for a bounded time instead, and
 * [[invalidate]] drops it at once, for a caller whose vendor has rejected it. Each key read is registered for
 * redaction as a rotating token: a replaced key stays registered for an hour, then is forgotten.
 *
 * Concurrent callers share one read, and its failure: a read that fails is a `Left` for the callers waiting behind it
 * and for those arriving in the next second (a retryable error: network, timeout, 429, 5xx) or five seconds (anything
 * else, such as refused credentials or a missing secret); the first call after that reads again. So an outage costs
 * the callers queued behind a read one [[AwsSecretsManagerSettings.requestTimeout]], not one each in turn. A caller
 * interrupted while it reads, or while it waits for another caller's read, gets a `CancelledError` at once with its
 * interrupt flag set; a cancellation is never shared or cached. No monitor is held across the read, so a virtual
 * thread is not pinned by it.
 *
 * {{{
 * for
 *   keys   <- AwsSecretsManagerApiKeyProvider(
 *               AwsSecretsManagerSettings("eu-west-1", AwsCredentials(accessKeyId, Secret(secretAccessKey)), "llm4s/openai")
 *                 .withField("apiKey")
 *             )
 *   config <- Llm4sConfig.provider(ProviderName("openai-main"), keys)
 *   client <- LLMConnect.getClient(config)
 * yield client
 * }}}
 *
 * Errors never hold the key or a credential: an `AuthenticationError` when AWS refuses the credentials or denies
 * access, a `NotFoundError` when there is no such secret or version stage, a `ConfigurationError` when the secret has
 * no usable string (binary only, a missing or blank field, a JSON object read without `withField`, more than one
 * line, a control character other than a tab or a character above U+00FF) or the credentials function fails (named
 * by its exception's class), a `RateLimitError` when AWS throttles the read, a `ServiceError` for any other answer,
 * and the HTTP client's own error when Secrets Manager cannot be reached. The key is trimmed and a leading byte-order
 * mark dropped before use.
 *
 * It depends on no AWS SDK: one `POST` with llm4s's own HTTP client, signed with Signature Version 4. Getting the
 * credentials - from an instance profile, IRSA or an assumed role - stays the caller's job. Close the provider to
 * close the HTTP client it created; one passed to `AwsSecretsManagerApiKeyProvider(settings, httpClient)` stays the
 * caller's to close.
 */
@Experimental
final class AwsSecretsManagerApiKeyProvider private (
  settings: AwsSecretsManagerSettings,
  http: Llm4sHttpClient,
  ownsClient: Boolean,
  clock: Clock
) extends ApiKeyProvider
    with AutoCloseable:

  import AwsSecretsManagerApiKeyProvider.*

  // One read in flight, its key cached for the interval, its failure shared briefly, a cancellation never.
  private val keys = new SingleFlightCache[ApiKey](Operation, clock)
  private val uri  = URI.create(settings.endpointUrl + "/")

  // Each key read registered as a rotating token, a replaced one kept for an hour (#3103).
  private val rotating = new ApiKeyProvider.RotatingKeys(clock)

  override def current(): Result[ApiKey] =
    keys.get(
      () =>
        // Taken before the read: it dates the signature, and the interval counts from when AWS was asked.
        val readAt = clock.instant()
        read(readAt).map(key => key -> readAt.plusNanos(settings.refreshInterval.toNanos))
      ,
      settings.staleOnError,
      error =>
        logger.warn(
          s"Reading ${settings.location} from AWS Secrets Manager failed (${error.getClass.getSimpleName}); " +
            s"serving the last key for up to ${settings.staleOnError} past its refresh interval"
        )
    )

  /**
   * Drops the cached key, and any failure being shared, so the next `current()` reads Secrets Manager again: for a
   * caller whose vendor has just rejected the key (a 401), which need not wait for the refresh interval (#3105).
   */
  def invalidate(): Unit = keys.invalidate()

  private def read(at: Instant): Result[ApiKey] =
    for
      credentials <- Try(settings.credentials()).toEither.left
        .map(e =>
          ConfigurationError(
            s"AWS credentials for ${settings.location} could not be obtained (${e.getClass.getSimpleName})"
          )
        )
        .flatten
      valid    <- validCredentials(credentials)
      response <- send(valid, at)
      key      <- answer(response, valid)
    yield key

  private def send(credentials: AwsCredentials, at: Instant): Result[HttpResponse] =
    val payload = ujson
      .write(ujson.Obj("SecretId" -> settings.secretId, "VersionStage" -> settings.versionStage))
      .getBytes(StandardCharsets.UTF_8)
    val headers = Map("Content-Type" -> ContentType, "X-Amz-Target" -> Target)
    val signed  = SigV4.sign("POST", uri, headers, payload, credentials, settings.region, Service, at)
    http.postBytes(uri.toString, headers ++ signed + ("Accept" -> ContentType), payload, settings.requestTimeout)

  private def answer(response: HttpResponse, credentials: AwsCredentials): Result[ApiKey] =
    if response.statusCode == 200 then keyOf(response.body)
    else
      val (kind, detail) = errorOf(response, credentials)
      val status         = response.statusCode
      val what           = s"reading ${settings.location} (HTTP $status${kind.fold("")(", " + _)})$detail"
      kind match
        case Some("ResourceNotFoundException") =>
          Left(NotFoundError(s"AWS Secrets Manager has no secret ${settings.location}$detail", settings.location))
        case Some(k) if Throttled.contains(k) =>
          // Answered as HTTP 400, which retry logic reads as a bad request: it is a rate limit (#3108).
          Left(RateLimitError(Provider).withHttpStatus(status).withDetail(s"AWS Secrets Manager throttled $what"))
        case Some(k) if AuthFailures.contains(k) =>
          Left(AuthenticationError(Provider, s"AWS refused the credentials $what"))
        case _ if status == 401 || status == 403 =>
          Left(AuthenticationError(Provider, s"AWS refused the credentials $what"))
        case _ =>
          Left(ServiceError(status, Provider, s"AWS Secrets Manager answered $what"))

  private def keyOf(body: String): Result[ApiKey] =
    val reply  = Try(ujson.read(body)).toOption
    val text   = reply.flatMap(r => Try(r("SecretString")).toOption).flatMap(_.strOpt)
    val binary = reply.exists(r => Try(r("SecretBinary")).isSuccess)
    text match
      case None if binary => Left(failure("holds only SecretBinary, not a SecretString"))
      case None           => Left(failure("came back with no SecretString"))
      case Some(secret)   =>
        // Without a field the whole string is sent as the key: a JSON object (the console's key/value secret) would
        // leak its sibling fields to the vendor. Only the key names are reported, never a value.
        val objectKeys =
          if settings.field.isEmpty then
            Try(ujson.read(ApiKeyProvider.keyText(secret))).toOption.flatMap(_.objOpt).map(_.value.keys.toSeq)
          else None
        settings.field
          .fold(Option(secret))(field =>
            Try(ujson.read(ApiKeyProvider.keyText(secret))(field)).toOption.flatMap(_.strOpt)
          )
          .map(ApiKeyProvider.keyText)
          .filter(_.nonEmpty)
          .toRight(failure(settings.field.fold("has a blank SecretString")(f => s"has no non-blank string field '$f'")))
          .flatMap { key =>
            objectKeys.fold[Result[String]](Right(key)) { keys =>
              Left(
                failure(
                  s"is a JSON object (keys: ${keys.mkString(", ")}), not a key: " +
                    "choose the field that holds the API key with withField"
                )
              )
            }
          }
          .flatMap { key =>
            ApiKeyProvider.keyFault(key) match
              case Some(reason) => Left(failure(reason))
              case None         => Right(rotating.key(key))
          }

  private def failure(reason: String): ConfigurationError =
    ConfigurationError(s"AWS Secrets Manager secret ${settings.location} $reason")

  /**
   * AWS's error type (without its namespace) and message, such as `AccessDeniedException` and the policy that denied
   * it. Only an error reply's body is read here, never a secret's, and the credentials are removed should AWS ever
   * echo them.
   */
  private def errorOf(response: HttpResponse, credentials: AwsCredentials): (Option[String], String) =
    val json = Try(ujson.read(response.body)).toOption
    def str(key: String): Option[String] =
      json.flatMap(j => Try(j(key)).toOption).flatMap(_.strOpt).map(_.trim).filter(_.nonEmpty)
    val kind = str("__type")
      .orElse(response.header("x-amzn-ErrorType").map(_.takeWhile(_ != ':')))
      .map(_.split('#').last)
    val secrets = credentials.secretAccessKey.reveal +: credentials.sessionToken.map(_.reveal).toSeq
    val message = str("message").orElse(str("Message")).map { m =>
      secrets.filter(_.nonEmpty).foldLeft(m)((text, secret) => text.replace(secret, "***"))
    }
    (kind, message.fold("")(": " + _))

  /** Closes the HTTP client this provider created; one the caller passed in is left open. */
  override def close(): Unit = if ownsClient then http.close()

  override def toString: String =
    s"AwsSecretsManagerApiKeyProvider(${Redaction.url(settings.endpointUrl)}, ${settings.location})"

@Experimental
object AwsSecretsManagerApiKeyProvider:

  private val Provider    = ProviderId("aws-secrets-manager")
  private val Service     = "secretsmanager"
  private val Target      = "secretsmanager.GetSecretValue"
  private val ContentType = "application/x-amz-json-1.1"

  /** The error types AWS answers when it throttles the caller: retryable, after a pause. */
  private val Throttled = Set("ThrottlingException", "TooManyRequestsException", "RequestLimitExceeded", "Throttling")

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[AwsSecretsManagerApiKeyProvider])

  /** The error types AWS answers when it does not accept the credentials or the signature, or denies the read. */
  private val AuthFailures = Set(
    "AccessDeniedException",
    "UnrecognizedClientException",
    "InvalidSignatureException",
    "IncompleteSignature",
    "MissingAuthenticationToken",
    "ExpiredTokenException",
    "InvalidClientTokenId",
    "SignatureDoesNotMatch"
  )

  /** The operation a `CancelledError` names when a caller is interrupted reading the key or waiting for a read. */
  private val Operation = "aws-secrets-manager.read-api-key"

  /**
   * A provider reading the key `settings` locates, over an HTTP client of its own that
   * [[AwsSecretsManagerApiKeyProvider.close]] closes. A `ConfigurationError` when a setting is blank or invalid;
   * Secrets Manager is not contacted, nor are the credentials asked for, until the first `current()`.
   */
  def apply(settings: AwsSecretsManagerSettings): Result[AwsSecretsManagerApiKeyProvider] =
    AwsSecretsManagerSettings
      .validated(settings)
      .map(valid =>
        new AwsSecretsManagerApiKeyProvider(valid, Llm4sHttpClient.create(), ownsClient = true, Clock.systemUTC())
      )

  /**
   * A provider reading the key `settings` locates over `httpClient` - one configured with a proxy or custom TLS, say -
   * which stays the caller's to close.
   */
  def apply(settings: AwsSecretsManagerSettings, httpClient: Llm4sHttpClient): Result[AwsSecretsManagerApiKeyProvider] =
    apply(settings, httpClient, Clock.systemUTC())

  private[aws] def apply(
    settings: AwsSecretsManagerSettings,
    httpClient: Llm4sHttpClient,
    clock: Clock
  ): Result[AwsSecretsManagerApiKeyProvider] =
    AwsSecretsManagerSettings
      .validated(settings)
      .map(valid => new AwsSecretsManagerApiKeyProvider(valid, httpClient, ownsClient = false, clock))

  /**
   * Refuses credentials with a blank part, a line break, a control character other than a tab or a character above
   * U+00FF, naming the part but never its value, and drops a leading byte-order mark from each part (#3115). A part
   * that changes is rewrapped as a [[Secret.token]], so a rotated credential is not kept registered for good.
   */
  private def validCredentials(credentials: AwsCredentials): Result[AwsCredentials] =
    def invalid(what: String) = Left(ConfigurationError(s"AWS credentials: $what"))
    def part(name: String, s: Secret): Result[Secret] =
      val text = ApiKeyProvider.keyText(Option(s).map(_.reveal).getOrElse(""))
      if text.isEmpty then invalid(s"$name is blank")
      else
        ApiKeyProvider.keyFault(text) match
          case Some(reason)             => invalid(s"$name $reason")
          case None if text == s.reveal => Right(s)
          case None                     => Right(Secret.token(text))
    Option(credentials) match
      case None => invalid("none were given")
      case Some(c) =>
        val id = ApiKeyProvider.keyText(Option(c.accessKeyId).getOrElse(""))
        if id.isEmpty then invalid("accessKeyId is blank")
        else if id.exists(_.isWhitespace) then invalid("accessKeyId holds whitespace")
        else
          for
            _      <- ApiKeyProvider.keyFault(id).fold[Result[Unit]](Right(()))(r => invalid(s"accessKeyId $r"))
            secret <- part("secretAccessKey", c.secretAccessKey)
            token <- c.sessionToken.fold[Result[Option[Secret]]](Right(None))(t => part("sessionToken", t).map(Some(_)))
          yield AwsCredentials(id, secret).withSessionToken(token)
