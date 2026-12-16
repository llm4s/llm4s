package org.llm4s.llmconnect.provider

import org.llm4s.error._
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.duration._

class HttpErrorMapperSpec extends AnyFlatSpec with Matchers {

  private val provider = ProviderId("test-provider")
  private val clock = java.time.Clock.fixed(java.time.Instant.parse("2026-10-01T12:00:00Z"), java.time.ZoneOffset.UTC)

  // ── Status code mapping ──────────────────────────────────────────

  "HttpErrorMapper.mapHttpError" should "return AuthenticationError for 401" in {
    val result = Left(HttpErrorMapper.toError(401, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[AuthenticationError]
  }

  it should "return AuthenticationError for 403" in {
    val result = Left(HttpErrorMapper.toError(403, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[AuthenticationError]
  }

  it should "carry the HTTP status as the AuthenticationError's code, so a caller can tell 401 from 403" in {
    for status <- Seq(401, 403) do
      val error = Left(HttpErrorMapper.toError(status, "{}", provider, Map.empty)).left.getOrElse(fail())
      error.asInstanceOf[AuthenticationError].code shouldBe Some(status.toString)
  }

  it should "return RateLimitError for 429" in {
    val result = Left(HttpErrorMapper.toError(429, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[RateLimitError]
  }

  it should "return ValidationError for 400" in {
    val result = Left(HttpErrorMapper.toError(400, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[ValidationError]
  }

  it should "return ServiceError for 500" in {
    val result = Left(HttpErrorMapper.toError(500, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[ServiceError]
  }

  it should "return ServiceError for 502" in {
    val result = Left(HttpErrorMapper.toError(502, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[ServiceError]
  }

  it should "return ServiceError for 503" in {
    val result = Left(HttpErrorMapper.toError(503, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[ServiceError]
  }

  it should "return ServiceError for unknown status codes like 418" in {
    val result = Left(HttpErrorMapper.toError(418, "{}", provider, Map.empty))
    result.left.getOrElse(fail()) shouldBe a[ServiceError]
  }

  // ── Error detail extraction ──────────────────────────────────────

  "HttpErrorMapper.extractErrorDetails" should "extract top-level message field" in {
    val body = """{"message": "bad request"}"""
    HttpErrorMapper.extractErrorDetails(body, 400, provider) shouldBe "bad request"
  }

  it should "extract nested error.message field" in {
    val body = """{"error": {"message": "invalid model"}}"""
    HttpErrorMapper.extractErrorDetails(body, 400, provider) shouldBe "invalid model"
  }

  it should "extract error as plain string" in {
    val body = """{"error": "something went wrong"}"""
    HttpErrorMapper.extractErrorDetails(body, 500, provider) shouldBe "something went wrong"
  }

  it should "prefer top-level message over error.message" in {
    val body = """{"message": "top level", "error": {"message": "nested"}}"""
    HttpErrorMapper.extractErrorDetails(body, 400, provider) shouldBe "top level"
  }

  it should "fall back to default message on invalid JSON" in {
    val body = "not json"
    HttpErrorMapper.extractErrorDetails(body, 500, provider) shouldBe "test-provider API error (HTTP 500)"
  }

  it should "fall back to default message when no known fields present" in {
    val body = """{"code": 42}"""
    HttpErrorMapper.extractErrorDetails(body, 404, provider) shouldBe "test-provider API error (HTTP 404)"
  }

  it should "fall back to default message on empty body" in {
    HttpErrorMapper.extractErrorDetails("", 500, provider) shouldBe "test-provider API error (HTTP 500)"
  }

  // ── Sanitization / truncation ────────────────────────────────────

  it should "truncate long error messages" in {
    val longMessage = "x" * 1000
    val body        = s"""{"message": "$longMessage"}"""
    val result      = HttpErrorMapper.extractErrorDetails(body, 400, provider)
    result.length should be < 1000
    result should endWith("…[truncated]")
  }

  it should "trim whitespace from error messages" in {
    val body = """{"message": "  trimmed  "}"""
    HttpErrorMapper.extractErrorDetails(body, 400, provider) shouldBe "trimmed"
  }

  // ── API key redaction ────────────────────────────────────────────

  it should "redact an OpenAI API key embedded in a provider error message" in {
    val key    = "sk-" + "A" * 40
    val body   = s"""{"message": "invalid key: $key"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 401, provider)
    (result should not).include(key)
    result should include("[REDACTED")
  }

  it should "redact an Anthropic API key embedded in a provider error message" in {
    val key    = "sk-ant-" + "B" * 30
    val body   = s"""{"error": {"message": "auth failure for key $key"}}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 401, provider)
    (result should not).include(key)
    result should include("[REDACTED")
  }

  it should "redact a Google API key embedded in a provider error message" in {
    val key    = "AIza" + "C" * 35
    val body   = s"""{"error": "bad api key $key"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 403, provider)
    (result should not).include(key)
    result should include("[REDACTED")
  }

  it should "redact a Voyage API key embedded in a provider error message" in {
    val key    = "pa-" + "D" * 25
    val body   = s"""{"message": "unauthorized: $key"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 401, provider)
    (result should not).include(key)
    result should include("[REDACTED")
  }

  it should "redact a Langfuse key embedded in a provider error message" in {
    val key    = "sk-lf-" + "E" * 20
    val body   = s"""{"message": "invalid credentials: $key"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 401, provider)
    (result should not).include(key)
    result should include("[REDACTED")
  }

  it should "not alter messages that contain no credentials" in {
    val body   = """{"message": "model not found"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 404, provider)
    result shouldBe "model not found"
  }

  it should "redact API key in the LLMError.message returned by mapHttpError for 401" in {
    val key       = "sk-" + "F" * 40
    val body      = s"""{"message": "invalid key $key"}"""
    val Left(err) = Left(HttpErrorMapper.toError(401, body, provider, Map.empty)): @unchecked
    (err.message should not).include(key)
    err.message should include("[REDACTED")
  }

  it should "redact API key in the LLMError.message returned by mapHttpError for 400" in {
    val key       = "sk-ant-" + "G" * 30
    val body      = s"""{"message": "bad request with key $key"}"""
    val Left(err) = Left(HttpErrorMapper.toError(400, body, provider, Map.empty)): @unchecked
    (err.message should not).include(key)
    err.message should include("[REDACTED")
  }

  it should "redact API key in the LLMError.message returned by mapHttpError for 500" in {
    val key       = "AIza" + "H" * 35
    val body      = s"""{"message": "server error processing $key"}"""
    val Left(err) = Left(HttpErrorMapper.toError(500, body, provider, Map.empty)): @unchecked
    (err.message should not).include(key)
    err.message should include("[REDACTED")
  }

  it should "redact an AWS access key embedded in a provider error message" in {
    val key    = "AKIA" + "B" * 16
    val body   = s"""{"message": "invalid credentials: $key"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 401, provider)
    (result should not).include(key)
    result should include("[REDACTED")
  }

  it should "redact a JWT token embedded in a provider error message" in {
    val key    = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMTIzIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
    val body   = s"""{"message": "unauthorized token: $key"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 401, provider)
    (result should not).include(key)
    result should include("[REDACTED")
  }

  it should "fully redact a key that straddles the 256-char truncation boundary" in {
    // prefix(250) + key(43) = 293 chars raw; after redact becomes prefix(250) + "[REDACTED]"(10) = 260 chars,
    // which exceeds MaxErrorDetailLength(256) and triggers truncation.
    // Without the fix (truncate-before-redact), the raw would be cut at 256 leaving a 6-char partial key.
    val key    = "sk-" + "A" * 40
    val prefix = "x" * 250
    val body   = s"""{"message": "$prefix$key"}"""
    val result = HttpErrorMapper.extractErrorDetails(body, 400, provider)
    (result should not).include(key)   // full key must not appear
    (result should not).include("sk-") // no partial key prefix either
    result should endWith("…[truncated]")
  }

  // ── Integration: provider name in error ──────────────────────────

  it should "include provider name in AuthenticationError" in {
    val Left(err) =
      Left(HttpErrorMapper.toError(401, """{"message":"denied"}""", ProviderId("gemini"), Map.empty)): @unchecked
    err.asInstanceOf[AuthenticationError].provider shouldBe ProviderId("gemini")
  }

  it should "include provider name in RateLimitError" in {
    val Left(err) = Left(HttpErrorMapper.toError(429, "{}", ProviderId("deepseek"), Map.empty)): @unchecked
    err.asInstanceOf[RateLimitError].provider shouldBe ProviderId("deepseek")
  }

  it should "include provider name in ServiceError" in {
    val Left(err) = Left(HttpErrorMapper.toError(503, "{}", ProviderId("ollama"), Map.empty)): @unchecked
    err.asInstanceOf[ServiceError].provider shouldBe ProviderId("ollama")
  }

  // ── Retry-After on 503 ───────────────────────────────────────────

  private def serviceError(status: Int, headers: Map[String, Seq[String]]): ServiceError =
    Left(HttpErrorMapper.toErrorAt(status, "{}", provider, headers, clock)) match {
      case Left(err: ServiceError) => err
      case other                   => fail(s"Expected ServiceError, got: $other")
    }

  "HttpErrorMapper.mapHttpError on 503" should "carry Retry-After as the service error's delay" in {
    val err = serviceError(503, Map("Retry-After" -> Seq("120")))
    err.retryAfter shouldBe Some(120.seconds)
    err.context("retryAfter") shouldBe "120s"
  }

  it should "accept an HTTP-date Retry-After" in {
    serviceError(503, Map("Retry-After" -> Seq("Thu, 01 Oct 2026 12:00:30 GMT"))).retryAfter shouldBe Some(30.seconds)
  }

  it should "carry no delay without Retry-After" in {
    val err = serviceError(503, Map.empty)
    err.retryAfter shouldBe None
  }

  // ── Retry-After on 429 ───────────────────────────────────────────

  private def rateLimit(headers: Map[String, Seq[String]]): RateLimitError =
    Left(HttpErrorMapper.toErrorAt(429, "{}", provider, headers, clock)) match {
      case Left(err: RateLimitError) => err
      case other                     => fail(s"Expected RateLimitError, got: $other")
    }

  "HttpErrorMapper.mapHttpError on 429" should "turn Retry-After delta-seconds into a delay" in {
    val err = rateLimit(Map("retry-after" -> Seq("5")))
    err.retryAfter shouldBe Some(5.seconds)
  }

  it should "use the public overload with headers" in {
    val Left(err) = Left(HttpErrorMapper.toError(429, "{}", provider, Map("retry-after" -> Seq("2")))): @unchecked
    err.asInstanceOf[RateLimitError].retryAfter shouldBe Some(2.seconds)
  }

  it should "match the header name case-insensitively and trim the value" in {
    rateLimit(Map("Retry-After" -> Seq(" 3 "))).retryAfter shouldBe Some(3.seconds)
    rateLimit(Map("RETRY-AFTER" -> Seq("4"))).retryAfter shouldBe Some(4.seconds)
  }

  it should "measure an HTTP-date against the clock" in {
    rateLimit(Map("retry-after" -> Seq("Thu, 1 Oct 2026 12:00:30 GMT"))).retryAfter shouldBe Some(30.seconds)
  }

  it should "treat an HTTP-date already past as no wait" in {
    rateLimit(Map("retry-after" -> Seq("Thu, 1 Oct 2026 11:59:00 GMT"))).retryAfter shouldBe Some(Duration.Zero)
  }

  it should "ignore an unparseable, negative or empty Retry-After" in {
    Seq("soon", "-5", "", "1.5", "99999999999999999999").foreach { value =>
      withClue(s"Retry-After: '$value'") {
        rateLimit(Map("retry-after" -> Seq(value))).retryAfter shouldBe None
      }
    }
  }

  it should "ignore a Retry-After too large to hold as a FiniteDuration" in {
    Seq("9999999999999", "Fri, 31 Dec 9999 23:59:59 GMT").foreach { value =>
      withClue(s"Retry-After: '$value'") {
        rateLimit(Map("retry-after" -> Seq(value))).retryAfter shouldBe None
      }
    }
  }

  it should "leave the delay unset without the header, so the default backoff applies" in {
    val err = rateLimit(Map.empty)
    err.retryAfter shouldBe None
    org.llm4s.reliability.RetryPolicy.exponentialBackoff().delayFor(1, err) shouldBe 30.seconds
  }

  it should "not read Retry-After for other statuses" in {
    Left(HttpErrorMapper.toErrorAt(503, "{}", provider, Map("retry-after" -> Seq("5")), clock)) match {
      case Left(err: ServiceError) => err.status shouldBe 503
      case other                   => fail(s"Expected ServiceError, got: $other")
    }
  }

  "extractErrorDetails" should "read IBM watsonx's errors array, and keep a 413's message" in {
    val watsonx = ujson.Obj("errors" -> ujson.Arr(ujson.Obj("code" -> "bad", "message" -> "too many images"))).render()
    HttpErrorMapper.extractErrorDetails(watsonx, 400, ProviderId("watsonx")) shouldBe "too many images"
    Left(
      HttpErrorMapper
        .toError(413, """{"error":{"message":"request too large"}}""", ProviderId("gemini"), Map.empty)
    ).left.toOption.get.message should
      include("request too large")
  }

  "mapStreamError" should "map a mid-stream error by its status, keeping the provider's message in every error" in {
    val limited = HttpErrorMapper.mapStreamError(429, "quota exceeded for this minute", ProviderId("gemini"))
    limited shouldBe a[RateLimitError]
    limited.message should include("quota exceeded for this minute")
    val unavailable = HttpErrorMapper.mapStreamError(503, "overloaded", ProviderId("gemini"))
    unavailable shouldBe a[ServiceError]
    unavailable.asInstanceOf[ServiceError].status shouldBe 503
    unavailable.message should include("overloaded")
    (HttpErrorMapper
      .mapStreamError(502, "sk-proj-abcdefghijklmnopqrstuvwxyz0123456789", ProviderId("x"))
      .message should not)
      .include("abcdefghijklmnopqrstuvwxyz0123456789")
  }

  // ── Google RetryInfo and ErrorInfo (#3132) ───────────────────────

  import HttpErrorMapperSpec.*

  "HttpErrorMapper on a Google-shaped 429" should "take the delay from the body's RetryInfo when no Retry-After is sent" in {
    val error = HttpErrorMapper.toError(429, googleBody(retryInfo36s), ProviderId("gemini"), Map.empty)
    error shouldBe a[RateLimitError]
    error.asInstanceOf[RateLimitError].retryAfter shouldBe Some(36.seconds)
  }

  it should "prefer the Retry-After header to the body's RetryInfo" in {
    val error =
      HttpErrorMapper.toError(429, googleBody(retryInfo36s), ProviderId("gemini"), Map("Retry-After" -> Seq("5")))
    error.asInstanceOf[RateLimitError].retryAfter shouldBe Some(5.seconds)
  }

  "HttpErrorMapper.googleRetryDelay" should "read a fractional protobuf Duration, and ignore other forms" in {
    HttpErrorMapper.googleRetryDelay(
      googleBody("""{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"1.5s"}""")
    ) shouldBe Some(1500.millis)
    HttpErrorMapper.googleRetryDelay(
      googleBody("""{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"soon"}""")
    ) shouldBe None
    HttpErrorMapper.googleRetryDelay(googleBody("""{"@type":"x.ErrorInfo","retryDelay":"3s"}""")) shouldBe None
    HttpErrorMapper.googleRetryDelay("not json") shouldBe None
  }

  it should "ignore a delay longer than a FiniteDuration holds, which wrapped to a negative one (#4041)" in {
    def delay(d: String) =
      HttpErrorMapper.googleRetryDelay(
        googleBody(s"""{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"$d"}""")
      )
    delay("9223372036s") shouldBe Some(9223372036L.seconds)
    delay("9223372036.854775807s") shouldBe Some(FiniteDuration(Long.MaxValue, NANOSECONDS))
    delay("9223372036.854775808s") shouldBe None
    delay("9223372037s") shouldBe None
    delay("9999999999.999999999s") shouldBe None
  }

  "HttpErrorMapper.toError" should "not ask for an immediate retry when a Google 429's delay is past a FiniteDuration (#4041)" in {
    val body = googleBody("""{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"9999999999s"}""")
    HttpErrorMapper
      .toError(429, body, ProviderId("gemini"), Map.empty)
      .retryAfter
      .forall(_ >= Duration.Zero) shouldBe true
  }

  "HttpErrorMapper.googleErrorReasons" should "list the reasons of the body's ErrorInfo entries" in {
    HttpErrorMapper.googleErrorReasons(
      googleBody(
        retryInfo36s,
        """{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"API_KEY_INVALID","domain":"googleapis.com"}"""
      )
    ) shouldBe Set("API_KEY_INVALID")
    HttpErrorMapper.googleErrorReasons("{}") shouldBe empty
  }

  "HttpErrorMapper.typed" should "read Bedrock's invalid model identifier as a ModelNotFoundError" in {
    HttpErrorMapper
      .typed(400, Set.empty, "The provided model identifier is invalid.", ProviderId("bedrock"))
      .map(
        _.getClass
      ) shouldBe Some(classOf[ModelNotFoundError])
  }

  it should "not cut an emoji in half when it shortens a long error detail" in {
    // The 256-character limit falls between the two halves of the emoji's surrogate pair.
    val message = "a" * 255 + "\uD83D\uDE00" + "tail"
    val body    = ujson.Obj("error" -> ujson.Obj("message" -> message)).render()
    val error   = HttpErrorMapper.toError(400, body, provider, Map.empty)
    val text    = error.message

    new String(
      text.getBytes(java.nio.charset.StandardCharsets.UTF_8),
      java.nio.charset.StandardCharsets.UTF_8
    ) shouldBe text
    text should include("a" * 255 + "…[truncated]")
  }
}

object HttpErrorMapperSpec {

  def googleBody(details: String*): String =
    s"""{"error":{"code":429,"message":"Resource exhausted","status":"RESOURCE_EXHAUSTED","details":[${details
        .mkString(",")}]}}"""

  val retryInfo36s = """{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"36s"}"""
}
