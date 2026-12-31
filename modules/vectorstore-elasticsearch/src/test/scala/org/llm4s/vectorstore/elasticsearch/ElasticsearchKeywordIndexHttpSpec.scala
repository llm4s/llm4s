package org.llm4s.vectorstore.elasticsearch

import org.llm4s.error.{
  AuthenticationError,
  ConfigurationError,
  ProcessingError,
  RateLimitError,
  ServiceError,
  ValidationError
}
import org.llm4s.http.HttpResponse
import org.llm4s.security.Secret
import org.llm4s.testutil.EchoedCredentials
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordDocument, MetadataFilter }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import FakeElasticsearch.*

/**
 * Every `KeywordIndex` operation of [[ElasticsearchKeywordIndex]] against a fake Elasticsearch (#4421): the request it
 * sends (method, URL and body), how it reads the answer, and how a failure maps to an `LLMError`. The suite against a
 * real cluster is `ElasticsearchKeywordIndexContractSpec` in `modules/it`.
 */
class ElasticsearchKeywordIndexHttpSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val Root     = "http://localhost:9200"
  private val IndexUrl = s"$Root/keywords"
  private val config   = ElasticsearchConfig(index = "keywords")

  /** A keyword index's mapping, as `GET /<index>` reports it. */
  private val KeywordMapping: Result[HttpResponse] =
    ok(ujson.Obj("keywords" -> SearchKeywordStore.indexDefinition(SearchTextAnalyzer.Standard)))

  private def index(
    respond: PartialFunction[(String, String), Result[HttpResponse]],
    cfg: ElasticsearchConfig = config,
    analyzer: SearchTextAnalyzer = SearchTextAnalyzer.Standard
  ): (ElasticsearchKeywordIndex, FakeElasticsearch) = {
    // an index the test does not describe exists, and is a keyword index
    val fake = new FakeElasticsearch(respond.orElse { case ("GET", IndexUrl) => KeywordMapping })
    (ElasticsearchKeywordIndex(cfg, analyzer, fake).value, fake)
  }

  private val doc = KeywordDocument("doc-1", "Scala on the JVM", Map("lang" -> "en", "a.b" -> "dotted"))

  private def source(id: String, content: String, meta: (String, String)*): ujson.Obj =
    ujson.Obj(
      "id"       -> id,
      "content"  -> content,
      "metadata" -> ujson.Obj.from(meta.map { case (k, v) => k -> ujson.Str(v) })
    )

  private def hit(id: String, score: Double, src: ujson.Obj, highlight: Seq[String] = Nil): ujson.Obj = {
    val h = ujson.Obj("_index" -> "keywords", "_id" -> id, "_score" -> score, "_source" -> src)
    if (highlight.nonEmpty) h("highlight") = ujson.Obj("content" -> ujson.Arr.from(highlight.map(ujson.Str(_))))
    h
  }

  private def searchResponse(hits: ujson.Value*): ujson.Obj =
    ujson.Obj("hits" -> ujson.Obj("total" -> ujson.Obj("value" -> hits.size), "hits" -> ujson.Arr.from(hits)))

  // ============================================================
  // index / indexBatch / update
  // ============================================================

  "index" should "create a missing index with a strict keyword mapping, then bulk-index the document" in {
    val (es, fake) = index {
      case ("GET", IndexUrl)                                       => IndexNotFound
      case ("PUT", IndexUrl)                                       => ok("""{"acknowledged":true}""")
      case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => BulkOk
    }

    es.index(doc) shouldBe Right(())

    val mapping = fake.sent("PUT", IndexUrl).head.json("mappings")
    mapping("dynamic") shouldBe ujson.Str("strict")
    mapping("properties") shouldBe ujson.Obj(
      "id"               -> ujson.Obj("type" -> "keyword"),
      "content"          -> ujson.Obj("type" -> "text", "analyzer" -> "standard"),
      "metadata"         -> ujson.Obj("type" -> "object", "enabled" -> false),
      "metadata_entries" -> ujson.Obj("type" -> "keyword"),
      "metadata_keys"    -> ujson.Obj("type" -> "keyword")
    )
    mapping("properties").obj.contains("embedding") shouldBe false

    val lines = fake.sent("POST", s"$IndexUrl/_bulk?refresh=wait_for").head.ndjson
    lines.head shouldBe ujson.Obj("index" -> ujson.Obj("_id" -> "doc-1"))
    lines(1) shouldBe ujson.Obj(
      "id"               -> "doc-1",
      "content"          -> "Scala on the JVM",
      "metadata"         -> ujson.Obj("lang" -> "en", "a.b" -> "dotted"),
      "metadata_entries" -> ujson.Arr("3:a.bdotted", "4:langen"),
      "metadata_keys"    -> ujson.Arr("a.b", "lang")
    )
  }

  it should "create the index with the analyzer it was given" in {
    val (es, fake) = index(
      {
        case ("GET", IndexUrl)                                       => IndexNotFound
        case ("PUT", IndexUrl)                                       => ok("""{"acknowledged":true}""")
        case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => BulkOk
      },
      analyzer = SearchTextAnalyzer.English
    )
    es.analyzer shouldBe SearchTextAnalyzer.English
    es.index(doc) shouldBe Right(())
    fake.sent("PUT", IndexUrl).head.json("mappings")("properties")("content")("analyzer") shouldBe ujson.Str("english")
  }

  it should "treat an index another writer created first as created" in {
    val (es, _) = index {
      case ("GET", IndexUrl) => IndexNotFound
      case ("PUT", IndexUrl) =>
        status(400, """{"error":{"type":"resource_already_exists_exception","reason":"index [keywords] exists"}}""")
      case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => BulkOk
    }
    es.index(doc) shouldBe Right(())
  }

  it should "report an index that could not be created" in {
    val (es, fake) = index {
      case ("GET", IndexUrl) => IndexNotFound
      case ("PUT", IndexUrl) =>
        status(400, """{"error":{"type":"illegal_argument_exception","reason":"no analyzer"}}""")
    }
    val error = es.index(doc).left.value
    error shouldBe a[ServiceError]
    error.message should include("create index")
    fake.requests.map(_.method) should not contain "POST"
  }

  it should "ask whether the index exists on every write, so one another process deleted is created again" in {
    val (es, fake) = index {
      case ("GET", IndexUrl)                                       => KeywordMapping
      case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => BulkOk
    }
    es.index(doc) shouldBe Right(())
    es.index(doc) shouldBe Right(())
    fake.sent("GET", IndexUrl).size shouldBe 2
  }

  it should "refuse an index that holds vectors, before writing to it" in {
    val vectors = ok(ujson.Obj("keywords" -> ElasticsearchQueries.indexDefinition(2, ElasticsearchSimilarity.Cosine)))
    val (es, fake) = index { case ("GET", IndexUrl) => vectors }

    val error = es.index(doc).left.value
    error shouldBe a[ConfigurationError]
    error.message should (include("holds vectors").and(include("withIndex")))
    fake.requests.map(_.method).distinct shouldBe Seq("GET")
    // and every read, as the index is never marked checked
    es.search("scala").left.value shouldBe a[ConfigurationError]
    es.count().left.value shouldBe a[ConfigurationError]
    es.get("doc-1").left.value shouldBe a[ConfigurationError]
    es.deleteByPrefix("doc").left.value shouldBe a[ConfigurationError]
    es.delete("doc-1").left.value shouldBe a[ConfigurationError]
    es.stats().left.value shouldBe a[ConfigurationError]
    // clear() too: the vector store's index is never deleted through a keyword index
    es.clear().left.value shouldBe a[ConfigurationError]
    fake.requests.map(_.method).distinct shouldBe Seq("GET")
  }

  "indexBatch" should "send nothing for no documents" in {
    val (es, fake) = index(PartialFunction.empty)
    es.indexBatch(Seq.empty) shouldBe Right(())
    fake.requests shouldBe empty
  }

  it should "send a large batch in requests of at most 500 documents, then refresh once" in {
    val (es, fake) = index {
      case ("POST", u) if u == s"$IndexUrl/_bulk" => BulkOk
      case ("POST", u) if u == s"$IndexUrl/_refresh" =>
        ok("""{"_shards":{"total":1,"successful":1,"failed":0}}""")
    }
    es.indexBatch((0 until 1200).map(i => KeywordDocument(s"d$i", s"text $i"))) shouldBe Right(())

    fake.sent("POST", s"$IndexUrl/_bulk").map(_.ndjson.size / 2) shouldBe Seq(500, 500, 200)
    fake.sent("POST", s"$IndexUrl/_refresh").size shouldBe 1
  }

  it should "not wait for a refresh when refreshOnWrite is off" in {
    val (es, fake) = index(
      { case ("POST", u) if u == s"$IndexUrl/_bulk" => BulkOk },
      config.withRefreshOnWrite(false)
    )
    es.indexBatch(Seq(doc, doc.copy(id = "doc-2"))) shouldBe Right(())
    fake.sent("POST", s"$IndexUrl/_bulk").size shouldBe 1
  }

  it should "report the documents a bulk request refused, naming them" in {
    val refused = ok(
      """{"errors":true,"items":[
        |{"index":{"_id":"doc-1","status":400,"error":{"type":"strict_dynamic_mapping_exception","reason":"no field [x]"}}},
        |{"index":{"_id":"doc-2","status":201}}]}""".stripMargin
    )
    val (es, _) = index { case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => refused }
    val error   = es.indexBatch(Seq(doc, doc.copy(id = "doc-2"))).left.value
    error shouldBe a[ProcessingError]
    error.message should (include("1 record(s)").and(include("'doc-1'")).and(include("no field [x]")))
  }

  "requests" should "start a new request before one would pass the byte limit, a large document going alone" in {
    val small = "x" * 10
    val large = "y" * (SearchKeywordStore.MaxRequestBytes.toInt + 1)
    SearchKeywordStore.requests(Seq(small, large, small)).toSeq shouldBe Seq(small, large, small)
    SearchKeywordStore.requests(Seq(small, small)).toSeq shouldBe Seq(small + small)
    SearchKeywordStore.requests(Seq.empty).toSeq shouldBe empty
  }

  "update" should "re-index the document in one write, never deleting it first" in {
    val (es, fake) = index { case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => BulkOk }
    es.update(doc) shouldBe Right(())
    fake.requests.map(r => (r.method, r.url)) shouldBe Seq(
      ("GET", IndexUrl),
      ("POST", s"$IndexUrl/_bulk?refresh=wait_for")
    )
    fake.requests.last.ndjson.head shouldBe ujson.Obj("index" -> ujson.Obj("_id" -> "doc-1"))
  }

  // ============================================================
  // search / searchWithHighlights
  // ============================================================

  "search" should "send a match query on the content with the filter beside it, and read hits best first" in {
    val (es, fake) = index {
      case ("POST", u) if u == s"$IndexUrl/_search" =>
        ok(
          searchResponse(
            hit("doc-2", 3.5, source("doc-2", "Scala Scala", "lang" -> "en")),
            hit("doc-1", 1.25, source("doc-1", "Scala on the JVM", "lang" -> "en"))
          )
        )
    }
    val results = es.search("scala AND \"jvm", 5, Some(MetadataFilter.Equals("lang", "en"))).value

    results.map(r => (r.id, r.content, r.score, r.metadata)) shouldBe Seq(
      ("doc-2", "Scala Scala", 3.5, Map("lang" -> "en")),
      ("doc-1", "Scala on the JVM", 1.25, Map("lang" -> "en"))
    )
    results.flatMap(_.highlights) shouldBe empty
    fake.sent("POST", s"$IndexUrl/_search").head.json shouldBe ujson.Obj(
      "query" -> ujson.Obj(
        "bool" -> ujson.Obj(
          "must"   -> ujson.Obj("match" -> ujson.Obj("content" -> ujson.Obj("query" -> "scala AND \"jvm"))),
          "filter" -> ujson.Arr(ujson.Obj("term" -> ujson.Obj("metadata_entries" -> "4:langen")))
        )
      ),
      "size" -> 5
    )
  }

  it should "filter on nothing without a filter" in {
    val (es, fake) = index { case ("POST", u) if u == s"$IndexUrl/_search" => ok(searchResponse()) }
    es.search("scala", 3) shouldBe Right(Seq.empty)
    fake.sent("POST", s"$IndexUrl/_search").head.json("query")("bool")("filter") shouldBe
      ujson.Arr(ujson.Obj("match_all" -> ujson.Obj()))
  }

  it should "check the index once, not before every read" in {
    val (es, fake) = index { case ("POST", u) if u == s"$IndexUrl/_search" => ok(searchResponse()) }
    es.search("a") shouldBe Right(Seq.empty)
    es.search("b") shouldBe Right(Seq.empty)
    fake.sent("GET", IndexUrl).size shouldBe 1
  }

  it should "score a hit without a score 0 and read a document written elsewhere by its _id" in {
    val bare    = ujson.Obj("_id" -> "outside", "_source" -> ujson.Obj("content" -> "text", "metadata" -> ujson.Obj()))
    val (es, _) = index { case ("POST", u) if u == s"$IndexUrl/_search" => ok(searchResponse(bare)) }
    es.search("text").value.map(r => (r.id, r.score)) shouldBe Seq(("outside", 0.0))
  }

  it should "read metadata values that are not strings as their JSON" in {
    val src     = ujson.Obj("id" -> "d", "content" -> "c", "metadata" -> ujson.Obj("n" -> 3, "nil" -> ujson.Null))
    val (es, _) = index { case ("POST", u) if u == s"$IndexUrl/_search" => ok(searchResponse(hit("d", 1, src))) }
    es.search("c").value.head.metadata shouldBe Map("n" -> "3", "nil" -> "")
  }

  it should "answer a blank query, or a topK of 0, with nothing and no request" in {
    val (es, fake) = index(PartialFunction.empty)
    es.search("   ") shouldBe Right(Seq.empty)
    es.search("scala", 0) shouldBe Right(Seq.empty)
    es.searchWithHighlights("", 5) shouldBe Right(Seq.empty)
    fake.requests shouldBe empty
  }

  it should "answer a missing index with nothing" in {
    val (es, _) = index {
      case ("GET", IndexUrl)                        => IndexNotFound
      case ("POST", u) if u == s"$IndexUrl/_search" => IndexNotFound
    }
    es.search("scala") shouldBe Right(Seq.empty)
  }

  it should "refuse a topK past the index's result window" in {
    val (es, fake) = index(PartialFunction.empty)
    es.search("scala", SearchKeywordStore.MaxTopK + 1).left.value shouldBe a[ValidationError]
    fake.requests shouldBe empty
  }

  it should "refuse a filter that compares numbers, as the vector store does" in {
    val (es, fake) = index(PartialFunction.empty)
    val error      = es.search("scala", 5, Some(MetadataFilter.Gt("rank", 1))).left.value
    error shouldBe a[ValidationError]
    error.message should include("Elasticsearch")
    fake.requests shouldBe empty
  }

  it should "report an unreadable response as a ProcessingError" in {
    val (es, _) = index { case ("POST", u) if u == s"$IndexUrl/_search" => ok("""{"hits":{"hits":[{"x":1}]}}""") }
    val error   = es.search("scala").left.value
    error shouldBe a[ProcessingError]
    error.message should include("search")
  }

  "searchWithHighlights" should "ask for one fragment marked with <b>, and return it" in {
    val (es, fake) = index {
      case ("POST", u) if u == s"$IndexUrl/_search" =>
        ok(searchResponse(hit("doc-1", 2.0, source("doc-1", "the scala compiler"), Seq("the <b>compiler</b>"))))
    }
    val results = es.searchWithHighlights("compiler", 5, 40, Some(MetadataFilter.HasKey("lang"))).value

    results.map(r => (r.id, r.highlights)) shouldBe Seq(("doc-1", Seq("the <b>compiler</b>")))
    val body = fake.sent("POST", s"$IndexUrl/_search").head.json
    body("highlight") shouldBe ujson.Obj(
      "pre_tags"  -> ujson.Arr("<b>"),
      "post_tags" -> ujson.Arr("</b>"),
      "fields" -> ujson.Obj(
        "content" -> ujson.Obj("fragment_size" -> 40, "number_of_fragments" -> 1, "no_match_size" -> 40)
      )
    )
    body("query")("bool")("filter") shouldBe ujson.Arr(ujson.Obj("term" -> ujson.Obj("metadata_keys" -> "lang")))
  }

  it should "refuse a snippet length that is not positive" in {
    val (es, fake) = index(PartialFunction.empty)
    es.searchWithHighlights("scala", 5, 0).left.value shouldBe a[ValidationError]
    fake.requests shouldBe empty
  }

  // ============================================================
  // get / delete / deleteBatch / deleteByPrefix
  // ============================================================

  "get" should "read a document by id, its id escaped in the URL" in {
    val url = s"$IndexUrl/_doc/a%20b%2Fc"
    val (es, fake) = index {
      case ("GET", u) if u == url =>
        ok(ujson.Obj("_id" -> "a b/c", "found" -> true, "_source" -> source("a b/c", "text", "k" -> "v")))
    }
    es.get("a b/c") shouldBe Right(Some(KeywordDocument("a b/c", "text", Map("k" -> "v"))))
    fake.sent("GET", url).size shouldBe 1
  }

  it should "answer a document or index that does not exist with None" in {
    val (es, _) = index {
      case ("GET", u) if u == s"$IndexUrl/_doc/gone" => status(404, """{"_id":"gone","found":false}""")
      case ("GET", u) if u == s"$IndexUrl/_doc/no"   => ok("""{"_id":"no","found":false}""")
    }
    es.get("gone") shouldBe Right(None)
    es.get("no") shouldBe Right(None)
  }

  "delete" should "bulk-delete the ids, tolerating those already gone" in {
    val gone = ok("""{"errors":true,"items":[{"delete":{"_id":"x","status":404,"error":{"reason":"not found"}}}]}""")
    val (es, fake) = index { case ("POST", u) if u == s"$IndexUrl/_bulk?refresh=wait_for" => gone }
    es.delete("x") shouldBe Right(())
    fake.requests.last.ndjson shouldBe Seq(ujson.Obj("delete" -> ujson.Obj("_id" -> "x")))
  }

  "deleteBatch" should "send nothing for no ids, or when the index does not exist" in {
    val (es, fake) = index { case ("GET", IndexUrl) => IndexNotFound }
    es.deleteBatch(Seq.empty) shouldBe Right(())
    fake.requests shouldBe empty
    es.deleteBatch(Seq("a", "b")) shouldBe Right(())
    fake.requests.map(_.method) shouldBe Seq("GET")
  }

  "deleteByPrefix" should "delete by a literal prefix query on the id and say how many" in {
    val url        = s"$IndexUrl/_delete_by_query?refresh=true"
    val (es, fake) = index { case ("POST", u) if u == url => ok("""{"deleted":2,"failures":[]}""") }
    es.deleteByPrefix("a_%") shouldBe Right(2L)
    fake.sent("POST", url).head.json shouldBe ujson.Obj(
      "query" -> ujson.Obj("prefix" -> ujson.Obj("id" -> ujson.Obj("value" -> "a_%")))
    )
  }

  it should "count nothing on a missing index, and report the failures a delete names" in {
    val url = s"$IndexUrl/_delete_by_query?refresh=true"
    val (missing, _) = index {
      case ("GET", IndexUrl)       => IndexNotFound
      case ("POST", u) if u == url => IndexNotFound
    }
    missing.deleteByPrefix("a") shouldBe Right(0L)

    val (failing, _) = index { case ("POST", u) if u == url => ok("""{"deleted":0,"failures":[{"cause":"busy"}]}""") }
    failing.deleteByPrefix("a").left.value.message should include("busy")
  }

  // ============================================================
  // count / clear / stats / close
  // ============================================================

  "count" should "count every document with _count, and 0 for a missing index" in {
    val (es, fake) = index { case ("POST", u) if u == s"$IndexUrl/_count" => ok("""{"count":7}""") }
    es.count() shouldBe Right(7L)
    fake.sent("POST", s"$IndexUrl/_count").head.json shouldBe ujson.Obj(
      "query" -> ujson.Obj("match_all" -> ujson.Obj())
    )

    val (missing, _) = index {
      case ("GET", IndexUrl)                       => IndexNotFound
      case ("POST", u) if u == s"$IndexUrl/_count" => IndexNotFound
    }
    missing.count() shouldBe Right(0L)
  }

  "clear" should "delete the index, a missing one too, and check the next index's layout again" in {
    val (es, fake) = index {
      case ("DELETE", IndexUrl)                     => ok("""{"acknowledged":true}""")
      case ("POST", u) if u == s"$IndexUrl/_search" => ok(searchResponse())
    }
    es.search("a") shouldBe Right(Seq.empty)
    es.clear() shouldBe Right(())
    es.search("a") shouldBe Right(Seq.empty)
    // the search's check, clear()'s own, and the next search's after it
    fake.sent("GET", IndexUrl).size shouldBe 3

    val (gone, _) = index { case ("DELETE", IndexUrl) => IndexNotFound }
    gone.clear() shouldBe Right(())

    val (missing, missingFake) = index { case ("GET", IndexUrl) => IndexNotFound }
    missing.clear() shouldBe Right(())
    missingFake.sent("DELETE", IndexUrl) shouldBe empty

    val (refused, _) = index { case ("DELETE", IndexUrl) => status(403, "denied") }
    refused.clear().left.value shouldBe a[AuthenticationError]
  }

  "stats" should "report the documents and the index's size on disk" in {
    val (es, _) = index {
      case ("POST", u) if u == s"$IndexUrl/_count" => ok("""{"count":3}""")
      case ("GET", u) if u == s"$IndexUrl/_stats/store" =>
        ok("""{"_all":{"primaries":{"store":{"size_in_bytes":4096}}}}""")
    }
    val stats = es.stats().value
    stats.totalDocuments shouldBe 3L
    stats.indexSizeBytes shouldBe Some(4096L)
  }

  it should "report an empty index when there is none" in {
    val (es, fake) = index { case ("GET", IndexUrl) => IndexNotFound }
    es.stats().value.totalDocuments shouldBe 0L
    fake.requests.size shouldBe 1
  }

  "close" should "close a client the index created, and never one passed in" in {
    val (es, fake) = index(PartialFunction.empty)
    es.close()
    fake.closed shouldBe false
  }

  // ============================================================
  // errors and construction
  // ============================================================

  "every operation" should "map 401 and 403 to AuthenticationError, 429 to RateLimitError, others to ServiceError" in {
    Seq(
      401 -> classOf[AuthenticationError],
      403 -> classOf[AuthenticationError],
      429 -> classOf[RateLimitError],
      503 -> classOf[ServiceError]
    ).foreach { case (code, expected) =>
      val (es, _) = index { case ("POST", u) if u == s"$IndexUrl/_search" => status(code, "nope") }
      withClue(code)(es.search("scala").left.value.getClass shouldBe expected)
    }
  }

  it should "never quote a credential the cluster echoes back" in {
    val cfg = config.withBaseUrl("https://es.example.com").withAuth(ElasticsearchAuth.ApiKey(Secret("my-key-123")))
    val url = "https://es.example.com/keywords"
    val (es, _) = index(
      {
        case ("GET", `url`) => KeywordMapping
        case ("POST", u) if u == s"$url/_search" =>
          status(500, EchoedCredentials.Text + " my-key-123")
      },
      cfg
    )
    val message = es.search("scala").left.value.formatted
    EchoedCredentials.leaked(message) shouldBe empty
    (message should not).include("my-key-123")
  }

  "apply" should "refuse a config validate refuses" in {
    ElasticsearchKeywordIndex(config.withIndex("Bad Index")).left.value shouldBe a[ConfigurationError]
    ElasticsearchKeywordIndex(
      config.withIndex("Bad Index"),
      new FakeElasticsearch(PartialFunction.empty)
    ).left.value shouldBe a[ConfigurationError]
  }

  it should "default to the standard analyzer, and local to an index of its own" in {
    val created = ElasticsearchKeywordIndex(config).value
    created.analyzer shouldBe SearchTextAnalyzer.Standard
    created.close()
    val local = ElasticsearchKeywordIndex.local().value
    local.config.index shouldBe "llm4s-keywords"
    local.config.index should not be ElasticsearchConfig.DefaultIndex
    local.close()
  }

  "SearchTextAnalyzer.named" should "take a built-in or custom analyzer's name, and refuse anything else" in {
    SearchTextAnalyzer.named("french").value.name shouldBe "french"
    SearchTextAnalyzer.named("my_synonyms-2").value.name shouldBe "my_synonyms-2"
    Seq("", "French", "1st", "a b", "x\"y").foreach(bad =>
      withClue(bad)(SearchTextAnalyzer.named(bad).left.value shouldBe a[ConfigurationError])
    )
  }
}
