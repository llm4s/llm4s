package org.llm4s.http

import java.net.URI

/**
 * Resolves a URL reference, such as the `Location` of a redirect, against the URL it was found at.
 *
 * `URI.resolve` follows the older RFC 2396 for a reference without a path and drops the last segment of the base:
 * `?page=2` at `/docs/list` becomes `/docs/?page=2`. RFC 3986, which HTTP uses for `Location` (RFC 9110, 10.2.2), keeps
 * the path, as browsers do: `/docs/list?page=2`.
 */
private[llm4s] object UrlReference:

  /** Throws what `URI.resolve` throws: an `IllegalArgumentException` when `reference` is not a URI reference. */
  def resolve(base: URI, reference: String): URI =
    val target  = URI.create(reference)
    val hasPath = target.isAbsolute || target.getRawAuthority != null || target.getRawPath.nonEmpty
    if hasPath then base.resolve(target)
    else
      // what the reference does not replace: the query only when it has none of its own, the fragment never
      val end = if target.getRawQuery == null then "#" else "?#"
      URI.create(base.toString.takeWhile(c => !end.contains(c)) + reference)
