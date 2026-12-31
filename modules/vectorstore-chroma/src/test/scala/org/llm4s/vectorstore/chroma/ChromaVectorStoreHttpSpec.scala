package org.llm4s.vectorstore.chroma

import org.llm4s.error.{
  AuthenticationError,
  NetworkError,
  ProcessingError,
  RateLimitError,
  ServiceError,
  TimeoutError,
  ValidationError
}
import org.llm4s.http.HttpResponse
import org.llm4s.security.Secret
import org.llm4s.testutil.EchoedCredentials
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter.*
import org.llm4s.vectorstore.VectorRecord
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

import FakeChroma.*

class ChromaVectorStoreHttpSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val Root           = "http://localhost:8000"
  private val CollectionsUrl = s"$Root/api/v2/tenants/default_tenant/databases/default_database/collections"
  private val CollectionUrl  = s"$CollectionsUrl/vectors"
  private val CollectionId   = "col-uuid-1"
  private val DataUrl        = s"$CollectionsUrl/$CollectionId"
  private val config         = ChromaConfig(collection = "vectors")

  private def store(
    respond: PartialFunction[(String, String), Result[HttpResponse]],
    cfg: ChromaConfig = config
  ): (ChromaVectorStore, FakeChroma) = {
    val fake = new FakeChroma(respond)
    (ChromaVectorStore(cfg, fake).value, fake)
  }

  private val sample   = VectorRecord("doc-1", Array(1f, 0f, 0f), Some("hello"), Map("lang" -> "en"))
  private val EmptyGet = ujson.Obj("ids" -> ujson.Arr(), "metadatas" -> ujson.Arr())

  // ============================================================
  // upsert / upsertBatch
  // ============================================================

  "upsert" should "create a missing collection with cosine space and upsert the record" in {
    val (chroma, fake) = store {
      case ("GET", CollectionUrl)                 => CollectionNotFound
      case ("POST", CollectionsUrl)               => ok(collectionJson(CollectionId, "vectors"))
      case ("POST", u) if u == s"$DataUrl/get"    => ok(EmptyGet)
      case ("POST", u) if u == s"$DataUrl/upsert" => ok("{}")
    }

    chroma.upsert(sample) shouldBe Right(())

    val create = fake.sent("POST", CollectionsUrl).head.json
    create("name").str shouldBe "vectors"
    create("get_or_create").bool shouldBe true
    create("metadata")("hnsw:space").str shouldBe "cosine"
    create("configuration")("hnsw")("space").str shouldBe "cosine"

    val metaRead = fake.sent("POST", s"$DataUrl/get").head.json
    metaRead("ids") shouldBe ujson.Arr("doc-1")
    metaRead("include") shouldBe ujson.Arr("metadatas")

    val body = fake.sent("POST", s"$DataUrl/upsert").head.json
    body("ids") shouldBe ujson.Arr("doc-1")
    body("documents") shouldBe ujson.Arr("hello")
    body("embeddings")(0).arr.map(_.num.toFloat) shouldBe Seq(1f, 0f, 0f)
    body("metadatas")(0)("lang").str shouldBe "en"
    body("metadatas")(0)(ChromaQueries.HasContentField).str shouldBe "1"
    body("metadatas")(0).obj.contains(ChromaQueries.SeqField) shouldBe true
  }

  it should "read existing metadata and send null for keys dropped on upsert" in {
    val (chroma, fake) = store {
      case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(3)))
      case ("POST", u) if u == s"$DataUrl/get" =>
        ok(
          ujson.Obj(
            "ids" -> ujson.Arr("doc-1", "doc-2"),
            "metadatas" -> ujson.Arr(
              ujson.Obj(
                "keep"                        -> "old",
                "drop"                        -> "bye",
                ChromaQueries.SeqField        -> 1,
                ChromaQueries.HasContentField -> "1"
              ),
              ujson.Null
            )
          )
        )
      case ("POST", u) if u == s"$DataUrl/upsert" => ok("{}")
    }

    val batch = Seq(
      VectorRecord("doc-1", Array(1f, 0f, 0f), Some("v2"), Map("keep" -> "new", "added" -> "1")),
      VectorRecord("doc-2", Array(0f, 1f, 0f), Some("fresh"), Map("k" -> "v")),
      VectorRecord("doc-1", Array(0f, 0f, 1f), Some("v3"), Map("added" -> "2"))
    )
    chroma.upsertBatch(batch) shouldBe Right(())

    val metaReq = fake.sent("POST", s"$DataUrl/get").head.json
    metaReq("ids") shouldBe ujson.Arr("doc-1", "doc-2")
    metaReq("include") shouldBe ujson.Arr("metadatas")

    val metas = fake.sent("POST", s"$DataUrl/upsert").head.json("metadatas").arr
    metas(0)("keep").str shouldBe "new"
    metas(0)("added").str shouldBe "1"
    metas(0)("drop") shouldBe ujson.Null
    metas(0).obj.contains(ChromaQueries.SeqField) shouldBe true

    metas(1)("k").str shouldBe "v"
    metas(1).obj.values.count(_ == ujson.Null) shouldBe 0

    metas(2)("added").str shouldBe "2"
    metas(2)("keep") shouldBe ujson.Null
    metas(2).obj.contains("drop") shouldBe false
  }

  it should "reuse an existing collection and send x-chroma-token when configured" in {
    val cfg = ChromaConfig(
      baseUrl = "https://api.trychroma.com",
      tenant = "acme",
      database = "prod",
      collection = "docs",
      authToken = Some(Secret("chroma-tok-123"))
    )
    val base = "https://api.trychroma.com/api/v2/tenants/acme/databases/prod/collections"
    val (chroma, fake) = store(
      {
        case ("GET", u) if u == s"$base/docs"          => ok(collectionJson("id-42", "docs", Some(3)))
        case ("POST", u) if u == s"$base/id-42/get"    => ok(EmptyGet)
        case ("POST", u) if u == s"$base/id-42/upsert" => ok("{}")
      },
      cfg
    )

    chroma.upsert(sample) shouldBe Right(())
    fake.sent("POST", base) shouldBe empty
    val upsertReq = fake.sent("POST", s"$base/id-42/upsert").head
    upsertReq.headers.get("x-chroma-token") shouldBe Some("chroma-tok-123")
  }

  it should "skip empty upsertBatch and reject dimension mismatches before sending" in {
    val (chroma, fake) = store { case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(3))) }

    chroma.upsertBatch(Seq.empty) shouldBe Right(())
    fake.requests shouldBe empty

    val badBatch = Seq(sample, VectorRecord("doc-2", Array(1f, 0f)))
    chroma.upsertBatch(badBatch).left.value shouldBe a[ValidationError]
    fake.sent("POST", s"$DataUrl/upsert") shouldBe empty

    val badDim = VectorRecord("doc-3", Array(1f, 0f, 0f, 0f))
    chroma.upsert(badDim).left.value shouldBe a[ValidationError]
    fake.sent("POST", s"$DataUrl/upsert") shouldBe empty
  }

  // ============================================================
  // search
  // ============================================================

  "search" should "return empty when collection does not exist or topK <= 0 or filter is Nothing" in {
    val (chroma, fake) = store { case ("GET", CollectionUrl) => CollectionNotFound }

    chroma.search(Array(1f, 0f, 0f), 0) shouldBe Right(Seq.empty)
    chroma.search(Array(1f, 0f, 0f), 5, Some(In("lang", Set.empty))) shouldBe Right(Seq.empty)
    fake.requests shouldBe empty

    chroma.search(Array(1f, 0f, 0f), 5) shouldBe Right(Seq.empty)
  }

  it should "send query_embeddings with where filter and convert cosine distance to (1 + cos) / 2" in {
    val (chroma, fake) = store {
      case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(3)))
      case ("POST", u) if u == s"$DataUrl/query" =>
        ok(
          ujson.Obj(
            "ids"       -> ujson.Arr(ujson.Arr("a", "b", "c")),
            "distances" -> ujson.Arr(ujson.Arr(0.0, 1.0, 2.0)),
            "documents" -> ujson.Arr(ujson.Arr("doc-a", "", "doc-c")),
            "metadatas" -> ujson.Arr(
              ujson.Arr(
                ujson.Obj("lang" -> "en", ChromaQueries.HasContentField -> "1", ChromaQueries.SeqField -> 1),
                ujson.Obj("lang" -> "en", ChromaQueries.HasContentField -> "0", ChromaQueries.SeqField -> 2),
                ujson.Obj("lang" -> "en", ChromaQueries.HasContentField -> "1", ChromaQueries.SeqField -> 3)
              )
            ),
            "embeddings" -> ujson.Arr(
              ujson.Arr(
                ujson.Arr(1.0, 0.0, 0.0),
                ujson.Arr(0.0, 1.0, 0.0),
                ujson.Arr(-1.0, 0.0, 0.0)
              )
            )
          )
        )
    }

    val hits = chroma.search(Array(1f, 0f, 0f), 3, Some(Equals("lang", "en"))).value
    val req  = fake.sent("POST", s"$DataUrl/query").head.json
    req("n_results").num.toInt shouldBe 3
    req("where") shouldBe ujson.Obj("lang" -> ujson.Obj("$eq" -> "en"))
    req("include") shouldBe ujson.Arr("documents", "metadatas", "distances", "embeddings")

    hits.map(_.record.id) shouldBe Seq("a", "b", "c")
    hits.map(_.score) shouldBe Seq(1.0, 0.5, 0.0)
    hits(0).record.content shouldBe Some("doc-a")
    hits(0).record.metadata shouldBe Map("lang" -> "en")
    hits(1).record.content shouldBe None
  }

  it should "refuse query vector dimension mismatches and unsupported filters" in {
    val (chroma, fake) = store { case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(3))) }

    chroma.search(Array(1f, 0f), 5).left.value shouldBe a[ValidationError]
    chroma.search(Array(1f, 0f, 0f), 5, Some(HasKey("lang"))).left.value shouldBe a[ValidationError]
    chroma.search(Array(1f, 0f, 0f), 5, Some(Contains("lang", "e"))).left.value shouldBe a[ValidationError]
    chroma.search(Array(1f, 0f, 0f), 5, Some(Gt("rank", 1.0))).left.value shouldBe a[ValidationError]
    fake.sent("POST", s"$DataUrl/query") shouldBe empty
  }

  // ============================================================
  // get / getBatch / list / count / stats
  // ============================================================

  "get and getBatch" should "return None/empty on missing collection and round-trip records" in {
    val (empty, _) = store { case ("GET", CollectionUrl) => CollectionNotFound }
    empty.get("x") shouldBe Right(None)
    empty.getBatch(Seq("x", "y")) shouldBe Right(Seq.empty)

    val (chroma, _) = store {
      case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(2)))
      case ("POST", u) if u == s"$DataUrl/get" =>
        ok(
          ujson.Obj(
            "ids"        -> ujson.Arr("x"),
            "documents"  -> ujson.Arr("text-x"),
            "metadatas"  -> ujson.Arr(ujson.Obj("k" -> "v", ChromaQueries.HasContentField -> "1")),
            "embeddings" -> ujson.Arr(ujson.Arr(0.5, 0.25))
          )
        )
    }

    val got = chroma.get("x").value.get
    got.id shouldBe "x"
    got.content shouldBe Some("text-x")
    got.metadata shouldBe Map("k" -> "v")
    got.embedding shouldBe Array(0.5f, 0.25f)
  }

  "count" should "use GET /count when unfiltered and page POST /get when filtered" in {
    val (chroma, fake) = store {
      case ("GET", CollectionUrl)               => ok(collectionJson(dimension = Some(2)))
      case ("GET", u) if u == s"$DataUrl/count" => ok("7")
      case ("POST", u) if u == s"$DataUrl/get" =>
        ok(ujson.Obj("ids" -> ujson.Arr("a", "b")))
    }

    chroma.count() shouldBe Right(7L)
    chroma.count(Some(Equals("lang", "en"))) shouldBe Right(2L)
    chroma.count(Some(In("lang", Set.empty))) shouldBe Right(0L)
    chroma.count(Some(HasKey("lang"))).left.value shouldBe a[ValidationError]

    fake.sent("POST", s"$DataUrl/get").head.json("where") shouldBe ujson.Obj("lang" -> ujson.Obj("$eq" -> "en"))
  }

  "list" should "page metadata first, sort by _llm4s_seq, and fetch full records only for the page" in {
    var getCalls = 0
    val (chroma, fake) = store {
      case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(2)))
      case ("POST", u) if u == s"$DataUrl/get" =>
        getCalls += 1
        if (getCalls == 1)
          ok(
            ujson.Obj(
              "ids" -> ujson.Arr("third", "first", "second"),
              "metadatas" -> ujson.Arr(
                ujson.Obj(ChromaQueries.SeqField -> 30, ChromaQueries.HasContentField -> "1"),
                ujson.Obj(ChromaQueries.SeqField -> 10, ChromaQueries.HasContentField -> "1"),
                ujson.Obj(ChromaQueries.SeqField -> 20, ChromaQueries.HasContentField -> "1")
              )
            )
          )
        else
          ok(
            ujson.Obj(
              "ids"       -> ujson.Arr("third", "second"),
              "documents" -> ujson.Arr("3", "2"),
              "metadatas" -> ujson.Arr(
                ujson.Obj(ChromaQueries.SeqField -> 30, ChromaQueries.HasContentField -> "1"),
                ujson.Obj(ChromaQueries.SeqField -> 20, ChromaQueries.HasContentField -> "1")
              ),
              "embeddings" -> ujson.Arr(ujson.Arr(1.0, 0.0), ujson.Arr(0.0, 1.0))
            )
          )
    }

    chroma.list(limit = 2, offset = 1).value.map(_.id) shouldBe Seq("second", "third")
    val reqs = fake.sent("POST", s"$DataUrl/get").map(_.json)
    reqs should have size 2
    reqs(0)("include") shouldBe ujson.Arr("metadatas")
    reqs(0).obj.contains("ids") shouldBe false
    reqs(1)("ids") shouldBe ujson.Arr("second", "third")
    reqs(1)("include") shouldBe ujson.Arr("documents", "metadatas", "embeddings")

    chroma.list(limit = 10, offset = -1).left.value shouldBe a[ValidationError]
    chroma.list(limit = 0, offset = 0) shouldBe Right(Seq.empty)
  }

  "stats" should "return zero stats when missing and total + dimension when present" in {
    val (empty, _) = store { case ("GET", CollectionUrl) => CollectionNotFound }
    empty.stats().value.totalRecords shouldBe 0L

    val (chroma, _) = store {
      case ("GET", CollectionUrl)               => ok(collectionJson(dimension = Some(3)))
      case ("GET", u) if u == s"$DataUrl/count" => ok("5")
    }
    val s = chroma.stats().value
    s.totalRecords shouldBe 5L
    s.dimensions shouldBe Set(3)
  }

  // ============================================================
  // deletes and clear
  // ============================================================

  "delete, deleteBatch, deleteByPrefix, deleteByFilter and clear" should "succeed on a missing collection" in {
    val (chroma, fake) = store {
      case ("GET", CollectionUrl)    => CollectionNotFound
      case ("DELETE", CollectionUrl) => CollectionNotFound
    }
    chroma.delete("a") shouldBe Right(())
    chroma.deleteBatch(Seq("a", "b")) shouldBe Right(())
    chroma.deleteByPrefix("a") shouldBe Right(0L)
    chroma.deleteByFilter(Equals("lang", "en")) shouldBe Right(0L)
    chroma.clear() shouldBe Right(())
    fake.sent("DELETE", CollectionUrl).size shouldBe 1
  }

  it should "delete matching ids and return exact counts for deleteByPrefix and deleteByFilter" in {
    val (chroma, fake) = store {
      case ("GET", CollectionUrl)                 => ok(collectionJson(dimension = Some(2)))
      case ("POST", u) if u == s"$DataUrl/get"    => ok(ujson.Obj("ids" -> ujson.Arr("doc-1", "doc-2", "other")))
      case ("POST", u) if u == s"$DataUrl/delete" => ok("{}")
      case ("DELETE", CollectionUrl)              => ok("{}")
    }

    chroma.delete("doc-1") shouldBe Right(())
    chroma.deleteByPrefix("doc-") shouldBe Right(2L)
    chroma.deleteByFilter(Equals("lang", "en")) shouldBe Right(3L)
    chroma.clear() shouldBe Right(())

    val deleteBodies = fake.sent("POST", s"$DataUrl/delete").map(_.json("ids").arr.map(_.str))
    deleteBodies(0) shouldBe Seq("doc-1")
    deleteBodies(1) shouldBe Seq("doc-1", "doc-2")
    deleteBodies(2) shouldBe Seq("doc-1", "doc-2", "other")
    fake.sent("DELETE", CollectionUrl).size shouldBe 1
    fake.sent("DELETE", DataUrl) shouldBe empty
  }

  // ============================================================
  // error mapping and redaction
  // ============================================================

  "error mapping" should "map 401/403, 429, dimension 400/422, 500 and transport errors cleanly" in {
    val (unauth, _) = store { case ("GET", CollectionUrl) =>
      status(401, """{"error":"AuthError","message":"denied"}""")
    }
    unauth.count().left.value shouldBe a[AuthenticationError]

    val (rate, _) = store { case ("GET", CollectionUrl) => status(429, "slow down") }
    rate.count().left.value shouldBe a[RateLimitError]

    val (serverErr, _) = store { case ("GET", CollectionUrl) =>
      status(500, EchoedCredentials.Text + " chroma-tok-123")
    }
    val err = serverErr.count().left.value
    err shouldBe a[ServiceError]
    EchoedCredentials.leaked(err.message) shouldBe empty

    val (netErr, _) = store { case ("GET", CollectionUrl) => Left(NetworkError("connection refused", None, Root)) }
    netErr.count().left.value shouldBe a[NetworkError]

    val (timeoutErr, _) = store { case ("GET", CollectionUrl) => Left(TimeoutError("timed out", 1.second, "count")) }
    timeoutErr.count().left.value shouldBe a[TimeoutError]

    val (forbidden, _) = store { case ("GET", CollectionUrl) => status(403, "forbidden") }
    forbidden.count().left.value shouldBe a[AuthenticationError]

    val (rateRetry, _) = store { case ("GET", CollectionUrl) =>
      Right(HttpResponse(429, "slow down", Map("retry-after" -> Seq("2"))))
    }
    rateRetry.count().left.value shouldBe a[RateLimitError]

    val (badJson, _) = store { case ("GET", CollectionUrl) => ok("not-json") }
    badJson.count().left.value shouldBe a[ProcessingError]

    val (badDim, _) = store {
      case ("GET", CollectionUrl) => ok(collectionJson())
      case ("POST", u) if u == s"$DataUrl/query" =>
        status(
          400,
          """{"error":"InvalidDimensionError","message":"Collection expecting embedding with dimension of 3, got 2"}"""
        )
    }
    badDim.search(Array(1f, 0f), 5).left.value shouldBe a[ValidationError]
  }

  "L2 and InnerProduct scoring" should "map distances to [0, 1] and handle NaN" in {
    val l2Cfg = ChromaConfig(collection = "vectors", distanceMetric = ChromaDistanceMetric.L2)
    val (l2, _) = store(
      {
        case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(2)))
        case ("POST", u) if u == s"$DataUrl/query" =>
          ok(
            ujson.Obj(
              "ids"        -> ujson.Arr(ujson.Arr("a", "b")),
              "distances"  -> ujson.Arr(ujson.Arr(0.0, 1.0)),
              "documents"  -> ujson.Arr(ujson.Arr("a", "b")),
              "metadatas"  -> ujson.Arr(ujson.Arr(ujson.Obj(), ujson.Obj())),
              "embeddings" -> ujson.Arr(ujson.Arr(ujson.Arr(1.0, 0.0), ujson.Arr(0.0, 1.0)))
            )
          )
      },
      l2Cfg
    )
    l2.search(Array(1f, 0f), 2).value.map(_.score) shouldBe Seq(1.0, 0.5)

    val ipCfg = ChromaConfig(collection = "vectors", distanceMetric = ChromaDistanceMetric.InnerProduct)
    val (ip, _) = store(
      {
        case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(2)))
        case ("POST", u) if u == s"$DataUrl/query" =>
          ok(
            ujson.Obj(
              "ids"        -> ujson.Arr(ujson.Arr("a", "b")),
              "distances"  -> ujson.Arr(ujson.Arr(0.0, ujson.Null)),
              "documents"  -> ujson.Arr(ujson.Arr("a", "b")),
              "metadatas"  -> ujson.Arr(ujson.Arr(ujson.Obj(), ujson.Obj())),
              "embeddings" -> ujson.Arr(ujson.Arr(ujson.Arr(1.0, 0.0), ujson.Arr(0.0, 1.0)))
            )
          )
      },
      ipCfg
    )
    ip.search(Array(1f, 0f), 2).value.map(_.score) shouldBe Seq(1.0, 0.0)
  }

  it should "score using configuration_json.hnsw.space, falling back to metadata.hnsw:space" in {
    def queryResp: Result[HttpResponse] =
      ok(
        ujson.Obj(
          "ids"        -> ujson.Arr(ujson.Arr("a", "b")),
          "distances"  -> ujson.Arr(ujson.Arr(0.0, 1.0)),
          "documents"  -> ujson.Arr(ujson.Arr("a", "b")),
          "metadatas"  -> ujson.Arr(ujson.Arr(ujson.Obj(), ujson.Obj())),
          "embeddings" -> ujson.Arr(ujson.Arr(ujson.Arr(1.0, 0.0), ujson.Arr(0.0, 1.0)))
        )
      )

    val (fromConfigJson, _) = store {
      case ("GET", CollectionUrl)                => ok(collectionJson(dimension = Some(2), space = Some("l2")))
      case ("POST", u) if u == s"$DataUrl/query" => queryResp
    }
    // config defaults to Cosine (score at distance 1.0 would be 0.5 either way); test distance 3.0 where l2=0.25, cosine=0.0
    val (fromConfigJsonDist3, _) = store {
      case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(2), space = Some("l2")))
      case ("POST", u) if u == s"$DataUrl/query" =>
        ok(
          ujson.Obj(
            "ids"        -> ujson.Arr(ujson.Arr("a")),
            "distances"  -> ujson.Arr(ujson.Arr(3.0)),
            "documents"  -> ujson.Arr(ujson.Arr("a")),
            "metadatas"  -> ujson.Arr(ujson.Arr(ujson.Obj())),
            "embeddings" -> ujson.Arr(ujson.Arr(ujson.Arr(1.0, 0.0)))
          )
        )
    }
    fromConfigJson.search(Array(1f, 0f), 2).value.map(_.score) shouldBe Seq(1.0, 0.5)
    fromConfigJsonDist3.search(Array(1f, 0f), 1).value.map(_.score) shouldBe Seq(0.25)

    val (fromMetadata, _) = store {
      case ("GET", CollectionUrl) => ok(collectionJson(dimension = Some(2), metadataSpace = Some("l2")))
      case ("POST", u) if u == s"$DataUrl/query" =>
        ok(
          ujson.Obj(
            "ids"        -> ujson.Arr(ujson.Arr("a")),
            "distances"  -> ujson.Arr(ujson.Arr(3.0)),
            "documents"  -> ujson.Arr(ujson.Arr("a")),
            "metadatas"  -> ujson.Arr(ujson.Arr(ujson.Obj())),
            "embeddings" -> ujson.Arr(ujson.Arr(ujson.Arr(1.0, 0.0)))
          )
        )
    }
    fromMetadata.search(Array(1f, 0f), 1).value.map(_.score) shouldBe Seq(0.25)

    val (configOverridesMetadata, _) = store {
      case ("GET", CollectionUrl) =>
        ok(collectionJson(dimension = Some(2), space = Some("cosine"), metadataSpace = Some("l2")))
      case ("POST", u) if u == s"$DataUrl/query" =>
        ok(
          ujson.Obj(
            "ids"        -> ujson.Arr(ujson.Arr("a")),
            "distances"  -> ujson.Arr(ujson.Arr(3.0)),
            "documents"  -> ujson.Arr(ujson.Arr("a")),
            "metadatas"  -> ujson.Arr(ujson.Arr(ujson.Obj())),
            "embeddings" -> ujson.Arr(ujson.Arr(ujson.Arr(1.0, 0.0)))
          )
        )
    }
    configOverridesMetadata.search(Array(1f, 0f), 1).value.map(_.score) shouldBe Seq(0.0)
  }

  it should "score using configuration_json.spann.space when hnsw is null" in {
    val cloudCollection = ujson.Obj(
      "id"                 -> CollectionId,
      "name"               -> "vectors",
      "dimension"          -> 2,
      "configuration_json" -> ujson.Obj("hnsw" -> ujson.Null, "spann" -> ujson.Obj("space" -> "l2"))
    )
    val (cloud, _) = store {
      case ("GET", CollectionUrl) => ok(cloudCollection)
      case ("POST", u) if u == s"$DataUrl/query" =>
        ok(
          ujson.Obj(
            "ids"        -> ujson.Arr(ujson.Arr("a", "b")),
            "distances"  -> ujson.Arr(ujson.Arr(2.0, 41.0)),
            "documents"  -> ujson.Arr(ujson.Arr("a", "b")),
            "metadatas"  -> ujson.Arr(ujson.Arr(ujson.Obj(), ujson.Obj())),
            "embeddings" -> ujson.Arr(ujson.Arr(ujson.Arr(1.0, 0.0), ujson.Arr(0.0, 1.0)))
          )
        )
    }

    val scores = cloud.search(Array(1f, 0f), 2).value.map(_.score)
    scores(0) shouldBe (1.0 / 3.0) +- 1e-6
    scores(1) shouldBe (1.0 / 42.0) +- 1e-6
  }

  "chunking and edge cases" should "split upsertBatch/getBatch/deleteBatch at 300, cap byte size, and encode short floats" in {
    val (chroma, fake) = store {
      case ("GET", CollectionUrl)                 => ok(collectionJson(dimension = Some(2)))
      case ("POST", u) if u == s"$DataUrl/upsert" => ok("{}")
      case ("POST", u) if u == s"$DataUrl/get"    => ok(EmptyGet)
      case ("POST", u) if u == s"$DataUrl/delete" => ok("{}")
    }

    val recs = (0 until 301).map(i => VectorRecord(s"r$i", Array(0.1f, 0.2f)))
    chroma.upsertBatch(recs) shouldBe Right(())
    val upsertReqs = fake.sent("POST", s"$DataUrl/upsert")
    upsertReqs.size shouldBe 2
    upsertReqs.head.body should include("[0.1,0.2]")
    (upsertReqs.head.body should not).include("0.10000000149011612")

    val getsAfterUpsert = fake.sent("POST", s"$DataUrl/get").size
    getsAfterUpsert shouldBe 2

    val ids = (0 until 301).map(i => s"r$i")
    chroma.getBatch(ids) shouldBe Right(Seq.empty)
    fake.sent("POST", s"$DataUrl/get").size shouldBe getsAfterUpsert + 2

    chroma.deleteBatch(ids) shouldBe Right(())
    fake.sent("POST", s"$DataUrl/delete").size shouldBe 2

    // Byte-size chunking splits before maxItems when payload exceeds maxBytes, keeping oversized single records alone.
    val smallRec = ChromaVectorStore.EncodedRecord("\"a\"", "[0.1]", "\"\"", "{}")
    val bigRec   = ChromaVectorStore.EncodedRecord("\"b\"", "[0.1]", "\"" + ("x" * 200) + "\"", "{}")
    val byBytes = ChromaVectorStore.chunkEncodedRecords(
      Seq(smallRec, smallRec, bigRec, smallRec),
      maxItems = 300,
      maxBytes = ChromaVectorStore.UpsertEnvelopeBytes + smallRec.byteSize * 2
    )
    byBytes.map(_.size) shouldBe Vector(2, 1, 1)

    chroma.upsert(VectorRecord("bad-meta", Array(1f, 0f), metadata = Map("_llm4s_seq" -> "1"))).left.value shouldBe a[
      ValidationError
    ]
    chroma
      .upsert(VectorRecord("bad-chroma-doc", Array(1f, 0f), metadata = Map("chroma:document" -> "x")))
      .left
      .value shouldBe a[ValidationError]
    chroma.upsert(VectorRecord("bad-nan", Array(Float.NaN, 0f))).left.value shouldBe a[ValidationError]
    chroma.search(Array(Float.PositiveInfinity, 0f), 5).left.value shouldBe a[ValidationError]
    chroma.search(Array(1f, 0f), 5, Some(Equals("_llm4s_has_content", "0"))).left.value shouldBe a[ValidationError]
    chroma.deleteBatch(Seq.empty) shouldBe Right(())
    chroma.deleteByFilter(In("lang", Set.empty)) shouldBe Right(0L)
    chroma.list(limit = 5, offset = 0, filter = Some(In("lang", Set.empty))) shouldBe Right(Seq.empty)
    chroma.list(limit = 5, offset = 0, filter = Some(Equals("lang", "en"))) shouldBe Right(Seq.empty)
    chroma.search(Array.emptyFloatArray, 5).left.value shouldBe a[ValidationError]
    chroma.close()
    fake.closed shouldBe false
  }

  "ChromaVectorStore.local" should "construct and close a store with its own HTTP client" in {
    val local = ChromaVectorStore.local("llm4s-test-local").value
    local.close()
  }
}
