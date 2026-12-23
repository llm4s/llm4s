package org.llm4s.agent.service

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ CheckpointStatus, TenantId, ThreadId }
import org.llm4s.error.{ CancelledError, NetworkError, ProcessingError, TimeoutError }
import org.llm4s.http.{
  HttpNetworkSettings,
  HttpProxy,
  HttpRequest,
  HttpResponse,
  Llm4sHttpClient,
  StreamingHttpResponse
}
import org.llm4s.llmconnect.auth.MutableClock
import org.llm4s.metrics.{ Metric, MetricsCollector }
import org.llm4s.security.Secret
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.trace.TraceContext
import org.llm4s.types.Result
import org.scalatest.{ BeforeAndAfterEach, EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.{ Instant, ZoneOffset, ZonedDateTime }
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.{ ConcurrentLinkedQueue, CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The webhook dispatcher (#2447, run-completion webhooks design, Decisions 2 and 5, slice H3), over the in-memory outbox
 * and a scripted `Llm4sHttpClient`, its time moved by hand:
 *
 *  - any 2xx is delivered; a transport failure, a timeout, 408, 429 and 5xx are retried, and so is an endpoint the
 *    resolver does not know; any other status, 3xx included, is dead;
 *  - the backoff is 10 seconds doubling to an hour with up to 20% jitter, `Retry-After` honoured up to the cap;
 *  - a delivery that cannot be delivered within `retryFor` of its entry's close is settled dead with its last failure;
 *  - every attempt is signed afresh (Standard Webhooks), dated by the store's time at its take;
 *  - a private address is refused unless the endpoint allows it; a redirect is never followed;
 *  - no secret, and no URL path, reaches a log line, a stored failure or a metric label.
 */
class WebhookDispatcherSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with LoneElement
    with BeforeAndAfterEach {

  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
  private val secret     = Secret(SecretText)
  private val Start      = Instant.parse("2026-12-01T10:00:00Z")
  private val orders     = WebhookName.of("orders").value
  private val PublicUrl  = "https://1.1.1.1/hooks/T0SECRETPATH/orders"

  // ---- the scripted client ----

  final private class ScriptedHttp(script: HttpRequest => Result[StreamingHttpResponse]) extends Llm4sHttpClient:
    val requests                                                  = new ConcurrentLinkedQueue[HttpRequest]()
    @volatile var closed                                          = false
    def send(request: HttpRequest): Result[StreamingHttpResponse] = { requests.add(request); script(request) }
    override def close(): Unit                                    = closed = true
    def sent: Vector[HttpRequest]                                 = requests.asScala.toVector

  private def status(code: Int, headers: Map[String, Seq[String]] = Map.empty): Result[StreamingHttpResponse] =
    Right(HttpResponse(code, "ignored", headers).toStreaming)

  private def always(code: Int) = new ScriptedHttp(_ => status(code))

  // ---- the store ----

  final private class Fixture(
    http: Llm4sHttpClient,
    endpoints: WebhookEndpoints,
    settings: WebhookSettings = WebhookSettings.default,
    metrics: MetricsCollector = MetricsCollector.noop
  ):
    val clock      = new MutableClock(Start)
    val outbox     = new InMemoryWebhookOutbox(clock, new ReentrantLock())
    val dispatcher = new WebhookDispatcher(outbox, endpoints, http, settings, metrics)
    dispatcher.jitter = () => 0.0
    private var nextEntry = 0L

    /** Closes a fresh entry naming `webhook` now, writing its delivery as the queue's close would. */
    def close(
      webhook: WebhookName = orders,
      tenant: Option[TenantId] = Some(TenantId("acme")),
      trace: Option[TraceContext] = None
    ): EntryId =
      nextEntry += 1
      val id = EntryId.of(nextEntry).value
      outbox.closed(
        QueueEntry
          .stored(
            id,
            ThreadId(s"thread-$nextEntry"),
            AgentId.of("assistant").value,
            tenant,
            QueuedInput.query("never sent"),
            BusyThreadPolicy.Enqueue,
            None,
            3,
            trace,
            clock.instant(),
            Vector.empty,
            admitted = true,
            leaseHolder = None,
            leaseExpiresAt = None,
            outcome = Some(EntryOutcome.Done(Some("c-1"), Some(CheckpointStatus.Completed))),
            closedAt = Some(clock.instant()),
            closedAtSeq = Some(7L),
            position = None,
            stopRequest = None
          )
          .withWebhook(Some(webhook))
      )
      id

    def delivery(entry: EntryId, tenant: Option[TenantId] = Some(TenantId("acme"))): WebhookDelivery =
      outbox.delivery(tenant, entry).value.value

  private def endpointsOf(url: String = PublicUrl, allowPrivate: Boolean = false): WebhookEndpoints =
    WebhookEndpoints.of(Map(orders -> WebhookEndpoint.of(url, secret, allowPrivate).value))

  // ---- the log ----

  private def logger: LogbackLogger = LoggerFactory.getLogger(classOf[WebhookDispatcher]).asInstanceOf[LogbackLogger]
  private var appender: ListAppender[ILoggingEvent] = scala.compiletime.uninitialized
  private var previous: Level                       = scala.compiletime.uninitialized

  override def beforeEach(): Unit =
    appender = new ListAppender[ILoggingEvent]()
    appender.start()
    previous = logger.getLevel
    logger.setLevel(Level.DEBUG)
    logger.addAppender(appender)

  override def afterEach(): Unit =
    logger.detachAppender(appender)
    logger.setLevel(previous)
    appender.stop()

  private def logged: Vector[String] = appender.synchronized(appender.list.asScala.toVector).map(_.getFormattedMessage)

  // ---- status classes ----

  "A webhook dispatcher" should "deliver on any 2xx" in {
    for code <- Vector(200, 201, 202, 204, 299) do
      val f     = Fixture(always(code), endpointsOf())
      val entry = f.close()
      f.dispatcher.dispatchOnce().value shouldBe 1
      val d = f.delivery(entry)
      d.state shouldBe DeliveryState.Delivered
      d.attempts shouldBe 1
      d.settledAt shouldBe Some(Start)
  }

  it should "retry a 408, a 429 and every 5xx, keeping the status as the failure" in {
    for code <- Vector(408, 429, 500, 502, 503, 504, 599) do
      val f     = Fixture(always(code), endpointsOf())
      val entry = f.close()
      f.dispatcher.dispatchOnce().value shouldBe 1
      val d = f.delivery(entry)
      d.state shouldBe DeliveryState.Pending
      d.nextAttemptAt shouldBe Some(Start.plusSeconds(10))
      d.lastFailure.value should include(code.toString)
  }

  it should "give up at once on any other status, a redirect included" in {
    for code <- Vector(100, 300, 301, 302, 303, 307, 308, 400, 401, 403, 404, 405, 409, 410, 413, 422, 451) do
      val f     = Fixture(always(code), endpointsOf())
      val entry = f.close()
      f.dispatcher.dispatchOnce().value shouldBe 1
      val d = f.delivery(entry)
      d.state shouldBe a[DeliveryState.Dead]
      d.lastFailure.value should include(code.toString)
  }

  it should "retry a transport failure and a timeout" in {
    val failures: Vector[Result[StreamingHttpResponse]] = Vector(
      Left(NetworkError("POST https://1.1.1.1/hooks/T0SECRETPATH/orders: connection failed: refused", None, "x")),
      Left(TimeoutError("POST https://1.1.1.1/hooks/T0SECRETPATH/orders: request timed out", 10.seconds, "http.POST"))
    )
    for failure <- failures do
      val f     = Fixture(new ScriptedHttp(_ => failure), endpointsOf())
      val entry = f.close()
      f.dispatcher.dispatchOnce().value shouldBe 1
      val d = f.delivery(entry)
      d.state shouldBe DeliveryState.Pending
      d.nextAttemptAt shouldBe Some(Start.plusSeconds(10))
      d.lastFailure.value should not be empty
      (d.lastFailure.value should not).include("T0SECRETPATH")
  }

  it should "retry a delivery whose endpoint the resolver does not know, or cannot answer for, and send nothing" in {
    val http    = always(200)
    val unknown = Fixture(http, WebhookEndpoints.of(Map.empty))
    val entry   = unknown.close()
    unknown.dispatcher.dispatchOnce().value shouldBe 1
    unknown.delivery(entry).state shouldBe DeliveryState.Pending
    unknown.delivery(entry).lastFailure.value should include("orders")

    val failing = new WebhookEndpoints:
      def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]] =
        Left(ProcessingError("endpoints", "the tenant table is unreachable"))
    val down   = Fixture(http, failing)
    val entry2 = down.close()
    down.dispatcher.dispatchOnce().value shouldBe 1
    down.delivery(entry2).state shouldBe DeliveryState.Pending
    http.sent shouldBe empty
  }

  it should "ask the resolver with the delivery's tenant" in {
    val asked        = new CopyOnWriteArrayList[Option[TenantId]]()
    val acmeEndpoint = WebhookEndpoint.of(PublicUrl, secret).value
    val perTenant = new WebhookEndpoints:
      def endpoint(tenantId: Option[TenantId], name: WebhookName): Result[Option[WebhookEndpoint]] =
        asked.add(tenantId)
        Right(Option.when(tenantId.contains(TenantId("acme")))(acmeEndpoint))
    val f      = Fixture(always(200), perTenant)
    val acme   = f.close(tenant = Some(TenantId("acme")))
    val globex = f.close(tenant = Some(TenantId("globex")))
    f.dispatcher.dispatchOnce().value shouldBe 2
    asked.asScala.toSet shouldBe Set(Some(TenantId("acme")), Some(TenantId("globex")))
    f.delivery(acme).state shouldBe DeliveryState.Delivered
    f.delivery(globex, Some(TenantId("globex"))).state shouldBe DeliveryState.Pending
  }

  // ---- backoff, Retry-After, give-up ----

  it should "back off 10 seconds, doubling, capped at an hour, by the store's clock" in {
    val f     = Fixture(always(503), endpointsOf())
    val entry = f.close()
    val waits = (1 to 11).map { _ =>
      val takenAt = f.clock.instant()
      f.dispatcher.dispatchOnce().value shouldBe 1
      val next = f.delivery(entry).nextAttemptAt.value
      f.clock.advance(java.time.Duration.between(f.clock.instant(), next).toMillis.millis)
      java.time.Duration.between(takenAt, next).getSeconds
    }
    waits shouldBe Vector(10, 20, 40, 80, 160, 320, 640, 1280, 2560, 3600, 3600)
    f.delivery(entry).attempts shouldBe 11
  }

  it should "take up to 20% off a backoff as jitter" in {
    val f = Fixture(always(503), endpointsOf())
    f.dispatcher.jitter = () => 1.0
    val entry = f.close()
    f.dispatcher.dispatchOnce().value shouldBe 1
    f.delivery(entry).nextAttemptAt shouldBe Some(Start.plusSeconds(8))
  }

  it should "honour a Retry-After longer than the backoff, up to the cap, in seconds or as a date" in {
    def waitFor(retryAfter: String): Long =
      val f     = Fixture(new ScriptedHttp(_ => status(429, Map("retry-after" -> Seq(retryAfter)))), endpointsOf())
      val entry = f.close()
      f.dispatcher.dispatchOnce().value shouldBe 1
      java.time.Duration.between(Start, f.delivery(entry).nextAttemptAt.value).getSeconds

    waitFor("120") shouldBe 120
    waitFor("999999") shouldBe 3600
    waitFor("1") shouldBe 10
    waitFor("garbage") shouldBe 10
    val date =
      DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(Start.plusSeconds(300), ZoneOffset.UTC))
    waitFor(date) shouldBe 300
  }

  it should "settle a delivery dead with its last failure once a retry would fall past retryFor from its close" in {
    val f     = Fixture(always(503), endpointsOf(), WebhookSettings.default.withRetryFor(1.minute))
    val entry = f.close()
    // attempts at 0 s (retry at 10), 10 s (retry at 30), 30 s (retry at 70: past the window, so dead)
    f.dispatcher.dispatchOnce().value shouldBe 1
    f.clock.advance(10.seconds)
    f.dispatcher.dispatchOnce().value shouldBe 1
    f.delivery(entry).state shouldBe DeliveryState.Pending
    f.clock.advance(20.seconds)
    f.dispatcher.dispatchOnce().value shouldBe 1
    val d = f.delivery(entry)
    d.state shouldBe a[DeliveryState.Dead]
    d.lastFailure.value should include("503")
    d.attempts shouldBe 3
  }

  it should "still make one attempt at a redelivered delivery older than retryFor" in {
    var code = 503
    val f = Fixture(new ScriptedHttp(_ => status(code)), endpointsOf(), WebhookSettings.default.withRetryFor(1.minute))
    val entry = f.close()
    f.clock.advance(2.minutes)
    f.dispatcher.dispatchOnce().value shouldBe 1
    val dead = f.delivery(entry)
    dead.state shouldBe a[DeliveryState.Dead]
    code = 200
    f.outbox.redeliver(Some(TenantId("acme")), dead.id).value
    f.dispatcher.dispatchOnce().value shouldBe 1
    f.delivery(entry).state shouldBe DeliveryState.Delivered
  }

  // ---- the request ----

  it should "POST the stored payload, signed for its id and the store's time at the take, with the entry's trace" in {
    val http  = always(200)
    val f     = Fixture(http, endpointsOf())
    val trace = TraceContext("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")
    f.clock.advance(1500.millis)
    val entry = f.close(trace = Some(trace))
    f.dispatcher.dispatchOnce().value shouldBe 1

    val request  = http.sent.loneElement
    val d        = f.delivery(entry)
    val body     = request.body.asInstanceOf[org.llm4s.http.HttpBody.Text].value
    val headerOf = (n: String) => request.headers.collectFirst { case (k, v) if k.equalsIgnoreCase(n) => v }
    request.method.name shouldBe "POST"
    request.url shouldBe PublicUrl
    ujson.read(body) shouldBe d.payload
    headerOf("webhook-id").value shouldBe d.id.value.toString
    headerOf("webhook-id").value shouldBe d.payload("id").str
    headerOf("webhook-timestamp").value shouldBe Start.plusMillis(1500).getEpochSecond.toString
    headerOf("content-type").value shouldBe "application/json"
    headerOf("traceparent").value shouldBe trace.traceParent
    request.responseTimeout shouldBe 10.seconds

    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(Base64.getDecoder.decode(SecretText.stripPrefix("whsec_")), "HmacSHA256"))
    val content  = s"${headerOf("webhook-id").value}.${headerOf("webhook-timestamp").value}.$body"
    val expected = Base64.getEncoder.encodeToString(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)))
    headerOf("webhook-signature").value shouldBe s"v1,$expected"
  }

  it should "send no traceparent for an entry without a trace, and sign every attempt afresh" in {
    val http  = always(503)
    val f     = Fixture(http, endpointsOf())
    val entry = f.close()
    f.dispatcher.dispatchOnce().value shouldBe 1
    f.clock.advance(10.seconds)
    f.dispatcher.dispatchOnce().value shouldBe 1
    val Vector(first, second) = http.sent
    first.headers.keys.map(_.toLowerCase) should not contain "traceparent"
    first.headers("webhook-id") shouldBe second.headers("webhook-id")
    first.headers("webhook-timestamp") should not be second.headers("webhook-timestamp")
    first.headers("webhook-signature") should not be second.headers("webhook-signature")
    first.body shouldBe second.body
    f.delivery(entry).attempts shouldBe 2
  }

  it should "sign once per secret of an endpoint being rotated" in {
    val other = "whsec_" + Base64.getEncoder.encodeToString(Array.tabulate[Byte](32)(_.toByte))
    val http  = always(200)
    val two   = WebhookEndpoint.of(PublicUrl, Vector(secret, Secret(other)), false).value
    val f     = Fixture(http, WebhookEndpoints.of(Map(orders -> two)))
    f.close()
    f.dispatcher.dispatchOnce().value shouldBe 1
    val signatures = http.sent.loneElement.headers("webhook-signature").split(' ').toVector
    signatures.size shouldBe 2
    all(signatures) should startWith("v1,")
  }

  // ---- addresses and redirects ----

  it should "refuse a private address unless the endpoint allows it, sending nothing" in {
    val http  = always(200)
    val f     = Fixture(http, endpointsOf("https://127.0.0.1/hooks/orders"))
    val entry = f.close()
    f.dispatcher.dispatchOnce().value shouldBe 1
    f.delivery(entry).state shouldBe a[DeliveryState.Dead]
    f.delivery(entry).lastFailure.value should include("allowPrivateAddresses")
    http.sent shouldBe empty

    val allowed = Fixture(http, endpointsOf("http://127.0.0.1:9/hooks/orders", allowPrivate = true))
    val entry2  = allowed.close()
    allowed.dispatcher.dispatchOnce().value shouldBe 1
    allowed.delivery(entry2).state shouldBe DeliveryState.Delivered
    http.sent.loneElement.url shouldBe "http://127.0.0.1:9/hooks/orders"
  }

  it should "never follow a redirect, over the JDK client, settling it dead" in {
    val server     = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val redirected = new AtomicInteger()
    server.createContext(
      "/hook",
      exchange =>
        exchange.getRequestBody.readAllBytes(): Unit
        exchange.getResponseHeaders.add("Location", "/elsewhere")
        exchange.sendResponseHeaders(302, -1)
        exchange.close()
    )
    server.createContext(
      "/elsewhere",
      exchange =>
        redirected.incrementAndGet(): Unit
        exchange.sendResponseHeaders(200, -1)
        exchange.close()
    )
    server.start()
    val http = Llm4sHttpClient.create()
    try
      val url   = s"http://127.0.0.1:${server.getAddress.getPort}/hook"
      val f     = Fixture(http, endpointsOf(url, allowPrivate = true))
      val entry = f.close()
      f.dispatcher.dispatchOnce().value shouldBe 1
      f.delivery(entry).state shouldBe a[DeliveryState.Dead]
      f.delivery(entry).lastFailure.value should include("302")
      redirected.get shouldBe 0
    finally
      http.close()
      server.stop(0)
  }

  it should "build a JDK client of its own when none is supplied, which does not follow a redirect either" in {
    val server     = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val redirected = new AtomicInteger()
    server.createContext(
      "/hook",
      exchange =>
        exchange.getRequestBody.readAllBytes(): Unit
        exchange.getResponseHeaders.add("Location", "/elsewhere")
        exchange.sendResponseHeaders(302, -1)
        exchange.close()
    )
    server.createContext(
      "/elsewhere",
      exchange =>
        redirected.incrementAndGet(): Unit
        exchange.sendResponseHeaders(200, -1)
        exchange.close()
    )
    server.start()
    val f          = Fixture(always(200), endpointsOf())
    val url        = s"http://127.0.0.1:${server.getAddress.getPort}/hook"
    val dispatcher = new WebhookDispatcher(f.outbox, endpointsOf(url, allowPrivate = true))
    val entry      = f.close()
    dispatcher.dispatchOnce().value shouldBe 1
    dispatcher.shutdown()
    server.stop(0)
    f.delivery(entry).state shouldBe a[DeliveryState.Dead]
    f.delivery(entry).lastFailure.value should include("302")
    redirected.get shouldBe 0
  }

  it should "give up waiting for a host lookup after the attempt timeout, retrying the delivery without sending it" in {
    val http  = always(200)
    val f     = Fixture(http, endpointsOf(), WebhookSettings.default.withAttemptTimeout(200.millis))
    val entry = f.close()
    val gate  = new java.util.concurrent.CountDownLatch(1)
    f.dispatcher.lookup = _ =>
      gate.await(10, java.util.concurrent.TimeUnit.SECONDS)
      Right(Seq.empty)
    val started = System.nanoTime()
    f.dispatcher.dispatchOnce().value shouldBe 1
    gate.countDown()
    (System.nanoTime() - started).nanos should be < 5.seconds
    f.delivery(entry).state shouldBe DeliveryState.Pending
    f.delivery(entry).lastFailure.value should include("lookup")
    http.sent shouldBe empty
  }

  it should "send through the application's proxy when it makes its own client" in {
    val proxy   = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val proxied = new CopyOnWriteArrayList[String]()
    proxy.createContext(
      "/",
      exchange =>
        proxied.add(exchange.getRequestURI.toString): Unit
        exchange.getRequestBody.readAllBytes(): Unit
        exchange.sendResponseHeaders(204, -1)
        exchange.close()
    )
    proxy.start()
    val network = HttpNetworkSettings().withProxy(HttpProxy("127.0.0.1", proxy.getAddress.getPort))
    val f       = Fixture(always(500), endpointsOf())
    // 192.0.2.1 is TEST-NET-1: nothing answers there, so only the proxy can deliver it
    val url = "http://192.0.2.1:9/hooks/orders"
    val dispatcher =
      new WebhookDispatcher(
        f.outbox,
        endpointsOf(url, allowPrivate = true),
        settings = WebhookSettings.default.withNetwork(network)
      )
    val entry = f.close()
    dispatcher.dispatchOnce().value shouldBe 1
    dispatcher.shutdown()
    proxy.stop(0)
    f.delivery(entry).state shouldBe DeliveryState.Delivered
    proxied.asScala.toVector shouldBe Vector(url)
  }

  it should "leave a client it was given open on shutdown, started or not, and close the one it made" in {
    val neverStarted = always(200)
    Fixture(neverStarted, endpointsOf()).dispatcher.shutdown()
    neverStarted.closed shouldBe false

    val started = always(200)
    val f       = Fixture(started, endpointsOf(), WebhookSettings.default.withPollInterval(10.millis))
    f.dispatcher.start()
    f.dispatcher.shutdown()
    started.closed shouldBe false

    val own = new WebhookDispatcher(f.outbox, endpointsOf())
    own.ownsClient shouldBe true
    own.shutdown()
    own.clientClosed shouldBe true
  }

  it should "close the client it made on a shutdown from an interrupted thread, and keep the interrupt" in {
    val f       = Fixture(always(200), endpointsOf())
    val taking  = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val stuck = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, depth, reclaim, settle }
      def take(holder: String, ttl: FiniteDuration, limit: Int): Result[Vector[LeasedDelivery]] =
        taking.countDown()
        release.await()
        Right(Vector.empty)
    val settings = WebhookSettings.default.withPollInterval(10.millis).withAttemptTimeout(100.millis)
    val own      = new WebhookDispatcher(stuck, endpointsOf(), settings)
    own.start()
    taking.await(10, TimeUnit.SECONDS) shouldBe true // the take loop is alive, inside a take, as the stop joins it

    Thread.currentThread().interrupt()
    val outcome     = CancelledError.catchInterrupt(own.shutdown())
    val interrupted = Thread.interrupted()
    release.countDown()

    outcome shouldBe Right(())
    interrupted shouldBe true
    own.clientClosed shouldBe true
  }

  // ---- secrets and URLs stay out ----

  it should "put no secret and no URL path in a log line or a stored failure, whatever happened" in {
    val responses = Iterator[Result[StreamingHttpResponse]](
      Left(NetworkError(s"POST $PublicUrl: connection failed: reset", None, PublicUrl)),
      status(503),
      status(404)
    )
    val f       = Fixture(new ScriptedHttp(_ => responses.next()), endpointsOf())
    val entries = Vector(f.close(), f.close(), f.close())
    f.dispatcher.dispatchOnce().value shouldBe 3
    val unknown = f.close(webhook = WebhookName.of("billing").value)
    f.dispatcher.dispatchOnce().value shouldBe 1

    val text = logged ++ (entries :+ unknown).flatMap(e => f.delivery(e).lastFailure) ++
      (entries :+ unknown).map(e => f.delivery(e).state.toString)
    text should not be empty
    all(logged) should include("orders").or(include("billing"))
    text.foreach { line =>
      (line should not).include(SecretText.stripPrefix("whsec_"))
      (line should not).include("T0SECRETPATH")
    }
  }

  // ---- leases ----

  it should "leave a delivery whose lease was taken over to the dispatcher that holds it" in {
    val f      = Fixture(always(200), endpointsOf())
    val entry  = f.close()
    val leased = f.outbox.take("someone-else", 30.seconds, 1).value.loneElement
    f.clock.advance(31.seconds)
    // the dispatcher takes the expired lease over; the old holder's settle is then refused
    f.dispatcher.dispatchOnce().value shouldBe 1
    f.outbox.settle(leased.lease, DeliveryResult.Dead("late")).left.value shouldBe a[QueueError.DeliveryLeaseLost]
    f.delivery(entry).state shouldBe DeliveryState.Delivered
  }

  it should "lease each attempt for the attempt timeout plus 20 seconds" in {
    val seen       = new ConcurrentLinkedQueue[Instant]()
    val f: Fixture = Fixture(always(200), endpointsOf())
    val wrapped = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, depth, reclaim, settle }
      def take(holder: String, ttl: FiniteDuration, limit: Int): Result[Vector[LeasedDelivery]] =
        f.outbox.take(holder, ttl, limit).map { taken =>
          taken.foreach(l => seen.add(l.lease.expiresAt)); taken
        }
    val dispatcher =
      new WebhookDispatcher(wrapped, endpointsOf(), always(200), WebhookSettings.default, MetricsCollector.noop)
    f.close()
    dispatcher.dispatchOnce().value shouldBe 1
    seen.asScala.toVector shouldBe Vector(Start.plusSeconds(30))
  }

  // ---- metrics ----

  final private class Recording extends MetricsCollector:
    val counts  = new CopyOnWriteArrayList[(String, Seq[String])]()
    val timings = new CopyOnWriteArrayList[(String, Seq[String], FiniteDuration)]()
    val gauges  = new CopyOnWriteArrayList[(String, Seq[String], Double)]()
    def observeRequest(p: String, model: String, outcome: org.llm4s.metrics.Outcome, d: FiniteDuration): Unit = ()
    def addTokens(p: String, model: String, inputTokens: Long, outputTokens: Long): Unit                      = ()
    def recordCost(p: String, model: String, costUsd: Double): Unit                                           = ()
    override def increment(metric: Metric.Counter, labelValues: Seq[String], amount: Double): Unit =
      counts.add(metric.name -> labelValues): Unit
    override def observe(metric: Metric.Timer, labelValues: Seq[String], duration: FiniteDuration): Unit =
      timings.add((metric.name, labelValues, duration)): Unit
    override def set(metric: Metric.Gauge, labelValues: Seq[String], value: Double): Unit =
      gauges.add((metric.name, labelValues, value)): Unit

  it should "count attempts by result and status class, time them, and record the lag of a delivery" in {
    val m         = new Recording
    val responses = Iterator(status(503), status(200), status(404))
    val f         = Fixture(new ScriptedHttp(_ => responses.next()), endpointsOf(), metrics = m)
    f.close(); f.close(); f.close()
    f.clock.advance(3.seconds)
    f.dispatcher.dispatchOnce().value shouldBe 3
    m.counts.asScala.toVector shouldBe Vector(
      "llm4s.agent.webhook.attempts" -> Seq("assistant", "retry", "5xx"),
      "llm4s.agent.webhook.attempts" -> Seq("assistant", "delivered", "2xx"),
      "llm4s.agent.webhook.attempts" -> Seq("assistant", "dead", "4xx")
    )
    m.timings.asScala.map(_._1).count(_ == "llm4s.agent.webhook.attempt.duration") shouldBe 3
    m.timings.asScala.collect { case ("llm4s.agent.webhook.lag", labels, lag) => labels -> lag }.toVector shouldBe
      Vector(Seq("assistant") -> 3.seconds)
    val labels = (m.counts.asScala.flatMap(_._2) ++ m.timings.asScala.flatMap(_._2)).toSet
    labels should contain noneOf ("orders", "acme", PublicUrl)
  }

  it should "count an attempt whose settle the store failed" in {
    val m = new Recording
    val f = Fixture(always(200), endpointsOf())
    val failing = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, depth, reclaim, take }
      def settle(lease: DeliveryLease, result: DeliveryResult): Result[WebhookDelivery] =
        Left(ProcessingError("outbox", "the store is read-only"))
    val dispatcher = new WebhookDispatcher(failing, endpointsOf(), always(200), WebhookSettings.default, m)
    f.close()
    dispatcher.dispatchOnce().value shouldBe 1
    m.counts.asScala.toVector shouldBe Vector("llm4s.agent.webhook.attempts" -> Seq("assistant", "delivered", "2xx"))
  }

  it should "count an attempt that got no response with the status class none" in {
    val m = new Recording
    val f = Fixture(
      new ScriptedHttp(_ => Left(TimeoutError("timed out", 10.seconds, "http.POST"))),
      endpointsOf(),
      metrics = m
    )
    f.close()
    f.dispatcher.dispatchOnce().value shouldBe 1
    m.counts.asScala.toVector shouldBe Vector("llm4s.agent.webhook.attempts" -> Seq("assistant", "retry", "none"))
  }

  it should "sample the outbox's depth into the pending and oldest gauges" in {
    val m = new Recording
    val f = Fixture(always(200), endpointsOf(), metrics = m)
    f.close(); f.close()
    f.clock.advance(5.seconds)
    f.dispatcher.sampleDepth()
    m.gauges.asScala.toSet shouldBe Set(
      ("llm4s.agent.webhook.pending", Seq("waiting"), 2.0),
      ("llm4s.agent.webhook.pending", Seq("leased"), 0.0),
      ("llm4s.agent.webhook.oldest.seconds", Seq.empty, 5.0)
    )
  }

  // ---- retention ----

  it should "reclaim settled deliveries older than deliveryLifetime, and never a pending one" in {
    val responses = Iterator(status(200), status(503))
    val f = Fixture(
      new ScriptedHttp(_ => responses.next()),
      endpointsOf(),
      WebhookSettings.default.withDeliveryLifetime(1.hour)
    )
    val delivered = f.close()
    val pending   = f.close()
    f.dispatcher.dispatchOnce().value shouldBe 2
    f.clock.advance(59.minutes)
    f.dispatcher.reclaimOnce().value shouldBe 0
    f.clock.advance(1.minute)
    f.dispatcher.reclaimOnce().value shouldBe 1
    f.outbox.delivery(Some(TenantId("acme")), delivered).value shouldBe None
    f.delivery(pending).state shouldBe DeliveryState.Pending
  }

  // ---- life ----

  it should "deliver on its own once started, and stop on shutdown" in {
    val http    = always(200)
    val f       = Fixture(http, endpointsOf(), WebhookSettings.default.withPollInterval(20.millis))
    val entries = Vector.fill(6)(f.close())
    f.dispatcher.start()
    f.dispatcher.start() // a second start changes nothing
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while entries.exists(e => f.delivery(e).state != DeliveryState.Delivered) && System.nanoTime() < deadline do
      Thread.sleep(10)
    f.dispatcher.shutdown()
    entries.map(f.delivery(_).state).distinct shouldBe Vector(DeliveryState.Delivered)
    http.sent.size shouldBe 6
    val later = f.close()
    Thread.sleep(100)
    f.delivery(later).state shouldBe DeliveryState.Pending
    f.dispatcher.shutdown() // a second shutdown changes nothing
  }

  it should "go on delivering after the outbox throws, giving back the permits of the turn that failed" in {
    val http   = always(200)
    val f      = Fixture(http, endpointsOf())
    val thrown = new AtomicInteger()
    val flaky = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, depth, reclaim, settle }
      def take(holder: String, ttl: FiniteDuration, limit: Int): Result[Vector[LeasedDelivery]] =
        if thrown.getAndIncrement() < 3 then throw new IllegalStateException("the store fell over")
        else f.outbox.take(holder, ttl, limit)
    val settings   = WebhookSettings.default.withPollInterval(10.millis).withConcurrency(2)
    val dispatcher = new WebhookDispatcher(flaky, endpointsOf(), http, settings, MetricsCollector.noop)
    val entries    = Vector.fill(4)(f.close())
    dispatcher.start()
    val deadline = System.nanoTime() + 10.seconds.toNanos
    while entries.exists(e => f.delivery(e).state != DeliveryState.Delivered) && System.nanoTime() < deadline do
      Thread.sleep(10)
    dispatcher.shutdown()
    thrown.get should be > 3
    entries.map(f.delivery(_).state).distinct shouldBe Vector(DeliveryState.Delivered)
  }

  it should "go on reclaiming after the outbox throws from a reclaim" in {
    val f     = Fixture(always(200), endpointsOf())
    val calls = new AtomicInteger()
    val flaky = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, depth, settle, take }
      def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] =
        if calls.getAndIncrement() == 0 then throw new IllegalStateException("the store fell over")
        else f.outbox.reclaim(lifetime, limit)
    val dispatcher =
      new WebhookDispatcher(
        flaky,
        endpointsOf(),
        always(200),
        WebhookSettings.default.withPollInterval(10.millis),
        MetricsCollector.noop
      )
    dispatcher.start()
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while calls.get < 2 && System.nanoTime() < deadline do Thread.sleep(10)
    dispatcher.shutdown()
    calls.get shouldBe 2
  }

  it should "go on sampling the outbox's depth after the outbox throws from a depth read" in {
    val m     = new Recording
    val f     = Fixture(always(200), endpointsOf())
    val calls = new AtomicInteger()
    val flaky = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, reclaim, settle, take }
      def depth: Result[QueueDepth] =
        if calls.getAndIncrement() == 0 then throw new IllegalStateException("the store fell over")
        else f.outbox.depth
    val dispatcher =
      new WebhookDispatcher(flaky, endpointsOf(), always(200), WebhookSettings.default.withPollInterval(10.millis), m)
    f.close()
    dispatcher.start()
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while m.gauges.isEmpty && System.nanoTime() < deadline do Thread.sleep(10)
    dispatcher.shutdown()
    calls.get should be >= 2
    m.gauges.asScala.map(_._1).toSet shouldBe Set("llm4s.agent.webhook.pending", "llm4s.agent.webhook.oldest.seconds")
  }

  it should "go on sampling the outbox's depth while every reclaim throws" in {
    val m = new Recording
    val f = Fixture(always(200), endpointsOf())
    val broken = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, depth, settle, take }
      def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] =
        throw new IllegalStateException("the store fell over")
    val dispatcher =
      new WebhookDispatcher(broken, endpointsOf(), always(200), WebhookSettings.default.withPollInterval(10.millis), m)
    dispatcher.start()
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while m.gauges.isEmpty && System.nanoTime() < deadline do Thread.sleep(10)
    dispatcher.shutdown()
    m.gauges.asScala.map(_._1).toSet shouldBe Set("llm4s.agent.webhook.pending", "llm4s.agent.webhook.oldest.seconds")
  }

  it should "back off from a poll interval after reclaims that throw, doubling up to the reclaim interval" in {
    val waits = (1 to 12).map(WebhookDispatcher.reclaimBackoff(1.second, 10.minutes, _))
    waits.take(10) shouldBe (0 until 10).map(n => (1L << n).seconds)
    waits.drop(10) shouldBe Vector.fill(2)(10.minutes)
    WebhookDispatcher.reclaimBackoff(1.second, 10.minutes, Int.MaxValue) shouldBe 10.minutes
  }

  /** The times of the calls to a dispatcher's outbox's reclaim, which throws unless `succeeds` says otherwise. */
  final private class ReclaimCalls(succeeds: Int => Boolean = _ => false):
    val times = new CopyOnWriteArrayList[Long]()
    def outbox(f: Fixture): WebhookOutbox = new WebhookOutbox:
      export f.outbox.{ delivery, redeliver, depth, settle, take }
      def reclaim(lifetime: FiniteDuration, limit: Int): Result[Int] =
        times.add(System.nanoTime())
        if succeeds(times.size) then Right(0) else throw new IllegalStateException("the store fell over")
    def awaitCalls(n: Int): Unit =
      val deadline = System.nanoTime() + 15.seconds.toNanos
      while times.size < n && System.nanoTime() < deadline do Thread.sleep(5)
    def gaps: Vector[FiniteDuration] = times.asScala.toVector.sliding(2).map(p => (p(1) - p(0)).nanos).toVector

  private def reclaimFailures: Vector[String] = logged.filter(_.contains("a reclaim failed"))

  it should "try a reclaim that keeps throwing less and less often, logging each try with the count" in {
    val f          = Fixture(always(200), endpointsOf())
    val calls      = new ReclaimCalls()
    val settings   = WebhookSettings.default.withPollInterval(10.millis)
    val dispatcher = new WebhookDispatcher(calls.outbox(f), endpointsOf(), always(200), settings, MetricsCollector.noop)
    dispatcher.start()
    calls.awaitCalls(7)
    Thread.sleep(300)
    dispatcher.shutdown()
    val n       = calls.times.size
    val elapsed = (calls.times.asScala.last - calls.times.asScala.head).nanos
    n should be >= 7
    // only lower bounds, which a busy machine makes truer: each wait is at least 4/5 of its backoff, 10 ms doubled per
    // try, so the tries in `elapsed` are at most 1 + log2(elapsed / 8 ms + 1), where a loop without a backoff makes
    // elapsed / 10 ms
    calls.gaps.zipWithIndex.foreach((gap, i) => gap should be >= 8.millis * (1L << i))
    n should be <= 1 + (math.log(elapsed / 8.millis + 1) / math.log(2)).toInt
    reclaimFailures.size shouldBe n
    reclaimFailures.head should include("(1 in a row)")
    reclaimFailures.last should include(s"($n in a row)")
  }

  it should "start the backoff again after a reclaim that did not throw" in {
    val f          = Fixture(always(200), endpointsOf())
    val calls      = new ReclaimCalls(succeeds = _ == 4)
    val settings   = WebhookSettings.default.withPollInterval(10.millis)
    val dispatcher = new WebhookDispatcher(calls.outbox(f), endpointsOf(), always(200), settings, MetricsCollector.noop)
    dispatcher.reclaimEvery = 200.millis
    dispatcher.start()
    calls.awaitCalls(6)
    dispatcher.shutdown()
    // three throw, the fourth succeeds, and the count, which sets the backoff, starts again from the fifth
    val inARow = """\((\d+) in a row\)""".r
    reclaimFailures.take(5).flatMap(inARow.findFirstMatchIn(_).map(_.group(1))) shouldBe Vector("1", "2", "3", "1", "2")
  }

  it should "send no more than its concurrency at once, and wait for the attempts in flight on shutdown" in {
    val inFlight = new AtomicInteger()
    val most     = new AtomicInteger()
    val release  = new java.util.concurrent.CountDownLatch(1)
    val http = new ScriptedHttp({ _ =>
      most.accumulateAndGet(inFlight.incrementAndGet(), (a, b) => math.max(a, b))
      release.await(5, java.util.concurrent.TimeUnit.SECONDS)
      inFlight.decrementAndGet()
      status(200)
    })
    val f       = Fixture(http, endpointsOf(), WebhookSettings.default.withPollInterval(10.millis).withConcurrency(2))
    val entries = Vector.fill(5)(f.close())
    f.dispatcher.start()
    val deadline = System.nanoTime() + 5.seconds.toNanos
    while inFlight.get < 2 && System.nanoTime() < deadline do Thread.sleep(5)
    Thread.sleep(100) // a third would have started by now if the bound did not hold
    most.get shouldBe 2
    val stopper = Thread.ofVirtual().start(() => f.dispatcher.shutdown())
    Thread.sleep(100)
    stopper.isAlive shouldBe true // waiting for the two in flight
    release.countDown()
    stopper.join(5000)
    stopper.isAlive shouldBe false
    entries.map(f.delivery(_).state).count(_ == DeliveryState.Delivered) shouldBe 2
  }

  it should "shut down at once when never started, and not start after a shutdown" in {
    val f = Fixture(always(200), endpointsOf(), WebhookSettings.default.withPollInterval(10.millis))
    f.dispatcher.shutdown()
    f.dispatcher.start()
    val entry = f.close()
    Thread.sleep(100)
    f.delivery(entry).state shouldBe DeliveryState.Pending
  }
}
