package org.llm4s.toolapi.builtin.http

import org.llm4s.core.safety.UsingOps.using
import org.llm4s.toolapi._
import org.llm4s.types.Result
import org.llm4s.util.{ DurationRounding, Redaction }
import upickle.default._

import java.io.InputStream
import java.net.{ HttpURLConnection, SocketTimeoutException, URI }
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{ Executors, ScheduledThreadPoolExecutor, ThreadFactory, TimeUnit, TimeoutException }
import scala.annotation.tailrec
import scala.concurrent.duration.{ Deadline, Duration, DurationInt, DurationLong, FiniteDuration }
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.util.Try

/**
 * HTTP response result.
 */
case class HTTPResult(
  url: String,
  method: String,
  statusCode: Int,
  statusMessage: String,
  headers: Map[String, String],
  body: String,
  contentType: Option[String],
  contentLength: Long,
  truncated: Boolean,
  @upickle.implicits.key("responseTimeMs") responseTime: FiniteDuration,
  binary: Boolean = false
)

object HTTPResult {
  import org.llm4s.util.DurationJson.millisRW
  implicit val httpResultRW: ReadWriter[HTTPResult] = macroRW[HTTPResult]
}

/**
 * Tool for making HTTP requests.
 *
 * Features:
 * - Support for GET, POST, PUT, DELETE, HEAD, OPTIONS (not PATCH, which `HttpURLConnection` cannot send)
 * - Request headers and body
 * - Domain allowlist/blocklist for security
 * - Response size limits
 * - Configurable timeout, bounding the whole call (connect, every redirect hop and the body read)
 * - Run as an agent's call, a POST, PUT or DELETE carries the call's idempotency key as an `Idempotency-Key`
 *   header, so a server that honours it does the write once however often the agent runs the call; a header of that
 *   name set in the call's `headers` is kept instead
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.builtin.http._
 *
 * for {
 *   httpTool <- HTTPTool.createSafe(
 *     HttpConfig(allowedDomains = Some(Seq("api.example.com")), allowedMethods = Seq("GET", "POST"))
 *   )
 *   registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(httpTool))
 * } yield registry
 * }}}
 */
object HTTPTool {

  private def createSchema = Schema
    .`object`[Map[String, Any]]("HTTP request parameters")
    .withProperty(
      Schema.property(
        "url",
        Schema.string("The URL to request (must include protocol, e.g., https://)")
      )
    )
    .withProperty(
      Schema.property(
        "method",
        Schema
          .string("HTTP method (default: GET)")
          .withEnum(Seq("GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS"))
      )
    )
    .withProperty(
      Schema.property(
        "headers",
        Schema.`object`[Map[String, String]]("Request headers as key-value pairs")
      )
    )
    .withProperty(
      Schema.property(
        "body",
        Schema.string("Request body (for POST, PUT or DELETE)")
      )
    )
    .withProperty(
      Schema.property(
        "content_type",
        Schema
          .string("Content-Type header (default: application/json for POST, PUT or DELETE)")
          .withEnum(Seq("application/json", "application/x-www-form-urlencoded", "text/plain", "application/xml"))
      )
    )

  /**
   * Create an HTTP tool with the given configuration, returning a Result for safe error handling.
   *
   * @param maxResultChars the most characters of a response body handed to the model; a longer body is cut there and
   *                       the result's `truncated` is `true` (#3273). The default is
   *                       [[org.llm4s.toolapi.builtin.BuiltinTools.DefaultMaxResultChars]]
   */
  def createSafe(
    config: HttpConfig = HttpConfig(),
    maxResultChars: Int = org.llm4s.toolapi.builtin.BuiltinTools.DefaultMaxResultChars
  ): Result[ToolFunction[HTTPResult]] =
    ToolBuilder[HTTPResult](
      name = "http_request",
      description = s"Make HTTP requests to fetch or send data. " +
        s"Allowed methods: ${config.normalizedAllowedMethods.mkString(", ")}. " +
        s"Blocked domains: ${config.blockedDomains.mkString(", ")}. " +
        config.allowedDomains
          .map(d => s"Allowed domains: ${d.mkString(", ")}")
          .getOrElse("All domains allowed (except blocked).") +
        s" Timeout: ${config.timeout.toMillis}ms." +
        s" A body over $maxResultChars characters is cut there, and the result's truncated is true.",
      schema = createSchema
    ).withHandler { extractor =>
      for {
        urlStr <- extractor.getString("url")
        // absent or null takes the default; a wrong type refuses the call rather than being dropped (#3057)
        method      <- extractor.getOptionalString("method").map(_.getOrElse("GET").trim)
        headers     <- extractHeaders(extractor)
        bodyOpt     <- extractor.getOptionalString("body")
        contentType <- extractor.getOptionalString("content_type")
        headersOpt = withIdempotencyKey(headers, method, extractor.call)
        result <- makeRequest(urlStr, method, headersOpt, bodyOpt, contentType, config).left.map(
          ToolHandlerError.failed
        )
      } yield capped(result, maxResultChars)
    }.build()
      .map(
        org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.http(config))
      )

  /** `result` with its body cut to `maxChars` characters (never inside a surrogate pair), marked `truncated`. */
  private[builtin] def capped(result: HTTPResult, maxChars: Int): HTTPResult =
    if (result.body.length <= maxChars) result
    else {
      val end =
        if (maxChars > 0 && Character.isHighSurrogate(result.body.charAt(maxChars - 1))) maxChars - 1 else maxChars
      result.copy(body = result.body.take(math.max(0, end)), truncated = true)
    }

  /** The `headers` object, `None` when it is absent or null; not an object, or a value not a string, refuses the call. */
  private def extractHeaders(extractor: SafeParameterExtractor): Either[ToolHandlerError, Option[Map[String, String]]] =
    extractor.getObject("headers") match {
      case Left(_: ToolParameterError.MissingParameter | _: ToolParameterError.NullParameter) => Right(None)
      case Left(other)                                                                        => Left(other)
      case Right(obj) =>
        obj.value
          .foldLeft[Either[ToolHandlerError, Map[String, String]]](Right(Map.empty)) {
            case (Right(acc), (k, ujson.Str(v))) => Right(acc + (k -> v))
            case (Right(_), (k, _))              => Left(ToolHandlerError.failed(s"Header '$k' must be a string"))
            case (failed, _)                     => failed
          }
          .map(Some(_))
    }

  /**
   * Methods that write, and so carry an agent call's idempotency key (#1740). They are also the only methods a
   * request body is sent with (#3048): `HttpURLConnection` sends any request whose body is written as a `POST`.
   */
  private val KeyedMethods: Set[String] = Set("POST", "PUT", "DELETE")

  /**
   * `headers` with `Idempotency-Key: <the call's key>` added when the tool runs as an agent's call (`call` is set) with
   * a method that writes, unless the headers already name one (in any case).
   */
  private[http] def withIdempotencyKey(
    headers: Option[Map[String, String]],
    method: String,
    call: Option[ToolCallInfo]
  ): Option[Map[String, String]] =
    call match {
      case Some(c) if KeyedMethods.contains(method.trim.toUpperCase(Locale.ROOT)) =>
        val current = headers.getOrElse(Map.empty)
        if (current.keys.exists(k => headerKey(k) == "idempotency-key")) headers
        else Some(current + ("Idempotency-Key" -> c.idempotencyKey.asString))
      case _ => headers
    }

  /**
   * Default HTTP tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[HTTPResult]] = createSafe()

  /**
   * Read a response body without ever holding more than `maxBytes + 1` bytes.
   *
   * A body that is longer than the cap is cut at the cap and reported as truncated; reading stops once the byte
   * after the cap has been seen, instead of reading the whole body first. The cap counts bytes (so an endless
   * response never has to fit in memory); a cut that falls inside a multi-byte character decodes it as U+FFFD.
   *
   * With a `deadline`, the deadline is checked before every read, and a body still arriving when it passes fails
   * with a `SocketTimeoutException`, so a server that sends a byte at a time cannot stretch the read past it.
   */
  private[http] def readBounded(
    in: InputStream,
    maxBytes: Long,
    deadline: Option[Deadline] = None
  ): (String, Boolean) = {
    val (bytes, longer) = readBoundedBytes(in, maxBytes, deadline)
    (new String(bytes, StandardCharsets.UTF_8), longer)
  }

  /** [[readBounded]]'s bytes, not yet decoded. */
  private[http] def readBoundedBytes(
    in: InputStream,
    maxBytes: Long,
    deadline: Option[Deadline] = None
  ): (Array[Byte], Boolean) = {
    val limit  = math.min(math.max(maxBytes, 0L), (Int.MaxValue - 9).toLong).toInt
    val wanted = limit + 1
    val out    = new java.io.ByteArrayOutputStream(math.min(wanted, ReadChunk))
    val buffer = new Array[Byte](math.min(wanted, ReadChunk))

    @tailrec
    def loop(total: Int): Unit =
      if (total < wanted) {
        if (deadline.exists(_.isOverdue())) throw new SocketTimeoutException("deadline reached while reading the body")
        val n = in.read(buffer, 0, math.min(buffer.length, wanted - total))
        if (n > 0) {
          out.write(buffer, 0, n)
          loop(total + n)
        } else if (n == 0) loop(total)
      }

    loop(0)
    val bytes    = out.toByteArray
    val isLonger = bytes.length > limit
    val kept     = if (isLonger) java.util.Arrays.copyOf(bytes, limit) else bytes
    (kept, isLonger)
  }

  /**
   * The body as text in the charset its `Content-Type` names, UTF-8 when it names none or one this JVM lacks (#3057),
   * and whether it is binary: a media type that is not text (an image, audio, video, a PDF, an archive, an octet
   * stream), or bytes that are not valid in the charset. A binary body is not decoded: its text is empty.
   */
  private[http] def decodeBody(bytes: Array[Byte], contentType: Option[String]): (String, Boolean) = {
    val mediaType = contentType.map(_.takeWhile(_ != ';').trim.toLowerCase(Locale.ROOT)).getOrElse("")
    val charset = contentType
      .flatMap(_.split(';').iterator.map(_.trim).collectFirst {
        case p if p.toLowerCase(Locale.ROOT).startsWith("charset=") =>
          p.drop("charset=".length).trim.stripPrefix("\"").stripSuffix("\"")
      })
      .flatMap(name => Try(java.nio.charset.Charset.forName(name)).toOption)
      .getOrElse(StandardCharsets.UTF_8)
    if (BinaryMediaPrefixes.exists(mediaType.startsWith) || BinaryMediaTypes.contains(mediaType)) ("", true)
    else
      strictly(bytes, bytes.length, charset) match {
        case Some(text) => (text, false)
        // a body cut by the size cap may end inside a character: kept, with that character replaced
        case None
            if (1 to math.min(3, bytes.length)).exists(cut => strictly(bytes, bytes.length - cut, charset).isDefined) =>
          (new String(bytes, charset), false)
        case None => ("", true)
      }
  }

  private def strictly(bytes: Array[Byte], length: Int, charset: java.nio.charset.Charset): Option[String] =
    Try(
      charset
        .newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(bytes, 0, length))
        .toString
    ).toOption

  private val BinaryMediaPrefixes = Seq("image/", "audio/", "video/", "font/")
  private val BinaryMediaTypes = Set(
    "application/octet-stream",
    "application/pdf",
    "application/zip",
    "application/gzip",
    "application/x-gzip",
    "application/x-tar",
    "application/x-7z-compressed",
    "application/vnd.rar",
    "application/wasm"
  )

  /** Every response header, a repeated name's values in order joined with `, `. */
  private def responseHeadersOf(connection: HttpURLConnection): Map[String, String] =
    Iterator
      .from(0)
      .map(i => (Option(connection.getHeaderFieldKey(i)), Option(connection.getHeaderField(i))))
      .takeWhile { case (k, v) => k.isDefined || v.isDefined }
      .take(1000)
      .collect { case (Some(k), Some(v)) => k -> v }
      .toSeq
      .groupBy(_._1.toLowerCase(Locale.ROOT))
      .values
      .map(group => group.head._1 -> group.map(_._2).mkString(", "))
      .toMap

  private val ReadChunk = 8192

  /**
   * Headers never sent to another origin, even when `HttpConfig.redirectSafeHeaders` lists them. Core's redaction
   * catches most other credential names (`X-Api-Key`, `X-Auth-Token`, `X-Client-Secret`, ...); these are the ones it
   * may not.
   */
  private val NeverForwarded: Set[String] =
    Set("authorization", "proxy-authorization", "cookie", "cookie2")

  /**
   * Header names ending in these (compared with `-` and `_` dropped) are credentials too: `Private-Token`,
   * `X-Amz-Security-Token`, `X-CSRF-Token`, `Ocp-Apim-Subscription-Key`. Redaction does not match a bare `token`
   * suffix, because a log is full of `max_tokens` and `next_page_token`; a request header named so is a credential.
   */
  private val CredentialHeaderSuffixes: Seq[String] = Seq("token", "key")

  private def headerKey(name: String): String = name.trim.toLowerCase(Locale.ROOT)

  /** Whether header `key` (from `headerKey`) can carry a credential, so that no allowlist may forward it. */
  private def isCredentialHeader(key: String): Boolean = {
    val compact = key.filter(_.isLetterOrDigit)
    NeverForwarded.contains(key) || Redaction.isCredentialName(key) || CredentialHeaderSuffixes.exists(compact.endsWith)
  }

  /**
   * The origin of a URL as RFC 6454 defines it: scheme, host and port, with the scheme's default port filled in, so
   * `http://a.example` and `http://a.example:80` are the same origin and `https://a.example` is not.
   */
  final private[http] case class Origin(scheme: String, host: String, port: Int)

  private[http] object Origin {
    def of(url: java.net.URL): Origin = {
      val port = if (url.getPort == -1) url.getDefaultPort else url.getPort
      Origin(url.getProtocol.toLowerCase(Locale.ROOT), Option(url.getHost).getOrElse("").toLowerCase(Locale.ROOT), port)
    }
  }

  /**
   * The headers to send on a hop to `hop`, and whether caller-set headers are stripped from here on.
   *
   * On a hop that stays on `initial` (the same scheme, host and port) every header is sent. Once any hop has left it
   * - which includes a downgrade from `https` to `http`, and an upgrade - only the headers named in `safe` (in any
   * case) are sent, and never one that names a credential: `Authorization`, `Proxy-Authorization`, `Cookie`, any
   * name `Redaction` treats as a credential (`isCredentialName`, plurals such as `X-Api-Keys` included), or one ending
   * in `token` or `key`. `Content-Type` is sent only with a body
   * (`sendsBody`). Stripping is sticky: it holds for every later hop, including one that comes back to the original
   * origin.
   */
  private[http] def headersForHop(
    headers: Option[Map[String, String]],
    initial: Origin,
    hop: Origin,
    alreadyStripped: Boolean,
    safe: Seq[String] = HttpConfig.DefaultRedirectSafeHeaders,
    sendsBody: Boolean = false
  ): (Option[Map[String, String]], Boolean) = {
    val strip = alreadyStripped || hop != initial
    val sent =
      if (strip) {
        val allowed = safe.map(headerKey).toSet
        headers.map(_.filter { case (k, _) =>
          val key = headerKey(k)
          allowed.contains(key) && !isCredentialHeader(key) && (sendsBody || key != "content-type")
        })
      } else headers
    (sent, strip)
  }

  /** A daemon thread factory, so that the tool's threads never keep a JVM alive. */
  private def daemonThreads(name: String): ThreadFactory = {
    val count = new AtomicLong(0)
    (r: Runnable) => {
      val t = new Thread(r, s"$name-${count.incrementAndGet()}")
      t.setDaemon(true)
      t
    }
  }

  /**
   * Runs each call, so that the caller can stop waiting at the deadline whatever the connection is doing. A call
   * abandoned at the deadline ends on its own soon after: the watchdog below and the deadline checks in the body
   * read stop it, and no single blocking read can last longer than the read timeout, itself no longer than the
   * whole call's timeout.
   */
  private lazy val callThreads: ExecutionContext =
    ExecutionContext.fromExecutorService(Executors.newCachedThreadPool(daemonThreads("llm4s-http-tool")))

  /**
   * Disconnects a connection still open at the call's deadline. Up to the response headers this closes the socket,
   * so a server that drips its status line or headers a byte at a time cannot keep the abandoned call's thread busy.
   * (Once the body is being read, `HttpURLConnection.disconnect` waits for the read to return, so [[readBounded]]
   * checks the deadline itself, and the disconnect runs on a call thread rather than on the watchdog's.)
   */
  private lazy val watchdog: ScheduledThreadPoolExecutor = {
    val executor = new ScheduledThreadPoolExecutor(1, daemonThreads("llm4s-http-tool-deadline"))
    executor.setRemoveOnCancelPolicy(true)
    executor
  }

  private def timeoutMessage(config: HttpConfig): String =
    s"TIMEOUT: HTTP request did not complete within ${DurationRounding.ceilMillis(config.timeout)} ms " +
      "(connect, redirects and body read)"

  /**
   * The longest timeout honoured. `Deadline.now + d` throws once the sum passes `Long.MaxValue` nanoseconds, so a
   * larger timeout (up to `FiniteDuration`'s own limit of about 292 years) is treated as this one, which is still
   * effectively "never".
   */
  private val MaxTimeout: FiniteDuration = 36500.days

  /** `timeout` from now, capped so that building the deadline can never overflow. */
  private[http] def deadlineAfter(timeout: FiniteDuration): Deadline = {
    val now  = Deadline.now
    val room = (Long.MaxValue - math.max(now.time.toNanos, 0L)).nanos
    now + timeout.min(MaxTimeout).min(room)
  }

  private def makeRequest(
    urlStr: String,
    method: String,
    headers: Option[Map[String, String]],
    body: Option[String],
    contentType: Option[String],
    config: HttpConfig
  ): Either[String, HTTPResult] =
    // Validate method
    if (method.equalsIgnoreCase("PATCH")) {
      // HttpURLConnection cannot send PATCH (setRequestMethod throws), so it is refused before anything is sent (#3057)
      Left("HTTP method 'PATCH' is not supported by http_request; use PUT or POST")
    } else if (!config.isMethodAllowed(method)) {
      Left(s"HTTP method '$method' is not allowed. Allowed: ${config.normalizedAllowedMethods.mkString(", ")}")
    } else if (body.isDefined && !KeyedMethods.contains(method.toUpperCase(Locale.ROOT))) {
      Left(
        s"HTTP method '${method.toUpperCase(Locale.ROOT)}' must not carry a request body; use POST, PUT or DELETE"
      )
    } else {
      if (config.timeout <= Duration.Zero)
        Left(s"TIMEOUT: HttpConfig.timeout must be positive (got ${config.timeout}), so no request was sent")
      else {
        // One deadline for the whole call: name resolution, every connect, every redirect hop and every body read.
        val deadline = deadlineAfter(config.timeout)
        val call = Future(followRedirects(urlStr, method, headers, body, contentType, config, deadline))(callThreads)
        Try(Await.result(call, deadline.timeLeft)).toEither.left.map {
          case _: TimeoutException => timeoutMessage(config)
          case e                   => s"HTTP request failed: ${e.getMessage}"
        }.flatten
      }
    }

  /** The request and every redirect hop it is allowed to follow, within `deadline`. */
  private def followRedirects(
    urlStr: String,
    method: String,
    headers: Option[Map[String, String]],
    body: Option[String],
    contentType: Option[String],
    config: HttpConfig,
    deadline: Deadline
  ): Either[String, HTTPResult] = {

    /**
     * Recursively follow redirects with per-hop SSRF validation.
     *
     * For every hop we:
     *  1. Parse and validate the URL
     *  2. Check the destination domain/IP against the SSRF filter
     *  3. Execute the request with auto-redirects disabled, within what is left of the call's deadline
     *  4. If the response is 3xx and we still have hops left, extract
     *     the `Location` header, resolve it to an absolute URL, and loop.
     *
     * Security measures applied on each redirect:
     *  - From the first hop that leaves the original origin (scheme, host and port) and on every hop after it,
     *    only the caller-set headers on `HttpConfig.redirectSafeHeaders` are sent, never a credential header
     *  - 301/302 convert POST→GET and drop the request body (per HTTP spec), and with it any `Content-Type`
     *  - 307/308 preserve the original method and body
     */
    def go(
      currentUrlStr: String,
      currentMethod: String,
      currentBody: Option[String],
      initialOrigin: Option[Origin],
      stripped: Boolean,
      hopsLeft: Int
    ): Either[String, HTTPResult] =
      Try(URI.create(currentUrlStr).toURL).toEither.left
        .map(e => s"Invalid URL: ${e.getMessage}")
        .flatMap { url =>
          val scheme = url.getProtocol.toLowerCase(Locale.ROOT)
          if (scheme != "http" && scheme != "https")
            Left(
              s"UNSUPPORTED_PROTOCOL: Only http and https are allowed (got: '$scheme')"
            )
          else {
            val domain = Option(url.getHost).getOrElse("")
            // the domain is checked once: the check resolves it
            lazy val domainRefusal = config.checkDomain(domain).left.toOption
            if (domain.isEmpty)
              Left("URL has no host")
            else if (domainRefusal.isDefined)
              Left(domainRefusal.getOrElse(""))
            else if (deadline.isOverdue())
              Left(timeoutMessage(config))
            else {
              val hopOrigin = Origin.of(url)
              val origin    = initialOrigin.getOrElse(hopOrigin)
              val (hopHeaders, nowOff) =
                headersForHop(headers, origin, hopOrigin, stripped, config.redirectSafeHeaders, currentBody.isDefined)
              // A Content-Type describes the body: a hop whose body a 301/302 dropped sends none, whatever its
              // origin, neither a caller-set header nor the tool's own content_type. A request that never had a
              // body keeps its Content-Type on a same-origin hop; a cross-origin hop sends one only with a body.
              val bodyDropped = body.isDefined && currentBody.isEmpty
              val safeHeaders =
                if (bodyDropped) hopHeaders.map(_.filter { case (k, _) => headerKey(k) != "content-type" })
                else hopHeaders
              val hopContentType = if (bodyDropped || (nowOff && currentBody.isEmpty)) None else contentType

              executeRequest(
                url,
                currentUrlStr,
                currentMethod,
                safeHeaders,
                currentBody,
                hopContentType,
                config,
                deadline
              )
                .flatMap { result =>
                  val isRedirect =
                    Set(301, 302, 303, 307, 308).contains(result.statusCode)
                  if (config.followRedirects && isRedirect) {
                    val locationOpt =
                      result.headers
                        .find { case (k, _) => k.equalsIgnoreCase("Location") }
                        .map(_._2)
                    locationOpt match {
                      case None =>
                        Right(result)
                      case Some(_) if hopsLeft <= 0 =>
                        Left(
                          s"TOO_MANY_REDIRECTS: Too many redirects (max ${config.maxRedirects})"
                        )
                      case Some(location) =>
                        val absoluteLocation =
                          Try(url.toURI.resolve(location).toString).getOrElse(location)

                        // Per HTTP spec: 301/302 convert POST→GET and drop the body, 303 makes any method but HEAD a GET
                        // without a body (#3057), and 307/308 preserve the original method and body.
                        val upper = currentMethod.toUpperCase(Locale.ROOT)
                        val (nextMethod, nextBody) =
                          if (result.statusCode == 303 && upper != "HEAD") ("GET", None)
                          else if (Set(301, 302).contains(result.statusCode) && upper != "GET" && upper != "HEAD")
                            ("GET", None)
                          else
                            (currentMethod, currentBody)

                        // a rewritten method is checked as the original was (#3057)
                        if (!config.isMethodAllowed(nextMethod))
                          Left(
                            s"HTTP method '$nextMethod' that the ${result.statusCode} redirect asks for is not allowed. " +
                              s"Allowed: ${config.normalizedAllowedMethods.mkString(", ")}"
                          )
                        else go(absoluteLocation, nextMethod, nextBody, Some(origin), nowOff, hopsLeft - 1)
                    }
                  } else {
                    Right(result)
                  }
                }
            }
          }
        }

    go(urlStr, method, body, initialOrigin = None, stripped = false, config.maxRedirects)
  }

  private def executeRequest(
    url: java.net.URL,
    urlStr: String,
    method: String,
    headers: Option[Map[String, String]],
    body: Option[String],
    contentType: Option[String],
    config: HttpConfig,
    deadline: Deadline
  ): Either[String, HTTPResult] = {
    val startTime  = System.nanoTime() // monotonic: a wall-clock jump would distort the duration (#4033)
    val connection = Try(url.openConnection().asInstanceOf[HttpURLConnection])
    // No single blocking read or connect may outlast what is left of the call; the watchdog closes a connection still
    // waiting for its response at the deadline.
    val remaining = deadline.timeLeft
    val guard = connection.toOption.map { c =>
      // The disconnect runs on a call thread: it can wait for a body read, which must not stall the watchdog.
      val disconnect: Runnable = () => callThreads.execute(() => c.disconnect())
      watchdog.schedule(disconnect, math.max(remaining.toNanos, 0L), TimeUnit.NANOSECONDS)
    }

    val outcome = connection.flatMap { connection =>
      Try {
        // Configure connection
        connection.setRequestMethod(method.toUpperCase(Locale.ROOT))
        // HttpURLConnection reads 0 as "no timeout": never pass it one.
        val timeoutMillis = math.max(DurationRounding.ceilMillisInt(remaining), 1)
        connection.setConnectTimeout(timeoutMillis)
        connection.setReadTimeout(timeoutMillis)
        // Auto-redirects are always disabled; the makeRequest loop handles
        // redirect following with per-hop SSRF validation (Issue #788).
        connection.setInstanceFollowRedirects(false)
        connection.setRequestProperty("User-Agent", config.userAgent)

        // Set headers
        headers.foreach(h => h.foreach { case (k, v) => connection.setRequestProperty(k, v) })

        // Set content type for requests with body: `content_type`, else a caller-set `Content-Type` header, else
        // JSON for every method that may carry one. Without one, HttpURLConnection labels a written body
        // application/x-www-form-urlencoded (a DELETE's did, #3048).
        val headerSetsContentType = headers.exists(_.keys.exists(k => headerKey(k) == "content-type"))
        val effectiveContentType = contentType.orElse(
          if (!headerSetsContentType && KeyedMethods.contains(method.toUpperCase(Locale.ROOT))) Some("application/json")
          else None
        )
        effectiveContentType.foreach(ct => connection.setRequestProperty("Content-Type", ct))

        // Send body if present
        body.foreach { b =>
          connection.setDoOutput(true)
          using(connection.getOutputStream) { outputStream =>
            outputStream.write(b.getBytes(StandardCharsets.UTF_8))
            outputStream.flush()
          }
        }

        // Get response
        val statusCode    = connection.getResponseCode
        val statusMessage = Option(connection.getResponseMessage).getOrElse("")

        // Get response headers
        // A repeated header (Set-Cookie, Link) keeps every value, in order, joined with ", " (#3057)
        val responseHeaders = responseHeadersOf(connection)

        val responseContentType   = Option(connection.getContentType)
        val responseContentLength = connection.getContentLengthLong

        // Read response body
        // A HEAD, or an error with no body, has no error stream: its body is empty, not a transport failure (#3057)
        val raw: InputStream =
          if (method.equalsIgnoreCase("HEAD")) new java.io.ByteArrayInputStream(Array.emptyByteArray)
          else if (statusCode >= 400)
            Option(connection.getErrorStream).getOrElse(new java.io.ByteArrayInputStream(Array.emptyByteArray))
          else connection.getInputStream
        // a gzip body is decompressed, and the size cap applies to what it decompresses to
        val gzipped = Option(connection.getContentEncoding).exists(_.trim.equalsIgnoreCase("gzip"))
        // decompressed only when there is a body: a HEAD, a 204/304 or a bodyless error with that header has none,
        // and a GZIPInputStream over nothing throws
        val inputStream: InputStream =
          if (!gzipped) raw
          else {
            val peeked = new java.io.PushbackInputStream(raw, 1)
            val first  = peeked.read()
            if (first < 0) peeked
            else { peeked.unread(first); new java.util.zip.GZIPInputStream(peeked) }
          }

        // Read at most maxResponseSize bytes (plus one, to detect a longer body) so that an oversized or endless
        // response never has to fit in memory, then decode. A cut that falls inside a multi-byte character decodes it
        // as U+FFFD. A body over the cap also drops the connection, so the server is not left sending the rest.
        val (bytes, truncated) = using(inputStream) { is =>
          val bounded = readBoundedBytes(is, config.maxResponseSize, Some(deadline))
          if (bounded._2) connection.disconnect()
          bounded
        }
        val (responseBody, binary) = decodeBody(bytes, responseContentType)

        connection.disconnect()
        // A response finished past the deadline is reported as a timeout, never as a possibly cut-short body.
        if (deadline.isOverdue()) throw new SocketTimeoutException("deadline reached")
        val endTime = System.nanoTime()

        HTTPResult(
          url = urlStr,
          method = method.toUpperCase(Locale.ROOT),
          statusCode = statusCode,
          statusMessage = statusMessage,
          headers = responseHeaders,
          body = responseBody,
          contentType = responseContentType,
          contentLength = responseContentLength,
          truncated = truncated,
          responseTime = ((endTime - startTime) / 1_000_000L).millis,
          binary = binary
        )
      }
    }
    guard.foreach(_.cancel(false))

    outcome.toEither.left.map { e =>
      if (deadline.isOverdue()) timeoutMessage(config) else s"HTTP request failed: ${e.getMessage}"
    }
  }
}
