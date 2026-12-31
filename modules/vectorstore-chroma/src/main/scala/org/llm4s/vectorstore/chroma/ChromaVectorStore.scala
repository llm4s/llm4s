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
 * `configuration.hnsw.space`. Reads of a missing collection answer as empty, and deletes/`clear()` succeed on one.
 *
 * Metadata filtering translates `All`, `Equals`, `In` (including empty), `And`, `Or`, and `Not` over those (`$ne` and
 * `$nin` include missing keys in Chroma 1.x). `HasKey`, `Contains`, numeric/time/integer range filters, and list
 * filters are refused with a [[org.llm4s.error.ValidationError]] so the store never returns silent wrong results.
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
        _       <- checkBatchDimensions(records)
        encoded <- encodeAll(records)
        info    <- ensureCollection()
        _ <- info.dimension match {
          case Some(existing) => checkAgainstExpected(records, existing)
          case None           => Right(())
        }
        _ <- records.zip(encoded).grouped(UpsertChunk).foldLeft[Result[Unit]](Right(())) { (acc, chunk) =>
          acc.flatMap { _ =>
            val body = ujson.Obj(
              "ids"        -> ujson.Arr.from(chunk.map { case (r, _) => ujson.Str(r.id) }),
              "embeddings" -> ujson.Arr.from(chunk.map { case (r, _) => vectorJson(r.embedding) }),
              "documents"  -> ujson.Arr.from(chunk.map { case (r, _) => ujson.Str(r.content.getOrElse("")) }),
              "metadatas"  -> ujson.Arr.from(chunk.map { case (_, m) => m })
            )
            postOk("upsert", s"${dataUrl(info.id)}/upsert", body).map(_ => ())
          }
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
              checkQueryDimension(queryVector, expectedDim).flatMap { _ =>
                val body = ujson.Obj(
                  "query_embeddings" -> ujson.Arr(vectorJson(queryVector)),
                  "n_results"        -> topK,
                  "include"          -> ujson.Arr("documents", "metadatas", "distances", "embeddings")
                )
                query match {
                  case Query.Where(w) => body("where") = w
                  case _              => ()
                }
                postJson("search", s"${dataUrl(info.id)}/query", body).flatMap { json =>
                  parse("search")(parseQueryResponse(json))
                }
              }
          }
    } yield hits

  override def get(id: String): Result[Option[VectorRecord]] =
    getBatch(Seq(id)).map(_.headOption)

  override def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] =
    if (ids.isEmpty) Right(Seq.empty)
    else
      getCollection().flatMap {
        case None => Right(Seq.empty)
        case Some(info) =>
          ids.grouped(IdChunk).foldLeft[Result[Vector[VectorRecord]]](Right(Vector.empty)) { (acc, chunk) =>
            acc.flatMap { found =>
              val body = ujson.Obj(
                "ids"     -> ujson.Arr.from(chunk.map(ujson.Str(_))),
                "include" -> ujson.Arr("documents", "metadatas", "embeddings")
              )
              postJson("get batch", s"${dataUrl(info.id)}/get", body).flatMap { json =>
                parse("get batch")(found ++ parseGetResponse(json).map(_._1))
              }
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
              collectRecords(info.id, whereOpt, offset = 0, acc = Vector.empty).map { all =>
                all.sortBy { case (rec, seq) => (seq, rec.id) }.map(_._1).drop(offset).take(limit)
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
  private def collectRecords(
    collectionId: String,
    where: Option[ujson.Obj],
    offset: Int,
    acc: Vector[(VectorRecord, Long)]
  ): Result[Vector[(VectorRecord, Long)]] = {
    val body = ujson.Obj(
      "include" -> ujson.Arr("documents", "metadatas", "embeddings"),
      "limit"   -> ReadPage,
      "offset"  -> offset
    )
    where.foreach(w => body("where") = w)
    postJson("list", s"${dataUrl(collectionId)}/get", body) match {
      case Left(err) => Left(err)
      case Right(json) =>
        parse("list")(parseGetResponse(json)) match {
          case Left(err)                           => Left(err)
          case Right(page) if page.isEmpty         => Right(acc)
          case Right(page) if page.size < ReadPage => Right(acc ++ page)
          case Right(page) => collectRecords(collectionId, where, offset + page.size, acc ++ page)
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

  private def encodeAll(records: Seq[VectorRecord]): Result[Vector[ujson.Obj]] =
    records.foldLeft[Result[Vector[ujson.Obj]]](Right(Vector.empty)) { (acc, r) =>
      acc.flatMap(done => encodeMetadata(r.metadata, r.content, nextSeq()).map(done :+ _))
    }

  private def postOk(operation: String, url: String, body: ujson.Obj): Result[HttpResponse] =
    httpClient.post(url, headers = jsonHeaders, body = ujson.write(body), timeout = config.timeout).flatMap {
      response =>
        if (isSuccess(response)) Right(response)
        else Left(failure(operation, response))
    }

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

  private def score(distance: Double): Double =
    if (distance.isNaN || distance.isInfinite) 0.0
    else {
      val s = config.distanceMetric match {
        case ChromaDistanceMetric.L2 => 1.0 / (1.0 + math.max(0.0, distance))
        case _                       => 1.0 - distance / 2.0
      }
      VectorScores.clamp(s)
    }

  private def parseQueryResponse(json: ujson.Value): Seq[ScoredRecord] = {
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
        ScoredRecord(decodeRecord(id, emb, doc, meta)._1, score(dist))
      }
      .sortBy(-_.score)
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

  final private case class CollectionInfo(id: String, dimension: Option[Int])

  private val Provider: ProviderId = ProviderId("chroma")

  private[chroma] val UpsertChunk: Int = 500
  private[chroma] val IdChunk: Int     = 1000
  private[chroma] val ReadPage: Int    = 1000

  private val seqs = new AtomicLong(0L)

  private[chroma] def nextSeq(): Long =
    seqs.updateAndGet(prev => math.max(prev + 1L, System.currentTimeMillis() * 1000L))

  private def isSuccess(response: HttpResponse): Boolean =
    response.statusCode >= 200 && response.statusCode < 300

  private def encode(segment: String): String =
    URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20")

  private def vectorJson(vector: Array[Float]): ujson.Arr =
    ujson.Arr.from(vector.iterator.map(f => ujson.Num(f.toDouble)))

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
    val obj = json.obj
    val id  = obj("id").str
    val dim = obj.get("dimension").collect { case ujson.Num(n) => n.toInt }
    CollectionInfo(id, dim)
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
