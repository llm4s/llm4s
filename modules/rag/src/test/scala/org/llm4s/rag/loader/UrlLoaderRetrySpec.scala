package org.llm4s.rag.loader

import org.llm4s.error.NetworkError
import org.llm4s.rag.loader.internal.PinnedHttpClient
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/** `UrlLoader.retryCount` is read (#3027): transient failures are tried again, others are not. */
class UrlLoaderRetrySpec extends AnyFlatSpec with Matchers {

  private def response(status: Int) = PinnedHttpClient.Response(status, "", Map.empty, "body", "http://x/")

  /** Runs `outcomes` in turn (the last one repeated), counting the attempts. */
  private def attempts(retries: Int)(outcomes: Either[NetworkError, PinnedHttpClient.Response]*): (Int, Int) = {
    var calls = 0
    val last = UrlLoader.withRetries(retries, Duration.Zero) {
      calls += 1
      outcomes(math.min(calls, outcomes.size) - 1)
    }
    (calls, last.fold(_ => -1, _.status))
  }

  private val ioFailure = NetworkError("Connection failed", Some(new java.net.ConnectException("refused")), "http")

  "UrlLoader's retries" should "try a retryable status again until it passes" in {
    attempts(2)(Right(response(503)), Right(response(429)), Right(response(200))) shouldBe ((3, 200))
  }

  it should "stop after retryCount more tries, returning the last outcome" in {
    attempts(2)(Right(response(502))) shouldBe ((3, 502))
    attempts(0)(Right(response(503))) shouldBe ((1, 503))
  }

  it should "retry an I/O failure" in {
    attempts(1)(Left(ioFailure), Right(response(200))) shouldBe ((2, 200))
  }

  it should "not retry a refused URL, a redirect failure, a handshake failure or an ordinary status" in {
    attempts(3)(Left(NetworkError("blocked", None, "ssrf-protection"))) shouldBe ((1, -1))
    attempts(3)(Left(NetworkError("Too many redirects", None, "http"))) shouldBe ((1, -1))
    attempts(3)(
      Left(NetworkError("handshake", Some(new javax.net.ssl.SSLHandshakeException("bad cert")), "http"))
    ) shouldBe ((1, -1))
    attempts(3)(Right(response(404))) shouldBe ((1, 404))
    attempts(3)(Right(response(200))) shouldBe ((1, 200))
  }
}
