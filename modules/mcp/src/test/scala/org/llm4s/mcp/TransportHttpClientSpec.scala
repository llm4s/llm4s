package org.llm4s.mcp

import org.llm4s.http.{ HttpRequest, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Seconds, Span }

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Using

/** When a transport's HTTP client is closed, and which thread waits for it. */
class TransportHttpClientSpec extends AnyFlatSpec with TestTimeLimit with Matchers with Eventually {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(10, Seconds))

  /** Counts its closes, each of which waits for `requests`, as a JDK client's does for the requests it has open. */
  private class Client(requests: CountDownLatch = new CountDownLatch(0)) extends Llm4sHttpClient {
    val closes                                                             = new AtomicInteger()
    override def send(request: HttpRequest): Result[StreamingHttpResponse] = fail("no request expected")
    override def close(): Unit = {
      closes.incrementAndGet(): Unit
      requests.await(30, TimeUnit.SECONDS): Unit
    }
  }

  "A transport's own HTTP client" should "be closed with it, once" in {
    val http  = new Client()
    val owned = new TransportHttpClient(http, owned = true)
    owned.close()
    owned.close()
    http.closes.get shouldBe 1
  }

  it should "stay open for a handshake that is running, and be closed when the last one ends" in {
    val http  = new Client()
    val owned = new TransportHttpClient(http, owned = true)
    owned.handshake {
      owned.handshake(owned.close())
      http.closes.get shouldBe 0
    }
    eventually(http.closes.get shouldBe 1)
  }

  it should "stay open after a handshake while the transport is" in {
    val http  = new Client()
    val owned = new TransportHttpClient(http, owned = true)
    owned.handshake("done") shouldBe "done"
    owned.close()
    http.closes.get shouldBe 1
  }

  // The event stream a handshake opened is still open as it returns, and only its caller can close it
  it should "not hold up the handshake that closes it, when a request is still open" in {
    val requests = new CountDownLatch(1)
    Using.resource(new AutoCloseable { def close(): Unit = requests.countDown() }) { _ =>
      val http   = new Client(requests)
      val owned  = new TransportHttpClient(http, owned = true)
      val caller = Thread.ofVirtual().start(() => owned.handshake(owned.close()))
      caller.join(5000)
      caller.isAlive shouldBe false
      eventually(http.closes.get shouldBe 1)
    }
  }

  "An HTTP client a transport was given" should "never be closed by it" in {
    val http  = new Client()
    val owned = new TransportHttpClient(http, owned = false)
    owned.handshake(owned.close())
    owned.close()
    http.closes.get shouldBe 0
  }
}
