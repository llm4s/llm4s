package org.llm4s.http

import com.sun.net.httpserver.{ HttpExchange, HttpHandler, HttpServer }
import org.llm4s.error.{ CancelledError, NetworkError, TimeoutError, ValidationError }
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Seconds, Span }

import java.net.{ ConnectException, InetAddress, InetSocketAddress, ServerSocket, Socket }
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import java.util.concurrent.{
  ConcurrentLinkedQueue,
  CountDownLatch,
  Executors,
  ForkJoinPool,
  ThreadLocalRandom,
  TimeUnit
}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.util.{ Try, Using }

/**
 * What a request's timeouts bound (#2802): the wait for the response head, and each wait for more of the
 * body. The JDK's own request timeout is not enough for them: up to JDK 25 it stops at the head, so a body that stalls
 * would block its reader for good, and from JDK 26 it covers the body too, so one that keeps coming would be cut off.
 */
class HttpTimeoutSemanticsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll with Eventually {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(10, Seconds))

  private var server: HttpServer = _
  private var baseUrl: String    = _
  private val client             = Llm4sHttpClient.create()
  private val timingHead         = new JdkHttpClient(None, timesHead = true)
  private val executor           = Executors.newCachedThreadPool()
  private val release            = new CountDownLatch(1)
  private given ExecutionContext = ExecutionContext.fromExecutor(executor)

  private val Raced       = 60.millis
  private val endless     = new AtomicInteger()
  private val Steady      = 15
  private val steadyLines = (1 to Steady).map(n => s"data: $n\n").mkString

  /** Fails the test rather than hanging it when the client never gives up. */
  private def within[A](limit: FiniteDuration)(body: => A): A =
    Try(Await.result(Future(body), limit)).fold(
      {
        case _: java.util.concurrent.TimeoutException => fail(s"still blocked after $limit")
        case other                                    => throw other
      },
      identity
    )

  override def beforeAll(): Unit = {
    server = HttpServer.create(new InetSocketAddress(0), 0)
    // Sends the head and the first bytes of a chunked body, then nothing until the suite ends.
    server.createContext(
      "/stall",
      new HttpHandler {
        override def handle(exchange: HttpExchange): Unit = {
          exchange.getRequestBody.readAllBytes()
          exchange.sendResponseHeaders(200, 0)
          exchange.getResponseBody.write("data: first\n\n".getBytes(StandardCharsets.UTF_8))
          exchange.getResponseBody.flush()
          release.await(30, TimeUnit.SECONDS)
          Try(exchange.close())
        }
      }
    )
    Seq("/quick" -> 0L, "/slow" -> 100L).foreach { case (path, delay) =>
      server.createContext(
        path,
        (exchange: HttpExchange) => {
          Thread.sleep(delay)
          exchange.sendResponseHeaders(200, 2)
          exchange.getResponseBody.write("ok".getBytes(StandardCharsets.UTF_8))
          exchange.close()
        }
      )
    }
    // Sends a line every 100 ms for 1.5 seconds: three times the timeout the tests give it, never a wait near it.
    server.createContext(
      "/steady",
      (exchange: HttpExchange) => {
        exchange.getRequestBody.readAllBytes()
        exchange.sendResponseHeaders(200, 0)
        (1 to Steady).foreach { n =>
          exchange.getResponseBody.write(s"data: $n\n".getBytes(StandardCharsets.UTF_8))
          exchange.getResponseBody.flush()
          Thread.sleep(100)
        }
        exchange.close()
      }
    )
    // Sends its head about when `Raced` passes, a little before for some calls and after for others, then a body without
    // an end, until the client lets go of the connection.
    server.createContext(
      "/endless",
      (exchange: HttpExchange) => {
        endless.incrementAndGet(): Unit
        Try {
          Thread.sleep(Raced.toMillis - 8 + ThreadLocalRandom.current.nextLong(12))
          exchange.sendResponseHeaders(200, 0)
          while (true) {
            exchange.getResponseBody.write('a')
            exchange.getResponseBody.flush()
            Thread.sleep(20)
          }
        }: Unit
        endless.decrementAndGet(): Unit
        exchange.close()
      }
    )
    server.setExecutor(executor)
    server.start()
    baseUrl = s"http://localhost:${server.getAddress.getPort}"
    // a JVM's first call takes longer than the timeouts below allow on a slow machine
    Seq(client, timingHead).foreach(_.get(s"$baseUrl/quick", timeout = 30.seconds))
  }

  override def afterAll(): Unit = {
    release.countDown()
    if (server != null) server.stop(0)
    // closing a client waits for its connections: one that a failed test found open must not hang the suite
    Try(within(10.seconds) { client.close(); timingHead.close() }): Unit
    executor.shutdownNow()
  }

  "A streamed body that stalls" should "fail its read once the timeout passes, not block for good" in {
    val response = client.postStream(s"$baseUrl/stall", body = "{}", timeout = 500.millis).toOption.get
    val outcome = within(10.seconds) {
      Try {
        val first = new String(response.body.readNBytes(13), StandardCharsets.UTF_8)
        first shouldBe "data: first\n\n"
        response.body.read()
      }
    }
    Try(response.body.close())
    outcome.failed.toOption.map(_.getClass) shouldBe Some(classOf[java.net.SocketTimeoutException])
  }

  "A buffered body that stalls" should "be a TimeoutError" in {
    val result = within(10.seconds)(client.post(s"$baseUrl/stall", body = "{}", timeout = 500.millis))
    result.left.toOption.map(_.getClass) shouldBe Some(classOf[TimeoutError])
  }

  /** Outlasts its response timeout three times over; its idle timeout is far off, so a slow machine cannot trip it. */
  private def steady =
    HttpRequest(HttpMethod.Post, s"$baseUrl/steady", body = HttpBody.Text("{}"))
      .withResponseTimeout(500.millis)
      .withIdleTimeout(10.seconds)

  /**
   * A server that accepts one connection and never answers. `asked` is counted down once a request arrives; the future
   * completes once the client lets go of the connection.
   */
  private def withSilentServer[A](body: (String, CountDownLatch, Future[Int]) => A): A =
    Using.resource(new ServerSocket(0, 1, InetAddress.getLoopbackAddress)) { silent =>
      val asked = new CountDownLatch(1)
      val letGo = Future {
        Using.resource(silent.accept()) { s =>
          Iterator.continually { val read = s.getInputStream.read(); asked.countDown(); read }.indexOf(-1)
        }
      }
      body(s"http://127.0.0.1:${silent.getLocalPort}/", asked, letGo)
    }

  /**
   * The address of a server whose queue of connections is full, so that one more is never made. The system has to drop
   * such a connection for it to time out: Windows refuses it at once, so the test is cancelled there.
   */
  private def withUnreachableServer[A](body: String => A): A =
    Using.resource(new ServerSocket(0, 1, InetAddress.getLoopbackAddress)) { full =>
      val address = new InetSocketAddress(InetAddress.getLoopbackAddress, full.getLocalPort)
      val waiting = Iterator
        .continually(new Socket())
        .take(500)
        .takeWhile(s => Try(s.connect(address, 300)).isSuccess || { s.close(); false })
        .toVector
      Using.resource(new AutoCloseable { def close(): Unit = waiting.foreach(_.close()) }) { _ =>
        val refused =
          Using(new Socket())(_.connect(address, 300)).failed.toOption.exists(_.isInstanceOf[ConnectException])
        assume(!refused, "this system refuses a connection its queue has no room for (Windows)")
        body(s"http://127.0.0.1:${full.getLocalPort}/")
      }
    }

  // The client as it is on this JDK, and the path it takes from JDK 26 on, which JDK 21 would not run by itself
  Seq("by default" -> client, "with the head timed by the client" -> timingHead).foreach { case (how, http) =>
    s"A streamed body that keeps coming, $how," should "be read to its end, however long after the response timeout" in {
      within(20.seconds) {
        http.send(steady).map(r => new String(Using.resource(r.body)(_.readAllBytes()), StandardCharsets.UTF_8))
      } shouldBe Right(steadyLines)
    }

    s"A buffered body that keeps coming, $how," should "be read to its end, however long after the response timeout" in {
      within(20.seconds)(http.sendText(steady)).map(_.body) shouldBe Right(steadyLines)
    }

    s"A server that never answers, $how," should "be given up on at the response timeout, and its connection dropped" in
      withSilentServer { (url, _, letGo) =>
        val started = System.nanoTime()
        val result  = within(20.seconds)(http.get(url, timeout = 500.millis))

        result.left.toOption.map(_.getClass) shouldBe Some(classOf[TimeoutError])
        (System.nanoTime() - started).nanos should ((be >= 500.millis).and(be < 10.seconds))
        Await.result(letGo, 10.seconds) should be > 0
      }

    it should "have its connection dropped when the caller is interrupted too" in withSilentServer {
      (url, asked, letGo) =>
        val outcome = new AtomicReference[Option[(Result[HttpResponse], Boolean)]](None)
        val caller = Thread.ofPlatform().start { () =>
          val result = http.get(url, timeout = 30.seconds)
          outcome.set(Some(result -> Thread.currentThread().isInterrupted))
        }
        asked.await(10, TimeUnit.SECONDS) shouldBe true
        caller.interrupt()
        caller.join(10000)

        outcome.get.map { case (result, flag) => result.left.toOption.map(_.getClass) -> flag } shouldBe
          Some(Some(classOf[CancelledError]) -> true)
        Await.result(letGo, 10.seconds) should be > 0
    }

    // The troubleshooting guide tells a wrong URL, proxy or firewall from a slow server by this message
    s"A server that cannot be reached, $how," should "be a connection that timed out, not a request" in
      withUnreachableServer { url =>
        Seq(http.get(url, timeout = 1.second), http.post(url, body = "{}", timeout = 1.second)).foreach {
          case Left(error: TimeoutError) => error.message should include("connection timed out")
          case other                     => fail(s"a TimeoutError expected, got $other")
        }
      }

    // The JDK counts a connection as made only once TLS is agreed, so this one times out on Windows too
    s"A server that never answers the TLS handshake, $how," should "be a connection that timed out, not a request" in
      Using.resource(new ServerSocket(0, 50, InetAddress.getLoopbackAddress)) { silent =>
        val url = s"https://127.0.0.1:${silent.getLocalPort}/"
        Seq(http.get(url, timeout = 1.second), http.post(url, body = "{}", timeout = 1.second)).foreach {
          case Left(error: TimeoutError) => error.message should include("connection timed out")
          case other                     => fail(s"a TimeoutError expected, got $other")
        }
      }

    s"An answer that arrives as its call is given up on, $how," should "leave no connection open" in {
      val request = HttpRequest(HttpMethod.Get, s"$baseUrl/endless").withResponseTimeout(Raced)
      val calls = (1 to 400).map { n =>
        Thread.sleep(if (n % 8 == 0) 10 else 0)
        Future(http.send(request).foreach(_.body.close()))
      }
      within(30.seconds)(calls.foreach(Await.result(_, 30.seconds)))
      eventually(endless.get shouldBe 0)
    }

    // What `HttpClient.sendAsync` returns completes on the common pool, which an application may keep busy
    s"A call made while the common pool is busy, $how," should "still see the server's answer, or its refusal, at once" in {
      val pool    = ForkJoinPool.commonPool()
      val busy    = new CountDownLatch(1)
      val started = new CountDownLatch(pool.getParallelism)
      (1 to pool.getParallelism * 4).foreach(_ =>
        pool.execute { () =>
          started.countDown(); busy.await()
        }
      )
      Using.resource(new AutoCloseable { def close(): Unit = busy.countDown() }) { _ =>
        started.await(10, TimeUnit.SECONDS) shouldBe true
        within(20.seconds)(http.get(s"$baseUrl/quick", timeout = 3.seconds)).map(_.body) shouldBe Right("ok")

        val refused = Using.resource(new ServerSocket(0))(_.getLocalPort)
        within(20.seconds)(http.get(s"http://127.0.0.1:$refused/", timeout = 3.seconds)).left.toOption
          .map(_.getClass) shouldBe Some(classOf[NetworkError])
      }
    }

    // The call runs on another thread once the client times the head, whose stack says nothing of the application
    s"A connection that is refused, $how," should "show in its failure who made the call" in {
      val refused = Using.resource(new ServerSocket(0))(_.getLocalPort)
      http.get(s"http://127.0.0.1:$refused/", timeout = 10.seconds) match {
        case Left(NetworkError(_, Some(cause), _)) =>
          (cause +: cause.getSuppressed.toSeq)
            .flatMap(_.getStackTrace)
            .map(_.getClassName)
            .filter(_.contains(getClass.getSimpleName)) should not be empty
        case other => fail(s"a NetworkError with its cause expected, got $other")
      }
    }

    s"A response timeout that is not positive, $how," should "be refused as invalid" in {
      http.get(s"$baseUrl/quick", timeout = Duration.Zero) match {
        case Left(error: ValidationError) => error.message should include("Invalid duration: PT0S")
        case other                        => fail(s"a ValidationError expected, got $other")
      }
    }
  }

  "The JDK's request timeout" should "be taken to cover the body from JDK 26 on, and not before" in {
    Seq(21, 24, 25, 26, 27).filter(JdkHttpClient.timeoutCoversBody) shouldBe Seq(26, 27)
  }

  // Before JDK 24 a virtual thread waiting inside `synchronized` holds its carrier: the call must not need another
  "Virtual threads that call inside synchronized" should "each get their answer, with every carrier held" in {
    val callers = Runtime.getRuntime.availableProcessors * 2
    val results = new ConcurrentLinkedQueue[Result[HttpResponse]]()
    val threads = (1 to callers).map { _ =>
      Thread.ofVirtual().start { () =>
        val monitor = new Object
        results.add(monitor.synchronized(client.get(s"$baseUrl/slow", timeout = 5.seconds))): Unit
      }
    }
    threads.foreach(_.join(20000))
    results.asScala.toSeq.map(_.map(_.body)) shouldBe Seq.fill(callers)(Right("ok"))
  }
}
