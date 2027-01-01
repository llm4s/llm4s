package org.llm4s.vectorstore.elasticsearch

import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, ScoredRecord, VectorRecord, VectorStore, VectorStoreStats }

import java.util.concurrent.atomic.AtomicLong
import scala.util.Try

/**
 * What differs between the products [[SearchIndexStore]] speaks to: Elasticsearch and OpenSearch share the document,
 * `_bulk`, `_mget`, `_count`, `_delete_by_query`, `_mapping` and `_stats` APIs and the query DSL, and differ in the
 * vector field's mapping, the kNN query, how a similarity becomes a `_score`, and authentication.
 */
private[vectorstore] trait SearchBackend extends SearchEndpoint {

  def dimensions: Option[Int]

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

  private val http = new SearchHttp(backend, httpClient)
  import http.*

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
  // Parsing
  // ============================================================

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
