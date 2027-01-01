package org.llm4s.vectorstore.chroma

import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.util.DurationRounding

import java.net.URI
import java.util.Locale
import scala.concurrent.duration.*
import scala.util.Try

/**
 * What [[ChromaVectorStore]] needs to reach one collection of a Chroma server (REST API v2).
 *
 * Load it from configuration with [[org.llm4s.config.ChromaVectorStoreConfigLoader]], which reads
 * `llm4s.vectorstore.chroma`, or build one in code:
 *
 * {{{
 * val config = ChromaConfig("https://api.trychroma.com")
 *   .withTenant("acme")
 *   .withDatabase("prod")
 *   .withCollection("docs")
 *   .withAuthToken(Secret("token"))
 * }}}
 *
 * The store checks it with [[ChromaConfig#validate]] when it is built. `toString` never prints the auth token.
 *
 * @param baseUrl        the Chroma server's root URL, optionally with a path prefix, without query or fragment. Must be
 *                       `https` when `authToken` is set, unless the host is loopback (`localhost`, `127.0.0.0/8`,
 *                       `[::1]`).
 * @param tenant         the Chroma tenant name; defaults to `default_tenant`
 * @param database       the Chroma database name; defaults to `default_database`
 * @param collection     the collection name (Chroma rules: 3-512 chars, lowercase alphanumeric start/end, only
 *                       lowercase letters, digits, `.`, `_`, `-`, no `..`, and not an IPv4 address)
 * @param authToken      optional authentication token sent in the `x-chroma-token` header
 * @param distanceMetric the distance space used when creating a collection (`cosine` by default)
 * @param dimensions     optional expected embedding dimension; when unset, taken from the collection or first record
 * @param timeout        how long each HTTP request may take
 */
final case class ChromaConfig private (
  baseUrl: String,
  tenant: String,
  database: String,
  collection: String,
  authToken: Option[Secret],
  distanceMetric: ChromaDistanceMetric,
  dimensions: Option[Int],
  timeout: FiniteDuration
) {

  def withBaseUrl(baseUrl: String): ChromaConfig                     = copy(baseUrl = baseUrl)
  def withTenant(tenant: String): ChromaConfig                       = copy(tenant = tenant)
  def withDatabase(database: String): ChromaConfig                   = copy(database = database)
  def withCollection(collection: String): ChromaConfig               = copy(collection = collection)
  def withAuthToken(authToken: Secret): ChromaConfig                 = copy(authToken = Some(authToken))
  def withAuthToken(authToken: Option[Secret]): ChromaConfig         = copy(authToken = authToken)
  def withDistanceMetric(metric: ChromaDistanceMetric): ChromaConfig = copy(distanceMetric = metric)
  def withDimensions(dimensions: Int): ChromaConfig                  = copy(dimensions = Some(dimensions))
  def withDimensions(dimensions: Option[Int]): ChromaConfig          = copy(dimensions = dimensions)
  def withTimeout(timeout: FiniteDuration): ChromaConfig             = copy(timeout = timeout)

  /** Checks the config; the first problem is reported, naming the setting. */
  def validate: Result[ChromaConfig] = {
    def bad(why: String): Result[ChromaConfig] = Left(ConfigurationError(s"The Chroma $why"))
    def unsafe(s: String): Boolean             = s.exists(c => c.isWhitespace || c.isControl)
    for {
      _ <- ChromaConfig.checkBaseUrl(baseUrl, authToken.isDefined)
      _ <- if (tenant.isEmpty || unsafe(tenant)) bad("tenant is blank or contains whitespace") else Right(())
      _ <- if (database.isEmpty || unsafe(database)) bad("database is blank or contains whitespace") else Right(())
      _ <- ChromaConfig.checkCollection(collection)
      _ <- authToken match {
        case Some(token) if token.reveal.trim.isEmpty || unsafe(token.reveal) =>
          bad("authToken is blank or contains whitespace")
        case _ => Right(())
      }
      _ <- dimensions match {
        case Some(d) if d < 1 || d > ChromaConfig.MaxDimensions =>
          bad(s"dimensions must be between 1 and ${ChromaConfig.MaxDimensions}, got $d")
        case _ => Right(())
      }
      _ <-
        if (timeout <= Duration.Zero) bad(s"timeout must be positive, got $timeout")
        else if (DurationRounding.ceilMillis(timeout) > Int.MaxValue)
          bad(s"timeout must be at most ${Int.MaxValue} milliseconds, got $timeout")
        else Right(())
    } yield this
  }

  /** The base URL without a trailing slash. */
  private[chroma] def root: String = baseUrl.stripSuffix("/")

  override def toString: String =
    s"ChromaConfig($baseUrl, tenant=$tenant, database=$database, collection=$collection, " +
      s"authToken=${if (authToken.isDefined) "***" else "none"}, distanceMetric=${distanceMetric.wireName}, " +
      s"dimensions=${dimensions.fold("auto")(_.toString)}, timeout=$timeout)"
}

object ChromaConfig {

  val DefaultBaseUrl: String         = "http://localhost:8000"
  val DefaultTenant: String          = "default_tenant"
  val DefaultDatabase: String        = "default_database"
  val DefaultCollection: String      = "llm4s-vectors"
  val DefaultTimeout: FiniteDuration = 30.seconds
  val MaxDimensions: Int             = 32768

  private val CollectionPattern = "^[a-z0-9][a-z0-9._-]{1,510}[a-z0-9]$".r

  private def isLoopback(host: String): Boolean =
    host.equalsIgnoreCase("localhost") || host == "[::1]" || isIPv4(host) && host.startsWith("127.")

  private def isIPv4(s: String): Boolean = {
    val octets = s.split('.')
    octets.length == 4 && octets.forall(o => o.nonEmpty && o.forall(_.isDigit) && o.length <= 3 && o.toInt <= 255)
  }

  private def checkBaseUrl(url: String, hasCredentials: Boolean): Result[Unit] = {
    def bad(why: String): Result[Unit] = Left(ConfigurationError(s"The Chroma baseUrl $why"))
    if (url.exists(c => c.isWhitespace || c.isControl)) bad("must not contain whitespace or control characters")
    else
      Try(new URI(url)).toOption match {
        case None => bad("is not a valid URL")
        case Some(uri) =>
          val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT))
          val host   = Option(uri.getHost)
          if (host.isEmpty || scheme.isEmpty) bad("must be an absolute URL with a host")
          else if (!scheme.exists(s => s == "http" || s == "https")) bad("must be http or https")
          else if (uri.getRawUserInfo != null) bad("must not carry credentials; configure them as authToken instead")
          else if (uri.getRawQuery != null || uri.getRawFragment != null) bad("must not have a query or a fragment")
          else if (scheme.contains("https") || !hasCredentials || host.exists(isLoopback)) Right(())
          else bad("must be https when authToken is configured, unless the host is loopback")
      }
  }

  private def checkCollection(name: String): Result[Unit] = {
    def bad(why: String): Result[Unit] = Left(ConfigurationError(s"The Chroma collection name '$name' $why"))
    if (!CollectionPattern.matches(name))
      bad("must be 3-512 chars, start and end with a lowercase letter or digit, and use only [a-z0-9._-]")
    else if (name.contains("..")) bad("must not contain consecutive dots")
    else if (isIPv4(name)) bad("must not be an IPv4 address")
    else Right(())
  }

  /** Creates a config for the Chroma server at `baseUrl`. */
  def apply(
    baseUrl: String = DefaultBaseUrl,
    tenant: String = DefaultTenant,
    database: String = DefaultDatabase,
    collection: String = DefaultCollection,
    authToken: Option[Secret] = None,
    distanceMetric: ChromaDistanceMetric = ChromaDistanceMetric.Cosine,
    dimensions: Option[Int] = None,
    timeout: FiniteDuration = DefaultTimeout
  ): ChromaConfig =
    new ChromaConfig(baseUrl, tenant, database, collection, authToken, distanceMetric, dimensions, timeout)
}
