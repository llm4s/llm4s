// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
package org.llm4s.toolapi.builtin.search

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._
import scala.concurrent.duration.*

import scala.util.control.NonFatal

import org.llm4s.config.DuckDuckGoSearchToolConfig
import org.llm4s.http.{ HttpResponse, Llm4sHttpClient }
import org.llm4s.util.Redaction

/**
 * A related topic from web search.
 */
case class RelatedTopic(
  text: String,
  url: Option[String]
)

object RelatedTopic {
  implicit val relatedTopicRW: ReadWriter[RelatedTopic] = macroRW[RelatedTopic]
}

/**
 * DuckDuckGo search result.
 */
case class DuckDuckGoSearchResult(
  query: String,
  abstract_ : String,
  abstractSource: String,
  abstractUrl: String,
  answer: String,
  answerType: String,
  relatedTopics: Seq[RelatedTopic],
)

object DuckDuckGoSearchResult {
  implicit val duckDuckGoSearchResultRW: ReadWriter[DuckDuckGoSearchResult] = macroRW[DuckDuckGoSearchResult]
}

/**
 * Configuration for DuckDuckGo search tool.
 *
 * @param timeout Request timeout.
 * @param maxResults Maximum number of related topics to return.
 * @param safeSearch Whether to enable safe search.
 */
case class DuckDuckGoSearchConfig(
  timeout: FiniteDuration = 10.seconds,
  maxResults: Int = 10,
  safeSearch: Boolean = true
)

/**
 * Tool for web searching using DuckDuckGo's Instant Answer API.
 *
 * This tool provides quick answers and definitions without requiring an API key.
 * It's best suited for factual queries, definitions, and quick lookups.
 *
 * Note: This uses DuckDuckGo's free Instant Answer API which provides:
 * - Definitions from Wikipedia
 * - Quick facts
 * - Related topics
 * - Disambiguation pages
 *
 * It does NOT provide full web search results (that would require a paid API).
 *
 * Architecture:
 * This tool follows the "config at the edge" pattern:
 * 1. Configuration is loaded at the application boundary via ToolsConfigLoader.loadDuckDuckGoSearchTool()
 * 2. The loaded DuckDuckGoSearchToolConfig is passed to create() method
 * 3. The tool operates with the provided configuration
 *
 * This keeps the tool implementation pure and testable without direct config dependencies.
 *
 * @example
 * {{{
 * import org.llm4s.config.ToolsConfigLoader
 * import org.llm4s.toolapi.builtin.search._
 *
 * // Load configuration at the application edge
 * val toolConfigResult = ToolsConfigLoader.loadDuckDuckGoSearchTool()
 *
 * for {
 *   toolConfig <- toolConfigResult
 *   searchTool <- DuckDuckGoSearchTool.create(toolConfig)
 *   registry   <- org.llm4s.toolapi.ToolRegistry.of(Seq(searchTool))
 * } yield registry
 * }}}
 *
 * For testing, you can create a config directly:
 * {{{
 * import org.llm4s.config.DuckDuckGoSearchToolConfig
 * import org.llm4s.toolapi.builtin.search.DuckDuckGoSearchTool
 *
 * val testConfig = DuckDuckGoSearchToolConfig(apiUrl = "https://api.duckduckgo.com")
 * val searchTool = DuckDuckGoSearchTool.create(testConfig)
 * }}}
 */
object DuckDuckGoSearchTool {

  private def createSchema = Schema
    .`object`[Map[String, Any]]("DuckDuckGo search parameters")
    .withProperty(
      Schema.property(
        "search_query",
        Schema.string("The search query (best for definitions, facts, quick lookups)")
      )
    )

  /**
   * Create a DuckDuckGo search tool with the given configuration.
   *
   * This method follows the "config at the edge" pattern where configuration is loaded
   * at the application boundary and passed in as a parameter.
   *
   * @param toolConfig The tool configuration: API URL, timeout, maxResults and safeSearch (loaded via ToolsConfigLoader.loadDuckDuckGoSearchTool())
   * @param config Optional runtime configuration, used in place of `toolConfig`'s timeout, maxResults and safeSearch
   * @return A configured ToolFunction ready to be registered with the agent
   *
   * @example
   * {{{
   * import scala.concurrent.duration._
   * import org.llm4s.config.ToolsConfigLoader
   * import org.llm4s.toolapi.builtin.search._
   *
   * // Load config at the application edge, then create the tool with custom runtime settings
   * for {
   *   toolConfig <- ToolsConfigLoader.loadDuckDuckGoSearchTool()
   *   searchTool <- DuckDuckGoSearchTool.create(
   *     toolConfig = toolConfig,
   *     config = Some(DuckDuckGoSearchConfig(timeout = 5.seconds, maxResults = 5, safeSearch = true))
   *   )
   * } yield searchTool
   * }}}
   */
  def create(
    toolConfig: DuckDuckGoSearchToolConfig,
    config: Option[DuckDuckGoSearchConfig] = None,
    httpClient: Llm4sHttpClient = Llm4sHttpClient.create(),
    restoreInterrupt: () => Unit = () => Thread.currentThread().interrupt()
  ): Result[ToolFunction[DuckDuckGoSearchResult]] = {
    val finalConfig = config.getOrElse(
      DuckDuckGoSearchConfig(
        timeout = toolConfig.timeout,
        maxResults = toolConfig.maxResults,
        safeSearch = toolConfig.safeSearch
      )
    )
    for {
      // checked when the tool is built, as Brave's and Exa's are (#3058)
      apiUrl <- SearchHttp.https(toolConfig.apiUrl)
      _      <- SearchHttp.positiveTimeout(finalConfig.timeout)
      tool   <- build(apiUrl, finalConfig, httpClient, restoreInterrupt)
    } yield tool
  }

  private def build(
    apiUrl: String,
    config: DuckDuckGoSearchConfig,
    httpClient: Llm4sHttpClient,
    restoreInterrupt: () => Unit
  ): Result[ToolFunction[DuckDuckGoSearchResult]] =
    ToolBuilder[DuckDuckGoSearchResult](
      name = "duckduckgo_search",
      description = "Search the web for definitions, facts, and quick answers using DuckDuckGo. " +
        "Best for factual queries and definitions. Does not provide full web search results.",
      schema = createSchema
    ).withHandler { extractor =>
      for {
        searchQuery <- extractor.getString("search_query")
        _ <- if (searchQuery.trim.isEmpty) Left(ToolHandlerError.failed("search_query cannot be empty")) else Right(())
        result <- search(apiUrl, searchQuery.trim, config, httpClient, restoreInterrupt).left.map(
          ToolHandlerError.failed
        )
      } yield result
    }.build()
      .map(
        org.llm4s.toolapi.builtin.BuiltinToolHints
          .register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.ReadOnlyNetwork)
      )

  private val SAFE_SEARCH   = "1"
  private val UNSAFE_SEARCH = "-1"
  private[search] def search(
    apiUrl: String,
    query: String,
    config: DuckDuckGoSearchConfig,
    httpClient: Llm4sHttpClient,
    restoreInterrupt: () => Unit
  ): Either[String, DuckDuckGoSearchResult] = {

    val safeSearch = if (config.safeSearch) SAFE_SEARCH else UNSAFE_SEARCH
    val params = Map(
      "q"             -> query,
      "format"        -> "json",
      "no_html"       -> "1",
      "skip_disambig" -> "0",
      "t"             -> "llm4s",
      "safesearch"    -> safeSearch
    )

    // The client reports a transport failure as a Left; turn it into a user-facing message.
    val responseEither: Either[String, HttpResponse] =
      SearchHttp
        .get(
          httpClient,
          url = apiUrl,
          headers = Map(
            "User-Agent" -> "llm4s-duckduckgo-search/1.0"
          ),
          params = params,
          timeout = config.timeout
        )
        .left
        .map(describeTransportFailure(_, config.timeout))

    responseEither.flatMap { response =>
      if (response.statusCode == 200) {
        // Parse successful response, catching only non-fatal exceptions
        try {
          val json = ujson.read(response.body)
          Right(parseResults(query, json, config))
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
        Left(s"DuckDuckGo search returned status ${response.statusCode}: $body")
      }
    }
  }

  /**
   * Parses the JSON response from DuckDuckGo API into a structured result.
   *
   * This function safely extracts data from the DuckDuckGo API response using
   * `strOpt` and `arrOpt` to handle null values and type mismatches gracefully.
   *
   * @param query The original search query
   * @param json The parsed JSON response from DuckDuckGo API
   * @param config Configuration containing maxResults and other settings
   * @return A structured DuckDuckGoSearchResult containing:
   *         - Abstract: Summary from Wikipedia or other sources
   *         - Answer: Direct answer if available
   *         - RelatedTopics: List of related topics (limited by maxResults)
   */
  private[search] def parseResults(
    query: String,
    json: ujson.Value,
    config: DuckDuckGoSearchConfig
  ): DuckDuckGoSearchResult = {
    val fields: Map[String, ujson.Value] = json.objOpt.map(_.toMap).getOrElse(Map.empty)
    def text(name: String): String       = fields.get(name).flatMap(_.strOpt).getOrElse("")

    // A grouped topic (`{"Name": ..., "Topics": [...]}`) is flattened into its topics; entries without `Text` are
    // dropped; and only then is the list cut to maxResults, so a page of groups still fills it (#3058).
    def flatten(topics: Iterable[ujson.Value]): Iterator[ujson.Value] =
      topics.iterator.flatMap { topic =>
        topic.objOpt.flatMap(_.get("Topics")).flatMap(_.arrOpt) match {
          case Some(group) => flatten(group)
          case None        => Iterator.single(topic)
        }
      }
    val relatedTopics = flatten(fields.get("RelatedTopics").flatMap(_.arrOpt).getOrElse(Nil))
      .flatMap { topic =>
        topic.objOpt.flatMap { t =>
          t.get("Text").flatMap(_.strOpt).filter(_.nonEmpty).map { text =>
            RelatedTopic(text = text, url = t.get("FirstURL").flatMap(_.strOpt))
          }
        }
      }
      .take(math.max(config.maxResults, 0))
      .toSeq

    DuckDuckGoSearchResult(
      query = query,
      abstract_ = text("Abstract"),
      abstractSource = text("AbstractSource"),
      abstractUrl = text("AbstractURL"),
      answer = text("Answer"),
      answerType = text("AnswerType"),
      relatedTopics = relatedTopics,
    )
  }

}
