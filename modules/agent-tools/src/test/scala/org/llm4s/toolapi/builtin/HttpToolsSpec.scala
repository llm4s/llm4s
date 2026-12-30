package org.llm4s.toolapi.builtin

import com.sun.net.httpserver.HttpServer
import org.llm4s.toolapi.SafeParameterExtractor
import org.llm4s.toolapi.builtin.http._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class HttpToolsSpec extends AnyFlatSpec with Matchers {

  "HttpConfig" should "block localhost by default" in {
    val config = HttpConfig()

    config.isDomainAllowed("localhost") shouldBe false
    config.isDomainAllowed("127.0.0.1") shouldBe false
    config.isDomainAllowed("0.0.0.0") shouldBe false
    config.isDomainAllowed("::1") shouldBe false
  }

  it should "allow external domains by default" in {
    val config = HttpConfig()

    config.isDomainAllowed("example.com") shouldBe true
    config.isDomainAllowed("api.example.com") shouldBe true
    config.isDomainAllowed("google.com") shouldBe true
  }

  it should "ignore a leading www prefix in blocked domains" in {
    val config = HttpConfig(blockedDomains = Seq("www.example.com"))

    config.isDomainAllowed("www.example.com") shouldBe false
    config.isDomainAllowed("example.com") shouldBe false
    config.isDomainAllowed("WWW.Example.COM") shouldBe false
    config.isDomainAllowed("api.example.com") shouldBe false
    config.isDomainAllowed("notexample.com") shouldBe true

    val withoutPrefix = HttpConfig(blockedDomains = Seq("example.com"))
    withoutPrefix.isDomainAllowed("www.example.com") shouldBe false

    val blockedWins = HttpConfig(
      allowedDomains = Some(Seq("example.com")),
      blockedDomains = Seq("www.example.com")
    )
    blockedWins.isDomainAllowed("example.com") shouldBe false
  }

  // A trailing dot names the same host in DNS (the root), so `example.com.` must match what `example.com` matches.
  it should "block a domain written with a trailing dot" in {
    val config = HttpConfig(blockedDomains = Seq("example.com"))

    config.isDomainAllowed("example.com.") shouldBe false
    config.isDomainAllowed("EXAMPLE.COM.") shouldBe false
    config.isDomainAllowed("www.example.com.") shouldBe false
    config.isDomainAllowed("api.example.com.") shouldBe false
    config.isDomainAllowed("example.com..") shouldBe false
    config.isDomainAllowed("notexample.com.") shouldBe true
    config.isDomainAllowed("other.org.") shouldBe true
  }

  it should "match a blocklist entry written with a trailing dot" in {
    val config = HttpConfig(blockedDomains = Seq("example.com."))

    config.isDomainAllowed("example.com") shouldBe false
    config.isDomainAllowed("api.example.com") shouldBe false
    config.isDomainAllowed("notexample.com") shouldBe true
  }

  it should "block the default blocklist's names written with a trailing dot" in {
    val config = HttpConfig(blockInternalIPs = false)

    config.isDomainAllowed("localhost.") shouldBe false
    config.isDomainAllowed("LOCALHOST.") shouldBe false
    config.isDomainAllowed("127.0.0.1.") shouldBe false
    config.isDomainAllowed("0.0.0.0.") shouldBe false
  }

  it should "let an allowlisted domain through when written with a trailing dot" in {
    val config = HttpConfig.restricted(Seq("example.com"))

    config.isDomainAllowed("example.com.") shouldBe true
    config.isDomainAllowed("api.example.com.") shouldBe true
    config.isDomainAllowed("other.com.") shouldBe false
    config.isDomainAllowed("notexample.com.") shouldBe false

    val entryWithDot = HttpConfig.restricted(Seq("example.com."))
    entryWithDot.isDomainAllowed("example.com") shouldBe true
    entryWithDot.isDomainAllowed("api.example.com") shouldBe true
    entryWithDot.isDomainAllowed("other.com") shouldBe false
  }

  it should "not let an entry that is only dots or www. match every host" in {
    Seq(".", "..", "www.", "").foreach { entry =>
      val blocked = HttpConfig(blockedDomains = Seq(entry))
      blocked.isDomainAllowed("example.com") shouldBe true
      blocked.isDomainAllowed("example.com.") shouldBe true

      val allowed = HttpConfig.restricted(Seq(entry))
      allowed.isDomainAllowed("example.com") shouldBe false
      allowed.isDomainAllowed("example.com.") shouldBe false
    }
  }

  // Splitting "a.com, evil.com" on the comma leaves a space on the entry, which must still block.
  it should "ignore spaces around a blocked domain" in {
    val config = HttpConfig(blockedDomains = Seq(" evil.com "))

    config.isDomainAllowed("evil.com") shouldBe false
    config.isDomainAllowed("api.evil.com") shouldBe false
    config.isDomainAllowed("www.evil.com") shouldBe false
    config.isDomainAllowed("notevil.com") shouldBe true

    HttpConfig(blockedDomains = Seq(" www.evil.com. ")).isDomainAllowed("evil.com") shouldBe false
    HttpConfig(blockedDomains = Seq("evil.com")).isDomainAllowed(" evil.com ") shouldBe false
  }

  it should "ignore spaces around an allowed domain" in {
    val config = HttpConfig.restricted(Seq(" example.com", "docs.example.org "))

    config.isDomainAllowed("example.com") shouldBe true
    config.isDomainAllowed("api.example.com") shouldBe true
    config.isDomainAllowed("docs.example.org") shouldBe true
    config.isDomainAllowed(" example.com ") shouldBe true
    config.isDomainAllowed("example.org") shouldBe false
    config.isDomainAllowed("notexample.com") shouldBe false
  }

  it should "ignore a blank entry in either domain list" in {
    Seq("", "  ", " . ").foreach { blank =>
      withClue(s"'$blank': ") {
        val blocked = HttpConfig(blockedDomains = Seq(blank, "evil.com"))
        blocked.isDomainAllowed("example.com") shouldBe true
        blocked.isDomainAllowed("evil.com") shouldBe false

        val allowed = HttpConfig.restricted(Seq(blank, "example.com"))
        allowed.isDomainAllowed("example.com") shouldBe true
        allowed.isDomainAllowed("other.com") shouldBe false
        allowed.isDomainAllowed("") shouldBe false
        HttpConfig.restricted(Seq(blank)).isDomainAllowed("example.com") shouldBe false
      }
    }
  }

  it should "restrict to allowed domains when specified" in {
    val config = HttpConfig(allowedDomains = Some(Seq("api.example.com", "data.example.org")))

    config.isDomainAllowed("api.example.com") shouldBe true
    config.isDomainAllowed("data.example.org") shouldBe true
    config.isDomainAllowed("sub.api.example.com") shouldBe true // subdomain match
    config.isDomainAllowed("other.com") shouldBe false
  }

  it should "not let a www allowlist entry admit every subdomain of its bare host" in {
    val config = HttpConfig.restricted(Seq("www.example.com"))

    config.isDomainAllowed("example.com") shouldBe true
    config.isDomainAllowed("www.example.com") shouldBe true
    config.isDomainAllowed("WWW.Example.COM") shouldBe true
    config.isDomainAllowed("api.www.example.com") shouldBe true
    config.isDomainAllowed("api.example.com") shouldBe false
    config.isDomainAllowed("evil.example.com") shouldBe false
  }

  it should "validate methods" in {
    // Default config now only allows GET and HEAD for security (read-only by default)
    val defaultConfig = HttpConfig()

    defaultConfig.isMethodAllowed("GET") shouldBe true
    defaultConfig.isMethodAllowed("HEAD") shouldBe true
    defaultConfig.isMethodAllowed("POST") shouldBe false   // Changed: secure default
    defaultConfig.isMethodAllowed("DELETE") shouldBe false // Changed: secure default

    // Use withWriteMethods for full HTTP method access
    val fullConfig = HttpConfig().withAllMethods

    fullConfig.isMethodAllowed("GET") shouldBe true
    fullConfig.isMethodAllowed("POST") shouldBe true
    fullConfig.isMethodAllowed("DELETE") shouldBe true

    val readOnlyConfig = HttpConfig.readOnly()

    readOnlyConfig.isMethodAllowed("GET") shouldBe true
    readOnlyConfig.isMethodAllowed("HEAD") shouldBe true
    readOnlyConfig.isMethodAllowed("POST") shouldBe false
    readOnlyConfig.isMethodAllowed("DELETE") shouldBe false
  }

  it should "trim the configured methods, as the tool's hints do" in {
    val config = HttpConfig(allowedMethods = Seq("GET", " POST "))

    config.isMethodAllowed("POST") shouldBe true
    config.isMethodAllowed("post") shouldBe true
    config.isMethodAllowed(" POST ") shouldBe true
    config.isMethodAllowed("PUT") shouldBe false
  }

  it should "allow no blank method, even with a blank entry" in {
    val config = HttpConfig(allowedMethods = Seq("GET", "   "))

    config.isMethodAllowed("") shouldBe false
    config.isMethodAllowed(" ") shouldBe false
    config.isMethodAllowed("GET") shouldBe true
    HttpConfig().isMethodAllowed("") shouldBe false
  }

  "HTTPTool" should "reject blocked domains" in {
    val config = HttpConfig()
    HTTPTool
      .createSafe(config)
      .fold(
        e => fail(s"Tool creation failed: ${e.formatted}"),
        tool => {
          val params = ujson.Obj("url" -> "http://localhost:8080/test")
          tool
            .handler(SafeParameterExtractor(params))
            .left
            .map(_.message)
            .fold(
              err => err should include("not allowed"),
              result => fail(s"Expected Left but got Right: $result")
            )
        }
      )
  }

  // `blockInternalIPs = false` and a `.invalid` host (RFC 2606, never resolves): only the blocklist can answer
  // SSRF_BLOCKED here, so without the fix the call fails another way, network or not.
  it should "reject a blocked domain written with a trailing dot before any request" in {
    val config = HttpConfig(blockedDomains = Seq("blocked.invalid"), blockInternalIPs = false)
    HTTPTool
      .createSafe(config)
      .fold(
        e => fail(s"Tool creation failed: ${e.formatted}"),
        tool =>
          Seq("http://blocked.invalid./", "https://www.blocked.invalid./path").foreach { url =>
            tool
              .handler(SafeParameterExtractor(ujson.Obj("url" -> url)))
              .left
              .map(_.message)
              .fold(
                err => err should include("SSRF_BLOCKED"),
                result => fail(s"Expected $url to be blocked but got Right: $result")
              )
          }
      )
  }

  it should "reject disallowed methods" in {
    val config = HttpConfig.readOnly()
    HTTPTool
      .createSafe(config)
      .fold(
        e => fail(s"Tool creation failed: ${e.formatted}"),
        tool => {
          val params = ujson.Obj("url" -> "https://example.com/api", "method" -> "POST")
          tool
            .handler(SafeParameterExtractor(params))
            .left
            .map(_.message)
            .fold(
              err => err should include("not allowed"),
              result => fail(s"Expected Left but got Right: $result")
            )
        }
      )
  }

  it should "reject a GET with a body before opening a connection" in {
    val hits   = new AtomicInteger(0)
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange => {
        hits.incrementAndGet()
        exchange.sendResponseHeaders(200, -1)
        exchange.close()
      }
    )
    server.start()
    try
      HTTPTool
        .createSafe(HttpConfig(blockedDomains = Seq.empty, blockInternalIPs = false))
        .fold(
          e => fail(s"Tool creation failed: ${e.formatted}"),
          tool => {
            val params = ujson.Obj(
              "url"    -> s"http://127.0.0.1:${server.getAddress.getPort}/",
              "method" -> "GET",
              "body"   -> "{}"
            )
            tool
              .handler(SafeParameterExtractor(params))
              .left
              .map(_.message)
              .fold(
                err => err should include("must not carry a request body"),
                result => fail(s"Expected Left but got Right: $result")
              )
          }
        )
    finally server.stop(0)
    hits.get() shouldBe 0
  }

  // The allow-list trims a method, so the request must be made with the trimmed one: the handler trims it and the
  // request upper-cases it. Unnormalised, " post " with a body would be refused as a method that "must not carry a
  // request body" and " GET " would fail in setRequestMethod (#3617).
  it should "send a padded method as the method it names" in {
    val seen   = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange => {
        seen.add(s"${exchange.getRequestMethod} ${new String(exchange.getRequestBody.readAllBytes(), "UTF-8")}")
        exchange.sendResponseHeaders(200, -1)
        exchange.close()
      }
    )
    server.start()
    try
      HTTPTool
        .createSafe(
          HttpConfig(allowedMethods = Seq(" get ", " POST "), blockedDomains = Seq.empty, blockInternalIPs = false)
        )
        .fold(
          e => fail(s"Tool creation failed: ${e.formatted}"),
          tool => {
            val url = s"http://127.0.0.1:${server.getAddress.getPort}/"
            val calls = Seq(
              ujson.Obj("url" -> url, "method" -> " post ", "body" -> "{}"),
              ujson.Obj("url" -> url, "method" -> " GET ")
            )
            calls.foreach { params =>
              tool
                .handler(SafeParameterExtractor(params))
                .left
                .map(_.message)
                .fold(err => fail(s"Expected ${params("method")} to be sent but got: $err"), _.statusCode shouldBe 200)
            }
          }
        )
    finally server.stop(0)
    seen.toArray.toSeq shouldBe Seq("POST {}", "GET ")
  }

  it should "refuse a padded PATCH as it refuses PATCH" in {
    HTTPTool
      .createSafe(HttpConfig(allowedMethods = Seq("GET", "PATCH")))
      .fold(
        e => fail(s"Tool creation failed: ${e.formatted}"),
        tool =>
          tool
            .handler(SafeParameterExtractor(ujson.Obj("url" -> "https://example.com/api", "method" -> " patch ")))
            .left
            .map(_.message)
            .fold(
              err => err should include("HTTP method 'PATCH' is not supported"),
              result => fail(s"Expected Left but got Right: $result")
            )
      )
  }

  it should "list the allowed methods trimmed, in its description and in a refusal" in {
    HTTPTool
      .createSafe(HttpConfig(allowedMethods = Seq("GET", "  post ", " ")))
      .fold(
        e => fail(s"Tool creation failed: ${e.formatted}"),
        tool => {
          tool.description should include("Allowed methods: GET, POST. ")
          tool
            .handler(SafeParameterExtractor(ujson.Obj("url" -> "https://example.com/api", "method" -> " PUT ")))
            .left
            .map(_.message)
            .fold(
              err => err should include("HTTP method 'PUT' is not allowed. Allowed: GET, POST"),
              result => fail(s"Expected Left but got Right: $result")
            )
        }
      )
  }

  it should "reject invalid URLs" in {
    val config = HttpConfig()
    HTTPTool
      .createSafe(config)
      .fold(
        e => fail(s"Tool creation failed: ${e.formatted}"),
        tool => {
          val params = ujson.Obj("url" -> "not-a-valid-url")
          tool
            .handler(SafeParameterExtractor(params))
            .left
            .map(_.message)
            .fold(
              err => err should include("Invalid URL"),
              result => fail(s"Expected Left but got Right: $result")
            )
        }
      )
  }

  it should "default to GET method" in {
    // We can't easily test actual HTTP requests without a server,
    // but we can verify the method handling logic
    val config = HttpConfig(allowedDomains = Some(Seq("nonexistent.test")))
    HTTPTool
      .createSafe(config)
      .fold(
        e => fail(s"Tool creation failed: ${e.formatted}"),
        tool => {
          // This will fail with connection error, but we can verify the method is accepted
          val params = ujson.Obj("url" -> "https://nonexistent.test/api")
          tool
            .handler(SafeParameterExtractor(params))
            .left
            .map(_.message)
            .fold(
              // Will fail due to connection, but should not fail due to method
              err => (err should not).include("method"),
              result => fail(s"Expected Left but got Right: $result")
            )
        }
      )
  }

  "HttpConfig.readOnly" should "only allow read methods" in {
    val config = HttpConfig.readOnly()

    config.allowedMethods shouldBe Seq("GET", "HEAD")
    config.isMethodAllowed("GET") shouldBe true
    config.isMethodAllowed("POST") shouldBe false
    config.isMethodAllowed("PUT") shouldBe false
    config.isMethodAllowed("DELETE") shouldBe false
  }

  "HttpConfig.validateDomainWithSSRF" should "block internal IPs by default" in {
    val config = HttpConfig()

    config.validateDomainWithSSRF("10.0.0.1") shouldBe false
    config.validateDomainWithSSRF("192.168.1.10") shouldBe false
  }

  it should "allow internal IPs when explicitly enabled" in {
    val config = HttpConfig().withInternalIPsAllowed

    config.validateDomainWithSSRF("10.0.0.1") shouldBe true
  }

  "HttpConfig.unsafe" should "disable SSRF protection and allow write methods" in {
    val config = HttpConfig.unsafe

    config.blockInternalIPs shouldBe false
    config.blockedDomains shouldBe Seq.empty
    config.isMethodAllowed("POST") shouldBe true
    config.isMethodAllowed("DELETE") shouldBe true
  }

  "HttpConfig.restricted" should "limit to specified domains" in {
    val config = HttpConfig.restricted(Seq("api.trusted.com"))

    config.isDomainAllowed("api.trusted.com") shouldBe true
    config.isDomainAllowed("other.com") shouldBe false
  }

}
