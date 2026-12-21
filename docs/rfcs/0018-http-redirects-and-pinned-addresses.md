---
layout: page
title: "RFC 0018: Request redirect policy and connecting to a vetted address"
description: "Two additions to the frozen Llm4sHttpClient request API: a per-request redirect policy both clients honour, and a way to send a request to an address NetworkSecurity already vetted, closing SSRF redirect and DNS-rebinding gaps."
parent: RFCs
grand_parent: Reference
nav_exclude: true
type: project
---

# RFC 0018: Request redirect policy and connecting to a vetted address

- **Status:** Proposed
- **Author(s):** @parthparmar07
- **Tracking issue:** #3712
- **Pull request:** #NNNN

## Summary

`HttpRequest` gains two optional, additive settings that every `Llm4sHttpClient` honours: a redirect policy
(`withFollowRedirects(false)`), and a resolved address to connect to while keeping the original host name for the
`Host` header and the TLS server name (`withResolvedAddress(address)`). Together they let a caller that checked a URL
with `NetworkSecurity.validateUrl` be sure the request goes to the address it checked, which `WebhookDispatcher` needs
before it can accept a caller's HTTP client again.

## Motivation

Found reviewing #3698 (webhook dispatcher, slice H3 of #2447). Two gaps between checking a URL and sending to it:

1. **Redirects.** `Llm4sHttpClient` has no per-request redirect option. The JDK-backed client
   (`Llm4sHttpClient.create`) follows none, but `SttpLlm4sHttpClient` over a default sttp backend follows them. A
   caller that validates a URL with `NetworkSecurity.validateUrl` and sends with a client that follows redirects can be
   bounced to an address the check would have refused, for example `169.254.169.254`.
2. **DNS rebinding.** `NetworkSecurity.validateUrl` returns the `Seq[InetAddress]` it vetted, and its Scaladoc says a
   caller that hands the URL to a client that resolves the name again is not protected. No client can connect to a
   vetted address while keeping the original `Host` header and TLS server name, so no LLM4S caller can close the gap.

If nothing changes, `WebhookDispatcher` keeps its HTTP client parameter out of the public API, and an application whose
tenants register their own webhook URLs cannot rely on the dispatcher's address check alone.

## Detailed design

Both additions follow RFC 0002 (growth-prone data types): new private fields with defaults that keep today's
behaviour, and `with*` setters.

```scala
package org.llm4s.http

/** What a client does when a response is a redirect (3xx with a `Location`). */
sealed trait RedirectPolicy
object RedirectPolicy {
  /** The client's own default: the JDK client follows none, sttp follows its backend's setting. Today's behaviour. */
  case object ClientDefault extends RedirectPolicy
  /** Never follow: the 3xx response is returned to the caller as is. */
  case object Never extends RedirectPolicy
}

final case class HttpRequest private (
  // ...existing fields...
  redirectPolicy: RedirectPolicy,          // default RedirectPolicy.ClientDefault
  resolvedAddress: Option[InetAddress]     // default None
) {
  /** `false` sets [[RedirectPolicy.Never]]; `true` restores the client's default. */
  def withFollowRedirects(follow: Boolean): HttpRequest

  def withRedirectPolicy(policy: RedirectPolicy): HttpRequest

  /**
   * Connects to `address` instead of resolving the URL's host again. The URL's host still names the `Host` header
   * and, for `https`, the TLS server name (SNI) and the certificate check, so a vetted address can be used without
   * weakening TLS.
   */
  def withResolvedAddress(address: InetAddress): HttpRequest
}
```

**Client obligations** (documented on `Llm4sHttpClient`):

- `RedirectPolicy.Never`: return the 3xx response unchanged; never send a second request.
- `resolvedAddress = Some(a)`: open the connection to `a` on the URL's port; send `Host: <url host[:port]>`; for
  `https`, use the URL's host for SNI and hostname verification. A client that cannot honour it returns
  `Left(ConfigurationError(...))` rather than silently resolving again.

**Implementations:**

- *JDK client.* Redirects: `HttpClient.Redirect.NEVER` is already its default, so `Never` needs no change, and a
  per-request policy is checked against the client's setting. Resolved address: the JDK `HttpClient` cannot be told the
  address per request, so the request is sent to a URL whose host is the address literal with an explicit `Host`
  header, and the client's `SSLParameters` set the SNI host name and endpoint identification to the original host.
  (Open question 1.)
- *sttp client.* Redirects: `request.followRedirects(false)`. Resolved address: the same address-literal URL plus
  `Host` header approach; SNI and hostname verification depend on the backend. (Open question 2.)

**Callers:** `WebhookDispatcher` sends every webhook with `withFollowRedirects(false)` and
`withResolvedAddress(<first address validateUrl returned>)`, and accepts a caller-supplied `Llm4sHttpClient` again.

## Alternatives

- **Do nothing.** Keeps `WebhookDispatcher`'s client parameter private and leaves tenant-registered webhook URLs open
  to redirect and rebinding attacks.
- **Redirect setting on the client, not the request.** Simpler, but a shared client serves both callers that want
  redirects (model downloads) and callers that must not follow them (webhooks). Per request is the safer default.
- **Re-validate inside the client.** The client would call `NetworkSecurity` itself. That ties a transport to one
  policy and still leaves the gap between the client's own lookup and its connection.
- **A custom `DnsResolver` SPI.** Most general, but a new `@Stable` SPI is a larger commitment than two request
  settings, and the JDK client has no resolver hook.

## Compatibility impact

- **Modules and tiers:** `llm4s-core` (Frozen) gains the two `HttpRequest` settings and `RedirectPolicy`; `llm4s-sttp`
  and the JDK client implement them; `WebhookDispatcher` in `llm4s-agent` uses them.
- **Binary:** adding private fields to `HttpRequest` changes its private constructor; with RFC 0002's pattern (private
  constructor, no public `copy`) MiMa should report no problem for callers. To be confirmed with
  `sbt mimaReportBinaryIssues`.
- **Source:** additive; code that compiles today still compiles.
- **Behaviour:** unchanged unless a caller uses the new settings. Third-party `Llm4sHttpClient` implementations keep
  working but must honour the new settings to support the callers that use them; the documented fallback is a
  `ConfigurationError` for an unsupported `resolvedAddress`.
- **Wire formats:** none.

## Migration

None for existing code. A caller that checks URLs opts in:

```scala
// Before: checked, but the client may follow a redirect or resolve the name again.
NetworkSecurity.validateUrl(url).flatMap(_ => client.send(HttpRequest.post(url, body)))

// After: sent to the address that was checked, with redirects refused.
NetworkSecurity.validateUrl(url).flatMap { addresses =>
  client.send(
    HttpRequest.post(url, body)
      .withFollowRedirects(false)
      .withResolvedAddress(addresses.head)
  )
}
```

## Open questions

1. Can the JDK `HttpClient` set SNI to the original host while connecting to an address literal, per request, without a
   new client per address? If not, the JDK client may need a small cache of clients keyed by host. Decided during the
   prototype; the tests below will show it.
2. Which sttp backends support per-request SNI and hostname verification with an address-literal URL? Backends that
   cannot would return `ConfigurationError` for `resolvedAddress`.
3. Should `withResolvedAddress` take every vetted address (`Seq[InetAddress]`) and try them in order, as the JDK does
   for a name? Proposed: one address now, a sequence later if needed.

**Tests that make "done" checkable (from #3712):** for each client, a request to a local server answering 302 returns
the 302 under `withFollowRedirects(false)`; a request with `withResolvedAddress` still reaches the vetted address after
the name's DNS answer changes; `WebhookDispatcher` accepts a caller's client and passes both settings.
