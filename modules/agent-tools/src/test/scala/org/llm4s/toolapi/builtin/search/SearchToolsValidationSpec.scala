package org.llm4s.toolapi.builtin.search

import org.llm4s.config.{ BraveSearchToolConfig, DuckDuckGoSearchToolConfig, ExaSearchToolConfig }
import org.llm4s.http.{ HttpResponse, MockHttpClient }
import org.llm4s.security.Secret
import org.llm4s.toolapi.SafeParameterExtractor
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import scala.concurrent.duration._

/** #3058: the search tools' request, response bound and configuration checks. */
class SearchToolsValidationSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private def brave(
    apiUrl: String = "https://api.search.brave.com/res/v1",
    key: String = "k",
    count: Int = 5,
    safe: String = "moderate"
  ) =
    BraveSearchToolConfig(Secret(key), apiUrl, count, safe)

  private def ok(body: String) = new MockHttpClient(HttpResponse(200, body, Map.empty))

  "BraveSearchTool" should "send no Accept-Encoding header, since nothing decompresses gzip" in {
    val client = ok("""{"web": {"results": []}}""")
    val tool   = BraveSearchTool.create(brave(), httpClient = client).value
    tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "scala"))).isRight shouldBe true
    client.lastHeaders.value.keys.map(_.toLowerCase) should not contain "accept-encoding"
  }

  it should "send a string extra parameter as its text, without quotes" in {
    val client = ok("""{"web": {"results": []}}""")
    val config = BraveSearchConfig(extraParams = Map("country" -> ujson.Str("US"), "spellcheck" -> ujson.Bool(false)))
    val tool   = BraveSearchTool.create(brave(), config = Some(config), httpClient = client).value
    tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "scala"))).isRight shouldBe true
    client.lastParams.value("country") shouldBe "US"
    client.lastParams.value("spellcheck") shouldBe "false"
  }

  it should "refuse an unusable configuration when it is built" in {
    BraveSearchTool.create(brave(apiUrl = "http://api.search.brave.com/res/v1")).isLeft shouldBe true
    BraveSearchTool.create(brave(key = "  ")).isLeft shouldBe true
    BraveSearchTool.create(brave(safe = "strictest")).isLeft shouldBe true
    BraveSearchTool.create(brave(count = 0)).isLeft shouldBe true
    BraveSearchTool.create(brave(count = 21)).isLeft shouldBe true
    BraveSearchTool.create(brave(), config = Some(BraveSearchConfig(timeout = Duration.Zero))).isLeft shouldBe true
  }

  it should "use the loaded timeout, count and safeSearch when it is given no config" in {
    val client = ok("""{"web": {"results": []}}""")
    val tool   = BraveSearchTool.create(brave(count = 7).copy(timeout = 25.seconds), httpClient = client).value
    tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "scala"))).isRight shouldBe true
    client.lastTimeout.value shouldBe 25.seconds
    client.lastParams.value("count") shouldBe "7"
    client.lastParams.value("safesearch") shouldBe "moderate"
    BraveSearchTool.create(brave().copy(timeout = Duration.Zero)).isLeft shouldBe true
  }

  it should "refuse an empty query, and read \"web\": null as no results" in {
    val tool = BraveSearchTool.create(brave(), httpClient = ok("""{"web": null}""")).value
    tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "  "))).isLeft shouldBe true
    tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "x"))).value.results shouldBe empty
  }

  it should "refuse a response larger than the bound rather than read it whole" in {
    val huge = "x" * (SearchHttp.MaxResponseBytes + 10)
    val tool = BraveSearchTool.create(brave(), httpClient = ok(huge)).value
    tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "x"))).isLeft shouldBe true
  }

  "SearchHttp.readBounded" should "stop at the bound and at the deadline" in {
    val in = new ByteArrayInputStream(Array.fill[Byte](100)(1))
    SearchHttp.readBounded(in, 10, Deadline.now + 1.minute) shouldBe None
    SearchHttp
      .readBounded(new ByteArrayInputStream(Array[Byte](1, 2)), 10, Deadline.now + 1.minute)
      .map(_.toSeq) shouldBe
      Some(Seq[Byte](1, 2))
    an[java.net.SocketTimeoutException] should be thrownBy
      SearchHttp.readBounded(new ByteArrayInputStream(Array[Byte](1)), 10, Deadline.now - 1.second)
  }

  "ExaSearchTool" should "use the loaded timeout and numResults when it is given no config" in {
    val client = ok("""{"results": []}""")
    val loaded = ExaSearchToolConfig(Secret("k"), "https://api.exa.ai", 4, "auto", 500, 25.seconds)
    val tool   = ExaSearchTool.create(loaded, httpClient = client).value
    tool.handler(SafeParameterExtractor(ujson.Obj("query" -> "scala"))).isRight shouldBe true
    client.lastTimeout.value shouldBe 25.seconds
    ujson.read(client.lastBody.value)("numResults").num shouldBe 4
    ExaSearchTool.create(loaded.copy(timeout = 6.minutes)).isLeft shouldBe true
  }

  "DuckDuckGoSearchTool" should "refuse an http URL and a zero timeout" in {
    DuckDuckGoSearchTool.create(DuckDuckGoSearchToolConfig("http://api.duckduckgo.com")).isLeft shouldBe true
    DuckDuckGoSearchTool
      .create(
        DuckDuckGoSearchToolConfig("https://api.duckduckgo.com"),
        Some(DuckDuckGoSearchConfig(timeout = Duration.Zero))
      )
      .isLeft shouldBe true
  }

  private def threeTopics = """{"RelatedTopics": [{"Text": "a"}, {"Text": "b"}, {"Text": "c"}]}"""

  it should "use the loaded timeout, maxResults and safeSearch when it is given no config" in {
    val client = ok(threeTopics)
    val loaded =
      DuckDuckGoSearchToolConfig("https://api.duckduckgo.com", 25.seconds, maxResults = 2, safeSearch = false)
    val tool   = DuckDuckGoSearchTool.create(loaded, httpClient = client).value
    val result = tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "scala"))).value
    result.relatedTopics.map(_.text) shouldBe Seq("a", "b")
    client.lastTimeout.value shouldBe 25.seconds
    client.lastParams.value("safesearch") shouldBe "-1"
  }

  it should "use the given config in place of the loaded one" in {
    val client = ok(threeTopics)
    val loaded =
      DuckDuckGoSearchToolConfig("https://api.duckduckgo.com", 25.seconds, maxResults = 2, safeSearch = false)
    val given_ = DuckDuckGoSearchConfig(timeout = 5.seconds, maxResults = 1)
    val tool   = DuckDuckGoSearchTool.create(loaded, Some(given_), client).value
    val result = tool.handler(SafeParameterExtractor(ujson.Obj("search_query" -> "scala"))).value
    result.relatedTopics.map(_.text) shouldBe Seq("a")
    client.lastTimeout.value shouldBe 5.seconds
    client.lastParams.value("safesearch") shouldBe "1"
  }

  it should "flatten grouped topics, drop those without text, and only then take maxResults" in {
    val json = ujson.read(
      """{"RelatedTopics": [
        |  {"FirstURL": "https://x/none"},
        |  {"Name": "Group", "Topics": [{"Text": "a", "FirstURL": "https://x/a"}, {"Text": "b"}]},
        |  {"Text": "c"}
        |]}""".stripMargin
    )
    val result = DuckDuckGoSearchTool.parseResults("q", json, DuckDuckGoSearchConfig(maxResults = 2))
    result.relatedTopics.map(_.text) shouldBe Seq("a", "b")
  }
}
