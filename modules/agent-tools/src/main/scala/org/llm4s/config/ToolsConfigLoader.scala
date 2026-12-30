// scalafix:off DisableSyntax.NoPureConfigDefault
package org.llm4s.config

import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.error.ConfigurationError
import com.typesafe.config.Config
import org.llm4s.toolapi.builtin.search.SearchHttp
import pureconfig.{ ConfigReader => PureConfigReader, ConfigSource }

import scala.concurrent.duration._

/**
 * Configuration data for Brave Search tool.
 *
 * This configuration is loaded from application.conf at the edge (via [[ToolsConfigLoader]])
 * and passed to BraveSearchTool.create() when instantiating the tool.
 *
 * @param apiKey The Brave Search API key
 * @param apiUrl The base URL for the Brave Search API (default: https://api.search.brave.com/res/v1)
 * @param count The number of search results to return per request
 * @param safeSearch The safe search level (off, moderate, or strict)
 * @param timeout How long one search may take
 */
final case class BraveSearchToolConfig(
  apiKey: Secret,
  apiUrl: String,
  count: Int,
  safeSearch: String,
  timeout: FiniteDuration = 10.seconds
)

/**
 * Configuration data for DuckDuckGo Search tool.
 *
 * This configuration is loaded from application.conf at the edge (via [[ToolsConfigLoader]])
 * and passed to DuckDuckGoSearchTool.create() when instantiating the tool.
 *
 * @param apiUrl The base URL for the DuckDuckGo API (default: https://api.duckduckgo.com)
 * @param timeout How long one search may take
 * @param maxResults The most related topics one search returns, at least 1
 * @param safeSearch Whether to enable safe search
 */
final case class DuckDuckGoSearchToolConfig(
  apiUrl: String,
  timeout: FiniteDuration = 10.seconds,
  maxResults: Int = 10,
  safeSearch: Boolean = true
)

/**
 * Configuration data for Exa Search tool.
 *
 * @param apiKey The Exa API key
 * @param apiUrl Base URL (default: https://api.exa.ai)
 * @param numResults Number of results to return
 * @param searchType Search type (auto, neural, fast, deep)
 * @param maxCharacters Maximum characters for text content
 * @param timeout How long one search may take, from 1 second to 5 minutes
 */
final case class ExaSearchToolConfig(
  apiKey: Secret,
  apiUrl: String,
  numResults: Int,
  searchType: String,
  maxCharacters: Int,
  timeout: FiniteDuration = 10.seconds
)

object ExaSearchToolConfig {
  // Exa API-specific validation constants
  private val ValidSearchTypes = Set("auto", "neural", "fast", "deep")

  /**
   * Validate API key is non-empty.
   */
  def validateApiKey(key: Secret): Result[Secret] = {
    val trimmed = key.reveal.trim
    if (trimmed.nonEmpty) Right(Secret(trimmed))
    else Left(ConfigurationError("apiKey is required", List("apiKey")))
  }

  /**
   * Validate URL uses HTTPS protocol.
   */
  def validateHttps(url: String): Result[String] = {
    val trimmed = url.trim
    if (trimmed.startsWith("https://"))
      Right(trimmed)
    else
      Left(ConfigurationError(s"URL must use HTTPS protocol, got: $trimmed", List("apiUrl")))
  }

  /**
   * Validate number of search results is positive.
   */
  def validateNumResults(n: Int): Result[Int] =
    if (n > 0)
      Right(n)
    else
      Left(
        ConfigurationError(
          s"numResults must be greater than 0, got: $n",
          List("numResults")
        )
      )

  /**
   * Validate maximum characters is positive.
   */
  def validateMaxCharacters(n: Int): Result[Int] =
    if (n > 0)
      Right(n)
    else
      Left(ConfigurationError(s"maxCharacters must be greater than 0, got: $n", List("maxCharacters")))

  /**
   * Validate search type is one of Exa's allowed values.
   */
  def validateSearchType(s: String): Result[String] = {
    val normalized = s.trim.toLowerCase(java.util.Locale.ROOT)
    if (ValidSearchTypes.contains(normalized))
      Right(normalized)
    else
      Left(
        ConfigurationError(
          s"searchType must be one of ${ValidSearchTypes.mkString(", ")} (Exa API types), got: $s",
          List("searchType")
        )
      )
  }

  /**
   * Validate the timeout is from 1 second to 5 minutes, which Exa's API accepts.
   */
  def validateTimeout(timeout: FiniteDuration): Result[FiniteDuration] =
    if (timeout >= 1.second && timeout <= 5.minutes) Right(timeout)
    else
      Left(ConfigurationError(s"timeout must be between 1 second and 5 minutes, got: $timeout", List("timeout")))

  /**
   * Validate entire ExaSearchToolConfig.
   * Used by both config loading (fail-fast) and tool creation (defensive).
   */
  def validated(config: ExaSearchToolConfig): Result[ExaSearchToolConfig] =
    for {
      validatedApiKey        <- validateApiKey(config.apiKey)
      validatedApiUrl        <- validateHttps(config.apiUrl)
      validatedNumResults    <- validateNumResults(config.numResults)
      validatedSearchType    <- validateSearchType(config.searchType)
      validatedMaxCharacters <- validateMaxCharacters(config.maxCharacters)
      validatedTimeout       <- validateTimeout(config.timeout)
    } yield config.copy(
      apiKey = validatedApiKey,
      apiUrl = validatedApiUrl,
      numResults = validatedNumResults,
      searchType = validatedSearchType,
      maxCharacters = validatedMaxCharacters,
      timeout = validatedTimeout
    )
}

/**
 * Loads the search tools' configuration from `llm4s.tools.*`.
 *
 * This follows the "config at the edge" pattern used throughout llm4s: the application loads a
 * tool's config here and passes it to the tool's `create()`, so the tools themselves never read
 * configuration.
 *
 * {{{
 * import org.llm4s.config.ToolsConfigLoader
 * import org.llm4s.toolapi.builtin.search.BraveSearchTool
 *
 * for
 *   config <- ToolsConfigLoader.loadBraveSearchTool()
 *   tool   <- BraveSearchTool.create(config)
 * yield tool
 * }}}
 *
 * It replaces `Llm4sConfig.loadBraveSearchTool()`, `loadDuckDuckGoSearchTool()` and
 * `loadExaSearchTool()`, which left `llm4s-core` with the tools (#1242): the calls are the same,
 * on this object. The `llm4s.tools` block and its `BRAVE_SEARCH_*` / `EXA_*` bindings ship in
 * `llm4s-agent-tools`' `reference.conf`.
 */
object ToolsConfigLoader {

  implicit private val secretReader: PureConfigReader[Secret] =
    PureConfigReader[String].map(Secret(_))

  // A block that leaves out a key with a default still loads: those are read as `Option`s.
  implicit private val braveSectionReader: PureConfigReader[BraveSearchToolConfig] =
    PureConfigReader.forProduct5("apiKey", "apiUrl", "count", "safeSearch", "timeout") {
      (apiKey: Secret, apiUrl: String, count: Int, safeSearch: String, timeout: Option[FiniteDuration]) =>
        val config = BraveSearchToolConfig(apiKey, apiUrl, count, safeSearch)
        config.copy(timeout = timeout.getOrElse(config.timeout))
    }

  implicit private val duckDuckGoSectionReader: PureConfigReader[DuckDuckGoSearchToolConfig] =
    PureConfigReader.forProduct4("apiUrl", "timeout", "maxResults", "safeSearch") {
      (apiUrl: String, timeout: Option[FiniteDuration], maxResults: Option[Int], safeSearch: Option[Boolean]) =>
        val config = DuckDuckGoSearchToolConfig(apiUrl)
        config.copy(
          timeout = timeout.getOrElse(config.timeout),
          maxResults = maxResults.getOrElse(config.maxResults),
          safeSearch = safeSearch.getOrElse(config.safeSearch)
        )
    }

  implicit private val exaSearchSectionReader: PureConfigReader[ExaSearchToolConfig] =
    PureConfigReader.forProduct6(
      "apiKey",
      "apiUrl",
      "numResults",
      "searchType",
      "maxCharacters",
      "timeout"
    ) {
      (
        apiKey: Secret,
        apiUrl: String,
        numResults: Int,
        searchType: String,
        maxCharacters: Int,
        timeout: Option[FiniteDuration]
      ) =>
        val config = ExaSearchToolConfig(apiKey, apiUrl, numResults, searchType, maxCharacters)
        config.copy(timeout = timeout.getOrElse(config.timeout))
    }

  /**
   * Load Brave Search tool configuration from `llm4s.tools.brave`.
   * Refuses a timeout that is not positive.
   *
   * @param source The configuration source
   * @return BraveSearchToolConfig or error
   */
  def loadBraveSearchTool(source: ConfigSource): Result[BraveSearchToolConfig] =
    source
      .at("llm4s.tools.brave")
      .load[BraveSearchToolConfig]
      .left
      .map { failures =>
        val msg = failures.toList.map(_.description).mkString("; ")
        ConfigurationError(s"Failed to load llm4s tools config via PureConfig: $msg")
      }
      .flatMap(config => SearchHttp.positiveTimeout(config.timeout).map(_ => config))

  /**
   * Load DuckDuckGo Search tool configuration from `llm4s.tools.duckduckgo`.
   * Refuses a timeout or a `maxResults` that is not positive.
   *
   * @param source The configuration source
   * @return DuckDuckGoSearchToolConfig or error
   */
  def loadDuckDuckGoSearchTool(source: ConfigSource): Result[DuckDuckGoSearchToolConfig] =
    source
      .at("llm4s.tools.duckduckgo")
      .load[DuckDuckGoSearchToolConfig]
      .left
      .map { failures =>
        val msg = failures.toList.map(_.description).mkString("; ")
        ConfigurationError(s"Failed to load llm4s tools config via PureConfig: $msg")
      }
      .flatMap { config =>
        for {
          _ <- SearchHttp.positiveTimeout(config.timeout)
          _ <- positiveMaxResults(config.maxResults)
        } yield config
      }

  private def positiveMaxResults(n: Int): Result[Int] =
    if (n > 0) Right(n)
    else Left(ConfigurationError(s"maxResults must be greater than 0, got: $n", List("maxResults")))

  /**
   * Load Exa Search tool configuration from `llm4s.tools.exa`.
   * Validates config-specific fields: numResults, maxCharacters, searchType, timeout.
   *
   * @param source The configuration source
   * @return ExaSearchToolConfig or error
   */
  def loadExaSearchTool(source: ConfigSource): Result[ExaSearchToolConfig] =
    source
      .at("llm4s.tools.exa")
      .load[ExaSearchToolConfig]
      .left
      .map { failures =>
        val msg = failures.toList.map(_.description).mkString("; ")
        ConfigurationError(s"Failed to load Exa Search tool config: $msg")
      }
      .flatMap(ExaSearchToolConfig.validated)

  /** `loadBraveSearchTool(source)` from a `Config` the application already holds (#3065). */
  def loadBraveSearchTool(config: Config): Result[BraveSearchToolConfig] =
    loadBraveSearchTool(ConfigSource.fromConfig(config))

  /** `loadDuckDuckGoSearchTool(source)` from a `Config` the application already holds (#3065). */
  def loadDuckDuckGoSearchTool(config: Config): Result[DuckDuckGoSearchToolConfig] =
    loadDuckDuckGoSearchTool(ConfigSource.fromConfig(config))

  /** `loadExaSearchTool(source)` from a `Config` the application already holds (#3065). */
  def loadExaSearchTool(config: Config): Result[ExaSearchToolConfig] =
    loadExaSearchTool(ConfigSource.fromConfig(config))

  /** `loadBraveSearchTool(source)` against the current environment: system properties, `application.conf` and every `reference.conf`. */
  def loadBraveSearchTool(): Result[BraveSearchToolConfig] =
    loadBraveSearchTool(ConfigSource.default)

  /** `loadDuckDuckGoSearchTool(source)` against the current environment. */
  def loadDuckDuckGoSearchTool(): Result[DuckDuckGoSearchToolConfig] =
    loadDuckDuckGoSearchTool(ConfigSource.default)

  /** `loadExaSearchTool(source)` against the current environment. */
  def loadExaSearchTool(): Result[ExaSearchToolConfig] =
    loadExaSearchTool(ConfigSource.default)
}
