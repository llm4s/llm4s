// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
package org.llm4s.toolapi.builtin.search

import org.llm4s.security.Secret
import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._
import org.llm4s.config.BraveSearchToolConfig
import scala.concurrent.duration.*

import scala.util.control.NonFatal
import org.llm4s.http.{ HttpResponse, Llm4sHttpClient }
import org.llm4s.util.Redaction

/**
 * Type-class describing a Brave Search category (Web, Image, Video, News).
 *
 * Each case object encodes the API endpoint, the tool name exposed to the LLM,
 * a human-readable description, result parsing logic, and how to map a
 * [[SafeSearch]] level to the string the Brave API expects.
 *
 * @tparam R The Scala type that represents a search result for this category
 */
sealed trait BraveSearchCategory[R] {

  /** API path segment appended to the Brave Search base URL. */
  def endpoint: String

  /** Name used to register this tool with a [[org.llm4s.toolapi.ToolRegistry]]. */
  def toolName: String

  /** Natural-language description shown to the LLM. */
  def description: String

  /**
   * Parse the raw Brave API response JSON into a typed result.
   *
   * @param json  The parsed API response body
   * @param query The original search query (included in the result for traceability)
   */
  def parseResults(json: ujson.Value, query: String): R

  /**
   * Map a [[SafeSearch]] level to the string expected by this category's API endpoint.
   *
   * Some categories (e.g. Image) do not support all levels and remap them.
   *
   * @param safeSearch The requested safe-search level
   */
  def mapSafeSearch(safeSearch: SafeSearch): String

  /** The largest `count` the endpoint takes; a larger one is refused when the tool is built (#3058). */
  def maxCount: Int
}
object BraveSearchCategory {
  case object Web extends BraveSearchCategory[BraveWebSearchResult] {
    val endpoint    = "web/search"
    val toolName    = "brave_web_search"
    val description = "Searches the web using Brave Search"
    val maxCount    = 20

    def mapSafeSearch(safeSearch: SafeSearch): String = safeSearch.value

    def parseResults(json: ujson.Value, query: String): BraveWebSearchResult = {
      val webResultsArr = for {
        web     <- json.objOpt.flatMap(_.get("web"))
        results <- web.objOpt.flatMap(_.get("results"))
        arr     <- results.arrOpt
      } yield arr.toList

      val finalResults = webResultsArr.getOrElse(Nil).flatMap(_.objOpt).map { r =>
        BraveWebResult(
          title = r.get("title").flatMap(_.strOpt).getOrElse(""),
          url = r.get("url").flatMap(_.strOpt).getOrElse(""),
          description = r.get("description").flatMap(_.strOpt).getOrElse("")
        )
      }
      BraveWebSearchResult(query, finalResults)
    }
  }
  case object Image extends BraveSearchCategory[BraveImageSearchResult] {
    val endpoint    = "images/search"
    val toolName    = "brave_image_search"
    val description = "Searches for images using Brave Search"
    val maxCount    = 200

    def mapSafeSearch(safeSearch: SafeSearch): String = safeSearch match {
      case SafeSearch.Moderate => "strict" // Images don't support moderate, map to strict
      case other               => other.value
    }

    def parseResults(json: ujson.Value, query: String): BraveImageSearchResult = {
      val imageResultsArr = for {
        results <- json.objOpt.flatMap(_.get("results"))
        arr     <- results.arrOpt
      } yield arr.toList

      val finalResults = imageResultsArr.getOrElse(Nil).flatMap(_.objOpt).map { r =>
        BraveImageResult(
          title = r.get("title").flatMap(_.strOpt).getOrElse(""),
          url = r.get("url").flatMap(_.strOpt).getOrElse(""),
          thumbnail = r.get("thumbnail").flatMap(_.objOpt).flatMap(_.get("src")).flatMap(_.strOpt).getOrElse("")
        )
      }
      BraveImageSearchResult(query, finalResults)
    }
  }
  case object Video extends BraveSearchCategory[BraveVideoSearchResult] {
    val endpoint    = "videos/search"
    val toolName    = "brave_video_search"
    val description = "Searches for videos using Brave Search"
    val maxCount    = 50

    def mapSafeSearch(safeSearch: SafeSearch): String = safeSearch.value

    def parseResults(json: ujson.Value, query: String): BraveVideoSearchResult = {
      val videoResultsArr = for {
        results <- json.objOpt.flatMap(_.get("results"))
        arr     <- results.arrOpt
      } yield arr.toList

      val finalResults = videoResultsArr.getOrElse(Nil).flatMap(_.objOpt).map { r =>
        BraveVideoResult(
          title = r.get("title").flatMap(_.strOpt).getOrElse(""),
          url = r.get("url").flatMap(_.strOpt).getOrElse(""),
          description = r.get("description").flatMap(_.strOpt).getOrElse("")
        )
      }
      BraveVideoSearchResult(query, finalResults)
    }
  }
  case object News extends BraveSearchCategory[BraveNewsSearchResult] {
    val endpoint    = "news/search"
    val toolName    = "brave_news_search"
    val description = "Searches for news using Brave Search"
    val maxCount    = 50

    def mapSafeSearch(safeSearch: SafeSearch): String = safeSearch.value

    def parseResults(json: ujson.Value, query: String): BraveNewsSearchResult = {
      val newsResultsArr = for {
        results <- json.objOpt.flatMap(_.get("results"))
        arr     <- results.arrOpt
      } yield arr.toList

      val finalResults = newsResultsArr.getOrElse(Nil).flatMap(_.objOpt).map { r =>
        BraveNewsResult(
          title = r.get("title").flatMap(_.strOpt).getOrElse(""),
          url = r.get("url").flatMap(_.strOpt).getOrElse(""),
          description = r.get("description").flatMap(_.strOpt).getOrElse("")
        )
      }
      BraveNewsSearchResult(query, finalResults)
    }
  }
}

/**
 * Safe-search filtering level for Brave Search API requests.
 *
 * Controls whether adult or otherwise sensitive content is filtered from results.
 */
sealed trait SafeSearch {

  /** The raw string value sent to the Brave Search API. */
  def value: String
}

object SafeSearch {

  /** No content filtering — all results are returned. */
  case object Off extends SafeSearch { val value = "off" }

  /** Moderate filtering — explicit imagery is suppressed but text results are not filtered. */
  case object Moderate extends SafeSearch { val value = "moderate" }

  /** Strict filtering — explicit content is fully suppressed. */
  case object Strict extends SafeSearch { val value = "strict" }

  /**
   * Parse a string value from configuration into a SafeSearch enum.
   * @param value The string value (e.g., "off", "moderate", "strict")
   * @return The corresponding SafeSearch enum, defaulting to Moderate for invalid values
   */
  def fromString(value: String): SafeSearch = parse(value).getOrElse(Moderate)

  /** The level `value` names (`off`, `moderate` or `strict`, in any case), or `None`: what the tool builds with (#3058). */
  def parse(value: String): Option[SafeSearch] = value.trim.toLowerCase(java.util.Locale.ROOT) match {
    case "off"      => Some(Off)
    case "moderate" => Some(Moderate)
    case "strict"   => Some(Strict)
    case _          => None
  }
}

/**
 * Runtime configuration for Brave Search API requests.
 *
 * @param timeout     HTTP request timeout
 * @param count       Number of results to return per request
 * @param safeSearch  Safe-search filtering level (default: [[SafeSearch.Strict]]; the loaded `llm4s.tools.brave`
 *                    and `withApiKey` default to `moderate`)
 * @param extraParams Additional key-value parameters merged into every request
 */
case class BraveSearchConfig(
  timeout: FiniteDuration = 10.seconds,
  count: Int = 5,
  safeSearch: SafeSearch = SafeSearch.Strict,
  extraParams: Map[String, ujson.Value] = Map.empty
)

/** News search result container returned by [[BraveSearchCategory.News]]. */
case class BraveNewsSearchResult(
  query: String,
  results: List[BraveNewsResult]
)

/** A single news article result from the Brave News Search API. */
case class BraveNewsResult(
  title: String,
  url: String,
  description: String
)

/** Video search result container returned by [[BraveSearchCategory.Video]]. */
case class BraveVideoSearchResult(
  query: String,
  results: List[BraveVideoResult]
)

/** A single video result from the Brave Video Search API. */
case class BraveVideoResult(
  title: String,
  url: String,
  description: String
)

/** Image search result container returned by [[BraveSearchCategory.Image]]. */
case class BraveImageSearchResult(
  query: String,
  results: List[BraveImageResult]
)

/** A single image result from the Brave Image Search API. */
case class BraveImageResult(
  title: String,
  url: String,
  thumbnail: String
)

/** Web search result container returned by [[BraveSearchCategory.Web]]. */
case class BraveWebSearchResult(
  query: String,
  results: List[BraveWebResult]
)

/** A single organic web result from the Brave Web Search API. */
case class BraveWebResult(
  title: String,
  url: String,
  description: String
)

object BraveWebResult {
  implicit val braveWebResultRW: ReadWriter[BraveWebResult] = macroRW[BraveWebResult]
}

object BraveWebSearchResult {
  implicit val braveWebSearchResultRW: ReadWriter[BraveWebSearchResult] = macroRW[BraveWebSearchResult]
}

object BraveImageSearchResult {
  implicit val braveImageSearchResultRW: ReadWriter[BraveImageSearchResult] = macroRW[BraveImageSearchResult]
}

object BraveImageResult {
  implicit val braveImageResultRW: ReadWriter[BraveImageResult] = macroRW[BraveImageResult]
}

object BraveVideoResult {
  implicit val braveVideoResultRW: ReadWriter[BraveVideoResult] = macroRW[BraveVideoResult]
}

object BraveVideoSearchResult {
  implicit val braveVideoSearchResultRW: ReadWriter[BraveVideoSearchResult] = macroRW[BraveVideoSearchResult]
}

object BraveNewsResult {
  implicit val braveNewsResultRW: ReadWriter[BraveNewsResult] = macroRW[BraveNewsResult]
}

object BraveNewsSearchResult {
  implicit val braveNewsSearchResultRW: ReadWriter[BraveNewsSearchResult] = macroRW[BraveNewsSearchResult]
}

object BraveSearchTool {

  private def createSchema = Schema
    .`object`[Map[String, Any]]("Brave Search parameters")
    .withProperty(
      Schema.property(
        "search_query",
        Schema.string("The search query")
      )
    )

  /**
   * Create a Brave search tool with explicit configuration.
   *
   * @param toolConfig The Brave API configuration (apiKey, apiUrl, count, safeSearch)
   * @param category The search category (Web, Image, Video, or News)
   * @param config Optional configuration that replaces the loaded `count` and `safeSearch` whole (not merged with
   *               them): with it, `toolConfig` supplies only the key and the URL
   * @return A configured ToolFunction, or a `ConfigurationError` when the configuration is unusable (#3058): an
   *         `apiUrl` that is not `https`, an empty key, a `safeSearch` that is not `off`, `moderate` or `strict`, a
   *         `count` outside 1 to the category's `maxCount`, or a timeout that is not positive
   */
  def create[R: ReadWriter](
    toolConfig: BraveSearchToolConfig,
    category: BraveSearchCategory[R] = BraveSearchCategory.Web,
    config: Option[BraveSearchConfig] = None,
    httpClient: Llm4sHttpClient = Llm4sHttpClient.create(),
    restoreInterrupt: () => Unit = () => Thread.currentThread().interrupt()
  ): Result[ToolFunction[R]] =
    for {
      apiUrl <- SearchHttp.https(toolConfig.apiUrl)
      apiKey <- SearchHttp.nonEmptyKey(toolConfig.apiKey.reveal)
      finalConfig <- config match {
        case Some(chosen) => Right(chosen)
        case None =>
          SafeSearch
            .parse(toolConfig.safeSearch)
            .toRight(
              org.llm4s.error.ConfigurationError(
                s"safeSearch must be off, moderate or strict, got: '${toolConfig.safeSearch}'",
                List("safeSearch")
              )
            )
            .map(level => BraveSearchConfig(timeout = toolConfig.timeout, count = toolConfig.count, safeSearch = level))
      }
      _ <- SearchHttp.countInRange(finalConfig.count, category.maxCount)
      _ <- SearchHttp.positiveTimeout(finalConfig.timeout)
      checked = toolConfig.copy(apiUrl = apiUrl, apiKey = Secret(apiKey))
      tool <- ToolBuilder[R](
        name = category.toolName,
        description = category.description,
        schema = createSchema
      ).withHandler { extractor =>
        for {
          raw   <- extractor.getString("search_query")
          query <- SearchHttp.nonEmptyQuery(raw, "search_query").left.map(ToolHandlerError.failed)
          result <- search(query, finalConfig, checked, category, httpClient, restoreInterrupt).left.map(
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
   * Create a Brave search tool with explicit API key and optional overrides.
   *
   * Uses hardcoded defaults for apiUrl, count, and safeSearch.
   * For full control, use create() with a BraveSearchToolConfig instead.
   *
   * @param apiKey The Brave Search API key to use
   * @param apiUrl The Brave API URL (defaults to production endpoint)
   * @param category The search category (Web, Image, Video, or News)
   * @param config Optional search config overrides (count, safeSearch)
   * @return A configured ToolFunction ready to use
   */
  def withApiKey[R: ReadWriter](
    apiKey: String,
    apiUrl: String = "https://api.search.brave.com/res/v1",
    category: BraveSearchCategory[R] = BraveSearchCategory.Web,
    config: Option[BraveSearchConfig] = None,
    httpClient: Llm4sHttpClient = Llm4sHttpClient.create(),
    restoreInterrupt: () => Unit = () => Thread.currentThread().interrupt()
  ): Result[ToolFunction[R]] = {
    // Hardcoded defaults when using withApiKey
    val braveTool = BraveSearchToolConfig(
      apiKey = Secret(apiKey),
      apiUrl = apiUrl,
      count = 5,
      safeSearch = "moderate"
    )
    create(braveTool, category, config, httpClient, restoreInterrupt)
  }

  private[search] def search[R](
    query: String,
    config: BraveSearchConfig,
    braveTool: BraveSearchToolConfig,
    category: BraveSearchCategory[R],
    httpClient: Llm4sHttpClient,
    restoreInterrupt: () => Unit
  ): Either[String, R] = {

    // Build query parameters from config
    val params = Map(
      "q"          -> query,
      "count"      -> config.count.toString,
      "safesearch" -> category.mapSafeSearch(config.safeSearch)
    ) ++ config.extraParams.map {
      // a string is sent as its text: `toString` would send `"US"` with its quotes (#3058)
      case (k, ujson.Str(text)) => k -> text
      case (k, v)               => k -> ujson.write(v)
    }

    val url = s"${braveTool.apiUrl}/${category.endpoint}"

    // The client reports a transport failure as a Left; turn it into a user-facing message.
    val responseEither: Either[String, HttpResponse] =
      SearchHttp
        .get(
          httpClient,
          url = url,
          params = params,
          // no Accept-Encoding: nothing here decompresses a gzip body (#3058)
          headers = Map(
            "Accept"               -> "application/json",
            "X-Subscription-Token" -> braveTool.apiKey.reveal,
            "User-Agent"           -> "llm4s-brave-search/1.0"
          ),
          timeout = config.timeout
        )
        .left
        .map(describeTransportFailure(_, config.timeout))

    responseEither.flatMap { response =>
      if (response.statusCode == 200) {
        // Parse successful response, catching only non-fatal exceptions
        try {
          val json = ujson.read(response.body)
          Right(category.parseResults(json, query))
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
        val body = Redaction.safeBody(response.body, 1000)
        Left(s"Brave ${category.toolName} returned status ${response.statusCode}: $body")
      }
    }
  }
}
