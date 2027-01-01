package org.llm4s.vectorstore.elasticsearch

import org.llm4s.error.{ AuthenticationError, LLMError, ProcessingError, RateLimitError, ServiceError }
import org.llm4s.http.{ HttpResponse, Llm4sHttpClient }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.util.Redaction

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

/**
 * What every request to one index of a cluster needs, whichever llm4s type sends it: the vector stores
 * ([[SearchBackend]]) and the keyword indexes ([[SearchKeywordStore]]) over Elasticsearch and OpenSearch.
 */
private[vectorstore] trait SearchEndpoint {

  /** The product's name, for messages: `Elasticsearch`. */
  def product: String

  /** The provider name errors carry: `elasticsearch`. */
  def errorId: String

  /** The cluster's root URL, without a trailing slash. */
  def root: String
  def index: String
  def timeout: FiniteDuration
  def refreshOnWrite: Boolean

  /** The `Authorization` header, if any. */
  def authHeaders: Map[String, String]

  /** Every configured credential, masked wherever an error body echoes it. */
  def secrets: Seq[String]
}

/**
 * The requests to one index that the vector stores and the keyword indexes share: `_bulk` in chunks with one refresh,
 * `_delete_by_query`, `_count`, reads whose missing index means an empty one, and how a response becomes a `Result`.
 * A non-2xx status is typed by [[failure]]; every body quoted in an error is scrubbed of the configured credentials.
 */
final private[vectorstore] class SearchHttp(endpoint: SearchEndpoint, httpClient: Llm4sHttpClient) {

  val indexUrl: String = s"${endpoint.root}/${endpoint.index}"

  val product: String = endpoint.product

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
  def bulkAll(operation: String, bodies: Iterator[String], tolerateNotFound: Boolean): Result[Unit] = {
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
    if (!endpoint.refreshOnWrite) Right(())
    else
      httpClient
        .post(s"$indexUrl/_refresh", headers = jsonHeaders, body = "", timeout = endpoint.timeout)
        .flatMap(json(s"$operation refresh", _))
        .map(_ => ())

  private def bulk(operation: String, body: String, tolerateNotFound: Boolean, refresh: String): Result[Unit] = {
    val url = s"$indexUrl/_bulk$refresh"
    httpClient
      .post(
        url,
        headers = authHeaders ++ Map("Content-Type" -> "application/x-ndjson"),
        body = body,
        timeout = endpoint.timeout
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

  def deleteByQuery(operation: String, query: ujson.Obj): Result[Long] =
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

  def countMatching(query: ujson.Obj): Result[Long] =
    postOptional("count", s"$indexUrl/_count", ujson.Obj("query" -> query)).flatMap {
      case None       => Right(0L)
      case Some(json) => parse("count")(json("count").num.toLong)
    }

  /** A POST whose 404 means the index does not exist yet: `None`, which the caller reads as an empty store. */
  def postOptional(operation: String, url: String, body: ujson.Value): Result[Option[ujson.Value]] =
    httpClient.post(url, headers = jsonHeaders, body = ujson.write(body), timeout = endpoint.timeout).flatMap {
      response =>
        if (response.statusCode == 404 && isIndexMissing(response)) Right(None)
        else json(operation, response).map(Some(_))
    }

  def getJson(operation: String, url: String): Result[ujson.Value] =
    httpClient.get(url, headers = authHeaders, timeout = endpoint.timeout).flatMap(json(operation, _))

  def json(operation: String, response: HttpResponse): Result[ujson.Value] =
    if (!isSuccess(response)) Left(failure(operation, response))
    else
      Try(ujson.read(response.body)).toEither.left.map(e =>
        ProcessingError(storeId, s"$product $operation returned unreadable JSON: ${exceptionText(e)}")
      )

  def parse[A](operation: String)(thunk: => A): Result[A] =
    Try(thunk).toEither.left.map(e =>
      ProcessingError(
        storeId,
        s"$product $operation returned an unexpected response: ${e.getClass.getSimpleName}: ${exceptionText(e)}"
      )
    )

  def storeId: String = s"${endpoint.errorId}-store"

  def isSuccess(response: HttpResponse): Boolean =
    response.statusCode >= 200 && response.statusCode < 300

  def isIndexMissing(response: HttpResponse): Boolean =
    response.body.contains("index_not_found_exception")

  def failure(operation: String, response: HttpResponse): LLMError = {
    val body = scrub(response.body)
    response.statusCode match {
      case 401 | 403 => AuthenticationError(ProviderId(endpoint.errorId), s"$product $operation refused: $body")
      case 429       => RateLimitError(ProviderId(endpoint.errorId))
      case status    => ServiceError(status, ProviderId(endpoint.errorId), s"$product $operation failed: $body")
    }
  }

  /** An exception's message, scrubbed as a body is; its class name when it has no message. */
  private def exceptionText(e: Throwable): String =
    Option(e.getMessage).fold(e.getClass.getSimpleName)(scrub)

  /** Masks the configured credentials wherever a body echoes them, then applies the shared redaction. */
  def scrub(text: String): String =
    Redaction.safeBody(endpoint.secrets.filter(_.nonEmpty).foldLeft(text)((t, s) => t.replace(s, "***")))

  def refreshParam(value: String): String =
    if (endpoint.refreshOnWrite) s"?refresh=$value" else ""

  def authHeaders: Map[String, String] = endpoint.authHeaders

  def jsonHeaders: Map[String, String] = authHeaders ++ Map("Content-Type" -> "application/json")

  def encode(id: String): String =
    URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20")

  /** The hits of a `_search` response. */
  def hits(json: ujson.Value): Seq[ujson.Value] =
    json("hits")("hits").arr.toSeq
}
