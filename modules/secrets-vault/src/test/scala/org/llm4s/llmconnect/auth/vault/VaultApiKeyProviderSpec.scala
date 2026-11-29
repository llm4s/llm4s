package org.llm4s.llmconnect.auth.vault

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.error.{
  AuthenticationError,
  CancelledError,
  ConfigurationError,
  LLMError,
  NotFoundError,
  ServiceError
}
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.llmconnect.auth.MutableClock
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ asKey, ApiKey }
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, Executors, TimeUnit }
import scala.concurrent.duration.*

/** [[VaultApiKeyProvider]] against a fake Vault: a local HTTP server answering the KV API (#2479). */
class VaultApiKeyProviderSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val VaultToken = "hvs.test-vault-token-0123456789"

  /** Replies by request path; every request's path and headers are recorded. */
  private val replies                                    = new ConcurrentHashMap[String, (Int, String)]()
  private val requests                                   = new ConcurrentHashMap[String, AtomicInteger]()
  @volatile private var lastHeaders: Map[String, String] = Map.empty
  @volatile private var delayMillis: Long                = 0L
  private val replyHeaders                               = new ConcurrentHashMap[String, (String, String)]()

  /** A request counts `arrived` down, then waits for `gate` before it is answered. */
  @volatile private var arrived: CountDownLatch      = new CountDownLatch(0)
  @volatile private var gate: Option[CountDownLatch] = None

  private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
  server.setExecutor(Executors.newFixedThreadPool(8))
  server.createContext(
    "/",
    (exchange: HttpExchange) => {
      val path = exchange.getRequestURI.getRawPath
      requests.computeIfAbsent(path, _ => new AtomicInteger()).incrementAndGet()
      lastHeaders = Seq("X-Vault-Token", "X-Vault-Namespace")
        .flatMap(h => Option(exchange.getRequestHeaders.getFirst(h)).map(h -> _))
        .toMap
      arrived.countDown()
      gate.foreach(_.await(20, TimeUnit.SECONDS))
      if (delayMillis > 0) Thread.sleep(delayMillis)
      val (status, body) = Option(replies.get(path)).getOrElse(404 -> """{"errors":[]}""")
      val bytes          = body.getBytes(StandardCharsets.UTF_8)
      exchange.getResponseHeaders.add("Content-Type", "application/json")
      Option(replyHeaders.get(path)).foreach((name, value) => exchange.getResponseHeaders.add(name, value))
      exchange.sendResponseHeaders(status, bytes.length.toLong)
      exchange.getResponseBody.write(bytes)
      exchange.close()
    }
  )
  server.start()

  private val address = s"http://127.0.0.1:${server.getAddress.getPort}"
  private val http    = Llm4sHttpClient.create()

  override def afterAll(): Unit = {
    server.stop(0)
    http.close()
  }

  private def kv2(data: (String, ujson.Value)*): String =
    ujson.write(ujson.Obj("data" -> ujson.Obj("data" -> ujson.Obj.from(data), "metadata" -> ujson.Obj("version" -> 1))))

  private def kv1(data: (String, ujson.Value)*): String = ujson.write(ujson.Obj("data" -> ujson.Obj.from(data)))

  private def hits(path: String): Int = Option(requests.get(path)).map(_.get).getOrElse(0)

  private def settings(path: String, field: String = "apiKey"): VaultSettings =
    VaultSettings(address, Secret(VaultToken), path, field)

  private def provider(
    s: VaultSettings,
    clock: MutableClock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
  ): VaultApiKeyProvider =
    VaultApiKeyProvider(s, http, clock).fold(e => fail(e.formatted), identity)

  private def key(p: VaultApiKeyProvider): String = p.current().fold(e => fail(e.formatted), _.asKey)

  /** No error text - message, formatted or toString - holds the Vault token or a key Vault returned. */
  private def assertNoSecrets(error: LLMError, secrets: String*): Unit =
    (secrets :+ VaultToken).foreach { secret =>
      (error.message should not).include(secret)
      (error.formatted should not).include(secret)
      (error.toString should not).include(secret)
    }

  "VaultApiKeyProvider" should "read the field of a KV v2 secret, sending the token" in {
    replies.put("/v1/secret/data/llm4s/openai", 200 -> kv2("apiKey" -> "sk-from-vault-v2", "other" -> "x"))

    key(provider(settings("llm4s/openai"))) shouldBe "sk-from-vault-v2"
    lastHeaders.get("X-Vault-Token") shouldBe Some(VaultToken)
    lastHeaders.get("X-Vault-Namespace") shouldBe None
  }

  it should "read a KV v1 secret under its own mount" in {
    replies.put("/v1/kv/llm4s/anthropic", 200 -> kv1("key" -> "sk-ant-from-v1"))

    val s = settings("llm4s/anthropic", "key").withMount("/kv/").withKvVersion(VaultSettings.KvVersion.V1)
    key(provider(s)) shouldBe "sk-ant-from-v1"
  }

  it should "send the namespace and encode each path segment" in {
    replies.put("/v1/secret/data/team%20a/key%2B1", 200 -> kv2("apiKey" -> "sk-namespaced-key"))

    key(provider(settings("team a/key+1").withNamespace("admin/llm"))) shouldBe "sk-namespaced-key"
    lastHeaders.get("X-Vault-Namespace") shouldBe Some("admin/llm")
  }

  it should "cache the key for the refresh interval and read a rotated key after it" in {
    val path  = "/v1/secret/data/rotating"
    val clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    replies.put(path, 200 -> kv2("apiKey" -> "sk-rotating-key-one"))
    val p = provider(settings("rotating").withRefreshInterval(1.minute), clock)

    key(p) shouldBe "sk-rotating-key-one"
    replies.put(path, 200 -> kv2("apiKey" -> "sk-rotating-key-two"))
    clock.advance(59.seconds)
    key(p) shouldBe "sk-rotating-key-one"
    hits(path) shouldBe 1

    clock.advance(1.second)
    key(p) shouldBe "sk-rotating-key-two"
    hits(path) shouldBe 2
    key(p) shouldBe "sk-rotating-key-two"
    hits(path) shouldBe 2
  }

  it should "share one read between concurrent callers" in {
    val path = "/v1/secret/data/concurrent"
    replies.put(path, 200 -> kv2("apiKey" -> "sk-concurrent-key"))
    val p       = provider(settings("concurrent"))
    val pool    = Executors.newFixedThreadPool(8)
    val start   = new CountDownLatch(1)
    val results = new ConcurrentHashMap[Int, String]()
    delayMillis = 100
    (1 to 8).foreach(i =>
      pool.execute { () =>
        start.await()
        results.put(i, key(p))
      }
    )
    start.countDown()
    pool.shutdown()
    pool.awaitTermination(10, TimeUnit.SECONDS) shouldBe true
    delayMillis = 0

    results.size shouldBe 8
    results.values.toArray.distinct shouldBe Array("sk-concurrent-key")
    hits(path) shouldBe 1
  }

  it should "fail, not serve the expired key, when a read after the interval fails, and recover once the store does" in {
    val path  = "/v1/secret/data/outage"
    val clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    replies.put(path, 200 -> kv2("apiKey" -> "sk-before-outage"))
    val p = provider(settings("outage").withRefreshInterval(10.seconds), clock)
    key(p) shouldBe "sk-before-outage"

    replies.put(path, 503 -> """{"errors":["Vault is sealed"]}""")
    clock.advance(10.seconds)
    val error = p.current().left.toOption.get
    error shouldBe a[ServiceError]
    error.asInstanceOf[ServiceError].status shouldBe 503
    error.message should include("Vault is sealed")
    assertNoSecrets(error, "sk-before-outage")

    replies.put(path, 200 -> kv2("apiKey" -> "sk-after-outage"))
    clock.advance(1.second) // the failure is shared for a moment: see the tests below
    key(p) shouldBe "sk-after-outage"
  }

  it should "make one read, not one per caller, when concurrent callers meet a failing store" in {
    val path = "/v1/secret/data/outage-convoy"
    replies.put(path, 503 -> """{"errors":["Vault is sealed"]}""")
    val p       = provider(settings("outage-convoy"))
    val pool    = Executors.newFixedThreadPool(8)
    val start   = new CountDownLatch(1)
    val results = new ConcurrentHashMap[Int, Result[ApiKey]]()
    delayMillis = 100
    (1 to 8).foreach(i =>
      pool.execute { () =>
        start.await()
        results.put(i, p.current())
      }
    )
    start.countDown()
    pool.shutdown()
    pool.awaitTermination(10, TimeUnit.SECONDS) shouldBe true
    delayMillis = 0

    results.size shouldBe 8
    val errors = results.values.toArray(Array.empty[Result[ApiKey]]).toSeq.flatMap(_.left.toOption)
    errors.size shouldBe 8
    errors.distinct.size shouldBe 1
    errors.head shouldBe a[ServiceError]
    errors.head.asInstanceOf[ServiceError].status shouldBe 503
    hits(path) shouldBe 1
  }

  it should "share a refused read for five seconds, then read again and return a recovered store's key" in {
    val path  = "/v1/secret/data/failure-window"
    val clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    replies.put(path, 403 -> """{"errors":["permission denied"]}""")
    val p = provider(settings("failure-window"), clock)

    val first = p.current().left.toOption.get
    first shouldBe a[AuthenticationError]
    replies.put(path, 200 -> kv2("apiKey" -> "sk-after-refusal"))
    p.current() shouldBe Left(first)
    clock.advance(5.seconds - 1.milli)
    p.current() shouldBe Left(first)
    hits(path) shouldBe 1

    clock.advance(1.milli)
    key(p) shouldBe "sk-after-refusal"
    hits(path) shouldBe 2
  }

  it should "share a transient failure for one second only" in {
    val path  = "/v1/secret/data/transient-window"
    val clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    replies.put(path, 503 -> """{"errors":["Vault is sealed"]}""")
    val p = provider(settings("transient-window"), clock)

    val first = p.current().left.toOption.get
    first.isRetryable shouldBe true
    replies.put(path, 200 -> kv2("apiKey" -> "sk-after-blip"))
    clock.advance(1.second - 1.milli)
    p.current() shouldBe Left(first)
    hits(path) shouldBe 1

    clock.advance(1.milli)
    key(p) shouldBe "sk-after-blip"
    hits(path) shouldBe 2
  }

  it should "return a cancellation, the interrupt flag set, to a caller interrupted while it waits for a read" in {
    val path = "/v1/secret/data/interrupted"
    replies.put(path, 200 -> kv2("apiKey" -> "sk-slow-read-key"))
    val p       = provider(settings("interrupted"))
    val release = new CountDownLatch(1)
    arrived = new CountDownLatch(1)
    gate = Some(release)

    val reader = new AtomicReference[Option[Result[ApiKey]]](None)
    val waiter = new AtomicReference[Option[(Result[ApiKey], Boolean)]](None)
    val first  = new Thread(() => reader.set(Some(p.current())))
    val second = new Thread(() => waiter.set(Some((p.current(), Thread.currentThread().isInterrupted))))
    first.start()
    arrived.await(10, TimeUnit.SECONDS) shouldBe true // the read is in flight, held by the store
    second.start()
    val parked   = Set(Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.BLOCKED)
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while (!parked(second.getState) && System.nanoTime() < deadline) Thread.onSpinWait()
    parked(second.getState) shouldBe true

    second.interrupt()
    second.join(5000)
    val outcome = waiter.get
    release.countDown()
    gate = None
    first.join(10000)
    second.join(10000)

    outcome.map(_._1.left.toOption.map(_.getClass)) shouldBe Some(Some(classOf[CancelledError]))
    outcome.map(_._2) shouldBe Some(true)
    reader.get.map(_.map(_.asKey)) shouldBe Some(Right("sk-slow-read-key")) // the read itself is untouched
    hits(path) shouldBe 1
    key(p) shouldBe "sk-slow-read-key" // and nothing of the cancellation was cached
    hits(path) shouldBe 1
  }

  it should "report a refused token as an AuthenticationError without the token" in {
    replies.put("/v1/secret/data/forbidden", 403 -> s"""{"errors":["permission denied", "bad token $VaultToken"]}""")

    val error = provider(settings("forbidden")).current().left.toOption.get
    error shouldBe a[AuthenticationError]
    error.message should include("permission denied")
    error.message should include("secret/forbidden#apiKey")
    assertNoSecrets(error)
  }

  it should "report a missing secret as a NotFoundError" in {
    val error = provider(settings("does/not/exist")).current().left.toOption.get
    error shouldBe a[NotFoundError]
    error.message should include("secret/does/not/exist")
    assertNoSecrets(error)
  }

  it should "refuse a secret without the field, with a blank or non-string value, or not JSON, without its content" in {
    val cases = Seq(
      "nofield"   -> kv2("other" -> "sk-other-secret-value"),
      "blank"     -> kv2("apiKey" -> "   "),
      "number"    -> kv2("apiKey" -> 12345678),
      "multiline" -> kv2("apiKey" -> "sk-line-one\nsk-line-two"),
      "notjson"   -> "sk-raw-secret-body",
      "v1shape"   -> kv1("apiKey" -> "sk-v1-shaped-secret")
    )
    cases.foreach { case (name, body) =>
      replies.put(s"/v1/secret/data/$name", 200 -> body)
      val error = provider(settings(name)).current().left.toOption.get
      withClue(name) {
        error shouldBe a[ConfigurationError]
        error.message should include(s"secret/$name")
        assertNoSecrets(error, "sk-other-secret-value", "sk-line-one", "sk-raw-secret-body", "sk-v1-shaped-secret")
      }
    }
  }

  it should "drop a leading byte-order mark from the key (#3109)" in {
    replies.put("/v1/secret/data/bom", 200 -> kv2("apiKey" -> "\uFEFFsk-vault-bom-key"))
    key(provider(settings("bom"))) shouldBe "sk-vault-bom-key"
  }

  it should "refuse a key holding a control character or one above U+00FF, naming the kind, without the key (#3109)" in {
    val cases = Seq(
      "esc"      -> "sk-esc\u001bsecret-value" -> "a control character at position 7",
      "nul"      -> "sk-nul\u0000secret-value" -> "a control character at position 7",
      "nonascii" -> "sk-caf\u017esecret-value" -> "a character above U+00FF at position 7"
    )
    cases.foreach { case ((name, value), reason) =>
      replies.put(s"/v1/secret/data/chars-$name", 200 -> kv2("apiKey" -> value))
      val error = provider(settings(s"chars-$name")).current().left.toOption.get
      withClue(name) {
        error shouldBe a[ConfigurationError]
        error.message should include(s"secret/chars-$name")
        error.message should include("field 'apiKey'")
        error.message should include(reason)
        assertNoSecrets(error, "secret-value")
      }
    }
  }

  it should "report an unreachable Vault as the HTTP client's error, without the token" in {
    val closed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val port   = closed.getAddress.getPort
    closed.stop(0)
    val p = VaultApiKeyProvider(
      VaultSettings(s"http://127.0.0.1:$port", Secret(VaultToken), "x", "apiKey").withRequestTimeout(2.seconds)
    ).fold(e => fail(e.formatted), identity)

    val error = p.current().left.toOption.get
    assertNoSecrets(error)
    p.close()
  }

  it should "refuse invalid settings with a ConfigurationError naming the setting, not the token" in {
    val good = settings("llm4s/openai")
    val cases = Seq(
      VaultSettings("vault:8200", Secret(VaultToken), "p", "f")          -> "address",
      VaultSettings("ftp://vault", Secret(VaultToken), "p", "f")         -> "address",
      VaultSettings(address, Secret("  "), "p", "f")                     -> "token is blank",
      VaultSettings(address, Secret("hvs.a\nb-c-d-e-f-g"), "p", "f")     -> "more than one line",
      VaultSettings(address, Secret("hvs.a\u0000b-c-d-e-f-g"), "p", "f") -> "token holds a control character",
      VaultSettings(address, Secret("hvs.a\u2028b-c-d-e-f-g"), "p", "f") -> "token holds a character above U+00FF",
      VaultSettings(address, Secret(VaultToken), " / ", "f")             -> "path is blank",
      VaultSettings(address, Secret(VaultToken), "p", " ")               -> "field is blank",
      good.withMount("/")                                                -> "mount is blank",
      good.withNamespace(" ")                                            -> "namespace is blank",
      good.withRefreshInterval(Duration.Zero)                            -> "refreshInterval",
      good.withRequestTimeout(-1.second)                                 -> "requestTimeout"
    )
    cases.foreach { case (s, expected) =>
      val error = VaultApiKeyProvider(s).left.toOption.get
      withClue(expected) {
        error shouldBe a[ConfigurationError]
        error.message should include(expected)
        assertNoSecrets(error)
      }
    }
  }

  it should "drop a leading byte-order mark from the token before it is sent (#3115)" in {
    VaultApiKeyProvider(VaultSettings(address, Secret("\uFEFF" + VaultToken), "p", "f"))
      .map(_.close())
      .isRight shouldBe true
    VaultSettings
      .validated(VaultSettings(address, Secret(" \uFEFF" + VaultToken + "\n"), "p", "f"))
      .map(_.token.reveal) shouldBe
      Right(VaultToken)
  }

  private def vaultAt(a: String): VaultSettings = VaultSettings(a, Secret(VaultToken), "p", "f")

  it should "refuse cleartext http to a host that is not loopback unless allowCleartext is set" in {
    val e = VaultApiKeyProvider(vaultAt("http://vault.internal:8200")).left.toOption.get
    e shouldBe a[ConfigurationError]
    e.message should include("withCleartext")
    e.message should include("address")
    assertNoSecrets(e)
    VaultApiKeyProvider(vaultAt("http://vault.internal:8200").withCleartext(true)).isRight shouldBe true
    (vaultAt("http://vault.internal:8200").toString should not).include("cleartext")
    vaultAt("http://vault.internal:8200").withCleartext(true).toString should include("cleartext")
    Seq("https://vault.internal:8200", "https://vault.internal/proxy").foreach { addr =>
      VaultApiKeyProvider(vaultAt(addr)).isRight shouldBe true
    }
    Seq("http://localhost:8200", "http://LOCALHOST", "http://127.0.0.1:8200", "http://127.8.9.10", "http://[::1]:8200")
      .foreach(addr => withClue(addr)(VaultApiKeyProvider(vaultAt(addr)).isRight shouldBe true))
    Seq("http://127.0.0.1.example.com", "http://128.0.0.1", "http://[::2]", "http://localhost.example.com")
      .foreach(addr => withClue(addr)(VaultApiKeyProvider(vaultAt(addr)).isLeft shouldBe true))
  }

  it should "refuse userinfo, a query and a fragment in the address without printing them" in {
    val withUser = vaultAt("https://alice:hunter2pw@vault:8200")
    (withUser.toString should not).include("hunter2pw")
    Seq("https://alice:hunter2pw@vault:8200", "https://alice@vault:8200?x=hunter2pw").foreach { addr =>
      val e = VaultApiKeyProvider(vaultAt(addr)).left.toOption.get
      e shouldBe a[ConfigurationError]
      (e.message should not).include("hunter2pw")
    }
    Seq("https://vault:8200?x=1", "https://vault:8200/#frag", "https://vault:8200#frag").foreach { addr =>
      val e = VaultApiKeyProvider(vaultAt(addr)).left.toOption.get
      e shouldBe a[ConfigurationError]
      e.message should include("address")
    }
    val e = VaultApiKeyProvider(vaultAt("https://vault:8200?token=hunter2pw")).left.toOption.get
    (e.message should not).include("hunter2pw")
  }

  it should "never print the token" in {
    val s = settings("llm4s/openai").withNamespace(None)
    (s.toString should not).include(VaultToken)
    s.toString should include("secret/llm4s/openai#apiKey")
    (provider(s).toString should not).include(VaultToken)
  }

  it should "close an HTTP client it created and leave a supplied one open" in {
    replies.put("/v1/secret/data/closing", 200 -> kv2("apiKey" -> "sk-closing-key"))
    val closedFlag = new java.util.concurrent.atomic.AtomicBoolean(false)
    val supplied = new Llm4sHttpClient {
      private val inner                             = Llm4sHttpClient.create()
      def send(request: org.llm4s.http.HttpRequest) = inner.send(request)
      override def close(): Unit                    = closedFlag.set(true)
    }
    val p = VaultApiKeyProvider(settings("closing"), supplied).fold(e => fail(e.formatted), identity)
    key(p) shouldBe "sk-closing-key"
    p.close()
    closedFlag.get shouldBe false

    val owned = VaultApiKeyProvider(settings("closing")).fold(e => fail(e.formatted), identity)
    key(owned) shouldBe "sk-closing-key"
    owned.close()
  }

  it should "ask a token function on each read, checking each token and naming a thrown exception's class (#3104)" in {
    val path   = "/v1/secret/data/token-fn"
    val clock  = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    val calls  = new AtomicInteger()
    val tokens = Iterator("hvs.first-token-000001", "hvs.second-token-00002")
    replies.put(path, 200 -> kv2("apiKey" -> "sk-token-fn-key"))
    val p = provider(
      VaultSettings(
        address,
        () => { calls.incrementAndGet(); Right(Secret.token(tokens.next())) },
        "token-fn",
        "apiKey"
      )
        .withRefreshInterval(1.minute),
      clock
    )
    key(p) shouldBe "sk-token-fn-key"
    lastHeaders.get("X-Vault-Token") shouldBe Some("hvs.first-token-000001")
    clock.advance(61.seconds)
    key(p) shouldBe "sk-token-fn-key"
    lastHeaders.get("X-Vault-Token") shouldBe Some("hvs.second-token-00002")
    calls.get shouldBe 2

    val blank = provider(VaultSettings(address, () => Right(Secret.token("  ")), "token-fn", "apiKey"))
    blank.current().left.toOption.get.message should include("token is blank")
    // Each token a function supplies goes through the shared key check, as a fixed token does (#3115).
    val control =
      provider(VaultSettings(address, () => Right(Secret.token("hvs.a\u0001b-token-x")), "token-fn", "apiKey"))
    control.current().left.toOption.get.message should include("token holds a control character")
    val bom =
      provider(VaultSettings(address, () => Right(Secret.token("\uFEFFhvs.bom-token-0001")), "token-fn", "apiKey"))
    key(bom) shouldBe "sk-token-fn-key"
    lastHeaders.get("X-Vault-Token") shouldBe Some("hvs.bom-token-0001")
    val thrown = provider(
      VaultSettings(address, () => throw new IllegalStateException(s"leaked $VaultToken"), "token-fn", "apiKey")
    )
    val e = thrown.current().left.toOption.get
    e shouldBe a[ConfigurationError]
    e.message should include("IllegalStateException")
    assertNoSecrets(e)
    VaultSettings(address, () => Right(Secret.token(VaultToken)), "p", "f").toString should include("token=<function>")
  }

  it should "serve the last key for staleOnError after a failed read, and not past it (#3105)" in {
    val path  = "/v1/secret/data/stale"
    val clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    replies.put(path, 200 -> kv2("apiKey" -> "sk-stale-key-000001"))
    val p = provider(settings("stale").withRefreshInterval(1.minute).withStaleOnError(5.minutes), clock)
    key(p) shouldBe "sk-stale-key-000001"
    replies.put(path, 503 -> """{"errors":["Vault is sealed"]}""")
    clock.advance(2.minutes)
    key(p) shouldBe "sk-stale-key-000001"
    clock.advance(4.minutes + 1.second)
    p.current().left.toOption.get shouldBe a[ServiceError]

    val strict = provider(settings("stale").withRefreshInterval(1.minute), clock)
    replies.put(path, 200 -> kv2("apiKey" -> "sk-stale-key-000001"))
    key(strict)
    replies.put(path, 503 -> """{"errors":["Vault is sealed"]}""")
    clock.advance(61.seconds)
    strict.current().isLeft shouldBe true
    VaultApiKeyProvider(settings("stale").withStaleOnError(-1.second), http).left.toOption.get.message should
      include("staleOnError")
  }

  it should "read again after invalidate, without waiting for the interval (#3105)" in {
    val path = "/v1/secret/data/invalidate"
    replies.put(path, 200 -> kv2("apiKey" -> "sk-before-invalidate"))
    val p = provider(settings("invalidate"))
    key(p) shouldBe "sk-before-invalidate"
    replies.put(path, 200 -> kv2("apiKey" -> "sk-after-invalidate1"))
    key(p) shouldBe "sk-before-invalidate"
    p.invalidate()
    key(p) shouldBe "sk-after-invalidate1"
  }

  it should "keep a replaced key registered through any rotations within the grace window, then forget it (#3103)" in {
    val path                = "/v1/secret/data/registry"
    val clock               = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    val p                   = provider(settings("registry").withRefreshInterval(1.minute), clock)
    def scrubbed(k: String) = !org.llm4s.util.Redaction.scrubKnown(s"x $k y").contains(k)
    // A request sent with generation one is still in flight while the key rotates twice: its reply must be scrubbed.
    Seq("sk-generation-one-0001", "sk-generation-two-0002", "sk-generation-three-03").foreach { k =>
      replies.put(path, 200 -> kv2("apiKey" -> k))
      key(p) shouldBe k
      clock.advance(61.seconds)
    }
    scrubbed("sk-generation-one-0001") shouldBe true
    scrubbed("sk-generation-two-0002") shouldBe true
    // Past the grace window, the next rotation forgets the keys replaced before it; the current one stays.
    clock.advance(org.llm4s.llmconnect.auth.ApiKeyProvider.RotatingKeys.Grace)
    replies.put(path, 200 -> kv2("apiKey" -> "sk-generation-four-004"))
    key(p) shouldBe "sk-generation-four-004"
    scrubbed("sk-generation-one-0001") shouldBe false
    scrubbed("sk-generation-four-004") shouldBe true
  }

  it should "include Vault's errors and warnings in a 404, with a hint for a KV version mismatch (#3108)" in {
    replies.put(
      "/v1/secret/v1-on-v2",
      404 -> """{"errors":[],"warnings":["Invalid path for a versioned K/V secrets engine. See the API docs."]}"""
    )
    val e = provider(settings("v1-on-v2").withKvVersion(VaultSettings.KvVersion.V1)).current().left.toOption.get
    e shouldBe a[NotFoundError]
    e.message should include("Invalid path for a versioned K/V secrets engine")
    e.message should include("withKvVersion(VaultSettings.KvVersion.V2)")
    val v1 =
      provider(VaultSettings(s"$address/v1", Secret(VaultToken), "missing", "apiKey")).current().left.toOption.get
    v1.message should include("ends in /v1")
  }

  it should "report a redirect as its own error, naming only the target host (#3108)" in {
    replies.put("/v1/secret/data/standby", 307 -> "")
    replyHeaders.put(
      "/v1/secret/data/standby",
      "Location" -> "https://active.vault.internal:8200/v1/secret/data/standby?x=1"
    )
    val e = provider(settings("standby")).current().left.toOption.get
    e shouldBe a[ServiceError]
    e.message should include("redirected (HTTP 307 to active.vault.internal)")
    (e.message should not).include("?x=1")
    assertNoSecrets(e)
  }

  it should "trim a function's token, go back to a fixed token with withToken(secret), and show staleOnError" in {
    val path = "/v1/secret/data/token-trim"
    replies.put(path, 200 -> kv2("apiKey" -> "sk-token-trim-key"))
    key(provider(VaultSettings(address, () => Right(Secret.token(s" $VaultToken\n")), "token-trim", "apiKey"))) shouldBe
      "sk-token-trim-key"
    lastHeaders.get("X-Vault-Token") shouldBe Some(VaultToken)

    val fixed = VaultSettings(address, () => Right(Secret.token("hvs.unused-function-token")), "token-trim", "apiKey")
      .withToken(Secret(VaultToken))
    fixed.tokenSource shouldBe None
    key(provider(fixed)) shouldBe "sk-token-trim-key"
    lastHeaders.get("X-Vault-Token") shouldBe Some(VaultToken)

    settings("token-trim").withStaleOnError(2.minutes).toString should include("staleOnError=2 minutes")
    (settings("token-trim").toString should not).include("staleOnError")
  }
}
