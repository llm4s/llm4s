---
layout: page
title: "RFC 0018: Redirect policy and vetted addresses"
description: "A per-request redirect policy and a vetted address to connect to on HttpRequest in llm4s-core, with a capability check for clients that cannot honour them."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
type: project
module: llm4s-core
---

# RFC 0018: Redirect policy and vetted addresses

- **Status:** Proposed
- **Author(s):** @parthparmar07
- **Tracking issue:** [#3712](https://github.com/llm4s/llm4s/issues/3712)
- **Pull request:** [#4197](https://github.com/llm4s/llm4s/pull/4197)

## Summary

`HttpRequest` gains two optional settings: a redirect policy (`withFollowRedirects(false)`), and an address to connect
to that keeps the URL's host for the `Host` header, SNI and the certificate check (`withResolvedAddress(address)`).
`Llm4sHttpClient` gains `supports(feature)`, a concrete member that answers `false` unless a client says otherwise, so a
caller can tell before sending whether a client will honour a setting. The built-in clients honour both settings; for
the resolved address they send the request over a pinned transport generalised from `llm4s-rag`'s `PinnedHttpClient`.
`WebhookDispatcher` uses both, and accepts a caller's client again only when the client supports them.

## Motivation

Found reviewing #3698 (webhook dispatcher, slice H3 of #2447). Two gaps sit between checking a URL with
`NetworkSecurity.validateUrl` and sending to it through a core `Llm4sHttpClient`:

1. **Redirects.** `Llm4sHttpClient` has no per-request redirect option. The JDK client (`Llm4sHttpClient.create`)
   follows none, but `SttpLlm4sHttpClient` sets no redirect option and so inherits sttp's default of following them. A
   checked URL sent through it can be redirected to an address the check would have refused, such as `169.254.169.254`.
2. **DNS rebinding.** `validateUrl` returns the `Seq[InetAddress]` it vetted, and its Scaladoc says a client that
   resolves the name again is not protected. Neither core client can be told which address to connect to.

The codebase already solves the second gap in one place. `llm4s-rag`'s `PinnedHttpClient`
(`modules/rag/src/main/scala/org/llm4s/rag/loader/internal/PinnedHttpClient.scala`, `private[loader]`) serves
`UrlLoader` and `WebCrawlerLoader`. It opens the socket to an address `UrlPolicy` approved, sends the original `Host`,
and layers TLS over that socket with the original host name, so SNI and `HTTPS` endpoint identification check the
certificate against the name rather than the address. It also follows redirects itself, checking each hop again and
dropping credential headers across origins. It is `GET`-only and private to the loaders, so no other caller can use it.

If nothing changes, `WebhookDispatcher` keeps its client parameter `private[service]`, and an application whose tenants
register their own webhook URLs cannot rely on the dispatcher's address check alone.

## Detailed design

All new API is `@Experimental`, as RFCs 0015 and 0017 propose for new API in a frozen module. The fields follow RFC 0002
(growth-prone data types): private fields with defaults that keep today's behaviour, and `with*` setters.

```scala
package org.llm4s.http

/** What a client does when a response is a redirect (3xx with a `Location`). */
@Experimental
sealed trait RedirectPolicy
@Experimental
object RedirectPolicy {
  /** The client's own setting: the JDK client follows none, sttp follows its backend's setting. Today's behaviour. */
  case object ClientDefault extends RedirectPolicy
  /** Never follow: the 3xx response is returned to the caller as it is. */
  case object Never extends RedirectPolicy
}

/** A request setting a client may or may not honour; see [[Llm4sHttpClient.supports]]. */
@Experimental
sealed trait HttpClientFeature
@Experimental
object HttpClientFeature {
  case object NoRedirects     extends HttpClientFeature
  case object ResolvedAddress extends HttpClientFeature
}

final case class HttpRequest private (
  // ...existing fields...
  redirectPolicy: RedirectPolicy,          // default RedirectPolicy.ClientDefault
  resolvedAddress: Option[InetAddress]     // default None
) {
  /** `false` sets [[RedirectPolicy.Never]]; `true` restores [[RedirectPolicy.ClientDefault]]. */
  @Experimental def withFollowRedirects(follow: Boolean): HttpRequest
  @Experimental def withRedirectPolicy(policy: RedirectPolicy): HttpRequest

  /**
   * Connects to `address` instead of resolving the URL's host. The URL's host still names the `Host` header and,
   * for `https`, the SNI server name and the host the certificate must match. A request with a resolved address
   * never follows a redirect, whatever its redirect policy: the address was vetted for this URL only.
   */
  @Experimental def withResolvedAddress(address: InetAddress): HttpRequest
}

trait Llm4sHttpClient extends AutoCloseable {
  // ...existing members...

  /**
   * Whether this client honours `feature`. `false` unless the client overrides it, so a client written against an
   * earlier version, which would silently ignore the new settings, answers `false`. A client that wraps another
   * should forward this to the client it wraps.
   */
  @Experimental def supports(feature: HttpClientFeature): Boolean = false
}
```

**What a client that supports a feature must do:**

- `NoRedirects`: under `RedirectPolicy.Never`, return the 3xx response unchanged and send no second request.
- `ResolvedAddress`: open the connection to the given address on the URL's port; send `Host: <url host[:port]>`; for
  `https`, verify the certificate against the URL's host and send it as the SNI server name. A request it cannot send
  this way is a `Left(ConfigurationError)`, never a request sent by resolving the name again.

**A client that does not support a feature** sends the request as today. That is why `supports` exists: the caller
that depends on a setting checks it first.

### The built-in clients

**Redirects.**

- *JDK client.* It is built with `HttpClient.Redirect.NEVER` and callers cannot change that, so `Never` and
  `ClientDefault` both follow nothing, and `supports(NoRedirects)` is `true`.
- *sttp client.* `Never` sends `request.followRedirects(false)`; `ClientDefault` leaves the backend's setting.
  `supports(NoRedirects)` is `true`.

**Resolved address.** The JDK `HttpClient` cannot do this. It refuses `Host` as a request header (`restricted header
name: "Host"`, short of the JVM-wide `-Djdk.httpclient.allowRestrictedHeaders=host`, which a library cannot set for
its users). Its `HTTPS` endpoint identification checks the certificate against the host the connection was opened to,
and `SSLParameters` cannot name a different one. sttp's backends have the same problem.

So both built-in clients send a request that has a resolved address over a **pinned transport** in core
(`org.llm4s.http.internal.PinnedTransport`). This is `PinnedHttpClient` generalised:

- any method and any `HttpBody`, with a `StreamingHttpResponse`, so it can stand behind `send`;
- no redirect following (the caller follows one if it wants to, checking the next address itself);
- the client's TLS settings: the `SSLContext` built from `HttpClientOptions.network` (extra trust and client
  certificate), not only the JVM default;
- the same layered TLS socket: `createSocket(plain, host, port, autoClose = true)` with `HTTPS` endpoint
  identification and SNI set to the URL's host, so the certificate is checked against the name, never the address.

`llm4s-rag`'s `PinnedHttpClient` then keeps only its redirect loop and its `UrlPolicy` checks, and sends each hop
through `PinnedTransport`. Both built-in clients answer `supports(ResolvedAddress)` with `true`.

Requests the pinned transport refuses with `Left(ConfigurationError)`, rather than sending them unpinned:

- **A proxy applies to the URL.** Through a proxy, the proxy resolves the name, so the vetted address cannot be
  enforced.
- **The `https` host has an underscore**, such as a Docker Compose service (`docs_site`). Java's `SNIHostName` refuses
  the name, so neither SNI nor the certificate check can name it. Since #4205, `UrlAuthority` reads such a host from
  the URI; a plain-`http` request to it is sent normally.
- **HTTP/2.** The pinned transport speaks HTTP/1.1 only, which is enough for webhooks and loaders.

### Callers

`WebhookDispatcher` sends every delivery with `withFollowRedirects(false)` and `withResolvedAddress(<first address
validateUrl returned>)`. Its client parameter becomes public again. A caller's client is accepted only if
`supports(NoRedirects) && supports(ResolvedAddress)`; otherwise the delivery fails with a `ConfigurationError` that
names the missing feature.

## Alternatives

- **Do nothing.** The dispatcher's client parameter stays private, and tenant-registered webhook URLs stay open to
  redirect and rebinding attacks through a caller's client.
- **The JDK client sends an address-literal URL with a `Host` header and adjusted `SSLParameters`.** This was the first
  version of this RFC. It does not work: the JDK refuses `Host`, and the certificate check cannot be pointed at a name
  other than the connected host without a custom `X509ExtendedTrustManager`.
- **A custom `X509ExtendedTrustManager` for the JDK client.** It would let the certificate check name the original
  host, but the `Host` header is still refused, and a trust manager that changes which name is checked is easy to get
  subtly wrong. The pinned transport reuses code already in use and reviewed.
- **The built-in clients return `ConfigurationError` for every resolved address.** This is simpler, but then no core
  client can close the rebinding gap, and the dispatcher cannot accept any client.
- **Keep `PinnedHttpClient` in `llm4s-rag` and give the dispatcher its own copy.** That would leave two copies of the
  TLS and parsing code to keep in step; generalising it into core leaves one.
- **The redirect setting on the client, not the request.** A shared client serves callers that want redirects (model
  downloads) and callers that must not follow them (webhooks), so per request is safer.
- **A `DnsResolver` SPI.** Most general, but a new `@Stable` SPI is a larger commitment than two request settings,
  and the JDK client has no resolver hook.

## Compatibility impact

- **Modules:** `llm4s-core` (frozen) gains `RedirectPolicy`, `HttpClientFeature`, the two `HttpRequest` fields and
  setters, `Llm4sHttpClient.supports` and the internal `PinnedTransport`; `llm4s-sttp` implements both features;
  `llm4s-rag`'s `PinnedHttpClient` moves onto `PinnedTransport`; `WebhookDispatcher` in `llm4s-agent` uses them.
- **Stability:** all new members are `@Experimental`; existing `@Stable` members are unchanged.
- **Binary:** `HttpRequest`'s private constructor gains two parameters. `HttpRequest.apply` keeps its current
  signature and fills the new fields with their defaults, so it needs no old overload. `supports` is a concrete trait
  member, which compiles to a default method, so implementations compiled against 1.1 keep linking and inherit
  `false`. To be confirmed with `sbt mimaReportBinaryIssues`.
- **Source:** additive. A positional pattern on `HttpRequest` (`case HttpRequest(m, u, h, q, b, r, i)`) no longer
  compiles, because the pattern gains two fields. This needs a `PositionalPatternsGainFields` row in
  `modules/scalafix-rules` and a migration-guide line, as earlier field additions had.
- **Behaviour:** unchanged unless a caller uses the new settings. A third-party client keeps working, answers
  `supports(...)` with `false`, and is refused by callers that need the features, rather than silently ignoring them.
- **Wire formats:** none.
- **Docs:** `docs/rfcs/README.md` is also edited by #4181 (the rows for 0016 and 0017), so whichever PR merges second
  needs a rebase.

## Migration

None for existing code. A caller that checks URLs opts in:

```scala
// Before: checked, but the client may follow a redirect or resolve the name again.
NetworkSecurity.validateUrl(url).flatMap(_ => client.send(HttpRequest(HttpMethod.Post, url, body = body)))

// After: sent to the address that was checked, with redirects refused, or refused if the client cannot.
import HttpClientFeature._
if (!client.supports(NoRedirects) || !client.supports(ResolvedAddress))
  Left(ConfigurationError("this HTTP client cannot pin the address it was given"))
else
  NetworkSecurity.validateUrl(url).flatMap { addresses =>
    client.send(
      HttpRequest(HttpMethod.Post, url, body = body)
        .withFollowRedirects(false)
        .withResolvedAddress(addresses.head)
    )
  }
```

## Open questions

1. Should `withResolvedAddress` take every vetted address (`Seq[InetAddress]`) and try them in order, as
   `PinnedHttpClient` does today? Proposed: one address now, as the dispatcher needs; a `Seq` overload can be added
   later without breaking callers.
2. Should the pinned transport follow a redirect itself when the caller passes a check function for the next hop,
   as `PinnedHttpClient`'s loop does? Proposed: no; the loop stays in `llm4s-rag`, and `RedirectPolicy` can gain a
   case later without breaking callers, because it is sealed and `@Experimental`.

## Done when

For each supported transport (the JDK client and the sttp client, both through the pinned transport for a resolved
address):

- A request to a local server answering `302` returns the `302` under `withFollowRedirects(false)`, and no second
  request reaches the server.
- A request with `withResolvedAddress` reaches the vetted address after the name's DNS answer changes.
- **TLS identity, before the webhook change uses the transport:** against a local `https` server whose certificate is
  trusted by the test's trust store, a certificate for the URL's host passes, and a certificate for a different host
  fails with a TLS error and no request sent.
- A resolved address with a proxy configured, or with an `https` host containing an underscore, is a
  `Left(ConfigurationError)` and nothing is sent.
- A third-party client that does not override `supports` answers `false`, and `WebhookDispatcher` refuses it with a
  `ConfigurationError`.
- `WebhookDispatcher` passes both settings on every delivery through a client that supports them.
