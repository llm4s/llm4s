package org.llm4s.vectorstore.opensearch

import org.llm4s.error.{ AuthenticationError, ConfigurationError, ValidationError }
import org.llm4s.http.HttpResponse
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.elasticsearch.{ FakeElasticsearch, SearchKeywordStore, SearchTextAnalyzer }
import org.llm4s.vectorstore.elasticsearch.FakeElasticsearch.*
import org.llm4s.vectorstore.{ KeywordDocument, MetadataFilter }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[OpenSearchKeywordIndex]] against a fake OpenSearch (#4421). It sends what `ElasticsearchKeywordIndex` sends,
 * which `ElasticsearchKeywordIndexHttpSpec` covers request by request; this spec checks what is OpenSearch's own: the
 * URL, the credentials, the product in errors, and that an OpenSearch vector index is refused.
 */
class OpenSearchKeywordIndexHttpSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val Root     = "http://localhost:9200"
  private val IndexUrl = s"$Root/keywords"
  private val config   = OpenSearchConfig(index = "keywords")

  private val KeywordMapping: Result[HttpResponse] =
    ok(ujson.Obj("keywords" -> SearchKeywordStore.indexDefinition(SearchTextAnalyzer.Standard)))

  private def index(
    respond: PartialFunction[(String, String), Result[HttpResponse]],
    cfg: OpenSearchConfig = config
  ): (OpenSearchKeywordIndex, FakeElasticsearch) = {
    val fake = new FakeElasticsearch(respond.orElse { case ("GET", u) if u.endsWith("/keywords") => KeywordMapping })
    (OpenSearchKeywordIndex(cfg, fake).value, fake)
  }

  "OpenSearchKeywordIndex" should "create its index, write, and search over the shared requests" in {
    val (os, fake) = index {
      case ("GET", IndexUrl)                                       => IndexNotFound
      case ("PUT", IndexUrl)                                       => ok("""{"acknowledged":true}""")
      case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => BulkOk
    }
    os.index(KeywordDocument("d1", "hybrid search", Map("lang" -> "en"))) shouldBe Right(())
    val mapping = fake.sent("PUT", IndexUrl).head.json("mappings")
    mapping("dynamic") shouldBe ujson.Str("strict")
    mapping("properties")("content")("analyzer") shouldBe ujson.Str("standard")

    val (searching, sent) = index {
      case ("POST", u) if u == s"$IndexUrl/_search" =>
        ok(
          ujson.Obj(
            "hits" -> ujson.Obj(
              "hits" -> ujson.Arr(
                ujson.Obj(
                  "_id"     -> "d1",
                  "_score"  -> 0.9,
                  "_source" -> ujson.Obj("id" -> "d1", "content" -> "hybrid search", "metadata" -> ujson.Obj())
                )
              )
            )
          )
        )
    }
    searching.search("hybrid", 3, Some(MetadataFilter.HasKey("lang"))).value.map(r => (r.id, r.score)) shouldBe
      Seq(("d1", 0.9))
    sent.sent("POST", s"$IndexUrl/_search").head.json("query")("bool")("must") shouldBe
      ujson.Obj("match" -> ujson.Obj("content" -> ujson.Obj("query" -> "hybrid")))
  }

  it should "send its credentials and name OpenSearch in its errors" in {
    val url = "https://os.example.com/keywords"
    val cfg = config
      .withBaseUrl("https://os.example.com")
      .withAuth(OpenSearchAuth.Basic("admin", Secret("pw-123")))
    val (os, fake) = index(
      {
        case ("GET", `url`)                      => KeywordMapping
        case ("POST", u) if u == s"$url/_search" => status(401, "pw-123 is wrong")
      },
      cfg
    )
    val error = os.search("x").left.value
    error shouldBe a[AuthenticationError]
    error.message should include("OpenSearch")
    (error.message should not).include("pw-123")
    val sentAuth = fake.requests.flatMap(_.headers.get("Authorization")).distinct
    sentAuth should have size 1
    sentAuth.head should startWith("Basic ")
  }

  it should "refuse an OpenSearch vector index, and a filter it cannot run" in {
    val vectors = ok(ujson.Obj("keywords" -> OpenSearchQueries.indexDefinition(2, config)))
    val (os, _) = index { case ("GET", IndexUrl) => vectors }
    os.count().left.value shouldBe a[ConfigurationError]

    val (filtered, fake) = index(PartialFunction.empty)
    val refused          = filtered.search("x", 3, Some(MetadataFilter.Lt("rank", 2))).left.value
    refused shouldBe a[ValidationError]
    refused.message should include("OpenSearch")
    fake.requests shouldBe empty
  }

  it should "update in one write, take an analyzer, and build from config alone" in {
    val (os, fake) = index { case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => BulkOk }
    os.update(KeywordDocument("d1", "new text")) shouldBe Right(())
    fake.requests.map(_.method) shouldBe Seq("GET", "POST")
    os.close()
    fake.closed shouldBe false

    OpenSearchKeywordIndex(config, SearchTextAnalyzer.English).value.analyzer shouldBe SearchTextAnalyzer.English
    val local = OpenSearchKeywordIndex.local().value
    local.config.index shouldBe OpenSearchKeywordIndex.DefaultIndex
    local.analyzer shouldBe SearchTextAnalyzer.Standard
    local.close()
    OpenSearchKeywordIndex(config.withIndex("Bad Index")).left.value shouldBe a[ConfigurationError]
  }
}
