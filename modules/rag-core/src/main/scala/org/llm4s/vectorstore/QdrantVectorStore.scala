package org.llm4s.vectorstore

import org.llm4s.types.Result
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.http.Llm4sHttpClient

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import scala.util.Try
import org.llm4s.util.Redaction
import org.llm4s.security.Secret

/**
 * Qdrant vector database implementation of VectorStore.
 *
 * Uses Qdrant's REST API for vector similarity search with support
 * for filtering, payload storage, and multiple distance metrics.
 *
 * Features:
 * - Cloud-native architecture with horizontal scaling
 * - HNSW indexing for fast approximate nearest neighbor search
 * - Rich filtering on payload (metadata) fields
 * - Multiple distance metrics (Cosine, Euclid, Dot)
 * - Snapshot and backup capabilities
 *
 * Requirements:
 * - Qdrant server running (docker or cloud)
 * - REST API enabled (default port 6333)
 *
 * Metadata is stored as one payload field per key, `meta_<key>`, and a filter addresses it as a quoted path
 * (`"meta_a.b"`), so a key holding `.`, a space, `:` or `[` matches as written rather than as a nested path (#3167).
 * Qdrant's path syntax has no escape for `"` or `\` inside a quoted key, so a filter on a key holding either is
 * refused with a [[org.llm4s.error.ValidationError]]; such keys are still stored and read back.
 *
 * `list` returns records in insertion order: each write stores a sequence number under `llm4s_seq`, which a collection
 * this store creates indexes, and `list` scrolls by it. A collection created before #3025 has no such index; there
 * `list` falls back to Qdrant's point-id order. Batches go in chunks: 500 points per upsert, 1,000 ids per get or
 * delete, so 5,000 vectors of 1,536 dimensions stay under Qdrant's 32 MB request limit; a failed chunk fails the call,
 * leaving the chunks before it written.
 *
 * @param baseUrl Base URL for Qdrant API (e.g., "http://localhost:6333")
 * @param collectionName Name of the collection to use
 * @param apiKey Optional API key for authentication
 */
final class QdrantVectorStore private (
  val baseUrl: String,
  val collectionName: String,
  private val apiKey: Option[Secret],
  suppliedClient: Llm4sHttpClient
) extends VectorStore {

  // the caller's client, or one this store builds and so closes (#3004)
  private val httpClient: Llm4sHttpClient =
    Llm4sHttpClient.resolve(suppliedClient, org.llm4s.http.HttpNetworkSettings.default)

  /** Whether this store sends an `api-key` header: lets the factory's tests check the key reached the store offline. */
  private[vectorstore] def hasApiKey: Boolean = apiKey.isDefined

  private val collectionsUrl = s"$baseUrl/collections/$collectionName"
  private val pointsUrl      = s"$collectionsUrl/points"

  /**
   * Qdrant point IDs must be an unsigned integer or a UUID - it rejects anything else with
   * "not a valid point ID" - while a `VectorRecord` ID is an arbitrary string. A UUID ID is
   * used as-is, so records already stored under one stay reachable; every other ID is mapped
   * to a UUID derived from it, stably across processes and stores.
   *
   * The two must not meet. Deriving a UUID that a caller could also supply literally would
   * let two distinct records share one point and silently overwrite each other - and the
   * derivation is public, so such an ID is constructible rather than merely unlucky. Derived
   * IDs therefore live in UUID version 8, which RFC 9562 reserves for exactly this kind of
   * custom value, and an ID that is itself a version 8 UUID is derived from rather than
   * passed through. The two spaces cannot overlap, and within the derived space a collision
   * would take a SHA-256 collision.
   *
   * The record's own ID is what callers search, get and delete by, so it travels in the
   * payload under `llm4s_id` and is read back from there rather than from the point ID.
   */
  private def pointId(id: String): String =
    if (QdrantVectorStore.isPassthroughUuid(id)) id else QdrantVectorStore.derivedPointId(id)

  /** The record ID a point carries, falling back to its point ID for foreign-written points. */
  private def recordId(point: ujson.Value): String =
    point.obj
      .get("payload")
      .flatMap(_.objOpt)
      .flatMap(_.get(QdrantVectorStore.IdKey))
      .collect { case ujson.Str(value) => value }
      .getOrElse(pointIdString(point("id")))

  private def pointIdString(id: ujson.Value): String = id match {
    case ujson.Str(value) => value
    case ujson.Num(value) => value.toLong.toString
    case other            => other.toString
  }

  // Initialize collection if it doesn't exist
  ensureCollection()

  private def ensureCollection(): Unit = {
    // Check if collection exists
    val checkResult = httpGet(collectionsUrl)
    if (checkResult.isLeft) {
      // Collection doesn't exist, will be created on first upsert
      // We need dimension info to create, so defer until first insert
    }
  }

  private def createCollection(dimension: Int): Result[Unit] =
    Try {
      val body = ujson.Obj(
        "vectors" -> ujson.Obj(
          "size"     -> dimension,
          "distance" -> "Cosine"
        )
      )
      // A 409 means a concurrent first write created the collection between our check and this create (`ingestAsync`
      // runs several documents at once): the collection is there, so it counts as created, and the index below is
      // still ensured, as it is idempotent (#4094).
      // the integer index on the write sequence is what lets `list` scroll in insertion order (#3025)
      httpPut(collectionsUrl, body, tolerated = Set(409)).flatMap(_ =>
        httpPut(
          s"$collectionsUrl/index?wait=true",
          ujson.Obj("field_name" -> QdrantVectorStore.SeqKey, "field_schema" -> "integer")
        )
      )
    }.toEither.left
      .map(e => ProcessingError("qdrant-store", s"Failed to create collection: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  /** Runs `f` over `items` in chunks of `size`, in order, stopping at the first failure. */
  private def inChunks[A, B](items: Seq[A], size: Int)(f: Seq[A] => Result[Seq[B]]): Result[Seq[B]] =
    items.grouped(size).foldLeft[Result[Vector[B]]](Right(Vector.empty)) { (acc, chunk) =>
      acc.flatMap(done => f(chunk).map(done ++ _))
    }

  override def upsert(record: VectorRecord): Result[Unit] =
    upsertBatch(Seq(record))

  override def upsertBatch(records: Seq[VectorRecord]): Result[Unit] =
    if (records.isEmpty) Right(())
    else {
      // Ensure collection exists with correct dimension: created only on a 404, so a 401 or 503 on the check is
      // returned as itself rather than hidden behind the create's error (#4094)
      val dimension = records.head.dimensions
      val ensureResult = httpGetOptional(collectionsUrl).flatMap {
        case Some(_) => Right(())
        case None    => createCollection(dimension)
      }

      ensureResult.flatMap { _ =>
        inChunks(records, QdrantVectorStore.UpsertChunk) { chunk =>
          Try {
            val points = ujson.Arr(chunk.map { record =>
              ujson.Obj(
                "id"      -> pointId(record.id),
                "vector"  -> ujson.Arr(record.embedding.toIndexedSeq.map(f => ujson.Num(f.toDouble)): _*),
                "payload" -> recordToPayload(record)
              )
            }: _*)

            val body = ujson.Obj("points" -> points)
            httpPut(s"$pointsUrl?wait=true", body).map(_ => Seq.empty[Unit])
          }.toEither.left
            .map(e => ProcessingError("qdrant-store", s"Failed to upsert: ${Redaction.scrubKnown(e.getMessage)}"))
            .flatMap(identity)
        }.map(_ => ())
      }
    }

  override def search(
    queryVector: Array[Float],
    topK: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[ScoredRecord]] =
    checkFilter(filter).flatMap(_ =>
      Try {
        val body = ujson.Obj(
          "vector"       -> ujson.Arr(queryVector.toIndexedSeq.map(f => ujson.Num(f.toDouble)): _*),
          "limit"        -> topK,
          "with_payload" -> true,
          "with_vector"  -> true
        )

        filter.foreach(f => body("filter") = filterToQdrant(f))

        httpPostOptional(s"$pointsUrl/search", body).map { responseOpt =>
          val results = responseOpt.map(_("result").arr).getOrElse(ujson.Arr().arr)
          results.map { point =>
            val id       = recordId(point)
            val score    = point("score").num
            val vector   = point("vector").arr.map(_.num.toFloat).toArray
            val payload  = point("payload").obj
            val content  = payload.get("content").flatMap(v => if (v.isNull) None else Some(v.str))
            val metadata = payloadToMetadata(payload)

            // Qdrant's cosine score is in [-1, 1]: mapped to [0, 1] as every store maps it (#3006)
            val normalizedScore = VectorScores.fromCosine(score)

            ScoredRecord(
              VectorRecord(id, vector, content, metadata),
              normalizedScore
            )
          }.toSeq
        }
      }.toEither.left
        .map(e => ProcessingError("qdrant-store", s"Search failed: ${Redaction.scrubKnown(e.getMessage)}"))
        .flatMap(identity)
    )

  override def get(id: String): Result[Option[VectorRecord]] =
    Try {
      httpGetOptional(s"$pointsUrl/${pointId(id)}?with_payload=true&with_vector=true").map {
        _.map(_("result")).filterNot(_.isNull).map(pointToRecord)
      }
    }.toEither.left
      .map(e => ProcessingError("qdrant-store", s"Failed to get: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] =
    inChunks(ids, QdrantVectorStore.IdChunk) { chunk =>
      Try {
        val body = ujson.Obj(
          "ids"          -> ujson.Arr(chunk.map(id => ujson.Str(pointId(id))): _*),
          "with_payload" -> true,
          "with_vector"  -> true
        )

        // no collection yet (a new store, or after clear()) holds no records (#3004)
        httpPostOptional(s"$pointsUrl", body)
          .map(_.map(response => response("result").arr.map(pointToRecord).toSeq).getOrElse(Seq.empty))
      }.toEither.left
        .map(e => ProcessingError("qdrant-store", s"Failed to get batch: ${Redaction.scrubKnown(e.getMessage)}"))
        .flatMap(identity)
    }

  override def delete(id: String): Result[Unit] =
    deleteBatch(Seq(id))

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    inChunks(ids, QdrantVectorStore.IdChunk) { chunk =>
      Try {
        val body = ujson.Obj(
          "points" -> ujson.Arr(chunk.map(id => ujson.Str(pointId(id))): _*)
        )
        // no collection: nothing to delete (#3004)
        httpPostOptional(s"$pointsUrl/delete?wait=true", body).map(_ => Seq.empty[Unit])
      }.toEither.left
        .map(e => ProcessingError("qdrant-store", s"Failed to delete: ${Redaction.scrubKnown(e.getMessage)}"))
        .flatMap(identity)
    }.map(_ => ())

  override def deleteByPrefix(prefix: String): Result[Long] =
    // Qdrant has no prefix match on a payload value without a text index: the points are scrolled, reading only the
    // record id (the point id is a UUID derived from it), and each page's matches deleted. A failed scroll or delete
    // fails the call; a missing collection holds nothing (#3004).
    if (prefix.isEmpty) count(None).flatMap(n => clear().map(_ => n))
    else
      Try {
        @annotation.tailrec
        def loop(offset: Option[ujson.Value], deleted: Long): Result[Long] =
          scrollPage(offset, 256, ujson.Arr(ujson.Str(QdrantVectorStore.IdKey)), withVector = false, None) match {
            case Left(error)                 => Left(error)
            case Right(None)                 => Right(deleted)
            case Right(Some((points, next))) =>
              // the id as the JSON value Qdrant gave: a point another tool wrote may have an integer id
              val matching = points.filter(recordId(_).startsWith(prefix)).map(_("id"))
              val removed =
                if (matching.isEmpty) Right(())
                else
                  httpPostOptional(s"$pointsUrl/delete?wait=true", ujson.Obj("points" -> ujson.Arr(matching*))).map(_ =>
                    ()
                  )
              removed match {
                case Left(error) => Left(error)
                case Right(_) =>
                  next match {
                    case None    => Right(deleted + matching.size)
                    case Some(n) => loop(Some(n), deleted + matching.size)
                  }
              }
          }
        loop(None, 0L)
      }.toEither.left
        .map(e => ProcessingError("qdrant-store", s"Failed to delete by prefix: ${Redaction.scrubKnown(e.getMessage)}"))
        .flatMap(identity)

  /**
   * One scroll page from `offset` (a point id as Qdrant gave it, passed back unchanged): its points and the next
   * page's offset, `None` on the last page (`next_page_offset` is `null`). `Right(None)` when the collection does
   * not exist.
   */
  private def scrollPage(
    offset: Option[ujson.Value],
    limit: Int,
    withPayload: ujson.Value,
    withVector: Boolean,
    filter: Option[MetadataFilter]
  ): Result[Option[(Seq[ujson.Value], Option[ujson.Value])]] = {
    val body = ujson.Obj("limit" -> limit, "with_payload" -> withPayload, "with_vector" -> withVector)
    offset.foreach(o => body("offset") = o)
    filter.foreach(f => body("filter") = filterToQdrant(f))
    httpPostOptional(s"$pointsUrl/scroll", body).map(_.map { response =>
      val result = response("result")
      val next   = result.obj.get("next_page_offset").filterNot(_.isNull)
      (result("points").arr.toSeq, next)
    })
  }

  override def deleteByFilter(filter: MetadataFilter): Result[Long] =
    checkFilter(Some(filter)).flatMap(_ => deleteMatching(filter))

  private def deleteMatching(filter: MetadataFilter): Result[Long] =
    Try {
      // the count first: a failed count fails the call rather than reporting 0 deleted (#3004); a missing
      // collection counts 0 and has nothing to delete
      count(Some(filter)).flatMap { countBefore =>
        if (countBefore == 0L) Right(0L)
        else
          httpPostOptional(s"$pointsUrl/delete?wait=true", ujson.Obj("filter" -> filterToQdrant(filter)))
            .map(_ => countBefore)
      }
    }.toEither.left
      .map(e => ProcessingError("qdrant-store", s"Failed to delete by filter: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def count(filter: Option[MetadataFilter]): Result[Long] =
    checkFilter(filter).flatMap(_ => countMatching(filter))

  private def countMatching(filter: Option[MetadataFilter]): Result[Long] =
    Try {
      val body = ujson.Obj("exact" -> true)
      filter.foreach(f => body("filter") = filterToQdrant(f))

      httpPostOptional(s"$pointsUrl/count", body)
        .map(_.map(_("result")("count").num.toLong).getOrElse(0L))
    }.toEither.left
      .map(e => ProcessingError("qdrant-store", s"Failed to count: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
    if (limit <= 0) Right(Seq.empty)
    else
      checkFilter(filter).flatMap(_ => httpGetOptional(collectionsUrl)).flatMap {
        case None => Right(Seq.empty)
        case Some(info) =>
          val ordered = Try(info("result")("payload_schema").obj.contains(QdrantVectorStore.SeqKey)).getOrElse(false)
          if (ordered) listInWriteOrder(limit, math.max(0, offset), filter)
          else listInPointIdOrder(limit, offset, filter)
      }

  /**
   * One page of `list` in insertion order: the points scrolled by `llm4s_seq`, ascending, the first `offset` skipped.
   * A scroll ordered by a payload field has no `next_page_offset`, so each page starts from the last page's last
   * sequence number (inclusive), and the points already read at that number are dropped (#3025).
   */
  private def listInWriteOrder(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
    Try {
      val pageSize = math.min(math.max(limit + offset, 64), 1024)
      def seqOf(point: ujson.Value): Option[Long] =
        point.obj.get("payload").flatMap(_.objOpt).flatMap(_.get(QdrantVectorStore.SeqKey)).collect {
          case ujson.Num(n) => n.toLong
        }
      @annotation.tailrec
      def loop(
        start: Option[Long],
        readAtStart: Set[String],
        skip: Int,
        taken: Vector[VectorRecord]
      ): Result[Seq[VectorRecord]] = {
        val orderBy = ujson.Obj("key" -> QdrantVectorStore.SeqKey, "direction" -> "asc")
        start.foreach(s => orderBy("start_from") = ujson.Num(s.toDouble))
        val body = ujson.Obj("limit" -> pageSize, "with_payload" -> true, "with_vector" -> true, "order_by" -> orderBy)
        filter.foreach(f => body("filter") = filterToQdrant(f))
        httpPostOptional(s"$pointsUrl/scroll", body) match {
          case Left(error) => Left(error)
          case Right(None) => Right(taken)
          case Right(Some(response)) =>
            val points    = response("result")("points").arr.toSeq
            val fresh     = points.filterNot(p => readAtStart.contains(pointIdString(p("id"))))
            val rest      = fresh.drop(skip)
            val collected = taken ++ rest.take(limit - taken.size).map(pointToRecord)
            val last      = points.lastOption.flatMap(seqOf)
            if (collected.size >= limit || points.size < pageSize || last.isEmpty) Right(collected)
            else if (fresh.isEmpty)
              Left(
                ProcessingError("qdrant-store", s"Failed to list: more than $pageSize points share one write sequence")
              )
            else {
              val atLast = points.filter(p => seqOf(p) == last).map(p => pointIdString(p("id"))).toSet
              val read   = if (last == start) readAtStart ++ atLast else atLast
              loop(last, read, skip - (fresh.size - rest.size), collected)
            }
        }
      }
      loop(None, Set.empty, offset, Vector.empty)
    }.toEither.left
      .map(e => ProcessingError("qdrant-store", s"Failed to list: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  /**
   * One page of `list` for a collection without the `llm4s_seq` index: in point-id order. Qdrant's scroll offset is a
   * point id, not a row count, so the pages are followed by `next_page_offset`, the first `offset` records skipped
   * (#3004).
   */
  private def listInPointIdOrder(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
    Try {
      val pageSize = math.min(math.max(limit, 64), 1024)
      @annotation.tailrec
      def loop(next: Option[ujson.Value], skip: Int, taken: Vector[VectorRecord]): Result[Seq[VectorRecord]] =
        scrollPage(next, pageSize, ujson.True, withVector = true, filter) match {
          case Left(error) => Left(error)
          case Right(None) => Right(taken)
          case Right(Some((points, following))) =>
            val (skipped, rest) = (math.min(skip, points.size), points.drop(skip))
            val collected       = taken ++ rest.take(limit - taken.size).map(pointToRecord)
            if (collected.size >= limit || following.isEmpty) Right(collected)
            else loop(following, skip - skipped, collected)
        }
      loop(None, math.max(0, offset), Vector.empty)
    }.toEither.left
      .map(e => ProcessingError("qdrant-store", s"Failed to list: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  /**
   * Every record, in point-id order (#4419): each page continues from the scroll's `next_page_offset`, so the walk is
   * linear, where `list` by offset scrolls from the first point for every page. A collection that does not exist yet
   * has no records.
   */
  override private[llm4s] def foreachPage(pageSize: Int)(visit: Seq[VectorRecord] => Result[Unit]): Result[Long] =
    VectorStore.Cursor.checked(pageSize)(VectorStore.Cursor.walk[ujson.Value](None) { next =>
      Try(scrollPage(next, pageSize, ujson.True, withVector = true, None).map {
        case None                      => (Seq.empty, None)
        case Some((points, following)) => (points.map(pointToRecord), following)
      }).toEither.left
        .map(e => ProcessingError("qdrant-store", s"Failed to list: ${Redaction.scrubKnown(e.getMessage)}"))
        .flatMap(identity)
    }(visit))

  override def clear(): Result[Unit] =
    // Delete collection - it will be recreated on next upsert; one that does not exist is already clear
    httpClient
      .delete(collectionsUrl, headers = authHeaders)
      .left
      .map(e => ProcessingError("qdrant-store", s"HTTP DELETE failed: ${e.message}"))
      .flatMap { response =>
        if ((response.statusCode >= 200 && response.statusCode < 300) || response.statusCode == 404) Right(())
        else Left(ProcessingError("qdrant-store", s"HTTP DELETE failed: ${response.statusCode}"))
      }

  override def stats(): Result[VectorStoreStats] =
    Try {
      httpGetOptional(collectionsUrl).map {
        // A collection that does not exist yet is an empty store, not a failure.
        case None => VectorStoreStats(totalRecords = 0L, dimensions = Set.empty, sizeBytes = None)
        case Some(response) =>
          val result        = response("result")
          val vectorsConfig = result("config")("params")("vectors")

          val dimensions =
            if (vectorsConfig.obj.contains("size")) Set(vectorsConfig("size").num.toInt)
            else Set.empty[Int]

          VectorStoreStats(
            totalRecords = result("points_count").num.toLong,
            dimensions = dimensions,
            sizeBytes = None // Qdrant doesn't expose this directly
          )
      }
    }.toEither.left
      .map(e => ProcessingError("qdrant-store", s"Failed to get stats: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  /** Closes the HTTP client when this store built it; a client the caller supplied stays the caller's (#3004). */
  override def close(): Unit = Llm4sHttpClient.closeIfOwned(suppliedClient, httpClient)

  // ============================================================
  // HTTP Helpers
  // ============================================================

  /**
   * A read of something that is not there.
   *
   * Qdrant answers 404 both for a point that does not exist and for a collection that does
   * not exist - and the collection legitimately does not exist much of the time here, since
   * it is created lazily on the first upsert and removed outright by `clear()`. Absence is
   * not a failure for a read: `get` has an `Option` in its return type precisely to say so,
   * and an empty store counts 0 rather than erroring. Writes keep the 404 as an error.
   */
  private def httpGetOptional(url: String): Result[Option[ujson.Value]] =
    httpClient
      .get(url, headers = authHeaders)
      .left
      .map(e => ProcessingError("qdrant-store", s"HTTP GET failed: ${e.message}"))
      .flatMap {
        case response if response.statusCode == 404 => Right(None)
        case response                               => handleResponse(response).map(Some(_))
      }

  private def httpPostOptional(url: String, body: ujson.Value): Result[Option[ujson.Value]] =
    httpClient
      .post(
        url,
        headers = authHeaders ++ Map("Content-Type" -> "application/json"),
        body = ujson.write(body)
      )
      .left
      .map(e => ProcessingError("qdrant-store", s"HTTP POST failed: ${e.message}"))
      .flatMap {
        case response if response.statusCode == 404 => Right(None)
        case response                               => handleResponse(response).map(Some(_))
      }

  private def httpGet(url: String): Result[ujson.Value] =
    httpClient
      .get(url, headers = authHeaders)
      .left
      .map(e => ProcessingError("qdrant-store", s"HTTP GET failed: ${e.message}"))
      .flatMap(handleResponse)

  private def httpPut(url: String, body: ujson.Value, tolerated: Set[Int] = Set.empty): Result[Unit] =
    httpClient
      .put(
        url,
        headers = authHeaders ++ Map("Content-Type" -> "application/json"),
        body = ujson.write(body)
      )
      .left
      .map(e => ProcessingError("qdrant-store", s"HTTP PUT failed: ${e.message}"))
      .flatMap { response =>
        if ((response.statusCode >= 200 && response.statusCode < 300) || tolerated.contains(response.statusCode))
          Right(())
        else
          Left(
            ProcessingError(
              "qdrant-store",
              s"HTTP PUT failed: ${response.statusCode} - ${Redaction.safeBody(response.body)}"
            )
          )
      }

  private def handleResponse(response: org.llm4s.http.HttpResponse): Result[ujson.Value] =
    if (response.statusCode >= 200 && response.statusCode < 300) {
      Right(ujson.read(response.body))
    } else if (response.statusCode == 404) {
      Left(ProcessingError("qdrant-store", "Not found"))
    } else {
      Left(
        ProcessingError(
          "qdrant-store",
          s"HTTP error: ${response.statusCode} - ${Redaction.safeBody(response.body)}"
        )
      )
    }

  private def authHeaders: Map[String, String] =
    apiKey.map(key => Map("api-key" -> key.reveal)).getOrElse(Map.empty)

  // ============================================================
  // Conversion Helpers
  // ============================================================

  private def recordToPayload(record: VectorRecord): ujson.Obj = {
    val payload = ujson.Obj()
    payload(QdrantVectorStore.IdKey) = record.id
    payload(QdrantVectorStore.SeqKey) = ujson.Num(QdrantVectorStore.nextSeq().toDouble)
    record.content.foreach(c => payload("content") = c)
    record.metadata.foreach { case (k, v) =>
      payload(s"meta_$k") = v
    }
    payload
  }

  private def payloadToMetadata(payload: ujson.Obj): Map[String, String] =
    payload.value
      .filter { case (k, _) => k.startsWith("meta_") }
      .map { case (k, v) => k.stripPrefix("meta_") -> v.str }
      .toMap

  private def pointToRecord(point: ujson.Value): VectorRecord = {
    val id       = recordId(point)
    val vector   = point("vector").arr.map(_.num.toFloat).toArray
    val payload  = point("payload").obj
    val content  = payload.get("content").flatMap(v => if (v.isNull) None else Some(v.str))
    val metadata = payloadToMetadata(payload)

    VectorRecord(id, vector, content, metadata)
  }

  /**
   * The filter path of metadata key `key`: its payload field, quoted, so `.`, `[` and the like are part of the key and
   * not path syntax (#3167). `checkFilter` has refused a key Qdrant cannot quote.
   */
  private def metaPath(key: String): String = "\"meta_" + key + "\""

  /** Refuses a filter on a key holding `"` or a backslash, which Qdrant's path syntax cannot quote. */
  private def checkFilter(filter: Option[MetadataFilter]): Result[Unit] = {
    def keys(f: MetadataFilter): Seq[String] = f match {
      case MetadataFilter.All              => Seq.empty
      case MetadataFilter.Equals(key, _)   => Seq(key)
      case MetadataFilter.Contains(key, _) => Seq(key)
      case MetadataFilter.HasKey(key)      => Seq(key)
      case MetadataFilter.In(key, _)       => Seq(key)
      case MetadataFilter.Gt(key, _)       => Seq(key)
      case MetadataFilter.Gte(key, _)      => Seq(key)
      case MetadataFilter.Lt(key, _)       => Seq(key)
      case MetadataFilter.Lte(key, _)      => Seq(key)
      case t: MetadataFilter.CompareTime   => Seq(t.key)
      case MetadataFilter.And(left, right) => keys(left) ++ keys(right)
      case MetadataFilter.Or(left, right)  => keys(left) ++ keys(right)
      case MetadataFilter.Not(inner)       => keys(inner)

      case i: MetadataFilter.CompareInteger   => Seq(i.key)
      case MetadataFilter.ContainsAny(key, _) => Seq(key)
      case MetadataFilter.ContainsAll(key, _) => Seq(key)
    }
    MetadataFilter.refuseComparisons("Qdrant", filter).toLeft(()).flatMap { _ =>
      filter.toSeq.flatMap(keys).find(k => k.contains('"') || k.contains('\\')) match {
        case Some(key) =>
          Left(
            ValidationError(
              "filter",
              s"Qdrant cannot filter on the metadata key '$key': it holds a quote or a backslash"
            )
          )
        case None => Right(())
      }
    }
  }

  private def filterToQdrant(filter: MetadataFilter): ujson.Obj = filter match {
    case MetadataFilter.All =>
      ujson.Obj()

    case MetadataFilter.Equals(key, value) =>
      ujson.Obj(
        "must" -> ujson.Arr(
          ujson.Obj(
            "key"   -> metaPath(key),
            "match" -> ujson.Obj("value" -> value)
          )
        )
      )

    case MetadataFilter.Contains(key, substring) =>
      ujson.Obj(
        "must" -> ujson.Arr(
          ujson.Obj(
            "key"   -> metaPath(key),
            "match" -> ujson.Obj("text" -> substring)
          )
        )
      )

    case MetadataFilter.HasKey(key) =>
      // a key that is present: `is_empty` matches a missing, null or empty field, so its negation is presence; the
      // `is_null` condition matched only an explicit null, so HasKey matched nothing (#3004)
      ujson.Obj("must_not" -> ujson.Arr(ujson.Obj("is_empty" -> ujson.Obj("key" -> metaPath(key)))))

    case MetadataFilter.In(key, values) =>
      ujson.Obj(
        "must" -> ujson.Arr(
          ujson.Obj(
            "key"   -> metaPath(key),
            "match" -> ujson.Obj("any" -> ujson.Arr(values.toSeq.map(ujson.Str(_)): _*))
          )
        )
      )

    // `checkFilter` has refused these, so they are not reached; if one were, match nothing, never everything:
    // the same condition `Not(All)` becomes
    case _: MetadataFilter.Gt | _: MetadataFilter.Gte | _: MetadataFilter.Lt | _: MetadataFilter.Lte |
        _: MetadataFilter.CompareTime | _: MetadataFilter.CompareInteger | _: MetadataFilter.ContainsAny |
        _: MetadataFilter.ContainsAll =>
      ujson.Obj("must_not" -> ujson.Arr(ujson.Obj()))

    case MetadataFilter.And(left, right) =>
      ujson.Obj(
        "must" -> ujson.Arr(
          filterToQdrant(left),
          filterToQdrant(right)
        )
      )

    case MetadataFilter.Or(left, right) =>
      ujson.Obj(
        "should" -> ujson.Arr(
          filterToQdrant(left),
          filterToQdrant(right)
        )
      )

    case MetadataFilter.Not(inner) =>
      ujson.Obj(
        "must_not" -> ujson.Arr(filterToQdrant(inner))
      )
  }
}

object QdrantVectorStore {

  /** Payload key holding the record's own ID; see `pointId` for why it is not the point ID. */
  private[vectorstore] val IdKey = "llm4s_id"

  /** Payload key holding the write's sequence number, which `list` orders by (#3025). */
  private[vectorstore] val SeqKey = "llm4s_seq"

  /** The most points one upsert request carries: 500 vectors of 1,536 dimensions are about 8 MB of JSON. */
  private[vectorstore] val UpsertChunk: Int = 500

  /** The most ids one get or delete request carries. */
  private[vectorstore] val IdChunk: Int = 1000

  private val seqs = new java.util.concurrent.atomic.AtomicLong(0L)

  /** A sequence number that increases on every call and tracks the clock (microseconds) across processes. */
  private[vectorstore] def nextSeq(): Long =
    seqs.updateAndGet(prev => math.max(prev + 1, System.currentTimeMillis() * 1000L))

  private val UuidPattern = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}".r

  /** The UUID version reserved here for derived point IDs (RFC 9562 "custom"). */
  private val DerivedVersion = 8

  /** True for a record ID usable as a point ID as it stands - any UUID outside the derived space. */
  private[vectorstore] def isPassthroughUuid(id: String): Boolean =
    UuidPattern.matches(id) && !Try(UUID.fromString(id).version()).toOption.contains(DerivedVersion)

  /** A version 8 UUID derived from the record ID; see `pointId` for why the version matters. */
  private[vectorstore] def derivedPointId(id: String): String = {
    val digest = MessageDigest.getInstance("SHA-256").digest(s"llm4s:$id".getBytes(StandardCharsets.UTF_8))
    digest(6) = ((digest(6) & 0x0f) | (DerivedVersion << 4)).toByte
    digest(8) = ((digest(8) & 0x3f) | 0x80).toByte // IETF variant
    val buffer = ByteBuffer.wrap(digest, 0, 16)
    new UUID(buffer.getLong, buffer.getLong).toString
  }

  /**
   * Configuration for QdrantVectorStore.
   *
   * @param host Qdrant host
   * @param port Qdrant port (default: 6333)
   * @param collectionName Collection name
   * @param apiKey Optional API key
   * @param https Use HTTPS (default: false for local)
   */
  final case class Config(
    host: String = "localhost",
    port: Int = 6333,
    collectionName: String = "vectors",
    apiKey: Option[Secret] = None,
    https: Boolean = false
  ) {
    def baseUrl: String = {
      val protocol = if (https) "https" else "http"
      s"$protocol://$host:$port"
    }
  }

  /**
   * Create a QdrantVectorStore from configuration.
   *
   * @param config The store configuration
   * @param httpClient HTTP client for DI/testing (defaults to JDK implementation)
   * @return The vector store or error
   */
  def apply(
    config: Config,
    httpClient: Llm4sHttpClient
  ): Result[QdrantVectorStore] =
    Try {
      new QdrantVectorStore(config.baseUrl, config.collectionName, config.apiKey, httpClient)
    }.toEither.left.map(e =>
      ProcessingError("qdrant-store", s"Failed to create store: ${Redaction.scrubKnown(e.getMessage)}")
    )

  /** Create a QdrantVectorStore from configuration with the default JDK HTTP client. */
  def apply(config: Config): Result[QdrantVectorStore] =
    apply(config, Llm4sHttpClient.FromConfig)

  /**
   * Create a QdrantVectorStore from base URL.
   *
   * @param baseUrl Base URL for Qdrant API
   * @param collectionName Collection name
   * @param apiKey Optional API key
   * @param httpClient HTTP client for DI/testing (defaults to JDK implementation)
   * @return The vector store or error
   */
  def apply(
    baseUrl: String,
    collectionName: String = "vectors",
    apiKey: Option[Secret] = None,
    httpClient: Llm4sHttpClient = Llm4sHttpClient.FromConfig
  ): Result[QdrantVectorStore] =
    Try {
      new QdrantVectorStore(baseUrl, collectionName, apiKey, httpClient)
    }.toEither.left.map(e =>
      ProcessingError("qdrant-store", s"Failed to create store: ${Redaction.scrubKnown(e.getMessage)}")
    )

  /**
   * Create a QdrantVectorStore with default local settings.
   *
   * Connects to localhost:6333.
   *
   * @param collectionName Collection name (default: "vectors")
   * @param httpClient HTTP client for DI/testing (defaults to JDK implementation)
   * @return The vector store or error
   */
  def local(
    collectionName: String = "vectors",
    httpClient: Llm4sHttpClient = Llm4sHttpClient.FromConfig
  ): Result[QdrantVectorStore] =
    apply(Config(collectionName = collectionName), httpClient)

  /**
   * Create a QdrantVectorStore for Qdrant Cloud.
   *
   * @param cloudUrl Qdrant Cloud URL
   * @param apiKey API key for authentication
   * @param collectionName Collection name
   * @param httpClient HTTP client for DI/testing (defaults to JDK implementation)
   * @return The vector store or error
   */
  def cloud(
    cloudUrl: String,
    apiKey: Secret,
    collectionName: String = "vectors",
    httpClient: Llm4sHttpClient = Llm4sHttpClient.FromConfig
  ): Result[QdrantVectorStore] =
    apply(cloudUrl, collectionName, Some(apiKey), httpClient)
}
