package org.llm4s.agent.a2a

import org.llm4s.error.{ LLMError, NetworkError, TimeoutError, ValidationError }
import org.llm4s.http.{ HttpFailures, HttpMethod, HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.syntax.toResult
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.util.Redaction

import java.io.{ BufferedReader, IOException, InputStream, InputStreamReader, InterruptedIOException }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.{ Try, Using }

/**
 * Requests to a remote agent through `http`, with every wait and every read bounded.
 *
 * Core's client gives up after 10 seconds unless told otherwise, between two reads too, and a healthy A2A stream is
 * silent for longer: each request here names its own limits ([[RpcConnection.Limits]]).
 */
final private[a2a] class RpcConnection(http: Llm4sHttpClient, headers: Map[String, String]):
  import RpcConnection.*

  /** The JSON at `url`. */
  def get(url: String, limits: Limits): Result[ujson.Value] =
    exchange(HttpRequest(HttpMethod.Get, url, all("Accept" -> "application/json")), limits)((_, body) =>
      whole(url, limits, body).flatMap(json)
    )

  /**
   * Calls `method`, passing each result in the reply, one or a stream of them, to `each` until it says `false`. A
   * JSON-RPC error is a [[A2aError.Refused]].
   */
  def call(url: String, method: String, params: ujson.Obj, limits: Limits)(
    each: Json => Result[Boolean]
  ): Result[Unit] =
    val request = HttpRequest(
      HttpMethod.Post,
      url,
      all(
        "Content-Type" -> "application/json",
        "Accept"       -> s"application/json, ${A2aSse.ContentType}",
        "A2A-Version"  -> A2aAgentCard.ProtocolVersion
      )
    ).withTextBody(
      ujson.write(ujson.Obj("jsonrpc" -> Wire.Version, "id" -> 1, "method" -> method, "params" -> params))
    )
    exchange(request, limits) { (response, body) =>
      if response.header("Content-Type").exists(_.trim.toLowerCase(Locale.ROOT).startsWith(A2aSse.ContentType)) then
        events(url, limits, new BufferedReader(new InputStreamReader(body, UTF_8)))(
          json(_).flatMap(result).flatMap(each)
        )
      else whole(url, limits, body).flatMap(json).flatMap(result).flatMap(each).map(_ => ())
    }

  /** The application's headers, and ours, which win. */
  private def all(ours: (String, String)*): Map[String, String] =
    headers.filterNot((name, _) => ours.exists(_._1.equalsIgnoreCase(name))) ++ ours

  private def exchange[A](request: HttpRequest, limits: Limits)(
    read: (StreamingHttpResponse, InputStream) => Result[A]
  ): Result[A] =
    val started = System.nanoTime()
    http.send(request.withResponseTimeout(limits.head).withIdleTimeout(limits.idle)).flatMap { response =>
      val open: AutoCloseable = () => Try(response.body.close()): Unit
      Using.resource(open) { _ =>
        val body = new BoundedBody(response.body, limits, started)
        if response.statusCode >= 200 && response.statusCode < 300 then read(response, body)
        else
          // the error's body is a courtesy: what can be read of it is quoted, redacted and cut
          val quoted = reading(request.url, limits)(new String(body.readNBytes(ErrorBytes), UTF_8)).getOrElse("")
          Left(
            HttpResponse
              .serviceError(HttpResponse(response.statusCode, "", response.headers), Remote, Redaction.safeBody(quoted))
          )
      }
    }

  private def whole(url: String, limits: Limits, body: InputStream): Result[String] =
    reading(url, limits)(new String(body.readAllBytes(), UTF_8))

  /**
   * Reads Server-Sent Events, of which A2A uses the `data` field only. An event the stream breaks off in is dropped, as
   * the standard says. (`SSEParser` in core searches its whole buffer again at each chunk, too slow for what an
   * untrusted server may send.)
   */
  private def events(url: String, limits: Limits, lines: BufferedReader)(
    each: String => Result[Boolean]
  ): Result[Unit] =
    @tailrec def next(data: Vector[String]): Result[Unit] =
      reading(url, limits)(Option(lines.readLine())) match
        case Left(error)                     => Left(error)
        case Right(None)                     => Right(())
        case Right(Some("")) if data.isEmpty => next(data)
        case Right(Some("")) =>
          each(data.mkString("\n")) match
            case Right(true) => next(Vector.empty)
            case ended       => ended.map(_ => ())
        case Right(Some(line)) if line.startsWith("data:") => next(data :+ line.drop(5).stripPrefix(" "))
        case Right(Some(_))                                => next(data)
    next(Vector.empty)

  private def json(text: String): Result[ujson.Value] =
    Try(ujson.read(text)).toResult.left.map(_ => ValidationError("a2a.response", "the agent did not send valid JSON"))

  private def result(response: ujson.Value): Result[Json] =
    val reply = Json(response, "the response")
    reply.obj("error").flatMap {
      case Some(error) =>
        for
          code    <- error.int("code")
          reason  <- error.optString("message")
          refused <- Left(A2aError.Refused(code, Redaction.safeBody(reason.getOrElse("no reason given"))))
        yield refused
      case None => reply.obj("result").flatMap(_.toRight(ValidationError("a2a.response", "the response has no result")))
    }

private[a2a] object RpcConnection:

  /**
   * How long to wait for a response to begin (`head`), for more of it (`idle`) and for all of it (`total`), and how many
   * bytes of it to read.
   */
  final case class Limits(head: FiniteDuration, idle: FiniteDuration, total: FiniteDuration, bytes: Int)

  private val Remote     = ProviderId("a2a")
  private val ErrorBytes = 64 * 1024

  /** Carries the error for a limit out of a read. */
  final private class Exceeded(val error: LLMError) extends IOException(error.message)

  /** `read`, its failure as core's error for it, or as the limit that was passed. */
  private def reading[A](url: String, limits: Limits)(read: => A): Result[A] =
    HttpFailures.attempt("A2A", url, limits.idle)(read).left.map {
      case e: NetworkError => e.cause.collect { case exceeded: Exceeded => exceeded.error }.getOrElse(e)
      case e               => e
    }

  /** `in`, up to `limits.bytes` and `limits.total` after `started`. Also ends a call whose thread is interrupted. */
  final private class BoundedBody(in: InputStream, limits: Limits, started: Long) extends InputStream:
    private var count = 0L

    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(bytes: Array[Byte], offset: Int, length: Int): Int =
      if Thread.currentThread().isInterrupted then throw new InterruptedIOException("interrupted")
      if System.nanoTime() - started >= limits.total.toNanos then
        throw new Exceeded(TimeoutError(s"The remote agent took longer than ${limits.total}", limits.total, "a2a.call"))
      val n = in.read(bytes, offset, length)
      if n > 0 then count += n
      if count > limits.bytes then
        throw new Exceeded(ValidationError("a2a.response", s"is longer than the ${limits.bytes} bytes allowed"))
      n
