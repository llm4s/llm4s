package org.llm4s.http

import java.net.URI
import scala.util.Try

/**
 * The host, port and user info of a URL whose host name `java.net.URI` does not accept.
 *
 * `URI` takes an authority such as `docs_site:8000` (an underscore, as a Docker Compose service name may have) as
 * registry-based: `getHost` is `null`, `getPort` is `-1` and `getUserInfo` is `null`, and the whole of it stays in
 * `getAuthority`. `java.net.URL` reads the host from it all the same. The readers here do too, for a plain host name
 * only, so that a URL has one host and one port wherever it is looked at (#3632, #4200).
 */
private[llm4s] object UrlAuthority:

  /** `host` is as `URI.getHost` gives it (an IPv6 literal in its brackets); `port` is `-1` when the URL names none. */
  final case class Parts(host: String, port: Int, userInfo: Option[String])

  /** An authority split by hand; `port` is what follows the last `:`, as written, when there is one. */
  final case class Split(host: String, port: Option[String], userInfo: Option[String])

  /**
   * For a URL that is going to be requested: the URI's own host, port and user info, or, when it gave no host only
   * because the name has an underscore, the same read from its authority ([[split]]).
   *
   * Nothing else the URI gave no host for is let through. The port must be a number or absent (`docs_site:abc`), and
   * the name must be one the URI takes with a letter in place of each underscore, so a name it refuses for another
   * reason (`10.0.0.256`, `site_1.5`, `a..b`) is still refused.
   */
  def of(uri: URI): Option[Parts] =
    if uri.getHost != null then Some(Parts(uri.getHost, uri.getPort, Option(uri.getUserInfo)))
    else
      split(uri).flatMap { authority =>
        val port = authority.port match
          case None | Some("") => Some(-1)
          case Some(text)      => digitsOnly(text).flatMap(_.toIntOption)
        port.filter(_ => refusedForUnderscoresOnly(authority.host)).map(Parts(authority.host, _, authority.userInfo))
      }

  /**
   * The decoded authority of a URI that gave no host, split by hand: the user info up to the last `@`, the port after
   * the last `:`. Only for a plain name ([[isHostName]]) written without percent escapes: anything else the URI gave
   * no host for (`host:3128:99`, `::1:3128`, `a_b%2Fc:80`, `-foo:80`) stays malformed, and is `None`.
   */
  def split(uri: URI): Option[Split] =
    Option(uri.getAuthority).flatMap { authority =>
      val at           = authority.lastIndexOf('@')
      val userInfo     = Option.when(at >= 0)(authority.substring(0, at))
      val hostPort     = authority.substring(at + 1)
      val colon        = hostPort.lastIndexOf(':')
      val host         = if colon >= 0 then hostPort.substring(0, colon) else hostPort
      val port         = Option.when(colon >= 0)(hostPort.substring(colon + 1))
      val rawAuthority = Option(uri.getRawAuthority).getOrElse("")
      val unescaped    = rawAuthority.substring(rawAuthority.lastIndexOf('@') + 1) == hostPort
      Option.when(isHostName(host) && unescaped)(Split(host, port, userInfo))
    }

  /** `text` when it is one or more ASCII digits. */
  def digitsOnly(text: String): Option[String] =
    Option.when(text.nonEmpty && text.forall(c => c >= '0' && c <= '9'))(text)

  /** Letters, digits, `.`, `_` and `-`, neither starting nor ending with `-` or `.`: `squid_proxy`, `my_proxy.internal`. */
  private def isHostName(host: String): Boolean =
    host.matches("[A-Za-z0-9._-]+") && !Seq("-", ".").exists(edge => host.startsWith(edge) || host.endsWith(edge))

  /** Whether `URI` takes `host` as a host name once each of its underscores is a letter. */
  private def refusedForUnderscoresOnly(host: String): Boolean =
    val lettered = host.replace('_', 'a')
    host.contains('_') && Try(new URI(s"http://$lettered")).toOption.exists(_.getHost == lettered)
