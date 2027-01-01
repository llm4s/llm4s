package org.llm4s.rag.loader.internal

import org.llm4s.error.NetworkError
import org.llm4s.http.{ UrlAuthority, UrlReference }
import org.llm4s.rag.loader.UrlPolicy
import org.llm4s.util.{ Deadlines, DurationRounding, Redaction }

import java.io.{ BufferedInputStream, ByteArrayOutputStream, InputStream }
import java.net.{ InetAddress, InetSocketAddress, Socket, URI }
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.net.ssl.{ SNIHostName, SSLContext, SSLSocket }
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.{ Failure, Success, Try, Using }

/**
 * A minimal HTTP/1.1 `GET` client that connects only to the addresses a [[UrlPolicy]] approved.
 *
 * `HttpURLConnection` and `java.net.http.HttpClient` resolve the host again when they connect, so a host whose DNS
 * answer changes after the check (DNS rebinding) could reach an address the policy refused, and neither lets a
 * caller choose the address per request. This client asks the policy, opens the socket to an approved address
 * itself, and sends the original `Host` header; for `https` it runs TLS over that socket with the original host as
 * the SNI server name and the certificate check (`HTTPS` endpoint identification), as a browser would. Redirects are
 * followed here, each hop asking the policy again; once a hop leaves the first URL's origin, caller headers that can
 * carry a credential (`Authorization`, `Cookie`, `X-Api-Key`, ...) are no longer sent, and a redirect from `https` to
 * `http` is refused when any were supplied. It speaks `Connection: close` and `identity` encoding, decodes a
 * chunked or `Content-Length` body, and reads the body as UTF-8. Only a `2xx` response's body is read: any other's is empty. It uses no proxy.
 */
private[loader] object PinnedHttpClient {

  /** A response: the status, the reason phrase, headers by lower-case name (first value wins) and the body (empty unless `2xx`). */
  final case class Response(
    status: Int,
    reason: String,
    headers: Map[String, String],
    body: String,
    url: String,
    bodyBytes: Array[Byte] = Array.emptyByteArray
  ) {
    def header(name: String): Option[String] = headers.get(name.toLowerCase(Locale.ROOT))
  }

  val DefaultMaxRedirects: Int = 5

  /** The largest body read by default: 20 MiB. A larger one fails the request before it is read whole (#3012). */
  val DefaultMaxResponseBytes: Long = 20L * 1024 * 1024

  /** The most header lines one response may have (#3012). */
  private val MaxHeaderLines: Int = 256

  /**
   * How long a whole request may take, from the connection to the last byte of the body, by default: four times the
   * per-read `timeout`, so a server sending a byte just inside each read timeout cannot hold the loader forever
   * (#3012).
   */
  def defaultDeadline(timeout: FiniteDuration): FiniteDuration = Deadlines.scaled(timeout, 4)

  /**
   * `GET url`, following up to `maxRedirects` redirects, each checked by `policy` before it is requested.
   *
   * @return the first response that is not a redirect, or why there is none
   */
  def get(
    url: String,
    headers: Seq[(String, String)],
    timeout: FiniteDuration,
    policy: UrlPolicy,
    maxRedirects: Int = DefaultMaxRedirects,
    maxResponseBytes: Long = DefaultMaxResponseBytes,
    acceptContentType: String => Boolean = _ => true
  ): Either[NetworkError, Response] = {
    // one deadline for the whole chain of redirects, not one per hop
    val deadline = System.nanoTime() + defaultDeadline(timeout).toNanos

    val hasCredentials = headers.exists { case (k, _) => isCredentialHeader(k) }

    // `hopHeaders` is what is sent to `current`: every caller header until a hop leaves the first URL's origin,
    // then (for the rest of the chain, even back on the first origin) only those that cannot carry a credential.
    @tailrec
    def loop(
      current: URI,
      hopHeaders: Seq[(String, String)],
      redirectsLeft: Int,
      first: Boolean
    ): Either[NetworkError, Response] =
      policy.resolve(current) match {
        case Left(err) if first => Left(err)
        case Left(err) =>
          Left(NetworkError(s"Redirect blocked by SSRF protection: ${err.message}", None, "ssrf-protection"))
        case Right(addresses) =>
          request(current, addresses, hopHeaders, timeout, deadline, maxResponseBytes, acceptContentType) match {
            case Left(err) => Left(err)
            case Right(resp) if resp.status >= 300 && resp.status < 400 =>
              resp.header("Location") match {
                case None => Left(http(s"HTTP ${resp.status} redirect without Location header"))
                case Some(_) if redirectsLeft <= 0 => Left(http("Too many redirects"))
                case Some(location) =>
                  Try(UrlReference.resolve(current, location.trim)) match {
                    case Failure(e) => Left(http(s"Invalid redirect location '$location': ${e.getMessage}"))
                    case Success(next) if hasCredentials && isDowngrade(current, next) =>
                      Left(http(s"Refusing to follow a redirect from https to http with credentials: $next"))
                    case Success(next) =>
                      val nextHeaders =
                        if (Origin.of(next) == Origin.of(current)) hopHeaders
                        else hopHeaders.filterNot { case (k, _) => isCredentialHeader(k) }
                      loop(next, nextHeaders, redirectsLeft - 1, first = false)
                  }
              }
            case Right(resp) => Right(resp)
          }
      }

    Try(new URI(url)) match {
      case Failure(e)   => Left(NetworkError(s"Invalid URL: ${e.getMessage}", Some(e), "ssrf-protection"))
      case Success(uri) => loop(uri, headers, maxRedirects, first = true)
    }
  }

  /**
   * Header names never sent to another origin. Core's redaction catches most other credential names (`X-Api-Key`,
   * `X-Auth-Token`, `X-Client-Secret`, ...); these are the ones it may not. Same rule as the HTTP tool's (#1734).
   */
  private val NeverForwarded: Set[String] = Set("authorization", "proxy-authorization", "cookie", "cookie2")

  /** Header names ending in these (with `-` and `_` dropped) are credentials too: `Private-Token`, `Ocp-Apim-Subscription-Key`. */
  private val CredentialHeaderSuffixes: Seq[String] = Seq("token", "key")

  /** Whether a caller header can carry a credential, so that it is withheld once a redirect leaves the origin. */
  private[internal] def isCredentialHeader(name: String): Boolean = {
    val key     = name.trim.toLowerCase(Locale.ROOT)
    val compact = key.filter(_.isLetterOrDigit)
    NeverForwarded.contains(key) || Redaction.isCredentialName(key) || CredentialHeaderSuffixes.exists(compact.endsWith)
  }

  /** A redirect from `https` to plain `http`, which would send whatever it carries in clear text. */
  private[internal] def isDowngrade(from: URI, to: URI): Boolean =
    scheme(from) == "https" && scheme(to) == "http"

  private def scheme(uri: URI): String = Option(uri.getScheme).getOrElse("").toLowerCase(Locale.ROOT)

  /** RFC 6454 origin: scheme, host and port, with the scheme's default port filled in. */
  final private[internal] case class Origin(scheme: String, host: String, port: Int)

  private[internal] object Origin {
    def of(uri: URI): Origin = {
      val s         = PinnedHttpClient.scheme(uri)
      val authority = UrlAuthority.of(uri)
      val host      = authority.fold("")(_.host).stripSuffix(".").toLowerCase(Locale.ROOT)
      val port      = authority.map(_.port).filter(_ != -1).getOrElse(if (s == "https") 443 else 80)
      Origin(s, host, port)
    }
  }

  private def http(message: String, cause: Option[Throwable] = None): NetworkError =
    NetworkError(message, cause, "http")

  /** One request to `uri`, tried at each address in turn until one accepts the connection. */
  private def request(
    uri: URI,
    addresses: Seq[InetAddress],
    headers: Seq[(String, String)],
    timeout: FiniteDuration,
    deadline: Long,
    maxBytes: Long,
    acceptContentType: String => Boolean
  ): Either[NetworkError, Response] = {
    val scheme = uri.getScheme.toLowerCase(Locale.ROOT)
    val millis = DurationRounding.ceilMillisInt(timeout)

    for {
      authority <- UrlAuthority.of(uri).toRight(http("URL has no host"))
      host = authority.host.stripPrefix("[").stripSuffix("]")
      port = if (authority.port == -1) if (scheme == "https") 443 else 80 else authority.port
      _      <- if (scheme == "https") tlsServerName(host) else Right(())
      _      <- validateHeaders(headers)
      socket <- connect(addresses, port, millis)
      resp <- Using(socket) { plain =>
        val s = if (scheme == "https") startTls(plain, host, port) else plain
        exchange(s, requestBytes(uri, host, port, scheme, headers), uri.toString, deadline, maxBytes, acceptContentType)
      }.flatten.toEither.left.map(e => http(Option(e.getMessage).getOrElse(e.toString), Some(e)))
    } yield resp
  }

  private def validateHeaders(headers: Seq[(String, String)]): Either[NetworkError, Unit] =
    headers.collectFirst {
      case (k, v)
          if k.isEmpty || k.exists(c => c <= ' ' || c == ':' || c >= 127) || v.exists(c => c == '\r' || c == '\n') =>
        k
    } match {
      case Some(name) => Left(http(s"Invalid HTTP header '$name'"))
      case None       => Right(())
    }

  private def connect(addresses: Seq[InetAddress], port: Int, millis: Int): Either[NetworkError, Socket] = {
    @tailrec
    def attempt(rest: List[InetAddress], last: Option[Throwable]): Either[NetworkError, Socket] =
      rest match {
        case Nil =>
          Left(http(s"Connection failed: ${last.flatMap(e => Option(e.getMessage)).getOrElse("no address")}", last))
        case address :: tail =>
          val socket = new Socket()
          Try {
            socket.connect(new InetSocketAddress(address, port), millis)
            socket.setSoTimeout(millis)
          } match {
            case Success(_) => Right(socket)
            case Failure(e) =>
              socket.close()
              attempt(tail, Some(e))
          }
      }
    attempt(addresses.toList, None)
  }

  /**
   * Refuses `https` to a host Java's TLS does not take as a server name, before anything is connected. The
   * certificate is checked against that name, and the check takes none with an underscore (`docs_site`): such a host
   * is reachable over `http` only.
   */
  private def tlsServerName(host: String): Either[NetworkError, Unit] = {
    val name = host.stripSuffix(".")
    if (isIpLiteral(name)) Right(())
    else
      Try(new SNIHostName(name)).toEither.left
        .map { e =>
          http(
            s"https is not available for host '$host': Java's TLS does not take it as a server name " +
              s"(${e.getMessage}), so its certificate cannot be checked"
          )
        }
        .map(_ => ())
  }

  /** TLS over the connected socket, verifying the certificate against `host` (not the address) and sending its SNI. */
  private def startTls(plain: Socket, host: String, port: Int): Socket = {
    // An absolute name (`example.com.`) is the same host; SNI and the certificate check take it without the dot
    val name   = host.stripSuffix(".")
    val tls    = SSLContext.getDefault.getSocketFactory.createSocket(plain, name, port, true).asInstanceOf[SSLSocket]
    val params = tls.getSSLParameters
    params.setEndpointIdentificationAlgorithm("HTTPS")
    if (!isIpLiteral(name)) params.setServerNames(java.util.List.of(new SNIHostName(name)))
    tls.setSSLParameters(params)
    tls.startHandshake()
    tls
  }

  private def isIpLiteral(host: String): Boolean =
    host.contains(':') || host.forall(c => c.isDigit || c == '.')

  private def requestBytes(
    uri: URI,
    host: String,
    port: Int,
    scheme: String,
    headers: Seq[(String, String)]
  ): Array[Byte] = {
    // A literal non-ASCII character in the path or query, UTF-8 percent-encoded as HttpURLConnection sent it
    val ascii     = URI.create(uri.toASCIIString)
    val path      = Option(ascii.getRawPath).filter(_.nonEmpty).getOrElse("/")
    val target    = Option(ascii.getRawQuery).fold(path)(q => s"$path?$q")
    val hostName  = if (host.contains(':')) s"[$host]" else host
    val default   = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
    val hostValue = if (default) hostName else s"$hostName:$port"
    val fixed     = Set("host", "connection", "accept-encoding", "content-length", "transfer-encoding")
    val caller    = headers.filterNot { case (k, _) => fixed.contains(k.toLowerCase(Locale.ROOT)) }
    val lines =
      Seq(s"GET $target HTTP/1.1", s"Host: $hostValue") ++
        caller.map { case (k, v) => s"$k: $v" } ++
        Seq("Accept-Encoding: identity", "Connection: close")
    lines.mkString("", "\r\n", "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1)
  }

  private def exchange(
    socket: Socket,
    request: Array[Byte],
    url: String,
    deadline: Long,
    maxBytes: Long,
    acceptContentType: String => Boolean
  ): Try[Response] = Try {
    val out = socket.getOutputStream
    out.write(request)
    out.flush()
    val in = new BoundedInputStream(new BufferedInputStream(socket.getInputStream), deadline, maxBytes)
    readResponse(in, url, maxBytes, acceptContentType)
  }

  private def readResponse(
    in: InputStream,
    url: String,
    maxBytes: Long,
    acceptContentType: String => Boolean
  ): Response = {
    val (status, reason, headers) = readHead(in)
    val contentType               = headers.getOrElse("content-type", "")
    val bodyBytes =
      // Only a 2xx body is used (a redirect is followed, an error status refused): any other closes the connection
      // after its headers, so a slow or endless body cannot stall the caller. A Content-Type the caller does not take
      // is not read either, nor a declared length over `maxBytes` (#3012).
      if (status < 200 || status >= 300 || !acceptContentType(contentType)) Array.emptyByteArray
      else if (headers.get("transfer-encoding").exists(_.toLowerCase(Locale.ROOT).contains("chunked"))) readChunked(in)
      else
        headers.get("content-length").flatMap(_.trim.toLongOption) match {
          case Some(n) if n > maxBytes =>
            throw new java.io.IOException(s"Response body too large: $n bytes, the limit is $maxBytes")
          case Some(n) => readExactly(in, n)
          case None    => in.readAllBytes()
        }
    Response(status, reason, headers, TextDecoding.decode(bodyBytes, contentType), url, bodyBytes)
  }

  /**
   * Reads from `in`, failing once more than `maxBytes` have been read or `deadline` (a `System.nanoTime` value) has
   * passed (#3012): the per-read socket timeout alone let a slow server, or an endless body, hold the caller.
   */
  final private class BoundedInputStream(in: InputStream, deadline: Long, maxBytes: Long) extends InputStream {
    private var count = 0L
    private def check(read: Int): Int = {
      if (Deadlines.passed(deadline)) throw new java.net.SocketTimeoutException("The response took too long")
      if (read > 0) count += read
      // the head counts too: headers and body together stay within the limit, plus room for the head itself
      if (count > maxBytes + MaxLineLength * 4L)
        throw new java.io.IOException(s"Response too large: more than $maxBytes bytes")
      read
    }
    override def read(): Int = {
      val b = in.read()
      check(if (b >= 0) 1 else 0)
      b
    }
    override def read(b: Array[Byte], off: Int, len: Int): Int = {
      val n = in.read(b, off, len)
      check(math.max(0, n))
      n
    }
    override def close(): Unit = in.close()
  }

  /** The status line and headers, skipping any interim `1xx` response. */
  @tailrec
  private def readHead(in: InputStream): (Int, String, Map[String, String]) = {
    val statusLine = readLine(in)
    val parts      = statusLine.split(" ", 3)
    val status = parts.lift(1).flatMap(_.toIntOption).filter(_ => parts(0).startsWith("HTTP/")) match {
      case Some(code) => code
      case None       => throw new java.io.IOException(s"Malformed HTTP status line: '$statusLine'")
    }
    val headers = Iterator
      .continually(readLine(in))
      .takeWhile(_.nonEmpty)
      .zipWithIndex
      .map { (line, i) =>
        if (i >= MaxHeaderLines) throw new java.io.IOException(s"More than $MaxHeaderLines header lines")
        line
      }
      .flatMap { line =>
        line.indexOf(':') match {
          case -1 => None
          case i  => Some(line.substring(0, i).trim.toLowerCase(Locale.ROOT) -> line.substring(i + 1).trim)
        }
      }
      .foldLeft(Map.empty[String, String]) { case (acc, (k, v)) => if (acc.contains(k)) acc else acc + (k -> v) }
    if (status >= 100 && status < 200) readHead(in) else (status, parts.lift(2).getOrElse(""), headers)
  }

  /** One CRLF- (or LF-) terminated line, as ISO-8859-1. */
  private def readLine(in: InputStream): String = {
    val buf = new ByteArrayOutputStream()
    @tailrec
    def loop(): Unit =
      in.read() match {
        case -1 if buf.size() == 0 => throw new java.io.EOFException("Connection closed before the response")
        case -1 | '\n'             => ()
        case b =>
          if (buf.size() > MaxLineLength) throw new java.io.IOException("HTTP header line too long")
          buf.write(b)
          loop()
      }
    loop()
    val line = buf.toString(StandardCharsets.ISO_8859_1)
    if (line.endsWith("\r")) line.dropRight(1) else line
  }

  private val MaxLineLength = 64 * 1024

  private def readExactly(in: InputStream, n: Long): Array[Byte] = {
    if (n > Int.MaxValue - 8) throw new java.io.IOException(s"Response body too large: $n bytes")
    val bytes = in.readNBytes(n.toInt)
    if (bytes.length < n) throw new java.io.EOFException(s"Response body ended after ${bytes.length} of $n bytes")
    bytes
  }

  private def readChunked(in: InputStream): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    @tailrec
    def loop(): Unit = {
      val sizeLine = readLine(in).takeWhile(_ != ';').trim
      val size = Try(java.lang.Long.parseLong(sizeLine, 16)).getOrElse(
        throw new java.io.IOException(s"Malformed chunk size: '$sizeLine'")
      )
      if (size == 0) {
        // Trailers, up to the blank line that ends the message (or the end of the stream)
        Iterator.continually(Try(readLine(in)).getOrElse("")).takeWhile(_.nonEmpty).foreach(_ => ())
      } else {
        out.write(readExactly(in, size))
        readLine(in) // the CRLF after the chunk
        loop()
      }
    }
    loop()
    out.toByteArray
  }
}
