package org.llm4s.toolapi.builtin.search

import org.llm4s.util.Deadlines

import org.llm4s.error.{ ConfigurationError, LLMError, TimeoutError, ValidationError }
import org.llm4s.http.{ HttpFailures, HttpMethod, HttpRequest, HttpResponse, Llm4sHttpClient }
import org.llm4s.types.Result

import java.io.InputStream
import java.net.SocketTimeoutException
import scala.annotation.tailrec
import scala.concurrent.duration.{ Deadline, Duration, FiniteDuration }
import scala.util.Using

/**
 * The one request path and the one set of checks the three search tools share (#3058).
 *
 *  - A response body is read at most [[MaxResponseBytes]] bytes (a longer one is refused, never held whole), and the
 *    whole call - head and body - within its timeout: the deadline is checked before every read, so a server that
 *    drips a byte at a time cannot stretch it.
 *  - A configuration is checked when the tool is built: an `https` URL, a non-empty key, a positive timeout and a
 *    result count in range, so a mistake fails at the edge rather than mid-conversation or with the key in clear
 *    text.
 */
private[search] object SearchHttp {

  /** The largest search response read: far above any page of results, far below what would hurt memory. */
  val MaxResponseBytes: Int = 4 * 1024 * 1024

  /** A GET with `params` as its query, read bounded within `timeout`. */
  def get(
    client: Llm4sHttpClient,
    url: String,
    params: Map[String, String],
    headers: Map[String, String],
    timeout: FiniteDuration,
    maxBytes: Int = MaxResponseBytes
  ): Result[HttpResponse] =
    fetch(client, HttpRequest(HttpMethod.Get, url, headers, params).withTimeout(timeout), timeout, maxBytes)

  /** A POST of `body` as text, read bounded within `timeout`. */
  def post(
    client: Llm4sHttpClient,
    url: String,
    headers: Map[String, String],
    body: String,
    timeout: FiniteDuration,
    maxBytes: Int = MaxResponseBytes
  ): Result[HttpResponse] =
    fetch(
      client,
      HttpRequest(HttpMethod.Post, url, headers).withTextBody(body).withTimeout(timeout),
      timeout,
      maxBytes
    )

  private def fetch(
    client: Llm4sHttpClient,
    request: HttpRequest,
    timeout: FiniteDuration,
    maxBytes: Int
  ): Result[HttpResponse] = {
    val deadline = Deadlines.after(timeout)
    client.send(request).flatMap { response =>
      HttpFailures
        .attempt(request.method.name, request.url, timeout)(
          Using.resource(response.body)(readBounded(_, maxBytes, deadline))
        )
        .flatMap {
          case None =>
            Left(ValidationError("response", s"The search response is larger than $maxBytes bytes, so it was not read"))
          case Some(bytes) =>
            Right(
              HttpResponse(
                response.statusCode,
                new String(bytes, HttpFailures.charsetOf(response.headers)),
                response.headers
              )
            )
        }
        .left
        .map {
          case e: LLMError if deadline.isOverdue() && !e.isInstanceOf[TimeoutError] =>
            TimeoutError(s"search request did not complete within $timeout", timeout, "http.search")
          case e => e
        }
    }
  }

  /** At most `maxBytes` bytes of `in`, or `None` when it holds more; a read past `deadline` fails. */
  private[search] def readBounded(in: InputStream, maxBytes: Int, deadline: Deadline): Option[Array[Byte]] = {
    val out    = new java.io.ByteArrayOutputStream(math.min(maxBytes + 1, 8192))
    val buffer = new Array[Byte](8192)
    @tailrec def loop(total: Int): Option[Array[Byte]] =
      if (total > maxBytes) None
      else if (deadline.isOverdue()) throw new SocketTimeoutException("deadline reached while reading the response")
      else {
        val n = in.read(buffer, 0, math.min(buffer.length, maxBytes + 1 - total))
        if (n < 0) Some(out.toByteArray)
        else {
          out.write(buffer, 0, n)
          loop(total + n)
        }
      }
    loop(0)
  }

  // ---- configuration checks, shared by the three tools

  /** `url` trimmed, when it is an `https` URL. */
  def https(url: String, field: String = "apiUrl"): Result[String] = {
    val trimmed = url.trim
    if (trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("https://") && trimmed.length > "https://".length)
      Right(trimmed)
    else Left(ConfigurationError(s"$field must be an https URL, got: '$trimmed'", List(field)))
  }

  /** The key, when it is not blank. */
  def nonEmptyKey(key: String, field: String = "apiKey"): Result[String] =
    if (key.trim.nonEmpty) Right(key.trim) else Left(ConfigurationError(s"$field is required", List(field)))

  /** A timeout above zero, which the JDK's request builder requires. */
  def positiveTimeout(timeout: FiniteDuration): Result[FiniteDuration] =
    if (timeout > Duration.Zero) Right(timeout)
    else Left(ConfigurationError(s"timeout must be positive, got: $timeout", List("timeout")))

  /** A result count from 1 to `max`. */
  def countInRange(count: Int, max: Int, field: String = "count"): Result[Int] =
    if (count >= 1 && count <= max) Right(count)
    else Left(ConfigurationError(s"$field must be from 1 to $max, got: $count", List(field)))

  /** A query that is not blank, trimmed. */
  def nonEmptyQuery(query: String, field: String): Either[String, String] =
    if (query.trim.nonEmpty) Right(query.trim) else Left(s"$field cannot be empty")
}
