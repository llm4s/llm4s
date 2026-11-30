package org.llm4s.vectorstore.elasticsearch

import org.llm4s.it.Tier
import org.llm4s.it.tags.{ Docker, SearchEngines }
import org.llm4s.security.Secret
import org.llm4s.vectorstore.VectorRecord
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }

/**
 * A chunked write with `refreshOnWrite` leaves every record visible on a multi-shard index (#3025, PR #3375).
 *
 * A `_bulk` request's refresh covers only the shards it touched. The index here has three shards and periodic refresh
 * off (`refresh_interval: -1`), so only the store's own refresh makes a write visible: a 501-record upsert whose last
 * chunk holds one record, refreshed through that chunk alone, would leave the other shards' records unseen.
 *
 * To run (see [[ElasticsearchVectorStoreSpec]] for the container):
 * {{{
 * export ELASTICSEARCH_TEST_URL=http://localhost:9200
 * sbt "it/testOnly org.llm4s.vectorstore.elasticsearch.ElasticsearchChunkedRefreshSpec"
 * }}}
 */
@Docker
@SearchEngines
class ElasticsearchChunkedRefreshSpec extends AnyFlatSpec with Matchers {

  private val testUrl = sys.env.get("ELASTICSEARCH_TEST_URL").filter(_.nonEmpty)
  private val auth = sys.env
    .get("ELASTICSEARCH_TEST_API_KEY")
    .filter(_.nonEmpty)
    .fold[ElasticsearchAuth](ElasticsearchAuth.NoAuth)(k => ElasticsearchAuth.ApiKey(Secret(k)))

  private val http = HttpClient.newHttpClient()

  private def send(method: String, url: String, body: String): HttpResponse[String] = {
    val builder = HttpRequest
      .newBuilder(URI.create(url))
      .header("Content-Type", "application/json")
      .method(method, HttpRequest.BodyPublishers.ofString(body))
    auth.headers.foreach { case (k, v) => builder.header(k, v) }
    http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
  }

  "A chunked upsert and delete with refreshOnWrite" should "leave every record visible on a multi-shard index" in {
    Tier.require(testUrl.isDefined, "ELASTICSEARCH_TEST_URL not set")
    val url   = testUrl.get
    val index = s"llm4s-shards-${System.nanoTime()}"

    // the store's own mapping, on three shards that never refresh by themselves
    val definition = ElasticsearchQueries.indexDefinition(2, ElasticsearchSimilarity.Cosine)
    definition("settings") = ujson.Obj(
      "index" -> ujson.Obj("number_of_shards" -> 3, "number_of_replicas" -> 0, "refresh_interval" -> "-1")
    )
    val created = send("PUT", s"$url/$index", ujson.write(definition))
    withClue(created.body())(created.statusCode() shouldBe 200)

    val store = ElasticsearchVectorStore(ElasticsearchConfig(baseUrl = url, index = index, auth = auth))
      .fold(e => fail(e.formatted), identity)
    val outcome = scala.util.Try {
      val records = (0 until 501).map(i => VectorRecord(s"r$i", Array(1f, i.toFloat)))
      store.upsertBatch(records) shouldBe Right(())
      store.count() shouldBe Right(501L)

      store.deleteBatch((0 until 1001).map(i => s"r$i")) shouldBe Right(())
      store.count() shouldBe Right(0L)
    }
    store.clear()
    store.close()
    outcome.get
  }
}
