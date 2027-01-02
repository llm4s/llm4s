// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
package org.llm4s.toolapi.builtin.search

import org.llm4s.security.Secret
import org.llm4s.toolapi._
import org.llm4s.util.DurationRounding
import upickle.default._
import org.llm4s.config.ExaSearchToolConfig
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.types.Result
import org.llm4s.http.{ HttpResponse, Llm4sHttpClient }
import org.llm4s.util.Redaction
import scala.util.control.NonFatal
import scala.concurrent.duration.*

/**
 * Search algorithm type used by the Exa Search API.
 *
 * Controls the ranking and crawling strategy applied to a query.
 */
sealed trait SearchType {

  /** The raw string value sent to the Exa API. */
  def value: String
}

object SearchType {

  /** Exa selects the best strategy automatically (recommended for most queries). */
  case object Auto extends SearchType { val value = "auto" }

  /** Neural semantic search — best for natural-language, meaning-based queries. */
  case object Neural extends SearchType { val value = "neural" }

  /** Keyword-style fast search — best for exact-match or identifier lookups. */
  case object Fast extends SearchType { val value = "fast" }

  /** Deep crawl search — most thorough but slowest; use when quality matters most. */
  case object Deep extends SearchType { val value = "deep" }

  /**
   * Parse a raw string from configuration or user input into a [[SearchType]].
   *
   * @param value Case-insensitive string (e.g. `"auto"`, `"neural"`)
   * @return `Some(SearchType)` if recognised, `None` otherwise
   */
  def fromString(value: String): Option[SearchType] = value.trim.toLowerCase(java.util.Locale.ROOT) match {
    case "auto"   => Some(Auto)
    case "neural" => Some(Neural)
    case "fast"   => Some(Fast)
    case "deep"   => Some(Deep)
    case _        => None
  }
}

/**
 * Content category filter for the Exa Search API.
 *
 * Restricts search results to pages belonging to a specific vertical.
 * Use with [[ExaSearchConfig.category]] to narrow the result set.
 */
sealed trait Category {

  /** The raw string value sent to the Exa API. */
  def value: String
}

object Category {
  case object Company         extends Category { val value = "company"          }
  case object ResearchPaper   extends Category { val value = "research paper"   }
  case object News            extends Category { val value = "news"             }
  case object Pdf             extends Category { val value = "pdf"              }
  case object Github          extends Category { val value = "github"           }
  case object Tweet           extends Category { val value = "tweet"            }
  case object PersonalSite    extends Category { val value = "personal site"    }
  case object LinkedinProfile extends Category { val value = "linkedin profile" }
  case object FinancialReport extends Category { val value = "financial report" }

  /**
   * Parse a raw string from configuration or user input into a [[Category]].
   *
   * @param value Case-insensitive string matching one of the category values
   * @return `Some(Category)` if recognised, `None` otherwise
   */
  def fromString(value: String): Option[Category] = value.trim.toLowerCase(java.util.Locale.ROOT) match {
    case "company"          => Some(Company)
    case "research paper"   => Some(ResearchPaper)
    case "news"             => Some(News)
    case "pdf"              => Some(Pdf)
    case "github"           => Some(Github)
    case "tweet"            => Some(Tweet)
    case "personal site"    => Some(PersonalSite)
    case "linkedin profile" => Some(LinkedinProfile)
    case "financial report" => Some(FinancialReport)
    case _                  => None
  }
}

/**
 * Runtime configuration for Exa Search requests.
 * Allows overriding defaults and providing advanced parameters via extraParams.
 *
 * @param timeout Request timeout, between 1 second and 5 minutes
 * @param numResults Number of results (mandatory, default 10)
 * @param searchType Search type (mandatory, default Auto)
 * @param maxCharacters Max text characters (mandatory, default 500)
 * @param maxAgeHours Max content age in hours (default 1)
 * @param category Data category (optional, default None)
 * @param additionalQueries Additional queries for deep search (optional, default None)
 * @param userLocation User location for local search (optional, default None)
 * @param livecrawlTimeout Timeout for livecrawl (optional, default None); sent to Exa in milliseconds
 * @param extraParams Advanced parameters merged into the request body
 */
case class ExaSearchConfig(
  timeout: FiniteDuration = 10.seconds,
  numResults: Int = 10,
  searchType: SearchType = SearchType.Auto,
  maxCharacters: Int = 500,
  maxAgeHours: Int = 1,
  category: Option[Category] = None,
  additionalQueries: Option[List[String]] = None,
  userLocation: Option[String] = None,
  livecrawlTimeout: Option[FiniteDuration] = None,
  extraParams: Map[String, ujson.Value] = Map.empty
)

/**
 * A single result returned by the Exa Search API.
 *
 * @param title            Page title
 * @param url              Page URL
 * @param id               Exa's internal document identifier
 * @param publishedDate    ISO-8601 date string of the page's publication date
 * @param author           Author name, if available
 * @param text             Extracted page text (truncated to `maxCharacters`)
 * @param highlights       Relevant text snippets highlighted by Exa
 * @param highlightScores  Relevance scores for each highlight
 * @param summary          AI-generated summary of the page, if requested
 * @param favicon          URL of the site's favicon
 * @param image            URL of the page's representative image
 * @param subPages         Nested sub-page results for deep crawl searches
 */
case class ExaResult(
  title: String,
  url: String,
  id: Option[String] = None,
  publishedDate: Option[String] = None,
  author: Option[String] = None,
  text: Option[String] = None,
  highlights: Option[List[String]] = None,
  highlightScores: Option[List[Double]] = None,
  summary: Option[String] = None,
  favicon: Option[String] = None,
  image: Option[String] = None,
  subPages: Option[List[ExaResult]] = None
)

object ExaResult {
  implicit val exaResultRW: ReadWriter[ExaResult] = macroRW[ExaResult]
}

/**
 * Container for search results returned by the Exa Search API.
 *
 * @param query      The original search query
 * @param results    Ordered list of matching results
 * @param requestId  Exa's unique identifier for this request (useful for debugging)
 * @param searchType The search type that was actually applied by Exa
 */
case class ExaSearchResult(
  query: String,
  results: List[ExaResult],
  requestId: Option[String] = None,
  searchType: Option[String] = None
)

object ExaSearchResult {
  implicit val exaSearchResultRW: ReadWriter[ExaSearchResult] = macroRW[ExaSearchResult]
}

object ExaSearchTool {

  // ===== Validation Helpers =====
  // These validators delegate to ExaSearchToolConfig from the config layer.
  // This maintains consistency between config loading and tool creation validation,
  // while respecting proper layering (tool layer can depend on config layer).
  //
  // ConfigurationError is converted to ValidationError for consistency with tool error types.

  private[llm4s] def validateApiKey(key: Secret): Result[Secret] =
    ExaSearchToolConfig
      .validateApiKey(key)
      .left
      .map {
        case ConfigurationError(msg, keys) =>
          ValidationError(keys.headOption.getOrElse("apiKey"), msg)
        case other => ValidationError("apiKey", other.message)
      }

  private[llm4s] def validateHttps(url: String): Result[String] =
    ExaSearchToolConfig
      .validateHttps(url)
      .left
      .map {
        case ConfigurationError(msg, keys) =>
          ValidationError(keys.headOption.getOrElse("apiUrl"), msg)
        case other => ValidationError("apiUrl", other.message)
      }

  private[llm4s] def validateNumResults(n: Int): Result[Int] =
    ExaSearchToolConfig
      .validateNumResults(n)
      .left
      .map {
        case ConfigurationError(msg, keys) =>
          ValidationError(keys.headOption.getOrElse("numResults"), msg)
        case other => ValidationError("numResults", other.message)
      }

  private[llm4s] def validateMaxCharacters(n: Int): Result[Int] =
    ExaSearchToolConfig
      .validateMaxCharacters(n)
      .left
      .map {
        case ConfigurationError(msg, keys) =>
          ValidationError(keys.headOption.getOrElse("maxCharacters"), msg)
        case other => ValidationError("maxCharacters", other.message)
      }

  private[llm4s] def validateSearchType(s: String): Result[String] =
    ExaSearchToolConfig
      .validateSearchType(s)
      .left
      .map {
        case ConfigurationError(msg, keys) =>
          ValidationError(keys.headOption.getOrElse("searchType"), msg)
        case other => ValidationError("searchType", other.message)
      }

  private[llm4s] def validateQuery(q: String): Result[String] = {
    val trimmed = q.trim
    if (trimmed.nonEmpty) Right(trimmed)
    else Left(ValidationError.required("query"))
  }

  private[llm4s] def validateTimeout(timeout: FiniteDuration): Result[FiniteDuration] =
    ExaSearchToolConfig
      .validateTimeout(timeout)
      .left
      .map {
        case ConfigurationError(msg, keys) =>
          ValidationError(keys.headOption.getOrElse("timeout"), msg)
        case other => ValidationError("timeout", other.message)
      }

  private[llm4s] def validateUserLocation(location: Option[String]): Result[Option[String]] =
    location match {
      case Some(loc) =>
        val trimmed = loc.trim
        if (trimmed.nonEmpty) Right(Some(trimmed))
        else Left(ValidationError.invalid("userLocation", "must not be empty"))
      case None => Right(None)
    }

  private[llm4s] def validateAdditionalQueries(queries: Option[List[String]]): Result[Option[List[String]]] =
    queries match {
      case Some(qs) =>
        val trimmed = qs.map(_.trim).filter(_.nonEmpty)
        if (trimmed.isEmpty) {
          Left(ValidationError.invalid("additionalQueries", "must contain at least one non-empty query"))
        } else if (trimmed.size != qs.size) {
          Left(ValidationError.invalid("additionalQueries", "contains empty queries"))
        } else {
          Right(Some(trimmed))
        }
      case None => Right(None)
    }

  /**
   * Validate entire ExaSearchToolConfig.
   * Used by create() to ensure all fields are valid.
   */
  private def validateToolConfig(config: ExaSearchToolConfig): Result[ExaSearchToolConfig] =
    for {
      validatedApiKey        <- validateApiKey(config.apiKey)
      validatedApiUrl        <- validateHttps(config.apiUrl)
      validatedNumResults    <- validateNumResults(config.numResults)
      validatedSearchType    <- validateSearchType(config.searchType)
      validatedMaxCharacters <- validateMaxCharacters(config.maxCharacters)
      validatedTimeout       <- validateTimeout(config.timeout)
    } yield ExaSearchToolConfig(
      apiKey = validatedApiKey,
      apiUrl = validatedApiUrl,
      numResults = validatedNumResults,
      searchType = validatedSearchType,
      maxCharacters = validatedMaxCharacters,
      timeout = validatedTimeout
    )

  private def createSchema = Schema
    .`object`[Map[String, Any]]("Exa Search parameters")
    .withProperty(
      Schema.property(
        "query",
        Schema.string("The search query - be specific and clear about what you're looking for")
      )
    )

  /**
   * Validate runtime ExaSearchConfig values.
   * Validates all externally configurable inputs at the boundary
   */
  private def validateSearchConfig(config: ExaSearchConfig): Result[ExaSearchConfig] =
    for {
      validatedTimeout           <- validateTimeout(config.timeout)
      validatedNumResults        <- validateNumResults(config.numResults)
      validatedMaxCharacters     <- validateMaxCharacters(config.maxCharacters)
      validatedUserLocation      <- validateUserLocation(config.userLocation)
      validatedAdditionalQueries <- validateAdditionalQueries(config.additionalQueries)
    } yield config.copy(
      timeout = validatedTimeout,
      numResults = validatedNumResults,
      maxCharacters = validatedMaxCharacters,
      userLocation = validatedUserLocation,
      additionalQueries = validatedAdditionalQueries
    )

  /**
   * Create an Exa search tool with explicit configuration.
   *
   * Security: This tool makes external HTTPS calls to the Exa API.
   * Ensure proper API key management and network access controls.
   *
   * @param toolConfig The Exa API configuration (must use HTTPS)
   * @param config Optional configuration overrides (will be validated)
   * @param httpClient HTTP client for making requests (injectable for testing)
   * @param restoreInterrupt Function to restore interrupt flag (injectable for testing)
   * @return Right(ToolFunction) if valid, Left(ValidationError) otherwise
   */
  def create(
    toolConfig: ExaSearchToolConfig,
    config: Option[ExaSearchConfig] = None,
    httpClient: Llm4sHttpClient = Llm4sHttpClient.create(),
    restoreInterrupt: () => Unit = () => Thread.currentThread().interrupt()
  ): Result[ToolFunction[ExaSearchResult]] =
    // Validate entire config using shared validators
    for {
      validatedConfig <- validateToolConfig(toolConfig)

      searchType <- SearchType
        .fromString(validatedConfig.searchType)
        .toRight(
          ValidationError.invalid("searchType", s"'${validatedConfig.searchType}' is not a valid search type")
        )

      // Build default config from validated toolConfig
      defaultConfig = ExaSearchConfig(
        timeout = validatedConfig.timeout,
        numResults = validatedConfig.numResults,
        searchType = searchType,
        maxCharacters = validatedConfig.maxCharacters
      )

      // If override config provided, validate it; otherwise use default
      finalConfig <- config match {
        case Some(overrideConfig) => validateSearchConfig(overrideConfig)
        case None                 => Right(defaultConfig)
      }

      tool <- ToolBuilder[ExaSearchResult](
        name = "exa_search",
        description =
          "Search the web using Exa's AI-powered search engine. Use this for semantic and intent-based searches that understand natural language queries (e.g., 'companies working on AI safety', 'recent papers about transformers'). Returns high-quality structured results with titles, URLs, text snippets, authors, and publication dates. Best for research, technical documentation, finding specific companies or people, and discovering recent content.",
        schema = createSchema
      ).withHandler { extractor =>
        for {
          rawQuery <- extractor.getString("query")
          query    <- validateQuery(rawQuery).left.map(e => ToolHandlerError.failed(e.message))
          result <- search(query, finalConfig, validatedConfig, httpClient, restoreInterrupt).left.map(
            ToolHandlerError.failed
          )
        } yield result
      }.build()
        .map(
          org.llm4s.toolapi.builtin.BuiltinToolHints
            .register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.ReadOnlyNetwork)
        )
    } yield tool

  /**
   * Create an Exa search tool with explicit API key and defaults.
   *
   * Security: This tool makes external HTTPS calls to the Exa API.
   * The provided API URL must use HTTPS protocol.
   *
   * @param apiKey The Exa API key (must not be empty)
   * @param apiUrl The Exa API URL (must use HTTPS, default: https://api.exa.ai)
   * @param config Optional request configuration
   * @param httpClient HTTP client for making requests (injectable for testing)
   * @param restoreInterrupt Function to restore interrupt flag (injectable for testing)
   * @return Right(ToolFunction) if valid, Left(ValidationError) otherwise
   */
  def withApiKey(
    apiKey: String,
    apiUrl: String = "https://api.exa.ai",
    config: Option[ExaSearchConfig] = None,
    httpClient: Llm4sHttpClient = Llm4sHttpClient.create(),
    restoreInterrupt: () => Unit = () => Thread.currentThread().interrupt()
  ): Result[ToolFunction[ExaSearchResult]] =
    // Validate only the parameters this function receives
    for {
      validatedApiKey <- validateApiKey(Secret(apiKey))
      validatedApiUrl <- validateHttps(apiUrl)

      toolConfig = ExaSearchToolConfig(
        apiKey = validatedApiKey,
        apiUrl = validatedApiUrl,
        numResults = 10,
        searchType = "auto",
        maxCharacters = 500
      )

      tool <- create(toolConfig, config, httpClient, restoreInterrupt)
    } yield tool

  private[search] def search(
    query: String,
    config: ExaSearchConfig,
    toolConfig: ExaSearchToolConfig,
    httpClient: Llm4sHttpClient,
    restoreInterrupt: () => Unit
  ): Either[String, ExaSearchResult] = {

    val url  = s"${toolConfig.apiUrl}/search"
    val body = buildRequestBody(query, config)

    // The client reports a transport failure as a Left; turn it into a user-facing message.
    val responseEither: Either[String, HttpResponse] =
      SearchHttp
        .post(
          httpClient,
          url = url,
          headers = Map(
            "Content-Type" -> "application/json",
            "x-api-key"    -> toolConfig.apiKey.reveal,
            "User-Agent"   -> "llm4s-exa-search/1.0"
          ),
          body = ujson.write(body),
          timeout = config.timeout
        )
        .left
        .map(describeTransportFailure(_, config.timeout))

    responseEither.flatMap { response =>
      if (response.statusCode == 200) {
        // Parse successful response, catching only non-fatal exceptions
        try {
          val json = ujson.read(response.body)
          Right(parseResponse(json, query))
        } catch {
          case _: InterruptedException =>
            // Restore interrupt flag for proper thread shutdown and timeout semantics
            restoreInterrupt()
            Left("Response parsing was cancelled or interrupted.")
          case e if isJsonParseFailure(e) =>
            Left("Failed to parse search results. The response format may be invalid.")
          case NonFatal(_) =>
            // Catch all other non-fatal exceptions
            // Fatal errors (OutOfMemoryError, StackOverflowError, etc.) will propagate
            Left("Failed to process search results. Please try again.")
        }
      } else {
        // Redact sensitive information and truncate for logging
        val body = Redaction.safeBody(response.body, 1000)
        Left(s"Exa search returned status ${response.statusCode}: $body")
      }
    }
  }

  private[search] def buildRequestBody(
    query: String,
    config: ExaSearchConfig
  ): ujson.Obj = {
    val contents = ujson.Obj(
      "text" -> ujson.Obj("maxCharacters" -> ujson.Num(config.maxCharacters))
    )
    contents("maxAgeHours") = ujson.Num(config.maxAgeHours)
    config.livecrawlTimeout.foreach(timeout =>
      contents("livecrawlTimeout") = ujson.Num(DurationRounding.ceilMillis(timeout).toDouble)
    )

    val body = ujson.Obj(
      "query"      -> ujson.Str(query),
      "type"       -> ujson.Str(config.searchType.value),
      "numResults" -> ujson.Num(config.numResults),
      "contents"   -> contents
    )

    config.category.foreach(c => body("category") = ujson.Str(c.value))
    config.userLocation.foreach(loc => body("userLocation") = ujson.Str(loc))
    config.additionalQueries.foreach(queries => body("additionalQueries") = ujson.Arr(queries.map(ujson.Str(_)): _*))

    // Merge extraParams
    config.extraParams.foreach { case (key, value) =>
      if (key == "contents") {
        value match {
          case obj: ujson.Obj =>
            obj.value.foreach { case (k, v) => contents(k) = v }
          case _ =>
            body(key) = value
        }
      } else {
        body(key) = value
      }
    }

    body
  }

  private[search] def parseResponse(json: ujson.Value, query: String): ExaSearchResult = {
    val resultsArr = json.obj.get("results").flatMap(_.arrOpt).getOrElse(Nil)
    val requestId  = json.obj.get("requestId").flatMap(_.strOpt)
    val searchType = json.obj.get("searchType").flatMap(_.strOpt)

    def parseExaResult(r: ujson.Value): ExaResult = {
      val obj = r.obj
      ExaResult(
        title = obj.get("title").flatMap(_.strOpt).getOrElse(""),
        url = obj.get("url").flatMap(_.strOpt).getOrElse(""),
        id = obj.get("id").flatMap(_.strOpt),
        publishedDate = obj.get("publishedDate").flatMap(_.strOpt),
        author = obj.get("author").flatMap(_.strOpt),
        text = obj.get("text").flatMap(_.strOpt),
        highlights = obj.get("highlights").flatMap(_.arrOpt).map(_.flatMap(_.strOpt).toList),
        highlightScores = obj.get("highlightScores").flatMap(_.arrOpt).map(_.flatMap(_.numOpt).toList),
        summary = obj.get("summary").flatMap(_.strOpt),
        favicon = obj.get("favicon").flatMap(_.strOpt),
        image = obj.get("image").flatMap(_.strOpt),
        subPages = obj.get("subPages").flatMap(_.arrOpt).map(_.map(parseExaResult).toList)
      )
    }

    val results = resultsArr.toList.map(parseExaResult)

    ExaSearchResult(query, results, requestId, searchType)
  }
}
