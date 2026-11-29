package org.llm4s.llmconnect.provider

import org.llm4s.error.{
  AuthenticationError,
  LLMError,
  NetworkError,
  RateLimitError,
  Safety,
  TimeoutError,
  UnknownError
}
import org.llm4s.testutil.{ EchoedCredentials, LinearTime, PerformanceTest, SmallStack }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.util.Redaction
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[SdkErrorMapper]] classifies a 401 or a 429 only when the exception's message names an HTTP
 * status, never on a bare substring (#1668). `Safety.fromThrowable`, the mapping every other caller gets, never
 * reads the message (#2821).
 */
class SdkErrorMapperSpec extends AnyFlatSpec with Matchers {
  import SdkErrorMapperSpec.{ Adversarial, Megabyte, ScalingSize }

  private def mapSdk(t: Throwable): LLMError = SdkErrorMapper(t, ProviderId("unknown"))

  private def unknownWithCause(t: Throwable): Unit =
    mapSdk(t) match {
      case e: UnknownError =>
        (e.cause should be).theSameInstanceAs(t)
        // none of these messages holds a credential: a short one is kept as it is, a long one capped (#1674)
        if (t.getMessage.length <= 2048) e.message shouldBe t.getMessage
        else e.message shouldBe Redaction.safeBody(t.getMessage)
      case other => fail(s"expected an UnknownError for '${t.getMessage}', got $other")
    }

  // Messages that merely contain the digits: an index, an id, a port, a count, a JSON path, a file name.
  private def notAStatus: Seq[Throwable] = Seq(
    new ArrayIndexOutOfBoundsException("Index 4012 out of bounds for length 10"),
    new IllegalStateException("request 1700401234 timed out"),
    new IllegalStateException("Connection to localhost port 14290 refused"),
    new IllegalStateException("wrote 1429 tokens"),
    new IllegalArgumentException("user 401 not found"),
    new IllegalArgumentException("amount 429.00 exceeds the limit"),
    new IllegalArgumentException("line 429: unexpected token"),
    new IllegalArgumentException("unexpected character at $[401]"),
    new java.io.FileNotFoundException("report-429.txt (No such file or directory)"),
    new RuntimeException("retry 401 of 500 failed"),
    new RuntimeException("timeout after 429ms")
  )

  "SdkErrorMapper" should "map a message that only contains 401 or 429 to UnknownError, keeping the cause" in {
    notAStatus.foreach(unknownWithCause)
  }

  it should "not classify a status code that is part of a longer number" in {
    unknownWithCause(new RuntimeException("HTTP 4010"))
    unknownWithCause(new RuntimeException("status code: 42901"))
    unknownWithCause(new RuntimeException("14290 Too Many Requests"))
    unknownWithCause(new RuntimeException("""{"status": 4010}"""))
    unknownWithCause(new RuntimeException("status: 4290"))
    unknownWithCause(new RuntimeException("http_status=14290"))
  }

  "SdkErrorMapper.timeout" should "report OkHttp's call timeout as the configured timeout (#3309)" in {
    val callTimeout = new java.io.InterruptedIOException("timeout")
    SdkErrorMapper.timeout(
      callTimeout,
      Some(scala.concurrent.duration.FiniteDuration(5, "minutes")),
      "completion"
    ) match {
      case Some(e: TimeoutError) =>
        e.timeoutDuration shouldBe scala.concurrent.duration.FiniteDuration(5, "minutes")
        e.operation shouldBe "completion"
      case other => fail(s"expected a TimeoutError, got $other")
    }
  }

  it should "report a read timeout under a wrapper as the configured timeout (#3309)" in {
    val read = new RuntimeException("stream failed", new java.net.SocketTimeoutException("Read timed out"))
    SdkErrorMapper
      .timeout(read, Some(scala.concurrent.duration.FiniteDuration(30, "seconds")), "stream") shouldBe a[Some[?]]
  }

  it should "not report a connect timeout as the configured request timeout (#3309)" in {
    val minutes = Some(scala.concurrent.duration.FiniteDuration(5, "minutes"))
    Seq(
      new java.net.SocketTimeoutException("Connect timed out"),
      new java.net.SocketTimeoutException("connect timed out"),
      new RuntimeException(
        "call failed",
        new java.net.SocketTimeoutException("Failed to connect to /10.0.0.1:443 after 60000ms")
      )
    ).foreach(t => SdkErrorMapper.timeout(t, minutes, "completion") shouldBe None)
  }

  it should "report nothing when the section configured no timeout (#3309)" in {
    SdkErrorMapper.timeout(new java.io.InterruptedIOException("timeout"), None, "completion") shouldBe None
  }

  it should "map OkHttp's call timeout, InterruptedIOException(\"timeout\"), to a retryable NetworkError (#380)" in {
    val timeout = new java.io.InterruptedIOException("timeout")
    mapSdk(timeout) match {
      case e: NetworkError =>
        e.message shouldBe "Request timeout"
        e.cause shouldBe Some(timeout)
        e.isRetryable shouldBe true
      case other => fail(s"expected a NetworkError, got $other")
    }
  }

  it should "map an exception without a message to UnknownError" in {
    val t = new RuntimeException()
    mapSdk(t) match {
      case e: UnknownError =>
        e.message shouldBe "Unknown error"
        (e.cause should be).theSameInstanceAs(t)
      case other => fail(s"expected an UnknownError, got $other")
    }
  }

  // Message shapes that name an HTTP status, from the SDKs and HTTP libraries an exception can come from.
  private def unauthorized: Seq[String] = Seq(
    // openai-java and anthropic-java (Stainless): "<status>: <body>"
    """401: {"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}""",
    // the same exception wrapped, whose message is the cause's toString
    new RuntimeException(
      new IllegalStateException("""401: {"error":{"message":"Incorrect API key provided"}}""")
    ).getMessage,
    "HTTP 401 Unauthorized",
    "HTTP 401",
    "HTTP/1.1 401 Unauthorized",
    "HTTP error 401",
    "Error: 401 - Unauthorized",
    "401 Unauthorized from POST https://api.example.com/v1/chat",           // Spring WebClient
    "401 Unauthorized: [no body]",                                          // Spring RestTemplate
    "status code: 401, reason phrase: Unauthorized",                        // Apache HttpClient
    "Request failed (Service: Bedrock, Status Code: 401, Request ID: abc)", // AWS SDK
    "Error code: 401 - {'error': 'invalid key'}",                           // OpenAI Python-style
    "statusCode=401",
    "received status 401 from server",
    // JSON-ish bodies and key=value pairs
    """{"status": 401, "message": "invalid api key"}""",
    """{"status":401}""",
    """{"status_code": "401"}""",
    "http_status=401",
    "HTTP status code 401",
    // AWS SDK v2 appends the status after the service's own message
    "The security token included in the request is invalid. (Service: BedrockRuntime, Status Code: 401, Request ID: abc)",
    // the Stainless SDK exception behind wrappers, as a wrapping exception's message reads
    "com.anthropic.errors.UnauthorizedException: 401: invalid x-api-key",
    "java.util.concurrent.CompletionException: com.anthropic.errors.UnauthorizedException: 401: invalid x-api-key"
  )

  private def rateLimited: Seq[String] = Seq(
    """429: {"type":"error","error":{"type":"rate_limit_error","message":"Number of requests exceeded"}}""",
    new RuntimeException(new IllegalStateException("""429: {"error":{"message":"Rate limit reached"}}""")).getMessage,
    "HTTP 429 Too Many Requests",
    "HTTP 429",
    "HTTP/2 429",
    "Error: 429 - Too Many Requests",
    "429 Too Many Requests from POST https://api.example.com/v1/chat",
    "429 Too Many Requests: [slow down]",
    "status code: 429, reason phrase: Too Many Requests",
    "Rate exceeded (Service: Bedrock, Status Code: 429, Request ID: abc)",
    "Error code: 429 - {'error': 'rate limit'}",
    "status_code=429",
    "Response code 429",
    """{"status": 429, "message": "slow down"}""",
    """{"status":429}""",
    "http_status=429",
    "Too many tokens, please wait before trying again. (Service: BedrockRuntime, Status Code: 429, Request ID: abc)",
    "com.openai.errors.RateLimitException: 429: Rate limit reached"
  )

  it should "map a message naming HTTP status 401 to AuthenticationError, keeping the message and code" in {
    unauthorized.foreach { message =>
      mapSdk(new RuntimeException(message)) match {
        case e: AuthenticationError =>
          e.provider shouldBe ProviderId("unknown")
          e.code shouldBe Some("401")
          e.message should startWith("Authentication failed for unknown: ")
          e.isRetryable shouldBe false
        case other => fail(s"expected an AuthenticationError for '$message', got $other")
      }
    }
  }

  it should "keep the original message, redacted, in the AuthenticationError" in {
    mapSdk(new RuntimeException("HTTP 401 Unauthorized")).message shouldBe
      "Authentication failed for unknown: HTTP 401 Unauthorized"

    val leaked = mapSdk(
      new RuntimeException("HTTP 401 Unauthorized: Authorization: Bearer sk-abcdefghijklmnopqrstuvwxyz123456")
    ).message
    leaked should include("HTTP 401 Unauthorized")
    (leaked should not).include("sk-abcdefghijklmnopqrstuvwxyz123456")
  }

  it should "redact and cap the message of an UnknownError and an AuthenticationError, keeping the cause as it is (#1674)" in {
    val unknown = new IllegalStateException("upstream said: " + EchoedCredentials.Text + " " + "x" * 5000)
    mapSdk(unknown) match {
      case e: UnknownError =>
        e.message should include("[REDACTED]")
        EchoedCredentials.leaked(e.message) shouldBe empty
        e.message should include("(truncated, original length: ")
        e.message.length should be < 2200
        // the cause is the original exception, unredacted (documented on Safety.fromThrowable)
        (e.cause should be).theSameInstanceAs(unknown)
      case other => fail(s"expected an UnknownError, got $other")
    }

    // anthropic-java and openai-java write the body after the status: "401: <body>"
    val auth = mapSdk(new RuntimeException("401: " + EchoedCredentials.JsonError))
    auth shouldBe an[AuthenticationError]
    auth.message should include("[REDACTED]")
    EchoedCredentials.leaked(auth.message) shouldBe empty
  }

  it should "map a message naming HTTP status 429 to RateLimitError" in {
    rateLimited.foreach { message =>
      mapSdk(new RuntimeException(message)) match {
        case e: RateLimitError =>
          e.provider shouldBe ProviderId("unknown")
          e.message shouldBe s"Rate limited by unknown: $message"
          e.isRetryable shouldBe true
        case other => fail(s"expected a RateLimitError for '$message', got $other")
      }
    }
  }

  it should "prefer authentication when a message names both statuses" in {
    mapSdk(new RuntimeException("HTTP 429 Too Many Requests, then HTTP 401 Unauthorized")) shouldBe
      a[AuthenticationError]
  }

  it should "name the provider it was given, and redact the message a RateLimitError keeps" in {
    SdkErrorMapper(new RuntimeException("HTTP 401 Unauthorized"), ProviderId("openai")).message shouldBe
      "Authentication failed for openai: HTTP 401 Unauthorized"
    val limited = SdkErrorMapper(new RuntimeException("429: " + EchoedCredentials.JsonError), ProviderId("anthropic"))
    limited shouldBe a[RateLimitError]
    limited.message should startWith("Rate limited by anthropic: 429: ")
    EchoedCredentials.leaked(limited.message) shouldBe empty
  }

  it should "leave what Safety.fromThrowable classifies by type as it is" in {
    val refused = new java.net.ConnectException("HTTP 401 Unauthorized")
    mapSdk(refused) shouldBe Safety.fromThrowable(refused)
    mapSdk(refused) shouldBe a[NetworkError]
  }

  "Safety.safely" should "not read a status out of a message: the same exceptions are UnknownErrors" in {
    Safety.safely(throw new IllegalStateException("request 1700401234 timed out")).left.toOption.get shouldBe
      an[UnknownError]
    Safety.safely(throw new IllegalStateException("HTTP 429 Too Many Requests")).left.toOption.get shouldBe
      an[UnknownError]
    Safety.safely(throw new IllegalStateException("HTTP 401 Unauthorized")).left.toOption.get shouldBe
      an[UnknownError]
  }

  // Inputs on which the patterns of d48da248 backtracked quadratically (#1669 review): seconds at 20k-40k.
  private def adversarial(size: Int): Seq[(String, String)] = Seq(
    "status + spaces + x"   -> ("status" + " " * size + "x"),
    "status + newlines"     -> ("status" + "\n" * size),
    "http + spaces"         -> ("http" + " " * size),
    "HTTP error + spaces"   -> ("HTTP error" + " " * size + "x"),
    "status_ + separators"  -> ("status" + "_ -" * (size / 3) + "x"),
    "401 + spaces"          -> ("401" + " " * size),
    "429 + spaces + too"    -> ("429" + " " * size + "too"),
    "repeated status words" -> ("status " * (size / 7)),
    "Error: prefix"         -> ("Error: " * (size / 7) + "401")
  )

  // Timing asserts how the cost scales, not an absolute time a slow runner can exceed (#1709): see LinearTime.
  it should "map a message shaped to make the patterns backtrack in linear time" taggedAs PerformanceTest in {
    // The mapper runs the patterns over a message's head and tail only, which bounds even a quadratic
    // pattern here, but it redacts the whole message, so its cost grows linearly with the message. The
    // patterns' own linearity is checked over the whole input by the next test.
    def mapped(t: Throwable): Unit = mapSdk(t) shouldBe an[UnknownError]
    adversarial(Adversarial / 8).zip(adversarial(Adversarial / 2)).foreach { case ((name, small), (_, large)) =>
      LinearTime.assertLinear(name, new RuntimeException(small), new RuntimeException(large))(mapped)
    }
  }

  it should "scan an entire adversarial message with each pattern in linear time, cap aside" taggedAs PerformanceTest in {
    // The mapper scans only a message's head and tail; this checks the patterns themselves, over the whole input.
    def scan(pattern: java.util.regex.Pattern)(message: String): Unit = {
      val matcher = pattern.matcher(message)
      while (matcher.find()) ()
    }
    for {
      ((name, small), (_, large)) <- adversarial(ScalingSize).zip(adversarial(4 * ScalingSize))
      pattern                     <- SdkErrorMapper.StatusPatterns
    } LinearTime.assertLinear(s"$name, ${pattern.pattern}", small, large)(scan(pattern))
  }

  // The two scaling tests above are PerformanceTest, run by `sbt testPerformance`; this one stays in `sbt test`: each
  // adversarial message at a megabyte, mapped and scanned whole by each pattern, under a generous hang guard.
  it should "map, and scan with each pattern, every megabyte adversarial message inside the hang guard" in {
    def scan(pattern: java.util.regex.Pattern)(message: String): Unit = {
      val matcher = pattern.matcher(message)
      while (matcher.find()) ()
    }
    adversarial(Megabyte).foreach { case (name, message) =>
      message.length should be >= 990000
      LinearTime.timed(name, LinearTime.MegabyteHangGuard)(
        mapSdk(new RuntimeException(message)) shouldBe an[UnknownError]
      )
      SdkErrorMapper.StatusPatterns.foreach { pattern =>
        LinearTime.timed(s"$name, ${pattern.pattern}", LinearTime.MegabyteHangGuard)(scan(pattern)(message))
      }
    }
  }

  it should "not overflow a small stack on a long run of exception-name prefixes" in {
    Seq(2000, 10000).foreach { n =>
      val message = "Error: " * n + "401: x"
      val mapped  = SmallStack.run(mapSdk(new RuntimeException(message)), stackBytes = 256L * 1024L)
      withClue(s"$n prefixes: ") {
        mapped.isRight shouldBe true
        mapped.toOption.get shouldBe an[UnknownError]
      }
      // the patterns themselves, over the whole message
      val scanned = SmallStack.run(
        SdkErrorMapper.StatusPatterns.map(_.matcher(message).find()),
        stackBytes = 256L * 1024L
      )
      withClue(s"$n prefixes, whole message: ")(scanned.isRight shouldBe true)
    }
  }

  it should "classify the SDK shape behind up to eight wrapping exceptions, and no more" in {
    mapSdk(new RuntimeException("Error: " * 8 + "401: x")) shouldBe an[AuthenticationError]
    unknownWithCause(new RuntimeException("Error: " * 9 + "401: x"))
  }

  it should "classify the known false positive: a message that starts with the SDK shape" in {
    // `401: ` and `429: ` leading a message is how openai-java and anthropic-java report a status; nothing
    // else tells it from a number that happens to lead the message, so this is classified (documented).
    mapSdk(new RuntimeException("429: unexpected token")) shouldBe a[RateLimitError]
  }

  it should "scan only a long message's head and tail" in {
    val padding = "x " * 3000
    mapSdk(new RuntimeException("HTTP 401 Unauthorized " + padding)) shouldBe an[AuthenticationError]
    mapSdk(
      new RuntimeException(padding + "(Service: BedrockRuntime, Status Code: 429, Request ID: abc)")
    ) shouldBe a[RateLimitError]
    unknownWithCause(new RuntimeException(padding + "HTTP 401 Unauthorized " + padding))
  }

  it should "not read a word boundary or a message start where the scanned tail begins" in {
    val tailLength = 1024
    // the tail region starts at "429", which is the end of "1429": no word boundary there
    val inNumber = " " * 6000 + "1" + ("429 Too Many Requests" + " " * tailLength).take(tailLength)
    unknownWithCause(new RuntimeException(inNumber))
    // the tail region starts with "429: ", which does not lead the message
    val notLeading = " " * 6000 + ("429: body" + " " * tailLength).take(tailLength)
    unknownWithCause(new RuntimeException(notLeading))
  }
}

object SdkErrorMapperSpec {

  /** The length of each adversarial input: ten times the 20,000 characters that took seconds before. */
  val Adversarial = 200000

  /** The length of each adversarial input of the hang guard, which stays in `sbt test`: a megabyte. */
  val Megabyte = 1000000

  /**
   * The smaller of the two lengths the patterns' scaling is measured at; the larger is four times it,
   * the 20,000 characters that took seconds, so a quadratic pattern still finishes and fails the ratio.
   */
  val ScalingSize = 5000
}
