package org.llm4s.rag.loader

import org.llm4s.error.NetworkError
import org.llm4s.rag.loader.internal.PinnedHttpClient
import org.llm4s.util.{ Redaction, StructuredRedaction }
import org.llm4s.security.Secret

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import scala.concurrent.duration.*

/**
 * Load documents from URLs.
 *
 * Supports HTTP/HTTPS URLs with configurable timeouts and headers.
 *
 * '''Versions.''' A document's version is the hash of its text, with the response's `ETag` and `Last-Modified`
 * recorded beside it (and in the `etag` and `lastModified` metadata). Every load, a sync's included, fetches every
 * URL in full: no conditional request is sent, so a sync saves the re-embedding of an unchanged page, not its
 * download (#3027).
 *
 * '''Retries.''' A request that fails in a way that may pass - the connection or read failed, or the server answered
 * 429, 500, 502, 503 or 504 - is tried again up to `retryCount` more times, after 250 ms, then 500 ms, doubling up to
 * 4 s. A URL the policy refuses, a redirect that cannot be followed, or any other status is not retried.
 *
 * @param urls URLs to load
 * @param headers HTTP headers to send with requests
 * @param timeout Connection and read timeout
 * @param metadata Additional metadata to attach
 * @param retryCount How many more times a request that failed transiently is tried (0 = once only)
 * @param urlPolicy Which URLs may be fetched, checked for each URL and every redirect hop, and the addresses the
 *                  loader connects to (default: [[UrlPolicy.default]], public addresses only)
 */
final case class UrlLoader(
  urls: Seq[String],
  headers: Map[String, String] = Map.empty,
  timeout: FiniteDuration = 30.seconds,
  metadata: Map[String, String] = Map.empty,
  retryCount: Int = 2,
  urlPolicy: UrlPolicy = UrlPolicy.default
) extends DocumentLoader {

  /** The case class's form, with each credential-named header's value (`Authorization`, `x-api-key`, ...) masked. */
  override def toString: String = {
    val shownHeaders = StructuredRedaction.redactHeaders(headers, placeholder = "***")
    s"UrlLoader(${urls.map(Redaction.url)},$shownHeaders,$timeout,$metadata,$retryCount,$urlPolicy)"
  }

  // Every failure names its document (the URL is the id): the URL is still in the list, so
  // RAG.sync keeps its indexed version until it is taken out of the list.
  def load(): Iterator[LoadResult] = urls.iterator.map(loadUrl)

  private def loadUrl(urlString: String): LoadResult =
    UrlLoader.withRetries(retryCount, UrlLoader.RetryDelay)(
      PinnedHttpClient.get(urlString, requestHeaders, timeout, urlPolicy)
    ) match {
      case Left(error) => LoadResult.failure(urlString, error, documentId = urlString)
      case Right(resp) if resp.status != 200 =>
        LoadResult.failure(
          urlString,
          NetworkError(s"HTTP ${resp.status}: ${resp.reason}", None, "http"),
          documentId = urlString
        )
      case Right(resp) =>
        val contentType = resp.header("Content-Type").getOrElse("text/plain")
        // the body's text by its Content-Type, through the extractor every other loader uses (#3013): an HTML page's
        // text, not its markup; a PDF's text, not its bytes decoded as UTF-8
        UrlLoader.textOf(resp, contentType) match {
          case Left(error)    => LoadResult.failure(urlString, error, documentId = urlString)
          case Right(content) => loaded(urlString, resp, content, contentType)
        }
    }

  private def loaded(
    urlString: String,
    resp: org.llm4s.rag.loader.internal.PinnedHttpClient.Response,
    content: String,
    contentType: String
  ): LoadResult = {
    val etag    = resp.header("ETag")
    val lastMod = resp.header("Last-Modified").flatMap(UrlLoader.parseHttpDate)

    val version = DocumentVersion(
      contentHash = DocumentVersion.fromContent(content).contentHash,
      timestamp = lastMod,
      etag = etag
    )

    LoadResult.success(
      Document(
        id = urlString,
        content = content,
        metadata = metadata ++ Map(
          "source"       -> urlString,
          "url"          -> urlString,
          "content_type" -> contentType
        ) ++ etag.map("etag" -> _).toMap
          ++ lastMod.map(m => "lastModified" -> m.toString).toMap,
        hints = Some(detectHints(urlString, contentType)),
        version = Some(version)
      )
    )
  }

  /** The caller's headers, with the default `User-Agent` unless they set one. */
  private def requestHeaders: Seq[(String, String)] =
    if (headers.keys.exists(_.equalsIgnoreCase("User-Agent"))) headers.toSeq
    else ("User-Agent" -> "LLM4S-RAG/1.0") +: headers.toSeq

  private def detectHints(url: String, contentType: String): DocumentHints =
    if (contentType.contains("markdown") || url.endsWith(".md")) {
      DocumentHints.markdown
    } else if (contentType.contains("html")) {
      DocumentHints.prose
    } else {
      DocumentHints.prose
    }

  override def estimatedCount: Option[Int] = Some(urls.size)

  def description: String = s"UrlLoader(${urls.size} URLs)"

  /** Add a URL */
  def withUrl(url: String): UrlLoader =
    copy(urls = urls :+ url)

  /** Add headers */
  def withHeaders(h: Map[String, String]): UrlLoader =
    copy(headers = headers ++ h)

  /** Set timeout */
  def withTimeout(timeout: FiniteDuration): UrlLoader =
    copy(timeout = timeout)

  /** Set the policy every URL and redirect hop is checked against */
  def withUrlPolicy(policy: UrlPolicy): UrlLoader =
    copy(urlPolicy = policy)

  /** Set retry count */
  def withRetries(n: Int): UrlLoader =
    copy(retryCount = n)
}

object UrlLoader {

  /** An HTTP-date (`Last-Modified`) as epoch milliseconds, as `HttpURLConnection.getLastModified` gave it. */
  private[loader] def parseHttpDate(value: String): Option[Long] =
    scala.util
      .Try(ZonedDateTime.parse(value.trim, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant.toEpochMilli)
      .toOption
      .filter(_ > 0)

  /** The first retry's delay; each later one doubles it, up to [[MaxRetryDelay]]. */
  private[loader] val RetryDelay: FiniteDuration = 250.millis

  private val MaxRetryDelay: FiniteDuration = 4.seconds

  /** Statuses that may pass on a later try: rate limited, or the server or a gateway failing. */
  private val RetryableStatuses: Set[Int] = Set(429, 500, 502, 503, 504)

  /**
   * `fetch`, tried again up to `retries` more times while it fails transiently (#3027): a failure caused by an I/O
   * error (connect, read, timeout), or a retryable status. The last attempt's outcome is returned.
   */
  private[loader] def withRetries(retries: Int, delay: FiniteDuration)(
    fetch: => Either[NetworkError, PinnedHttpClient.Response]
  ): Either[NetworkError, PinnedHttpClient.Response] = {
    @scala.annotation.tailrec
    def attempt(left: Int, wait: FiniteDuration): Either[NetworkError, PinnedHttpClient.Response] = {
      val outcome = fetch
      if (left <= 0 || !transient(outcome)) outcome
      else {
        if (wait > Duration.Zero) Thread.sleep(wait.toMillis)
        attempt(left - 1, (wait * 2).min(MaxRetryDelay))
      }
    }
    attempt(retries, delay)
  }

  private def transient(outcome: Either[NetworkError, PinnedHttpClient.Response]): Boolean =
    outcome match {
      case Right(resp) => RetryableStatuses.contains(resp.status)
      // a refused URL or an unfollowable redirect has no I/O cause, and fails the same way every time
      // (as does a certificate the handshake rejects)
      case Left(error) =>
        error.cause.exists(e =>
          e.isInstanceOf[java.io.IOException] && !e.isInstanceOf[javax.net.ssl.SSLHandshakeException]
        )
    }

  /**
   * The text of a response by its Content-Type (#3013): plain text and Markdown decoded in their charset, HTML as the
   * crawler extracts it, and anything else (a PDF, a DOCX) through `DocumentExtractor.default`.
   */
  private[loader] def textOf(
    resp: PinnedHttpClient.Response,
    contentType: String
  ): org.llm4s.types.Result[String] = {
    // the text before the first `;`: `split(";").head` throws on a header with no media type (`;`), as `split` drops
    // the empty strings it would hold (#3936)
    val mime = contentType.toLowerCase(java.util.Locale.ROOT).takeWhile(_ != ';').trim
    // text, JSON, XML and every structured `+json` / `+xml` type (ld+json, rss+xml, atom+xml) is decoded and returned
    // as it is; only a binary format goes to the extractor, whose parser-less fallback cannot read these
    val isText = mime.isEmpty || mime.startsWith("text/") || mime == "application/json" || mime == "application/xml" ||
      mime.endsWith("+json") || mime.endsWith("+xml")
    if (mime.contains("html")) Right(internal.HtmlContentExtractor.extract(resp.body, resp.url).content)
    else if (isText) Right(resp.body)
    else {
      val name = Option(new java.net.URI(resp.url).getPath).map(_.split('/').lastOption.getOrElse("")).getOrElse("")
      org.llm4s.extract.DocumentExtractor.default.extract(resp.bodyBytes, name, Some(mime)).map(_.text)
    }
  }

  def apply(url: String): UrlLoader =
    UrlLoader(Seq(url))

  def apply(urls: String*): UrlLoader =
    UrlLoader(urls.toSeq)

  /** Create with authorization header */
  def withAuth(urls: Seq[String], token: Secret): UrlLoader =
    UrlLoader(urls, headers = Map("Authorization" -> s"Bearer ${token.reveal}"))

  /** Create with custom user agent */
  def withUserAgent(urls: Seq[String], userAgent: String): UrlLoader =
    UrlLoader(urls, headers = Map("User-Agent" -> userAgent))
}
