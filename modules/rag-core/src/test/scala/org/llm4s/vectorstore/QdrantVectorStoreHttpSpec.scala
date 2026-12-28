package org.llm4s.vectorstore

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalamock.scalatest.MockFactory
import org.llm4s.http.{ HttpResponse, StubbedHttpCalls }
import org.llm4s.security.Secret

import scala.concurrent.duration.FiniteDuration

/**
 * Unit tests for QdrantVectorStore HTTP methods.
 *
 * Tests the HTTP helper methods (httpGet, httpPost, httpPut, httpDelete, handleResponse)
 * indirectly through public API methods with a mocked HTTP client.
 */
class QdrantVectorStoreHttpSpec extends AnyFlatSpec with Matchers with MockFactory {

  private val testUrl        = "http://localhost:6333"
  private val testCollection = "test_collection"
  private val collectionsUrl = s"$testUrl/collections/$testCollection"
  private val pointsUrl      = s"$collectionsUrl/points"

  // Qdrant only accepts an unsigned integer or a UUID as a point ID, so a record ID like
  // "test-1" reaches it as a UUID derived from that string, with the record's own ID carried
  // in the payload. Spelled out as a literal rather than recomputed, so that a change to the
  // derivation - which would orphan every point already written - shows up as a test failure.
  private val testPointId  = "0d75226c-b7a2-849e-8abb-9be195dca8ec"
  private val testPointUrl = s"$pointsUrl/$testPointId?with_payload=true&with_vector=true"

  // Helper to create a mock HTTP client
  private def createMockClient(): StubbedHttpCalls = stub[StubbedHttpCalls]

  // Helper to create HttpResponse
  private def httpResponse(statusCode: Int, body: String): HttpResponse =
    HttpResponse(statusCode, body, Map.empty)

  private val testConfig = QdrantVectorStore.Config(
    host = "localhost",
    port = 6333,
    collectionName = testCollection
  )

  // Helper to create a QdrantVectorStore with mocked HTTP client
  private def createStore(mockClient: StubbedHttpCalls): QdrantVectorStore = {
    // Mock the initial collection check in ensureCollection()
    (mockClient.onGet _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(404, "Not found")))
    // A new collection gets an integer index on the write sequence, which `list` orders by (#3025)
    (mockClient.onPut _)
      .when(s"$collectionsUrl/index?wait=true", *, *, *)
      .returns(Right(httpResponse(200, """{"result": {"status": "completed"}}""")))

    QdrantVectorStore(testConfig, mockClient) match {
      case Right(store) => store
      case Left(err)    => fail(s"Failed to create store: ${err.formatted}")
    }
  }

  "A store with an API key" should "send the real key in the api-key header" in {
    val mockClient = createMockClient()
    (mockClient.onGet _)
      .when(collectionsUrl, Map("api-key" -> "qdrant-key-real-1"), *, *)
      .returns(Right(httpResponse(404, "Not found")))

    QdrantVectorStore(testConfig.copy(apiKey = Some(Secret("qdrant-key-real-1"))), mockClient).isRight shouldBe true
  }

  // ============================================================
  // httpGet tests (via get, stats methods)
  // ============================================================

  "httpGet via get method" should "handle successful response (200 OK)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    val responseJson = """{
      "result": {
        "id": "test-1",
        "vector": [0.1, 0.2, 0.3],
        "payload": {
          "content": "Test content",
          "meta_type": "document"
        }
      }
    }"""

    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Right(httpResponse(200, responseJson)))

    val result = store.get("test-1")
    result.isRight shouldBe true
    result.toOption.flatten.map(_.id) shouldBe Some("test-1")
  }

  it should "report a 404 as an absent record, not as an error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Right(httpResponse(404, "Not found")))

    // Qdrant 404s for a point that does not exist, and for a collection not created yet.
    // `get` returns an Option precisely so that absence has somewhere to go other than Left.
    store.get("test-1") shouldBe Right(None)
  }

  it should "handle 500 Internal Server Error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Right(httpResponse(500, "Internal server error")))

    val result = store.get("test-1")
    result.isLeft shouldBe true
    result.left.map { error =>
      error.formatted should include("500")
      error.formatted should include("Internal server error")
    }
  }

  it should "redact credentials echoed in an error body (#1674)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Right(httpResponse(500, org.llm4s.testutil.EchoedCredentials.Text)))

    val error = store.get("test-1").left.toOption.get.formatted
    error should include("[REDACTED]")
    org.llm4s.testutil.EchoedCredentials.leaked(error) shouldBe empty
  }

  it should "handle other HTTP errors (403 Forbidden)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Right(httpResponse(403, "Forbidden")))

    val result = store.get("test-1")
    result.isLeft shouldBe true
    result.left.map { error =>
      error.formatted should include("403")
      error.formatted should include("Forbidden")
    }
  }

  it should "handle HTTP client exceptions" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Left(org.llm4s.error.NetworkError("Connection timeout", None, "http://localhost:6333")))

    val result = store.get("test-1")
    result.isLeft shouldBe true
    result.left.map { error =>
      error.formatted should include("HTTP GET failed")
      error.formatted should include("Connection timeout")
    }
  }

  "httpGet via stats method" should "handle successful response" in {
    val mockClient = createMockClient()

    // Mock the collection check in ensureCollection (constructor)
    (mockClient.onGet _)
      .when(collectionsUrl, *, *, *)
      .returns(
        Right(
          httpResponse(
            200,
            """{
      "result": {
        "vectors_count": 42,
        "points_count": 42,
        "config": {
          "params": {
            "vectors": {
              "size": 3
            }
          }
        }
      }
    }"""
          )
        )
      )
      .anyNumberOfTimes()

    val store = createStore(mockClient)

    val result = store.stats()
    result match {
      case Right(stats) =>
        stats.totalRecords shouldBe 42
        stats.dimensions shouldBe Set(3)
      case Left(err) => fail(s"Expected Right but got Left: ${err.formatted}")
    }
  }

  // ============================================================
  // Point ID mapping
  // ============================================================

  "point IDs" should "be sent to Qdrant as a UUID, with the record ID kept in the payload" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // The store creates the collection first, since the mocked existence check 404s.
    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": "ok"}""")))
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Right(httpResponse(200, """{"result": "ok"}""")))

    store.upsert(VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f), Some("Test content"))) shouldBe Right(())

    (mockClient.onPut _).verify(
      // Guard on the URL first: the collection-creation PUT above carries no points array.
      where { (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        url == s"$pointsUrl?wait=true" && {
          val point = ujson.read(body)("points").arr.head
          point("id").str == testPointId && point("payload")("llm4s_id").str == "test-1"
        }
      }
    )
  }

  it should "pass a record ID that is already a UUID through unchanged" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)
    val uuid       = "123e4567-e89b-12d3-a456-426614174000"

    (mockClient.onGet _)
      .when(s"$pointsUrl/$uuid?with_payload=true&with_vector=true", *, *, *)
      .returns(Right(httpResponse(404, "Not found")))

    // Reaching the stub at all is the assertion: an unmapped URL would not match it.
    store.get(uuid) shouldBe Right(None)
  }

  it should "keep a caller-supplied UUID clear of the derived ID it looks like" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // The derivation is public, so a caller can supply the UUID that "test-1" maps to as a
    // record ID in its own right. The two records must not end up on the same point.
    val literalUuidRecord = testPointId
    val itsPoint          = QdrantVectorStore.derivedPointId(literalUuidRecord)
    itsPoint should not be testPointId

    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(
        Right(
          httpResponse(
            200,
            s"""{"result": {"id": "$testPointId", "vector": [0.1],
                                     "payload": {"llm4s_id": "test-1"}}}"""
          )
        )
      )
    (mockClient.onGet _)
      .when(s"$pointsUrl/$itsPoint?with_payload=true&with_vector=true", *, *, *)
      .returns(
        Right(
          httpResponse(
            200,
            s"""{"result": {"id": "$itsPoint", "vector": [0.2],
                                     "payload": {"llm4s_id": "$literalUuidRecord"}}}"""
          )
        )
      )

    store.get("test-1").toOption.flatten.map(_.id) shouldBe Some("test-1")
    store.get(literalUuidRecord).toOption.flatten.map(_.id) shouldBe Some(literalUuidRecord)
  }

  it should "be read back from the payload rather than from the point ID" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    val responseJson = """{
      "result": {
        "id": "0d75226c-b7a2-849e-8abb-9be195dca8ec",
        "vector": [0.1, 0.2, 0.3],
        "payload": {
          "llm4s_id": "test-1",
          "content": "Test content"
        }
      }
    }"""

    (mockClient.onGet _).when(testPointUrl, *, *, *).returns(Right(httpResponse(200, responseJson)))

    store.get("test-1").toOption.flatten.map(_.id) shouldBe Some("test-1")
  }

  it should "fall back to the point ID for a point written without one" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // A point put there by something other than llm4s carries no `llm4s_id`, and Qdrant's
    // other legal ID form is an integer rather than a string.
    (mockClient.onPost _)
      .when(s"$pointsUrl/search", *, *, *)
      .returns(
        Right(
          httpResponse(
            200,
            """{"result": [{ "id": 7, "score": 0.5, "vector": [0.1], "payload": { "content": "foreign" } }]}"""
          )
        )
      )

    store.search(Array(0.1f), topK = 1).toOption.flatMap(_.headOption).map(_.record.id) shouldBe Some("7")
  }

  it should "degrade to the raw JSON for a point ID that is neither string nor integer" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // Not something Qdrant should ever send. Reading it as text keeps a malformed response
    // from throwing inside what is otherwise a total read path.
    (mockClient.onPost _)
      .when(s"$pointsUrl/search", *, *, *)
      .returns(
        Right(httpResponse(200, """{"result": [{ "id": null, "score": 0.5, "vector": [0.1], "payload": {} }]}"""))
      )

    store.search(Array(0.1f), topK = 1).toOption.flatMap(_.headOption).map(_.record.id) shouldBe Some("null")
  }

  it should "be sent as derived UUIDs when deleting a batch" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPost _)
      .when(s"$pointsUrl/delete?wait=true", *, *, *)
      .returns(Right(httpResponse(200, """{"result": "ok"}""")))

    store.deleteBatch(Seq("test-1", "test-2")) shouldBe Right(())

    (mockClient.onPost _).verify(
      where { (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        url == s"$pointsUrl/delete?wait=true" &&
        ujson.read(body)("points").arr.map(_.str).toSeq ==
          Seq(testPointId, QdrantVectorStore.derivedPointId("test-2"))
      }
    )
  }

  // ============================================================
  // Reads of a store that does not exist yet
  // ============================================================

  "a read of a collection that does not exist" should "count zero rather than fail" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // `clear()` deletes the collection outright and the next upsert recreates it, so an
    // empty store legitimately 404s.
    (mockClient.onPost _).when(s"$pointsUrl/count", *, *, *).returns(Right(httpResponse(404, "Not found")))

    store.count() shouldBe Right(0L)
  }

  it should "search and list as empty rather than fail" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPost _).when(s"$pointsUrl/search", *, *, *).returns(Right(httpResponse(404, "Not found")))
    (mockClient.onPost _).when(s"$pointsUrl/scroll", *, *, *).returns(Right(httpResponse(404, "Not found")))

    store.search(Array(0.1f, 0.2f, 0.3f), topK = 5) shouldBe Right(Seq.empty)
    store.list(limit = 10, offset = 0) shouldBe Right(Seq.empty)
  }

  it should "report no dimensions for a collection configured with named vectors" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // Named-vector collections nest each vector's size under its name, so there is no single
    // dimension to report.
    val namedVectors = """{
      "result": {
        "points_count": 3,
        "config": { "params": { "vectors": { "title": { "size": 4, "distance": "Cosine" } } } }
      }
    }"""

    val freshClient = stub[StubbedHttpCalls]
    (freshClient.onGet _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, namedVectors)))
    val namedStore = QdrantVectorStore(testConfig, freshClient) match {
      case Right(s)  => s
      case Left(err) => fail(s"Failed to create store: ${err.formatted}")
    }

    namedStore.stats() shouldBe Right(VectorStoreStats(totalRecords = 3L, dimensions = Set.empty, sizeBytes = None))
    store.stats().isRight shouldBe true
  }

  it should "report a zero-record store rather than fail" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // The store's constructor already stubs this URL as a 404.
    store.stats() shouldBe Right(VectorStoreStats(totalRecords = 0L, dimensions = Set.empty, sizeBytes = None))
  }

  // ============================================================
  // deleteByPrefix
  // ============================================================

  "deleteByPrefix" should "match on the record ID and delete by the ID Qdrant gave it" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // No `next_page_offset`, so one page ends the scroll. The integer ID is what a point
    // written by another tool looks like; the record ID still comes from the payload.
    val scrollJson = """{
      "result": {
        "points": [
          { "id": 7, "payload": { "llm4s_id": "doc-1" } },
          { "id": "0d75226c-b7a2-849e-8abb-9be195dca8ec", "payload": { "llm4s_id": "other-1" } }
        ]
      }
    }"""

    (mockClient.onPost _).when(s"$pointsUrl/scroll", *, *, *).returns(Right(httpResponse(200, scrollJson)))
    (mockClient.onPost _)
      .when(s"$pointsUrl/delete?wait=true", *, *, *)
      .returns(Right(httpResponse(200, """{"result": "ok"}""")))

    store.deleteByPrefix("doc-") shouldBe Right(1L)

    (mockClient.onPost _).verify(
      where { (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        url == s"$pointsUrl/delete?wait=true" && ujson.read(body)("points") == ujson.Arr(ujson.Num(7))
      }
    )
  }

  // ============================================================
  // httpPost tests (via search, count, getBatch methods)
  // ============================================================

  "httpPost via search method" should "handle successful response (200 OK)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    val searchResponseJson = """{
      "result": [
        {
          "id": "test-1",
          "score": 0.95,
          "vector": [0.1, 0.2, 0.3],
          "payload": {
            "content": "Test content"
          }
        }
      ]
    }"""

    (mockClient.onPost _).when(s"$pointsUrl/search", *, *, *).returns(Right(httpResponse(200, searchResponseJson)))

    val result = store.search(Array(0.1f, 0.2f, 0.3f), topK = 1)
    result match {
      case Right(scored) =>
        scored should have size 1
        scored.headOption match {
          // Qdrant's cosine 0.95 is (1 + 0.95) / 2 on the shared scale (#3006)
          case Some(r) => r.score shouldBe 0.975 +- 1e-9
          case None    => fail("Expected at least one result but got empty list")
        }
      case Left(err) => fail(s"Expected Right but got Left: ${err.formatted}")
    }
  }

  it should "handle 400 Bad Request error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPost _)
      .when(s"$pointsUrl/search", *, *, *)
      .returns(Right(httpResponse(400, "Bad Request: Invalid vector dimensions")))

    val result = store.search(Array(0.1f, 0.2f), topK = 1)
    result.isLeft shouldBe true
    result.left.map { error =>
      error.formatted should include("400")
      error.formatted should include("Bad Request")
    }
  }

  it should "handle 500 Internal Server Error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPost _).when(s"$pointsUrl/search", *, *, *).returns(Right(httpResponse(500, "Internal server error")))

    val result = store.search(Array(0.1f, 0.2f, 0.3f), topK = 1)
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("500"))
  }

  it should "handle HTTP client exceptions" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPost _)
      .when(s"$pointsUrl/search", *, *, *)
      .returns(Left(org.llm4s.error.NetworkError("Network error", None, "http://localhost:6333")))

    val result = store.search(Array(0.1f, 0.2f, 0.3f), topK = 1)
    result.isLeft shouldBe true
    result.left.map { error =>
      error.formatted should include("HTTP POST failed")
      error.formatted should include("Network error")
    }
  }

  "httpPost via count method" should "handle successful response" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    val countResponseJson = """{
      "result": {
        "count": 42
      }
    }"""

    (mockClient.onPost _).when(s"$pointsUrl/count", *, *, *).returns(Right(httpResponse(200, countResponseJson)))

    val result = store.count()
    result shouldBe Right(42L)
  }

  it should "handle error responses" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPost _).when(s"$pointsUrl/count", *, *, *).returns(Right(httpResponse(503, "Service unavailable")))

    val result = store.count()
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("503"))
  }

  "A metadata filter" should "quote the key, so a key holding a dot is one key, not a nested path (#3167)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)
    (mockClient.onPost _)
      .when(s"$pointsUrl/count", *, *, *)
      .returns(Right(httpResponse(200, """{"result":{"count":1}}""")))

    store.count(Some(MetadataFilter.Equals("a.b", "x").and(MetadataFilter.HasKey("ns:k[0]")))) shouldBe Right(1L)

    (mockClient.onPost _).verify(
      where { (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        url == s"$pointsUrl/count" && {
          val must = ujson.read(body)("filter")("must").arr
          must(0)("must")(0)("key").str == "\"meta_a.b\"" &&
          must(1)("must_not")(0)("is_empty")("key").str == "\"meta_ns:k[0]\""
        }
      }
    )
  }

  it should "be refused, without a request, on a key holding a quote or a backslash" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    store.count(Some(MetadataFilter.Equals("say \"hi\"", "x"))).left.toOption.get shouldBe
      a[org.llm4s.error.ValidationError]
    store.search(Array(1f), 5, Some(MetadataFilter.HasKey("C:\\path"))).isLeft shouldBe true
    store.deleteByFilter(MetadataFilter.Not(MetadataFilter.In("a\\b", Set("x")))).isLeft shouldBe true
    (mockClient.onPost _).verify(*, *, *, *).never()
  }

  it should "refuse a range, time, integer or list filter, without a request, rather than run it without the condition" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    store.count(Some(MetadataFilter.Gt("rank", 9))).left.toOption.get shouldBe a[org.llm4s.error.ValidationError]
    store.search(Array(1f), 5, Some(MetadataFilter.Not(MetadataFilter.Lte("rank", 9)))).isLeft shouldBe true
    store.deleteByFilter(MetadataFilter.between("rank", 1, 9)).isLeft shouldBe true

    Seq[MetadataFilter](
      MetadataFilter.after("at", java.time.Instant.EPOCH),
      MetadataFilter.CompareInteger("rank", MetadataFilter.Comparison.Gt, 9),
      MetadataFilter.ContainsAny("tags", Set("scala")),
      MetadataFilter.ContainsAll("tags", Set.empty)
    ).foreach { typed =>
      store.count(Some(typed)).left.toOption.get shouldBe a[org.llm4s.error.ValidationError]
      store.search(Array(1f), 5, Some(MetadataFilter.Not(typed))).isLeft shouldBe true
      store.deleteByFilter(typed).isLeft shouldBe true
    }
    (mockClient.onPost _).verify(*, *, *, *).never()
  }

  "httpPost via getBatch method" should "handle successful response" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    val getBatchResponseJson = """{
      "result": [
        {
          "id": "test-1",
          "vector": [0.1, 0.2],
          "payload": {"content": "Content 1"}
        },
        {
          "id": "test-2",
          "vector": [0.3, 0.4],
          "payload": {"content": "Content 2"}
        }
      ]
    }"""

    (mockClient.onPost _).when(pointsUrl, *, *, *).returns(Right(httpResponse(200, getBatchResponseJson)))

    val result = store.getBatch(Seq("test-1", "test-2"))
    result match {
      case Right(records) => records should have size 2
      case Left(err)      => fail(s"Expected Right but got Left: ${err.formatted}")
    }
  }

  // ============================================================
  // httpPut tests (via upsert method)
  // ============================================================

  "httpPut via upsert method" should "handle successful response (200 OK)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // Mock collection creation PUT
    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    // Mock successful PUT for upsert
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Right(httpResponse(200, """{"result": "ok"}""")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f), Some("Test content"))
    val result = store.upsert(record)
    result shouldBe Right(())
  }

  it should "handle 201 Created response" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Right(httpResponse(201, """{"result": "created"}""")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f))
    val result = store.upsert(record)
    result shouldBe Right(())
  }

  it should "handle 204 No Content response" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _).when(s"$pointsUrl?wait=true", *, *, *).returns(Right(httpResponse(204, "")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f))
    val result = store.upsert(record)
    result shouldBe Right(())
  }

  it should "handle 400 Bad Request error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Right(httpResponse(400, "Bad Request: Invalid vector size")))

    val record = VectorRecord("test-1", Array(0.1f))
    val result = store.upsert(record)
    result.isLeft shouldBe true
    result.left.map { error =>
      error.formatted should include("400")
      error.formatted should include("Bad Request")
    }
  }

  it should "handle 401 Unauthorized error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _).when(s"$pointsUrl?wait=true", *, *, *).returns(Right(httpResponse(401, "Unauthorized")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f))
    val result = store.upsert(record)
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("401"))
  }

  it should "handle 500 Internal Server Error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _).when(s"$pointsUrl?wait=true", *, *, *).returns(Right(httpResponse(500, "Internal error")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f))
    val result = store.upsert(record)
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("500"))
  }

  it should "handle 503 Service Unavailable error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Right(httpResponse(503, "Service temporarily unavailable")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f))
    val result = store.upsert(record)
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("503"))
  }

  it should "handle HTTP client exceptions" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Left(org.llm4s.error.NetworkError("Connection refused", None, "http://localhost:6333")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f))
    val result = store.upsert(record)
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("Connection refused"))
  }

  // ============================================================
  // httpDelete tests (via clear method)
  // ============================================================

  "httpDelete via clear method" should "handle successful response (200 OK)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(200, """{"result": true}""")))

    val result = store.clear()
    result shouldBe Right(())
  }

  it should "handle 204 No Content response" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(204, "")))

    val result = store.clear()
    result shouldBe Right(())
  }

  it should "handle 400 Bad Request error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(400, "Bad Request")))

    val result = store.clear()
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("400"))
  }

  it should "handle 401 Unauthorized error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(401, "Unauthorized")))

    val result = store.clear()
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("401"))
  }

  it should "handle 403 Forbidden error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(403, "Forbidden")))

    val result = store.clear()
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("403"))
  }

  it should "treat a 404 as a collection already gone (#3004)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(404, "Collection not found")))

    store.clear() shouldBe Right(())
  }

  it should "handle 500 Internal Server Error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(500, "Internal error")))

    val result = store.clear()
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("500"))
  }

  it should "handle 503 Service Unavailable error" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    (mockClient.onDelete _).when(collectionsUrl, *, *).returns(Right(httpResponse(503, "Service unavailable")))

    val result = store.clear()
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("503"))
  }

  it should "handle HTTP client exceptions" in {
    val mockClient = createMockClient()

    // Mock the initial GET in constructor
    (mockClient.onGet _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(404, "Not found")))

    // Create a fresh mock for delete that will throw
    val throwingClient = stub[StubbedHttpCalls]
    (throwingClient.onGet _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(404, "Not found")))
    (throwingClient.onDelete _)
      .when(collectionsUrl, *, *)
      .returns(Left(org.llm4s.error.NetworkError("Network timeout", None, "http://localhost:6333")))

    val store = QdrantVectorStore(testConfig, throwingClient) match {
      case Right(s)  => s
      case Left(err) => fail(s"Failed to create store: ${err.formatted}")
    }

    val result = store.clear()
    result.isLeft shouldBe true
    result.left.map { error =>
      error.formatted should include("HTTP DELETE failed")
      error.formatted should include("Network timeout")
    }
  }

  // ============================================================
  // handleResponse edge cases
  // ============================================================

  "handleResponse" should "handle 2xx range properly" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // Test 202 Accepted via upsert (which uses httpPut that checks 200-299 range)
    (mockClient.onPut _).when(collectionsUrl, *, *, *).returns(Right(httpResponse(200, """{"result": true}""")))
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Right(httpResponse(202, """{"result": "accepted"}""")))

    val record = VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f))
    val result = store.upsert(record)
    result shouldBe Right(())
  }

  it should "handle various 4xx errors" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // Test 405 Method Not Allowed
    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Right(httpResponse(405, "Method Not Allowed")))

    val result = store.get("test-1")
    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("405"))
  }

  it should "handle JSON parse errors gracefully" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // Return invalid JSON
    (mockClient.onGet _)
      .when(testPointUrl, *, *, *)
      .returns(Right(httpResponse(200, "not valid json")))

    val result = store.get("test-1")
    result.isLeft shouldBe true
    // Should fail during JSON parsing in handleResponse
  }

  // ============================================================
  // Collection creation (#4094)
  // ============================================================

  "upsert creating the collection" should "succeed when a concurrent write created it first (409)" in {
    val mockClient = createMockClient()
    val store      = createStore(mockClient)

    // the check saw no collection, but another write created it before this create arrived
    (mockClient.onPut _)
      .when(collectionsUrl, *, *, *)
      .returns(Right(httpResponse(409, """{"status":{"error":"Collection already exists"}}""")))
    (mockClient.onPut _)
      .when(s"$pointsUrl?wait=true", *, *, *)
      .returns(Right(httpResponse(200, """{"result": "ok"}""")))

    store.upsert(VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f), Some("Test content"))) shouldBe Right(())

    // the sequence index is still ensured after the 409
    (mockClient.onPut _).verify(s"$collectionsUrl/index?wait=true", *, *, *)
  }

  it should "return a failed existence check as itself, without trying to create the collection" in {
    val mockClient = createMockClient()
    // the constructor's check is the first GET; every later one fails with a 503
    var gets = 0
    (mockClient.onGet _).when(collectionsUrl, *, *, *).onCall {
      (_: String, _: Map[String, String], _: Map[String, String], _: FiniteDuration) =>
        gets += 1
        Right(if (gets == 1) httpResponse(404, "Not found") else httpResponse(503, "Service Unavailable"))
    }
    val store = QdrantVectorStore(testConfig, mockClient) match {
      case Right(created) => created
      case Left(err)      => fail(s"Failed to create store: ${err.formatted}")
    }

    val result = store.upsert(VectorRecord("test-1", Array(0.1f, 0.2f, 0.3f), Some("Test content")))

    result.isLeft shouldBe true
    result.left.map(error => error.formatted should include("503"))
    (mockClient.onPut _).verify(*, *, *, *).never()
  }
}

class QdrantVectorStoreForeachPageSpec extends AnyFlatSpec with Matchers with MockFactory {

  private val collectionsUrl = "http://localhost:6333/collections/test_collection"
  private val pointsUrl      = s"$collectionsUrl/points"

  private def response(body: String) = Right(HttpResponse(200, body, Map.empty))

  private def point(id: String, uuid: String) =
    s"""{ "id": "$uuid", "vector": [1.0, 0.5], "payload": { "llm4s_id": "$id", "content": "text of $id" } }"""

  "foreachPage" should "follow the scroll's next_page_offset, every point once, never scrolling from the start again (#4419)" in {
    val http = stub[StubbedHttpCalls]
    (http.onGet _).when(collectionsUrl, *, *, *).returns(Right(HttpResponse(404, "Not found", Map.empty)))
    val store = QdrantVectorStore(QdrantVectorStore.Config("localhost", 6333, "test_collection"), http)
      .fold(e => fail(e.formatted), identity)

    val second = "00000000-0000-0000-0000-000000000003"
    (http.onPost _)
      .when(where { (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        url == s"$pointsUrl/scroll" && !ujson.read(body).obj.contains("offset")
      })
      .returns(
        response(
          s"""{ "result": { "points": [${point("a", "00000000-0000-0000-0000-000000000001")}, ${point(
              "b",
              "00000000-0000-0000-0000-000000000002"
            )}], "next_page_offset": "$second" } }"""
        )
      )
    (http.onPost _)
      .when(where { (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
        url == s"$pointsUrl/scroll" && ujson.read(body).obj.get("offset").contains(ujson.Str(second))
      })
      .returns(response(s"""{ "result": { "points": [${point("c", second)}], "next_page_offset": null } }"""))

    val seen = scala.collection.mutable.ArrayBuffer.empty[VectorRecord]
    store.foreachPage(2) { page =>
      seen ++= page
      Right(())
    } shouldBe Right(3L)
    seen.map(r => (r.id, r.content)).toSeq shouldBe Seq("a", "b", "c").map(id => (id, Some(s"text of $id")))

    (http.onPost _)
      .verify(where {
        (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
          val json = ujson.read(body)
          url == s"$pointsUrl/scroll" && json("limit").num == 2 && json("with_vector").bool && !json.obj
            .contains("offset")
      })
      .once()
    (http.onPost _)
      .verify(where {
        (url: String, _: Map[String, String], body: String, _: scala.concurrent.duration.FiniteDuration) =>
          url == s"$pointsUrl/scroll" && ujson.read(body).obj.get("offset").contains(ujson.Str(second))
      })
      .once()
  }

  it should "visit nothing when the collection does not exist yet (#4419)" in {
    val http = stub[StubbedHttpCalls]
    (http.onGet _).when(collectionsUrl, *, *, *).returns(Right(HttpResponse(404, "Not found", Map.empty)))
    (http.onPost _).when(s"$pointsUrl/scroll", *, *, *).returns(Right(HttpResponse(404, "Not found", Map.empty)))
    val store = QdrantVectorStore(QdrantVectorStore.Config("localhost", 6333, "test_collection"), http)
      .fold(e => fail(e.formatted), identity)
    store.foreachPage(10)(_ => fail("no page")) shouldBe Right(0L)
  }
}
