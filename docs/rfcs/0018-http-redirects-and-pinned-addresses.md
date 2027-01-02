---
layout: page
title: "RFC 0018: Redirect policy and vetted addresses"
description: "A per-request redirect policy and a vetted address to connect to on HttpRequest in llm4s-core, with a capability check for clients that cannot honour them."
parent: RFCs
grand_parent: Reference
nav_exclude: true
type: project
module: llm4s-core
---

# RFC 0018: Redirect policy and vetted addresses

- **Status:** Final comment period (ends 2026-12-30)
- **Author(s):** @parthparmar07
- **Tracking issue:** [#3712](https://github.com/llm4s/llm4s/issues/3712)
- **Pull request:** [#4197](https://github.com/llm4s/llm4s/pull/4197)

## Summary

`HttpRequest` gains two optional settings: a redirect policy (`withFollowRedirects(false)`), and an address to connect
to that keeps the URL's host for the `Host` header, SNI and the certificate check (`withResolvedAddress(address)`).
`Llm4sHttpClient` gains `supports(feature)`, a concrete member that answers `false` unless a client says otherwise, so a
caller can tell before sending whether a client will honour a setting. The JDK client honours both settings, sending a
resolved-address request over a pinned transport generalised from `llm4s-rag`'s `PinnedHttpClient`. The sttp client
cannot see how its backend is configured, so it refuses a resolved address, and honours the redirect policy only when
the caller states that the backend's own client follows no redirects. `WebhookDispatcher` uses both where it can, and accepts a caller's client again when the client supports
what it needs.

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

**A client written against an earlier version** knows nothing of the settings and sends the request as today; it
answers `supports(...)` with `false`, which is why `supports` exists: the caller that depends on a setting checks it
first. **A client that knows the settings but does not support one** returns `Left(ConfigurationError)` for a request
that uses it, with nothing sent, instead of ignoring it.

### The built-in clients

**Redirects.**

- *JDK client.* It is built with `HttpClient.Redirect.NEVER` and callers cannot change that, so `Never` and
  `ClientDefault` both follow nothing, and `supports(NoRedirects)` is `true`.
- *sttp client.* `Never` sends `request.followRedirects(false)`; `ClientDefault` leaves the backend's setting. That
  option only controls sttp's own redirect handling. If the HTTP client underneath the backend follows redirects
  itself, sttp never sees the `302`: with sttp 4.0.27, `HttpClientSyncBackend.usingClient(client)` over a JDK client
  built with `Redirect.NORMAL` returns the redirect target's `200` under `followRedirects(false)`, while
  `DefaultSyncBackend()` returns the `302`. The sttp client cannot see how its backend is configured, so it does not
  claim this by default. It gains an `@Experimental` constructor parameter, `backendFollowsNoRedirects: Boolean =
  false`. A caller that sets it states that the backend's own client follows no redirects; only then is
  `supports(NoRedirects)` `true`. Otherwise it is `false`, and a request with `RedirectPolicy.Never` is a
  `Left(ConfigurationError)` with nothing sent. The class's Scaladoc gives the example above as the case the parameter
  must not be set for.

**Resolved address.** The JDK `HttpClient` cannot do this. It refuses `Host` as a request header (`restricted header
name: "Host"`, short of the JVM-wide `-Djdk.httpclient.allowRestrictedHeaders=host`, which a library cannot set for
its users). Its `HTTPS` endpoint identification checks the certificate against the host the connection was opened to,
and `SSLParameters` cannot name a different one. sttp's backends have the same problem.

So the JDK client sends a request that has a resolved address over a **pinned transport** in core
(`org.llm4s.http.internal.PinnedTransport`). This is `PinnedHttpClient` generalised:

- any method and any `HttpBody`, with a `StreamingHttpResponse`, so it can stand behind `send`;
- no redirect following (the caller follows one if it wants to, checking the next address itself);
- the JDK client's own TLS settings: the `SSLContext` built from its `HttpClientOptions.network` (extra trust and
  client certificate), not only the JVM default;
- the same layered TLS socket: `createSocket(plain, host, port, autoClose = true)` with `HTTPS` endpoint
  identification and SNI set to the URL's host, so the certificate is checked against the name, never the address;
- HTTP/1.1 for every pinned request, which is enough for webhooks and loaders. Requests without a resolved address
  are unchanged and still use HTTP/2 where the JDK client negotiates it;
- the limits `Llm4sHttpClient.send` requires: the JDK client's connect timeout; `responseTimeout` as one deadline from
  the start of `send` to the end of the response's status line and headers, covering the TLS handshake and writing
  the request body as well as reading the head; `idleTimeout` on each read of the body; and a `CancelledError` with
  the interrupt flag kept when the thread is interrupted. A blocking socket does not bound the handshake or the write
  by itself (`setSoTimeout` restarts with every byte of the handshake and does not apply to writes), so the transport
  closes the socket when the deadline passes. A webhook delivery's lease depends on its attempt timeout, so this
  deadline must hold.

`llm4s-rag`'s `PinnedHttpClient` then keeps only its redirect loop and its `UrlPolicy` checks, and sends each hop
through `PinnedTransport`. The JDK client answers `supports(ResolvedAddress)` with `true`.

**The sttp client does not support a resolved address.** `SttpLlm4sHttpClient` takes only a `SyncBackend`, so it
cannot see the backend's trust, client certificate, proxy or middleware. Sending a pinned request around the backend
would use the JVM's default trust, connect directly when the backend has a proxy, skip its middleware, and open a real
connection when the backend is a `SyncBackendStub`. So it answers `supports(ResolvedAddress)` with `false`, and a
request with a resolved address is a `Left(ConfigurationError)` with nothing sent. Pinned requests through sttp can
be added later, if it gains explicit network settings for them.

**When a proxy applies.** The JDK client and the dispatcher decide this by the same rule as the JDK client routes a
request today: the proxy in `HttpClientOptions.network` when one is configured, honouring its bypass list, and
otherwise the JVM's default `ProxySelector` (so `-Dhttps.proxyHost` and `-Dhttp.nonProxyHosts` count). A proxy applies
when that rule picks an HTTP proxy for the URL. A SOCKS proxy does not count: `java.net.http.HttpClient` ignores one
and connects directly today, so the pinned socket is opened with `Proxy.NO_PROXY` and connects directly too, rather
than through a SOCKS proxy the JDK client never used.

Requests the JDK client refuses with `Left(ConfigurationError)` when they have a resolved address, rather than sending
them unpinned:

- **A proxy applies to the URL**, by the rule above. Through a proxy, the proxy resolves the name, so the vetted
  address cannot be enforced.
- **The `https` host has an underscore**, such as a Docker Compose service (`docs_site`). Java's `SNIHostName` refuses
  the name, so neither SNI nor the certificate check can name it. Since #4205, `UrlAuthority` reads such a host from
  the URI; a plain-`http` request to it is sent normally.

### Callers

`WebhookDispatcher` sends every delivery with `withFollowRedirects(false)`. It also sets `withResolvedAddress(<first
address validateUrl returned>)`, except in two cases where it sends the delivery as it does today, with redirects
refused but the address not pinned:

- **The endpoint allows private addresses.** Such an endpoint skips `validateUrl`, so there is no vetted address to
  pass.
- **A proxy applies to the endpoint's URL for the dispatcher's own client**, by the rule above: the `settings.network`
  proxy (the application's `llm4s.http` proxy when the settings come from `WebhookConfigLoader`), or otherwise the
  JVM's default proxy selector. Pinning would make every delivery fail for a deployment behind a proxy, and the proxy,
  not the dispatcher, resolves the name there. The rebinding gap stays open for these deliveries, so the class's
  Scaladoc keeps its warning for URLs tenants register when a proxy applies.

Its client parameter becomes public again. A caller's client must support `NoRedirects`, and must also support
`ResolvedAddress` unless every endpoint allows private addresses; otherwise the delivery is settled as `Dead`, with a
`ConfigurationError` that names the missing feature as its reason. Retrying cannot help, since the client does not
change between attempts. The proxy exception above applies only to the dispatcher's own
client: it cannot see a caller's client's proxy, so a caller's client behind a proxy returns the `ConfigurationError`
for a pinned request, and the caller passes a client without a proxy. The dispatcher settles a delivery as `Dead`
when `send` returns a `ConfigurationError`, as well as when `supports` answers `false`: a retry would meet the same
client and the same proxy. Other `Left`s from `send` (timeouts, network errors) are still `Retry`, as today.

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
  setters, `Llm4sHttpClient.supports` and the internal `PinnedTransport`; the JDK client supports both features;
  `llm4s-sttp` (`@Experimental`) gains the `backendFollowsNoRedirects` constructor parameter, supports `NoRedirects`
  only when it is set, and refuses a resolved address; `llm4s-rag`'s `PinnedHttpClient` moves onto
  `PinnedTransport`; `WebhookDispatcher` in `llm4s-agent` uses them. `llm4s-testkit`'s `CassetteHttpClient` wraps a
  live client, so in `Record` and `RecordNew` (which sends a request the cassette lacks live) it forwards `supports` to
  that client. In `Replay`, and `RecordIfMissing` when the cassette exists, there is no live client and nothing reaches
  the network, so it answers `true` for both features and replays the recorded response, which lets a dispatcher be
  tested over a cassette.
- **Stability:** all new members are `@Experimental`; existing `@Stable` members are unchanged.
- **Binary:** `HttpRequest`'s private constructor gains two parameters. `HttpRequest.apply` keeps its current
  signature and fills the new fields with their defaults, so it needs no old overload. `supports` is a concrete trait
  member, which compiles to a default method, so implementations compiled against 1.1 keep linking and inherit
  `false`. `SttpLlm4sHttpClient` shipped in 1.1.0 with the constructor `(backend: SyncBackend)`; adding a defaulted
  parameter would remove that constructor from the bytecode, so the class keeps `def this(backend: SyncBackend)`
  beside the new one. To be confirmed with `sbt mimaReportBinaryIssues`.
- **Source:** additive. A positional pattern on `HttpRequest` (`case HttpRequest(m, u, h, q, b, r, i)`) no longer
  compiles, because the pattern gains two fields. This needs a `PositionalPatternsGainFields` row in
  `modules/scalafix-rules` and a migration-guide line, as earlier field additions had.
- **Behaviour:** unchanged for callers that do not use the new settings. A third-party client keeps working, answers
  `supports(...)` with `false`, and is refused by callers that need the features, rather than silently ignoring them.
- **`WebhookDispatcher` (shipped in 1.1.0):** a delivery to an endpoint that does not allow private addresses, with no
  proxy applying, now goes to the address `validateUrl` vetted, over HTTP/1.1. A `3xx` stays `Dead`, as today: its own
  JDK client already follows no redirects. Deliveries to private-address endpoints, or through a proxy that applies (the
  configured `settings.network` proxy, or otherwise the JVM's default proxy selector), are sent unpinned as today. This goes in the changelog and the migration guide.
- **Wire formats:** none.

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

- **Redirects:** a request to a local server answering `302` returns the `302` under `withFollowRedirects(false)`, and
  no second request reaches the server, through the JDK client and through an sttp client built with
  `backendFollowsNoRedirects = true` over `DefaultSyncBackend()`.
- **sttp redirects not claimed:** without `backendFollowsNoRedirects`, `supports(NoRedirects)` is `false` and a request
  with `RedirectPolicy.Never` is a `Left(ConfigurationError)` with nothing sent.
- **Resolved address, JDK client:** a request with `withResolvedAddress` reaches the vetted address after the name's DNS
  answer changes, and is sent over HTTP/1.1.
- **TLS identity, JDK client, before the webhook change uses it:** against a local `https` server whose certificate is
  trusted by the test's trust store, a certificate for the URL's host passes, and a certificate for a different host
  fails with a TLS error and no request sent. The trust store and client certificate come from the client's
  `HttpClientOptions.network`.
- **Refusals, JDK client:** a resolved address with a proxy that applies, or with an `https` host containing an
  underscore, is a `Left(ConfigurationError)` and nothing is sent. "A proxy applies" is tested both ways: a proxy in
  `HttpClientOptions.network`, and none there with the JVM's proxy set by system properties (`-Dhttps.proxyHost`).
  With only `-DsocksProxyHost` set, a pinned request is not refused and connects directly to the vetted address.
- **Limits, pinned transport:** each of these fails at `responseTimeout`, with the socket closed: a server that sends
  its status line and headers one byte at a time, each inside the per-read timeout; a server that sends its TLS
  handshake one byte at a time; and a server that accepts the connection but never reads a large request body. A body
  read stalled past `idleTimeout` fails; an interrupted request is a `CancelledError` with the interrupt flag kept.
- **sttp client:** `supports(ResolvedAddress)` is `false`, and a request with a resolved address is a
  `Left(ConfigurationError)` with nothing sent, against a `SyncBackendStub` as well.
- **Third-party clients:** a client that does not override `supports` answers `false`, and `WebhookDispatcher` refuses
  it with a `ConfigurationError`.
- **`WebhookDispatcher`:** every delivery refuses redirects; one to a vetted endpoint also sets the resolved address;
  one to a private-address endpoint, or through its own client's proxy (configured in `settings.network`, or set by
  `-Dhttps.proxyHost` when none is configured), sets only `withFollowRedirects(false)` and is delivered through the
  proxy.
