package org.llm4s.vectorstore.chroma

import org.llm4s.error.{ AuthenticationError, LLMError, ProcessingError, RateLimitError, ValidationError }
import org.llm4s.http.{ HttpHeaders, HttpResponse, Llm4sHttpClient }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.util.Redaction
import org.llm4s.vectorstore.{ MetadataFilter, ScoredRecord, VectorRecord, VectorScores, VectorStore, VectorStoreStats }

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import scala.annotation.tailrec
import scala.util.Try

/**
 * A [[org.llm4s.vectorstore.VectorStore]] over one collection of a Chroma server via Chroma REST API v2 and
 * [[org.llm4s.http.Llm4sHttpClient]]: no Chroma client SDK is required.
 *
 * Targets Chroma 1.x servers (`/api/v2/tenants/{tenant}/databases/{database}/collections`). Collections are created on
 * the first upsert when missing, with the configured [[ChromaDistanceMetric]] in both `metadata.hnsw:space` and
 * `configuration.hnsw.space`. When reading an existing collection, scoring uses `configuration_json.hnsw.space`, then
 * `configuration_json.spann.space` (for Chroma Cloud SPANN collections), falling back to `metadata.hnsw:space` and then
 * the configured metric. Reads of a missing collection answer as empty, and deletes/`clear()` succeed on one.
 *
 * Upserts read existing metadata for each group first and send `null` for keys dropped by the new record, because
 * Chroma merges metadata on upsert. Requests stay within Chroma Cloud quotas (300 records per write, 300 results per
 * read) and a 32 MB JSON payload cap; embeddings are written in short float form (`f.toString`).
 *
 * Metadata filtering translates `All`, `Equals`, `In` (including empty), `And`, `Or`, and `Not` over those (`$ne` and
 * `$nin` include missing keys in Chroma 1.x). `HasKey`, `Contains`, numeric/time/integer range filters, list filters,
 * and reserved keys (`_llm4s_*` and `chroma:document`) are refused with a [[org.llm4s.error.ValidationError]] so the
 * store never returns silent wrong results.
 *
 * Every operation returns a `Result`: transport failures pass through as [[org.llm4s.error.NetworkError]] or
 * [[org.llm4s.error.TimeoutError]], `401`/`403` map to [[org.llm4s.error.AuthenticationError]], `429` to
 * [[org.llm4s.error.RateLimitError]], dimension-mismatch `400`/`422` replies to [[org.llm4s.error.ValidationError]],
 * and other non-2xx statuses to [[org.llm4s.error.ServiceError]] with a redacted body.
 */
final class ChromaVectorStore private (
  val config: ChromaConfig,
  httpClient: Llm4sHttpClient,
  ownsClient: Boolean
) extends VectorStore {

  import ChromaQueries.*
  import ChromaVectorStore.*

  private val collectionsUrl: String =
    s"${config.root}/api/v2/tenants/${encode(config.tenant)}/databases/${encode(config.database)}/collections"
  private val collectionUrl: String = s"$collectionsUrl/${encode(config.collection)}"
  private def dataUrl(id: String)   = s"$collectionsUrl/${encode(id)}"

  private val authHeaders: Map[String, String] =
    config.authToken.fold(Map.empty[String, String])(t => Map("x-chroma-token" -> t.reveal))
  private val jsonHeaders: Map[String, String] = authHeaders + ("Content-Type" -> "application/json")

  // ============================================================
  // Writes
  // ============================================================

  override def upsert(record: VectorRecord): Result[Unit] =
    upsertBatch(Seq(record))

  override def upsertBatch(records: Seq[VectorRecord]): Result[Unit] =
    if (records.isEmpty) Right(())
    else
      for {
        _    <- checkBatchDimensions(records)
        _    <- checkBatchFinite(records)
        _    <- validateAllMetadata(records)
        info <- ensureCollection()
        _ <- info.dimension match {
          case Some(existing) => checkAgainstExpected(records, existing)
          case None           => Right(())
        }
        _ <- records.grouped(UpsertChunk).foldLeft[Result[Unit]](Right(())) { (acc, group) =>
          acc.flatMap(_ => upsertGroup(info.id, group))
        }
      } yield ()

  private def upsertGroup(collectionId: String, group: Seq[VectorRecord]): Result[Unit] =
    for {
      existing <- fetchExistingKeys(collectionId, group.map(_.id).distinct)
      encoded  <- encodeGroup(group, existing)
      _ <- chunkEncodedRecords(encoded, UpsertChunk, MaxUpsertBytes).foldLeft[Result[Unit]](Right(())) { (acc, chunk) =>
        acc.flatMap(_ =>
          postRawOk("upsert", s"${dataUrl(collectionId)}/upsert", assembleUpsertBody(chunk)).map(_ => ())
        )
      }
    } yield ()

  override def delete(id: String): Result[Unit] =
    deleteBatch(Seq(id))

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    if (ids.isEmpty) Right(())
    else
      getCollection().flatMap {
        case None       => Right(())
        case Some(info) => deleteIds(info.id, ids)
      }

  override def deleteByPrefix(prefix: String): Result[Long] =
    getCollection().flatMap {
      case None => Right(0L)
      case Some(info) =>
        collectIds(info.id, None).flatMap { all =>
          val matching = all.filter(_.startsWith(prefix))
          if (matching.isEmpty) Right(0L)
          else deleteIds(info.id, matching).map(_ => matching.size.toLong)
        }
    }

  override def deleteByFilter(filter: MetadataFilter): Result[Long] =
    translate(filter).flatMap {
      case Query.Nothing => Right(0L)
      case query =>
        getCollection().flatMap {
          case None => Right(0L)
          case Some(info) =>
            val whereOpt = query match {
              case Query.Where(w) => Some(w)
              case _              => None
            }
            collectIds(info.id, whereOpt).flatMap { matching =>
              if (matching.isEmpty) Right(0L)
              else deleteIds(info.id, matching).map(_ => matching.size.toLong)
            }
        }
    }

  override def clear(): Result[Unit] =
    // Chroma REST API v2 routes DELETE .../collections/{name} by collection name, not UUID.
    httpClient.delete(collectionUrl, headers = authHeaders, timeout = config.timeout).flatMap { response =>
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
    for {
      query <- translate(filter)
      hits <-
        if (topK <= 0 || query == Query.Nothing) Right(Seq.empty)
        else
          getCollection().flatMap {
            case None => Right(Seq.empty)
            case Some(info) =>
              val expectedDim = info.dimension.orElse(config.dimensions)
              val metric      = info.space.getOrElse(config.distanceMetric)
              for {
                _ <- checkQueryDimension(queryVector, expectedDim)
                _ <- checkVectorFinite(queryVector, "query vector")
                body = {
                  val b = new StringBuilder(128)
                  b.append("""{"query_embeddings":[""").append(encodeEmbedding(queryVector))
                  b.append("""],"n_results":""").append(topK)
                  b.append(""","include":["documents","metadatas","distances","embeddings"]""")
                  query match {
                    case Query.Where(w) => b.append(""","where":""").append(ujson.write(w))
                    case _              => ()
                  }
                  b.append('}').toString
                }
                response <- postRawOk("search", s"${dataUrl(info.id)}/query", body)
                json     <- parse("search")(ujson.read(response.body))
                parsed   <- parse("search")(parseQueryResponse(json, metric))
              } yield parsed
          }
    } yield hits

  override def get(id: String): Result[Option[VectorRecord]] =
    getBatch(Seq(id)).map(_.headOption)

  override def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] =
    if (ids.isEmpty) Right(Seq.empty)
    else
      getCollection().flatMap {
        case None       => Right(Seq.empty)
        case Some(info) => fetchByIds(info.id, ids)
      }

  private def fetchByIds(collectionId: String, ids: Seq[String]): Result[Vector[VectorRecord]] =
    ids.grouped(IdChunk).foldLeft[Result[Vector[VectorRecord]]](Right(Vector.empty)) { (acc, chunk) =>
      acc.flatMap { found =>
        val body = ujson.Obj(
          "ids"     -> ujson.Arr.from(chunk.map(ujson.Str(_))),
          "include" -> ujson.Arr("documents", "metadatas", "embeddings")
        )
        postJson("get batch", s"${dataUrl(collectionId)}/get", body).flatMap { json =>
          parse("get batch")(found ++ parseGetResponse(json).map(_._1))
        }
      }
    }

  override def count(filter: Option[MetadataFilter]): Result[Long] =
    translate(filter).flatMap {
      case Query.Nothing => Right(0L)
      case Query.Everything =>
        getCollection().flatMap {
          case None       => Right(0L)
          case Some(info) => getCount(info.id)
        }
      case Query.Where(w) =>
        getCollection().flatMap {
          case None       => Right(0L)
          case Some(info) => countIds(info.id, Some(w), offset = 0, total = 0L)
        }
    }

  override def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
    if (offset < 0) Left(ValidationError("offset", s"must not be negative, got $offset"))
    else
      translate(filter).flatMap {
        case Query.Nothing   => Right(Seq.empty)
        case _ if limit <= 0 => Right(Seq.empty)
        case query =>
          getCollection().flatMap {
            case None => Right(Seq.empty)
            case Some(info) =>
              val whereOpt = query match {
                case Query.Where(w) => Some(w)
                case _              => None
              }
              collectMetaIndex(info.id, whereOpt, offset = 0, acc = Vector.empty).flatMap { index =>
                val pageIds = index.sortBy { case (id, seq) => (seq, id) }.map(_._1).drop(offset).take(limit)
                if (pageIds.isEmpty) Right(Seq.empty)
                else
                  fetchByIds(info.id, pageIds).map { records =>
                    val byId = records.iterator.map(r => r.id -> r).toMap
                    pageIds.flatMap(byId.get)
                  }
              }
          }
      }

  override def stats(): Result[VectorStoreStats] =
    getCollection().flatMap {
      case None => Right(VectorStoreStats(totalRecords = 0L))
      case Some(info) =>
        getCount(info.id).map { total =>
          VectorStoreStats(totalRecords = total, dimensions = info.dimension.orElse(config.dimensions).toSet)
        }
    }

  override def close(): Unit =
    if (ownsClient) httpClient.close()

  // ============================================================
  // Collection helpers
  // ============================================================

  private def getCollection(): Result[Option[CollectionInfo]] =
    httpClient.get(collectionUrl, headers = authHeaders, timeout = config.timeout).flatMap { response =>
      if (response.statusCode == 404) Right(None)
      else if (!isSuccess(response)) Left(failure("get collection", response))
      else parse("get collection")(Some(parseCollection(ujson.read(response.body))))
    }

  private def ensureCollection(): Result[CollectionInfo] =
    getCollection().flatMap {
      case Some(info) => Right(info)
      case None =>
        val space = config.distanceMetric.wireName
        val body = ujson.Obj(
          "name"          -> config.collection,
          "get_or_create" -> true,
          "metadata"      -> ujson.Obj("hnsw:space" -> space),
          "configuration" -> ujson.Obj("hnsw" -> ujson.Obj("space" -> space))
        )
        postJson("create collection", collectionsUrl, body).flatMap { json =>
          parse("create collection")(parseCollection(json))
        }
    }

  private def getCount(collectionId: String): Result[Long] =
    httpClient.get(s"${dataUrl(collectionId)}/count", headers = authHeaders, timeout = config.timeout).flatMap {
      response =>
        if (!isSuccess(response)) Left(failure("count", response))
        else parse("count")(ujson.read(response.body).num.toLong)
    }

  private def deleteIds(collectionId: String, ids: Seq[String]): Result[Unit] =
    ids.grouped(IdChunk).foldLeft[Result[Unit]](Right(())) { (acc, chunk) =>
      acc.flatMap { _ =>
        val body = ujson.Obj("ids" -> ujson.Arr.from(chunk.map(ujson.Str(_))))
        postOk("delete", s"${dataUrl(collectionId)}/delete", body).map(_ => ())
      }
    }

  private def collectIds(collectionId: String, where: Option[ujson.Obj]): Result[Vector[String]] = {
    @tailrec
    def loop(offset: Int, acc: Vector[String]): Result[Vector[String]] = {
      val body = ujson.Obj(
        "include" -> ujson.Arr(),
        "limit"   -> ReadPage,
        "offset"  -> offset
      )
      where.foreach(w => body("where") = w)
      postJson("get ids", s"${dataUrl(collectionId)}/get", body) match {
        case Left(err) => Left(err)
        case Right(json) =>
          parse("get ids")(
            json.obj.get("ids").collect { case ujson.Arr(arr) => arr.map(_.str).toVector }.getOrElse(Vector.empty)
          ) match {
            case Left(err)                           => Left(err)
            case Right(page) if page.isEmpty         => Right(acc)
            case Right(page) if page.size < ReadPage => Right(acc ++ page)
            case Right(page)                         => loop(offset + page.size, acc ++ page)
          }
      }
    }
    loop(0, Vector.empty)
  }

  @tailrec
  private def countIds(collectionId: String, where: Option[ujson.Obj], offset: Int, total: Long): Result[Long] = {
    val body = ujson.Obj(
      "include" -> ujson.Arr(),
      "limit"   -> ReadPage,
      "offset"  -> offset
    )
    where.foreach(w => body("where") = w)
    postJson("count", s"${dataUrl(collectionId)}/get", body) match {
      case Left(err) => Left(err)
      case Right(json) =>
        parse("count")(json.obj.get("ids").collect { case ujson.Arr(arr) => arr.size }.getOrElse(0)) match {
          case Left(err)                      => Left(err)
          case Right(size) if size < ReadPage => Right(total + size)
          case Right(size)                    => countIds(collectionId, where, offset + size, total + size)
        }
    }
  }

  @tailrec
  private def collectMetaIndex(
    collectionId: String,
    where: Option[ujson.Obj],
    offset: Int,
    acc: Vector[(String, Long)]
  ): Result[Vector[(String, Long)]] = {
    val body = ujson.Obj(
      "include" -> ujson.Arr("metadatas"),
      "limit"   -> ReadPage,
      "offset"  -> offset
    )
    where.foreach(w => body("where") = w)
    postJson("list", s"${dataUrl(collectionId)}/get", body) match {
      case Left(err) => Left(err)
      case Right(json) =>
        parse("list")(parseMetaIndexResponse(json)) match {
          case Left(err)                           => Left(err)
          case Right(page) if page.isEmpty         => Right(acc)
          case Right(page) if page.size < ReadPage => Right(acc ++ page)
          case Right(page) => collectMetaIndex(collectionId, where, offset + page.size, acc ++ page)
        }
    }
  }

  private def fetchExistingKeys(collectionId: String, ids: Seq[String]): Result[Map[String, Set[String]]] =
    ids.grouped(IdChunk).foldLeft[Result[Map[String, Set[String]]]](Right(Map.empty)) { (acc, chunk) =>
      acc.flatMap { found =>
        val body = ujson.Obj(
          "ids"     -> ujson.Arr.from(chunk.map(ujson.Str(_))),
          "include" -> ujson.Arr("metadatas")
        )
        postJson("get metadata", s"${dataUrl(collectionId)}/get", body).flatMap { json =>
          parse("get metadata")(found ++ parseExistingKeys(json))
        }
      }
    }

  // ============================================================
  // Validation & HTTP helpers
  // ============================================================

  private def checkBatchDimensions(records: Seq[VectorRecord]): Result[Int] = {
    val expected = config.dimensions.getOrElse(records.head.dimensions)
    if (expected < 1) Left(ValidationError("embedding", "a record's embedding must not be empty"))
    else checkAgainstExpected(records, expected).map(_ => expected)
  }

  private def checkAgainstExpected(records: Seq[VectorRecord], expected: Int): Result[Unit] =
    records.find(_.dimensions != expected) match {
      case Some(r) =>
        Left(
          ValidationError(
            "embedding",
            s"record '${r.id}' has ${r.dimensions} dimensions; collection ${config.collection} expects $expected"
          )
        )
      case None => Right(())
    }

  private def checkQueryDimension(queryVector: Array[Float], expected: Option[Int]): Result[Unit] =
    if (queryVector.isEmpty) Left(ValidationError("embedding", "query vector must not be empty"))
    else
      expected match {
        case Some(dim) if queryVector.length != dim =>
          Left(
            ValidationError(
              "embedding",
              s"query vector has ${queryVector.length} dimensions; collection ${config.collection} expects $dim"
            )
          )
        case _ => Right(())
      }

  private def checkVectorFinite(vector: Array[Float], label: String): Result[Unit] =
    if (vector.exists(f => f.isNaN || f.isInfinite))
      Left(ValidationError("embedding", s"$label contains a non-finite float"))
    else Right(())

  private def checkBatchFinite(records: Seq[VectorRecord]): Result[Unit] =
    records.foldLeft[Result[Unit]](Right(())) { (acc, r) =>
      acc.flatMap(_ => checkVectorFinite(r.embedding, s"record '${r.id}' embedding"))
    }

  private def validateAllMetadata(records: Seq[VectorRecord]): Result[Unit] =
    records.foldLeft[Result[Unit]](Right(()))((acc, r) => acc.flatMap(_ => validateMetadata(r.metadata)))

  private def encodeGroup(
    group: Seq[VectorRecord],
    existingKeys: Map[String, Set[String]]
  ): Result[Vector[EncodedRecord]] = {
    var prevKeys = existingKeys
    group.foldLeft[Result[Vector[EncodedRecord]]](Right(Vector.empty)) { (acc, r) =>
      acc.flatMap { done =>
        val removed = prevKeys.getOrElse(r.id, Set.empty).diff(r.metadata.keySet)
        prevKeys = prevKeys.updated(r.id, r.metadata.keySet)
        encodeMetadata(r.metadata, r.content, nextSeq(), removed).map { metaObj =>
          done :+ EncodedRecord(
            idJson = ujson.write(ujson.Str(r.id)),
            embJson = encodeEmbedding(r.embedding),
            docJson = ujson.write(ujson.Str(r.content.getOrElse(""))),
            metaJson = ujson.write(metaObj)
          )
        }
      }
    }
  }

  private def postRawOk(operation: String, url: String, rawBody: String): Result[HttpResponse] =
    httpClient.post(url, headers = jsonHeaders, body = rawBody, timeout = config.timeout).flatMap { response =>
      if (isSuccess(response)) Right(response)
      else Left(failure(operation, response))
    }

  private def postOk(operation: String, url: String, body: ujson.Obj): Result[HttpResponse] =
    postRawOk(operation, url, ujson.write(body))

  private def postJson(operation: String, url: String, body: ujson.Obj): Result[ujson.Value] =
    postOk(operation, url, body).flatMap(response => parse(operation)(ujson.read(response.body)))

  private def failure(operation: String, response: HttpResponse): LLMError = {
    val body = scrub(response.body)
    response.statusCode match {
      case 401 | 403 => AuthenticationError(Provider, s"Chroma $operation refused: $body")
      case 429 =>
        HttpHeaders.retryAfter(response.headers, Clock.systemUTC()) match {
          case Some(delay) => RateLimitError(Provider, delay)
          case None        => RateLimitError(Provider)
        }
      case 400 | 422 if body.toLowerCase(Locale.ROOT).contains("dimension") =>
        ValidationError("embedding", s"Chroma $operation dimension mismatch: $body")
      case _ =>
        HttpResponse.serviceError(response, Provider, body)
    }
  }

  private def scrub(text: String): String = {
    val masked = config.authToken.fold(text)(t => if (t.reveal.nonEmpty) text.replace(t.reveal, "***") else text)
    Redaction.safeBody(masked)
  }

  private def parse[A](operation: String)(thunk: => A): Result[A] =
    Try(thunk).toEither.left.map(e =>
      ProcessingError(
        "chroma-store",
        s"Chroma $operation returned an unexpected reply: ${e.getClass.getSimpleName}: ${scrub(Option(e.getMessage).getOrElse(""))}"
      )
    )

  private def score(distance: Double, metric: ChromaDistanceMetric): Double =
    if (distance.isNaN || distance.isInfinite) 0.0
    else {
      val s = metric match {
        case ChromaDistanceMetric.L2 => 1.0 / (1.0 + math.max(0.0, distance))
        case _                       => 1.0 - distance / 2.0
      }
      VectorScores.clamp(s)
    }

  private def parseQueryResponse(json: ujson.Value, metric: ChromaDistanceMetric): Seq[ScoredRecord] = {
    val obj       = json.obj
    val ids       = obj.get("ids").flatMap(firstNestedArr).getOrElse(Seq.empty).map(_.str)
    val distances = obj.get("distances").flatMap(firstNestedArr).getOrElse(Seq.empty)
    val documents = obj.get("documents").flatMap(firstNestedArr).getOrElse(Seq.empty)
    val metadatas = obj.get("metadatas").flatMap(firstNestedArr).getOrElse(Seq.empty)
    val embeds    = obj.get("embeddings").flatMap(firstNestedArr).getOrElse(Seq.empty)

    ids.indices
      .map { i =>
        val id   = ids(i)
        val dist = distances.lift(i).collect { case ujson.Num(n) => n }.getOrElse(Double.NaN)
        val doc  = documents.lift(i).collect { case ujson.Str(s) => s }
        val meta = metadatas.lift(i).collect { case o: ujson.Obj => o }
        val emb  = embeds.lift(i).map(parseEmbedding).getOrElse(Array.emptyFloatArray)
        ScoredRecord(decodeRecord(id, emb, doc, meta)._1, score(dist, metric))
      }
      .sortBy(-_.score)
  }

  private def parseMetaIndexResponse(json: ujson.Value): Vector[(String, Long)] = {
    val obj       = json.obj
    val ids       = obj.get("ids").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty).map(_.str)
    val metadatas = obj.get("metadatas").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty)
    ids.indices.iterator.map { i =>
      val seq = metadatas
        .lift(i)
        .collect { case o: ujson.Obj => o }
        .flatMap(_.value.get(SeqField))
        .collect { case ujson.Num(n) => n.toLong }
        .getOrElse(0L)
      ids(i) -> seq
    }.toVector
  }

  private def parseExistingKeys(json: ujson.Value): Map[String, Set[String]] = {
    val obj       = json.obj
    val ids       = obj.get("ids").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty).map(_.str)
    val metadatas = obj.get("metadatas").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty)
    ids.indices.iterator.map { i =>
      val keys = metadatas
        .lift(i)
        .collect { case o: ujson.Obj => o }
        .map(_.value.keys.filterNot(isReservedKey).toSet)
        .getOrElse(Set.empty)
      ids(i) -> keys
    }.toMap
  }

  private def parseGetResponse(json: ujson.Value): Vector[(VectorRecord, Long)] = {
    val obj       = json.obj
    val ids       = obj.get("ids").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty).map(_.str)
    val documents = obj.get("documents").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty)
    val metadatas = obj.get("metadatas").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty)
    val embeds    = obj.get("embeddings").collect { case ujson.Arr(a) => a.toSeq }.getOrElse(Seq.empty)

    ids.indices.iterator.map { i =>
      val id   = ids(i)
      val doc  = documents.lift(i).collect { case ujson.Str(s) => s }
      val meta = metadatas.lift(i).collect { case o: ujson.Obj => o }
      val emb  = embeds.lift(i).map(parseEmbedding).getOrElse(Array.emptyFloatArray)
      decodeRecord(id, emb, doc, meta)
    }.toVector
  }
}

object ChromaVectorStore {

  final private case class CollectionInfo(id: String, dimension: Option[Int], space: Option[ChromaDistanceMetric])

  final private[chroma] case class EncodedRecord(
    idJson: String,
    embJson: String,
    docJson: String,
    metaJson: String
  ) {
    val byteSize: Int =
      idJson.getBytes(StandardCharsets.UTF_8).length +
        embJson.getBytes(StandardCharsets.UTF_8).length +
        docJson.getBytes(StandardCharsets.UTF_8).length +
        metaJson.getBytes(StandardCharsets.UTF_8).length + 4
  }

  private val Provider: ProviderId = ProviderId("chroma")

  // Match Chroma Cloud quotas (300 records per write, 300 results returned) and stay safely under ~40 MB payloads.
  private[chroma] val UpsertChunk: Int    = 300
  private[chroma] val IdChunk: Int        = 300
  private[chroma] val ReadPage: Int       = 300
  private[chroma] val MaxUpsertBytes: Int = 32 * 1024 * 1024

  private val UpsertPrefix = """{"ids":["""
  private val UpsertDocs   = """],"documents":["""
  private val UpsertEmbs   = """],"embeddings":["""
  private val UpsertMetas  = """],"metadatas":["""
  private val UpsertSuffix = """]}"""

  private[chroma] val UpsertEnvelopeBytes: Int =
    (UpsertPrefix + UpsertDocs + UpsertEmbs + UpsertMetas + UpsertSuffix).getBytes(StandardCharsets.UTF_8).length

  private val seqs = new AtomicLong(0L)

  private[chroma] def nextSeq(): Long =
    seqs.updateAndGet(prev => math.max(prev + 1L, System.currentTimeMillis() * 1000L))

  private def isSuccess(response: HttpResponse): Boolean =
    response.statusCode >= 200 && response.statusCode < 300

  private def encode(segment: String): String =
    URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20")

  private[chroma] def encodeEmbedding(vector: Array[Float]): String = {
    val b = new StringBuilder(vector.length * 8 + 2)
    b.append('[')
    var i = 0
    while (i < vector.length) {
      if (i > 0) b.append(',')
      b.append(vector(i).toString)
      i += 1
    }
    b.append(']').toString
  }

  private[chroma] def chunkEncodedRecords(
    records: Seq[EncodedRecord],
    maxItems: Int,
    maxBytes: Int
  ): Vector[Vector[EncodedRecord]] = {
    val out     = Vector.newBuilder[Vector[EncodedRecord]]
    var current = Vector.newBuilder[EncodedRecord]
    var count   = 0
    var bytes   = UpsertEnvelopeBytes

    records.foreach { rec =>
      if (count > 0 && (count >= maxItems || bytes + rec.byteSize > maxBytes)) {
        out += current.result()
        current = Vector.newBuilder[EncodedRecord]
        count = 0
        bytes = UpsertEnvelopeBytes
      }
      current += rec
      count += 1
      bytes += rec.byteSize
    }
    if (count > 0) out += current.result()
    out.result()
  }

  private def assembleUpsertBody(chunk: Seq[EncodedRecord]): String = {
    val totalBytes = UpsertEnvelopeBytes + chunk.iterator.map(_.byteSize).sum
    val b          = new StringBuilder(totalBytes)
    def appendField(pick: EncodedRecord => String): Unit = {
      var i = 0
      while (i < chunk.size) {
        if (i > 0) b.append(',')
        b.append(pick(chunk(i)))
        i += 1
      }
    }
    b.append(UpsertPrefix)
    appendField(_.idJson)
    b.append(UpsertDocs)
    appendField(_.docJson)
    b.append(UpsertEmbs)
    appendField(_.embJson)
    b.append(UpsertMetas)
    appendField(_.metaJson)
    b.append(UpsertSuffix).toString
  }

  private def parseEmbedding(value: ujson.Value): Array[Float] = value match {
    case ujson.Arr(values) => values.iterator.map(_.num.toFloat).toArray
    case _                 => Array.emptyFloatArray
  }

  private def firstNestedArr(value: ujson.Value): Option[Seq[ujson.Value]] = value match {
    case ujson.Arr(outer) if outer.nonEmpty =>
      outer.head match {
        case ujson.Arr(inner) => Some(inner.toSeq)
        case _                => None
      }
    case _ => None
  }

  private def parseCollection(json: ujson.Value): CollectionInfo = {
    val obj        = json.obj
    val id         = obj("id").str
    val dim        = obj.get("dimension").collect { case ujson.Num(n) => n.toInt }
    val configJson = obj.get("configuration_json").collect { case o: ujson.Obj => o }
    def configSpace(block: String): Option[ChromaDistanceMetric] =
      configJson
        .flatMap(_.value.get(block))
        .collect { case o: ujson.Obj => o }
        .flatMap(_.value.get("space"))
        .collect { case ujson.Str(s) => s }
        .flatMap(ChromaDistanceMetric.fromString)
    val metaSpace = obj
      .get("metadata")
      .collect { case o: ujson.Obj => o }
      .flatMap(_.value.get("hnsw:space"))
      .collect { case ujson.Str(s) => s }
      .flatMap(ChromaDistanceMetric.fromString)
    CollectionInfo(id, dim, configSpace("hnsw").orElse(configSpace("spann")).orElse(metaSpace))
  }

  /**
   * A store over `config`'s collection, sending through `httpClient`, which stays the caller's to close.
   *
   * No request is sent: the collection is created on the first upsert.
   */
  def apply(config: ChromaConfig, httpClient: Llm4sHttpClient): Result[ChromaVectorStore] =
    config.validate.map(valid => new ChromaVectorStore(valid, httpClient, ownsClient = false))

  /** A store over `config`'s collection with a JDK HTTP client of its own, closed by [[ChromaVectorStore#close]]. */
  def apply(config: ChromaConfig): Result[ChromaVectorStore] =
    config.validate.map(valid => new ChromaVectorStore(valid, Llm4sHttpClient.create(), ownsClient = true))

  /** A store over `collection` of a local Chroma server without authentication (`http://localhost:8000`). */
  def local(collection: String = ChromaConfig.DefaultCollection): Result[ChromaVectorStore] =
    apply(ChromaConfig(collection = collection))
}
