package org.llm4s.vectorstore.elasticsearch

import org.llm4s.error.{
  AuthenticationError,
  ConfigurationError,
  LLMError,
  ProcessingError,
  RateLimitError,
  ServiceError,
  ValidationError
}
import org.llm4s.http.{ HttpResponse, Llm4sHttpClient }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.util.Redaction
import org.llm4s.vectorstore.{ MetadataFilter, ScoredRecord, VectorRecord, VectorStore, VectorStoreStats }

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/**
 * What differs between the products [[SearchIndexStore]] speaks to: Elasticsearch and OpenSearch share the document,
 * `_bulk`, `_mget`, `_count`, `_delete_by_query`, `_mapping` and `_stats` APIs and the query DSL, and differ in the
 * vector field's mapping, the kNN query, how a similarity becomes a `_score`, and authentication.
 */
private[vectorstore] trait SearchBackend {

  /** The product's name, for messages: `Elasticsearch`. */
  def product: String

  /** The provider name errors carry: `elasticsearch`. */
  def errorId: String

  /** The cluster's root URL, without a trailing slash. */
  def root: String
  def index: String
  def timeout: FiniteDuration
  def refreshOnWrite: Boolean
  def dimensions: Option[Int]

  /** The `Authorization` header, if any. */
  def authHeaders: Map[String, String]

  /** Every configured credential, masked wherever an error body echoes it. */
  def secrets: Seq[String]

  /** The largest `topK` a search accepts. */
  def maxTopK: Int

  /** The body of `PUT /<index>` for vectors of `dimensions`. */
  def indexDefinition(dimensions: Int): ujson.Obj

  /** The key of the vector field's mapping that holds its size: `dims` or `dimension`. */
  def dimensionsKey: String

  /** The `_search` body of a kNN search for at most `topK` hits. */
  def searchBody(queryVector: Array[Float], topK: Int, filter: Option[MetadataFilter]): ujson.Obj

  /** A hit's `_score` as a [[org.llm4s.vectorstore.ScoredRecord]] score, in `[0, 1]`. */
  def score(raw: Double): Double
}

/**
 * The [[org.llm4s.vectorstore.VectorStore]] operations over one index, for every [[SearchBackend]]: the public
 * stores, [[ElasticsearchVectorStore]] and [[org.llm4s.vectorstore.opensearch.OpenSearchVectorStore]], delegate to it.
 */
final private[vectorstore] class SearchIndexStore(
  backend: SearchBackend,
  httpClient: Llm4sHttpClient,
  ownsClient: Boolean
) extends VectorStore {

  import ElasticsearchQueries.*

  private val indexUrl = s"${backend.root}/${backend.index}"

  private val product = backend.product

  /**
   * Set once `GET /<index>` has shown the index has the current metadata layout, so a filtered read need not ask
   * again; `clear()` resets it. Whether the index exists is never cached: another process may delete it (its own
   * `clear()`), and a `_bulk` write to a missing index would create one with dynamic mappings and no vector field
   * (#3025), so every write asks.
   */
  @volatile private var layoutChecked = false

  // ============================================================
  // Writes
  // ============================================================

  override def upsert(record: VectorRecord): Result[Unit] =
    upsertBatch(Seq(record))

  override def upsertBatch(records: Seq[VectorRecord]): Result[Unit] =
    if (records.isEmpty) Right(())
    else
      for {
        dimension <- checkDimensions(records)
        _         <- ensureIndex(dimension)
        bodies = records.grouped(SearchIndexStore.UpsertChunk).map { chunk =>
          chunk.map { r =>
            val action = ujson.Obj("index" -> ujson.Obj("_id" -> r.id))
            val doc    = document(r.id, r.embedding, r.content, r.metadata, SearchIndexStore.nextSeq())
            s"${ujson.write(action)}\n${ujson.write(doc)}\n"
          }.mkString
        }
        _ <- bulkAll("upsert", bodies, tolerateNotFound = false)
      } yield ()

  override def delete(id: String): Result[Unit] =
    deleteBatch(Seq(id))

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    if (ids.isEmpty) Right(())
    else
      indexExists().flatMap {
        case false => Right(())
        case true =>
          val bodies = ids.grouped(SearchIndexStore.IdChunk).map { chunk =>
            chunk.map(id => s"${ujson.write(ujson.Obj("delete" -> ujson.Obj("_id" -> id)))}\n").mkString
          }
          bulkAll("delete", bodies, tolerateNotFound = true)
      }

  override def deleteByPrefix(prefix: String): Result[Long] =
    deleteByQuery("delete by prefix", idPrefixQuery(prefix))

  override def deleteByFilter(filter: MetadataFilter): Result[Long] =
    checkLayout(Some(filter)).flatMap(_ => deleteByQuery("delete by filter", filterQuery(filter)))

  override def clear(): Result[Unit] =
    httpClient.delete(indexUrl, headers = authHeaders, timeout = backend.timeout).flatMap { response =>
      layoutChecked = false
      if (response.statusCode == 404 || isSuccess(response)) Right(())
      else Left(failure("clear", response))
    }

  // ============================================================
  // Reads
  // ============================================================

  override def search(
    queryVector: Array[Float],
    topK: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[ScoredRecord]] =
    if (topK <= 0) Right(Seq.empty)
    else if (topK > backend.maxTopK)
      Left(ValidationError("topK", s"must be at most ${backend.maxTopK} for an $product kNN search"))
    else
      checkLayout(filter)
        .flatMap(_ => postOptional("search", s"$indexUrl/_search", backend.searchBody(queryVector, topK, filter)))
        .flatMap {
          case None => Right(Seq.empty)
          case Some(json) =>
            parse("search") {
              hits(json).map { hit =>
                val raw = hit.obj.get("_score").collect { case ujson.Num(n) => n }
                ScoredRecord(
                  toRecord(hit),
                  raw.fold(0.0)(r => org.llm4s.vectorstore.VectorScores.clamp(backend.score(r)))
                )
              }
            }
        }

  override def get(id: String): Result[Option[VectorRecord]] =
    httpClient
      .get(s"$indexUrl/_doc/${encode(id)}", headers = authHeaders, timeout = backend.timeout)
      .flatMap { response =>
        if (response.statusCode == 404) Right(None)
        else
          json("get", response).flatMap { doc =>
            parse("get")(if (doc.obj.get("found").contains(ujson.Bool(true))) Some(toRecord(doc)) else None)
          }
      }

  override def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] =
    ids.grouped(SearchIndexStore.IdChunk).foldLeft[Result[Vector[VectorRecord]]](Right(Vector.empty)) { (acc, chunk) =>
      acc.flatMap { found =>
        postOptional("get batch", s"$indexUrl/_mget", ujson.Obj("ids" -> ujson.Arr.from(chunk.map(ujson.Str(_)))))
          .flatMap {
            case None => Right(found)
            case Some(json) =>
              parse("get batch") {
                found ++ json("docs").arr.toSeq.filter(_.obj.get("found").contains(ujson.Bool(true))).map(toRecord)
              }
          }
      }
    }

  override def count(filter: Option[MetadataFilter]): Result[Long] =
    checkLayout(filter).flatMap(_ => countMatching(query(filter)))

  override def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
    if (offset < 0) Left(ValidationError("offset", s"must not be negative, got $offset"))
    else if (limit <= 0) Right(Seq.empty)
    else
      checkLayout(filter)
        .flatMap(_ => postOptional("list", s"$indexUrl/_search", listPage(limit, offset, filter)))
        .flatMap {
          case None       => Right(Seq.empty)
          case Some(json) => parse("list")(hits(json).map(toRecord))
        }

  /**
   * Every record, in `list`'s order (#4419): each page asks for the records after the last one's sort values
   * (`search_after`), so the walk reads past `max_result_window` (10,000 by default), where `list` by offset stops.
   */
  override private[llm4s] def foreachPage(pageSize: Int)(visit: Seq[VectorRecord] => Result[Unit]): Result[Long] =
    VectorStore.Cursor.checked(pageSize)(VectorStore.Cursor.walk[ujson.Value](None) { after =>
      postOptional("list", s"$indexUrl/_search", ElasticsearchQueries.pageAfter(pageSize, after)).flatMap {
        case None => Right((Seq.empty, None))
        case Some(json) =>
          parse("list") {
            val page = hits(json)
            (page.map(toRecord), if (page.size < pageSize) None else page.lastOption.map(_("sort")))
          }
      }
    }(visit))

  override def stats(): Result[VectorStoreStats] =
    indexExists().flatMap {
      case false => Right(VectorStoreStats(totalRecords = 0L))
      case true  => countMatching(MatchAll).flatMap(fullStats)
    }

  /** Closes the HTTP client when the store created it; a client passed in belongs to the caller. */
  override def close(): Unit =
    if (ownsClient) httpClient.close()

  // ============================================================
  // Index management
  // ============================================================

  private def checkDimensions(records: Seq[VectorRecord]): Result[Int] = {
    val expected = backend.dimensions.getOrElse(records.head.dimensions)
    records.find(_.dimensions != expected) match {
      case Some(r) =>
        Left(
          ValidationError(
            "embedding",
            s"record '${r.id}' has ${r.dimensions} dimensions; the index ${backend.index} expects $expected"
          )
        )
      case None if expected < 1 => Left(ValidationError("embedding", "a record's embedding must not be empty"))
      case None                 => Right(expected)
    }
  }

  /**
   * Whether the index exists, asked of the cluster every time (see `layoutChecked`). An index whose mapping is the
   * pre-#3167 layout is refused with a [[org.llm4s.error.ConfigurationError]].
   */
  private def indexExists(): Result[Boolean] =
    httpClient.get(indexUrl, headers = authHeaders, timeout = backend.timeout).flatMap { response =>
      if (response.statusCode == 404) Right(false)
      else if (!isSuccess(response)) Left(failure("check index", response))
      else {
        val legacy = Try(ujson.read(response.body)).toOption
          .flatMap(_.objOpt)
          .exists(_.values.exists(idx => idx.objOpt.flatMap(_.get("mappings")).exists(isLegacyMapping)))
        if (legacy) Left(ConfigurationError(legacyLayoutMessage(product, backend.index)))
        else {
          layoutChecked = true
          Right(true)
        }
      }
    }

  /**
   * Before a filtered read: refuses a filter that compares numbers, which this store cannot do yet, and a pre-#3167
   * index, whose metadata fields no filter can match.
   */
  private def checkLayout(filter: Option[MetadataFilter]): Result[Unit] =
    MetadataFilter.refuseComparisons(product, filter) match {
      case Some(error)                             => Left(error)
      case None if filter.isEmpty || layoutChecked => Right(())
      case None                                    => indexExists().map(_ => ())
    }

  private def ensureIndex(dimension: Int): Result[Unit] =
    indexExists().flatMap {
      case true => Right(())
      case false =>
        val body = ujson.write(backend.indexDefinition(dimension))
        httpClient
          .put(indexUrl, headers = jsonHeaders, body = body, timeout = backend.timeout)
          .flatMap { response =>
            // Another writer may have created it between the check and this request: that is the same outcome.
            if (isSuccess(response) || response.body.contains("resource_already_exists_exception")) Right(())
            else Left(failure("create index", response))
          }
    }

  private def fullStats(total: Long): Result[VectorStoreStats] =
    for {
      mapping <- getJson("stats", s"$indexUrl/_mapping")
      store   <- getJson("stats", s"$indexUrl/_stats/store")
      stats <- parse("stats") {
        val dims = mapping.obj.values.flatMap { idx =>
          idx.obj
            .get("mappings")
            .flatMap(_.obj.get("properties"))
            .flatMap(_.obj.get(EmbeddingField))
            .flatMap(_.obj.get(backend.dimensionsKey))
            .collect { case ujson.Num(n) => n.toInt }
        }.toSet
        val size = store.obj
          .get("_all")
          .flatMap(_.obj.get("primaries"))
          .flatMap(_.obj.get("store"))
          .flatMap(_.obj.get("size_in_bytes"))
          .collect { case ujson.Num(n) => n.toLong }
        VectorStoreStats(totalRecords = total, dimensions = dims, sizeBytes = size)
      }
    } yield stats

  // ============================================================
  // Requests
  // ============================================================

  /**
   * Sends `bodies` as one `_bulk` request each, in order, stopping at the first failure. Chunks keep a request well
   * under the servers' default limit (`http.max_content_length`, 100 MB) for embeddings of a few thousand dimensions
   * (#3025).
   *
   * With `refreshOnWrite`, a single request waits for a refresh (`refresh=wait_for`), as before. Several requests send
   * no refresh parameter and are followed by one `POST /<index>/_refresh`: a `_bulk` refresh covers only the shards
   * that request touched, so waiting on the last chunk alone could leave a shard written only by an earlier chunk
   * unrefreshed, and an immediate read would miss its records.
   */
  private def bulkAll(operation: String, bodies: Iterator[String], tolerateNotFound: Boolean): Result[Unit] = {
    val first = if (bodies.hasNext) Some(bodies.next()) else None
    first match {
      case None                          => Right(())
      case Some(only) if !bodies.hasNext => bulk(operation, only, tolerateNotFound, refresh = refreshParam("wait_for"))
      case Some(head) =>
        @annotation.tailrec
        def loop(body: String): Result[Unit] =
          bulk(operation, body, tolerateNotFound, refresh = "") match {
            case Right(_) if bodies.hasNext => loop(bodies.next())
            case Right(_)                   => refreshIndex(operation)
            case left @ Left(_)             => left
          }
        loop(head)
    }
  }

  /** `POST /<index>/_refresh`, when `refreshOnWrite` is set: every shard's writes become visible. */
  private def refreshIndex(operation: String): Result[Unit] =
    if (!backend.refreshOnWrite) Right(())
    else
      httpClient
        .post(s"$indexUrl/_refresh", headers = jsonHeaders, body = "", timeout = backend.timeout)
        .flatMap(json(s"$operation refresh", _))
        .map(_ => ())

  private def bulk(operation: String, body: String, tolerateNotFound: Boolean, refresh: String): Result[Unit] = {
    val url = s"$indexUrl/_bulk$refresh"
    httpClient
      .post(
        url,
        headers = authHeaders ++ Map("Content-Type" -> "application/x-ndjson"),
        body = body,
        timeout = backend.timeout
      )
      .flatMap(json(operation, _))
      .flatMap { response =>
        if (!response.obj.get("errors").contains(ujson.Bool(true))) Right(())
        else
          parse(operation) {
            response("items").arr.toSeq.flatMap(_.obj.values.headOption).filter { item =>
              item.obj.contains("error") && !(tolerateNotFound && item.obj.get("status").contains(ujson.Num(404)))
            }
          }.flatMap { failed =>
            if (failed.isEmpty) Right(())
            else {
              val reasons = failed.take(3).map { item =>
                val id     = item.obj.get("_id").map(_.str).getOrElse("?")
                val error  = item("error")
                val reason = error.obj.get("reason").map(_.str).getOrElse(ujson.write(error))
                s"'$id': ${scrub(reason)}"
              }
              val more = if (failed.size > 3) s" (and ${failed.size - 3} more)" else ""
              Left(
                ProcessingError(
                  storeId,
                  s"$product $operation failed for ${failed.size} record(s): ${reasons.mkString("; ")}$more"
                )
              )
            }
          }
      }
  }

  private def deleteByQuery(operation: String, query: ujson.Obj): Result[Long] =
    postOptional(
      operation,
      s"$indexUrl/_delete_by_query${refreshParam("true")}",
      ujson.Obj("query" -> query)
    ).flatMap {
      case None => Right(0L)
      case Some(json) =>
        parse(operation)(json.obj.get("failures").map(_.arr.toSeq).getOrElse(Seq.empty)).flatMap { failures =>
          if (failures.isEmpty) parse(operation)(json("deleted").num.toLong)
          else Left(ProcessingError(storeId, s"$product $operation failed: ${scrub(ujson.write(failures.head))}"))
        }
    }

  private def countMatching(query: ujson.Obj): Result[Long] =
    postOptional("count", s"$indexUrl/_count", ujson.Obj("query" -> query)).flatMap {
      case None       => Right(0L)
      case Some(json) => parse("count")(json("count").num.toLong)
    }

  /** A POST whose 404 means the index does not exist yet: `None`, which the caller reads as an empty store. */
  private def postOptional(operation: String, url: String, body: ujson.Value): Result[Option[ujson.Value]] =
    httpClient.post(url, headers = jsonHeaders, body = ujson.write(body), timeout = backend.timeout).flatMap {
      response =>
        if (response.statusCode == 404 && isIndexMissing(response)) Right(None)
        else json(operation, response).map(Some(_))
    }

  private def getJson(operation: String, url: String): Result[ujson.Value] =
    httpClient.get(url, headers = authHeaders, timeout = backend.timeout).flatMap(json(operation, _))

  private def json(operation: String, response: HttpResponse): Result[ujson.Value] =
    if (!isSuccess(response)) Left(failure(operation, response))
    else
      Try(ujson.read(response.body)).toEither.left.map(e =>
        ProcessingError(storeId, s"$product $operation returned unreadable JSON: ${exceptionText(e)}")
      )

  private def parse[A](operation: String)(thunk: => A): Result[A] =
    Try(thunk).toEither.left.map(e =>
      ProcessingError(
        storeId,
        s"$product $operation returned an unexpected response: ${e.getClass.getSimpleName}: ${exceptionText(e)}"
      )
    )

  private def storeId: String = s"${backend.errorId}-store"

  private def isSuccess(response: HttpResponse): Boolean =
    response.statusCode >= 200 && response.statusCode < 300

  private def isIndexMissing(response: HttpResponse): Boolean =
    response.body.contains("index_not_found_exception")

  private def failure(operation: String, response: HttpResponse): LLMError = {
    val body = scrub(response.body)
    response.statusCode match {
      case 401 | 403 => AuthenticationError(ProviderId(backend.errorId), s"$product $operation refused: $body")
      case 429       => RateLimitError(ProviderId(backend.errorId))
      case status    => ServiceError(status, ProviderId(backend.errorId), s"$product $operation failed: $body")
    }
  }

  /** An exception's message, scrubbed as a body is; its class name when it has no message. */
  private def exceptionText(e: Throwable): String =
    Option(e.getMessage).fold(e.getClass.getSimpleName)(scrub)

  /** Masks the configured credentials wherever a body echoes them, then applies the shared redaction. */
  private def scrub(text: String): String =
    Redaction.safeBody(backend.secrets.filter(_.nonEmpty).foldLeft(text)((t, s) => t.replace(s, "***")))

  private def refreshParam(value: String): String =
    if (backend.refreshOnWrite) s"?refresh=$value" else ""

  private def authHeaders: Map[String, String] = backend.authHeaders

  private def jsonHeaders: Map[String, String] = authHeaders ++ Map("Content-Type" -> "application/json")

  private def encode(id: String): String =
    URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20")

  // ============================================================
  // Parsing
  // ============================================================

  private def hits(json: ujson.Value): Seq[ujson.Value] =
    json("hits")("hits").arr.toSeq

  /** A record from a hit or a document: its `_source`, with `_id` standing in for a document written elsewhere. */
  private def toRecord(hit: ujson.Value): VectorRecord = {
    val source = hit("_source").obj
    val id     = source.get(IdField).collect { case ujson.Str(s) => s }.getOrElse(hit("_id").str)
    val embedding = source.get(EmbeddingField) match {
      case Some(ujson.Arr(values)) => values.iterator.map(_.num.toFloat).toArray
      case _                       => Array.emptyFloatArray
    }
    val content = source.get(ContentField).collect { case ujson.Str(s) => s }
    val metadata = source.get(MetadataField) match {
      case Some(ujson.Obj(values)) =>
        values.iterator.collect {
          case (k, ujson.Str(v)) => k -> v
          case (k, ujson.Null)   => k -> ""
          case (k, other)        => k -> ujson.write(other)
        }.toMap
      case _ => Map.empty[String, String]
    }
    VectorRecord(id, embedding, content, metadata)
  }
}

private[vectorstore] object SearchIndexStore {

  private val seqs = new AtomicLong(0L)

  /** The most records one `_bulk` upsert request carries: 500 vectors of 1,536 dimensions are about 8 MB. */
  val UpsertChunk: Int = 500

  /** The most ids one `_mget` or `_bulk` delete request carries. */
  val IdChunk: Int = 1000

  /** A sequence number that increases on every call and roughly tracks the clock across processes. */
  def nextSeq(): Long =
    seqs.updateAndGet(prev => math.max(prev + 1, System.currentTimeMillis() * 1000L))
}
