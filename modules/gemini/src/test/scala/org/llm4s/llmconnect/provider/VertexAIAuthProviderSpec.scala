package org.llm4s.llmconnect.provider

import org.llm4s.error.{ AuthenticationError, LLMError, NetworkError }
import org.llm4s.http.{ HttpResponse, StubbedHttpCalls }
import org.llm4s.security.KnownSecrets
import org.llm4s.types.Result
import org.llm4s.testutil.EchoedCredentials
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import VertexAIAuthProvider._
import scala.concurrent.duration.*

/**
 * Unit tests for [[VertexAIAuthProvider]].
 *
 * All three credential paths are tested by injecting a mock HTTP client and
 * controlling the `envReader` / `fileReader` to simulate different environments
 * without touching the filesystem or real OAuth2 endpoints.
 */
class VertexAIAuthProviderSpec extends AnyFlatSpec with Matchers with MockFactory {

  private val tokenResponseBody = """{"access_token":"ya29.test-token","expires_in":3600}"""

  "VertexAIAuthProvider.getAccessToken()" should "return token from GOOGLE_ACCESS_TOKEN env var" in {
    val mockHttp = stub[StubbedHttpCalls]
    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = {
        case "GOOGLE_ACCESS_TOKEN" => Some("direct-token-from-env")
        case _                     => None
      }
    )

    val result = provider.getAccessToken()

    result.isRight shouldBe true
    result.toOption.get shouldBe "direct-token-from-env"
  }

  it should "cache the token and not call HTTP again" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenResponseBody, Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = _ => None
    )

    val r1 = provider.getAccessToken()
    val r2 = provider.getAccessToken()

    r1.isRight shouldBe true
    r2.isRight shouldBe true
    r1.toOption.get shouldBe r2.toOption.get
  }

  it should "return AuthenticationError on metadata server non-200" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(404, "Not Found", Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = _ => None
    )

    val result = provider.getAccessToken()

    result.isLeft shouldBe true
    result.left.toOption.get shouldBe a[AuthenticationError]
  }

  it should "fetch token from authorized_user credential file via refresh flow" in {
    val credFileContent =
      """{
        |  "type": "authorized_user",
        |  "client_id": "test-client-id",
        |  "client_secret": "test-secret",
        |  "refresh_token": "test-refresh-token"
        |}""".stripMargin

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenResponseBody, Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/path/creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credFileContent)
    )

    val result = provider.getAccessToken()

    result.isRight shouldBe true
    result.toOption.get shouldBe "ya29.test-token"
  }

  it should "return AuthenticationError when refresh token endpoint returns non-200" in {
    val credFileContent =
      """{
        |  "type": "authorized_user",
        |  "client_id": "test-client-id",
        |  "client_secret": "test-secret",
        |  "refresh_token": "test-refresh-token"
        |}""".stripMargin

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(401, "Unauthorized", Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/path/creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credFileContent)
    )

    val result = provider.getAccessToken()

    result.isLeft shouldBe true
    result.left.toOption.get shouldBe a[AuthenticationError]
    result.left.toOption.get.message should include("Token refresh failed")
  }

  it should "read the well-known credential file it is given, and only an existing one (#1939)" in {
    val file = java.nio.file.Files.createTempFile("adc", ".json")
    file.toFile.deleteOnExit()
    {
      val read     = collection.mutable.Buffer.empty[String]
      val mockHttp = stub[StubbedHttpCalls]
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenResponseBody, Map.empty)))
      (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(404, "Not Found", Map.empty)))
      def provider(path: Option[String]) = new VertexAIAuthProvider(
        credentialFilePath = None,
        httpClient = mockHttp,
        envReader = _ => None,
        fileReader = p => {
          read += p; Right("""{"type":"authorized_user","client_id":"i","client_secret":"s","refresh_token":"r"}""")
        },
        wellKnownCredentialPath = path
      )
      provider(Some(file.toString)).getAccessToken().isRight shouldBe true
      read.toList shouldBe List(file.toString)
      provider(Some(file.toString + ".missing")).getAccessToken().isLeft shouldBe true
      provider(None).getAccessToken().isLeft shouldBe true
      read.toList shouldBe List(file.toString)
    }
  }

  it should "redact credentials the token endpoint echoes in its error body (#1674)" in {
    val credFileContent =
      """{"type": "authorized_user", "client_id": "id", "client_secret": "s", "refresh_token": "r"}"""

    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(400, EchoedCredentials.Text, Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/path/creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credFileContent)
    )

    val message = provider.getAccessToken().left.toOption.get.message
    message should include("Token refresh failed")
    message should include("[REDACTED]")
    EchoedCredentials.leaked(message) shouldBe empty
  }

  it should "mask an access token it issued when a later refresh's error body echoes it (#1932)" in KnownSecrets
    .isolated {
      val credFileContent =
        """{"type":"authorized_user","client_id":"test-client-id","client_secret":"test-secret","refresh_token":"test-refresh-token"}"""
      // A shape no pattern heuristic recognises: only its registration can mask it.
      val issued   = "opaqueVertexAccess0001xyz"
      val calls    = new java.util.concurrent.atomic.AtomicInteger(0)
      val mockHttp = stub[StubbedHttpCalls]
      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_, _, _, _) =>
          // expires_in 0: the first token is stale at once, so the next call refreshes
          if (calls.getAndIncrement() == 0)
            Right(HttpResponse(200, s"""{"access_token":"$issued","expires_in":0}""", Map.empty))
          else Right(HttpResponse(400, s"refresh refused; the grant behind $issued was revoked", Map.empty))
        }

      val provider = new VertexAIAuthProvider(
        credentialFilePath = Some("/fake/path/creds.json"),
        httpClient = mockHttp,
        envReader = _ => None,
        fileReader = _ => Right(credFileContent)
      )

      provider.getAccessToken() shouldBe Right(issued)
      val message = provider.getAccessToken().left.toOption.get.message
      message should include("Token refresh failed")
      (message should not).include(issued)
      KnownSecrets.scrub(issued, "[X]") shouldBe "[X]"
    }

  it should "register the refresh token as a configured credential, which is never forgotten (#1932)" in KnownSecrets
    .isolated {
      val credFileContent =
        """{"type":"authorized_user","client_id":"test-client-id","client_secret":"test-secret","refresh_token":"opaqueRefresh0001xyz"}"""
      val mockHttp = stub[StubbedHttpCalls]
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenResponseBody, Map.empty)))
      val provider = new VertexAIAuthProvider(
        credentialFilePath = Some("/fake/path/creds.json"),
        httpClient = mockHttp,
        envReader = _ => None,
        fileReader = _ => Right(credFileContent)
      )

      provider.getAccessToken().isRight shouldBe true
      // a runtime token would be released by its last forget; a configured credential stays registered
      KnownSecrets.forget("opaqueRefresh0001xyz")
      KnownSecrets.scrub("opaqueRefresh0001xyz", "[X]") shouldBe "[X]"
    }

  it should "return AuthenticationError for unsupported credential type" in {
    val credFileContent = """{"type": "external_account"}"""
    val mockHttp        = stub[StubbedHttpCalls]

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/path/creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right(credFileContent)
    )

    val result = provider.getAccessToken()

    result.isLeft shouldBe true
    result.left.toOption.get shouldBe a[AuthenticationError]
    result.left.toOption.get.message should include("Unsupported credential type")
  }

  it should "return error for invalid JSON in credential file" in {
    val mockHttp = stub[StubbedHttpCalls]

    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/path/creds.json"),
      httpClient = mockHttp,
      envReader = _ => None,
      fileReader = _ => Right("{not valid json}")
    )

    val result = provider.getAccessToken()

    result.isLeft shouldBe true
  }

  it should "fall back to metadata server when no credentials are configured" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenResponseBody, Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = _ => None
    )

    val result = provider.getAccessToken()

    result.isRight shouldBe true
    result.toOption.get shouldBe "ya29.test-token"
  }

  it should "return AuthenticationError when metadata server is not available" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(503, "Service Unavailable", Map.empty)))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = _ => None
    )

    val result = provider.getAccessToken()

    result.isLeft shouldBe true
    result.left.toOption.get shouldBe a[AuthenticationError]
  }

  it should "return actionable no-credentials guidance when the metadata host does not resolve" in {
    // Off-GCP the metadata host does not resolve, so the HTTP client reports a NetworkError
    // caused by UnknownHostException. That signals "not on GCP" → the user should get the
    // helpful no-credentials message.
    val mockHttp   = stub[StubbedHttpCalls]
    val unresolved = new java.net.UnknownHostException("metadata.google.internal")
    (mockHttp.onGet _)
      .when(*, *, *, *)
      .returns(Left(NetworkError("unknown host", Some(new java.net.ConnectException("x").initCause(unresolved)), "")))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = _ => None
    )

    val result = provider.getAccessToken()

    result.isLeft shouldBe true
    val err = result.left.toOption.get
    err shouldBe a[AuthenticationError]
    err.message should include("No credentials found")
  }

  it should "preserve a transient metadata-server failure as a recoverable error" in {
    // On GCE/GKE the host resolves but may momentarily time out; that must stay retryable
    // (RecoverableError) rather than being reported as missing credentials.
    val mockHttp = stub[StubbedHttpCalls]
    val timedOut = NetworkError("metadata timeout", Some(new java.net.ConnectException("refused")), "")
    (mockHttp.onGet _).when(*, *, *, *).returns(Left(timedOut))

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = _ => None
    )

    val result = provider.getAccessToken()

    result.isLeft shouldBe true
    val err = result.left.toOption.get
    err shouldBe a[NetworkError]
    err.isRetryable shouldBe true
  }

  it should "fetch only once when racing concurrent callers on a cache miss" in {
    val fetchCount = new java.util.concurrent.atomic.AtomicInteger(0)
    val mockHttp   = stub[StubbedHttpCalls]
    (mockHttp.onGet _)
      .when(*, *, *, *)
      .onCall { (_, _, _, _) =>
        Right {
          fetchCount.incrementAndGet()
          Thread.sleep(50)
          HttpResponse(200, tokenResponseBody, Map.empty)
        }
      }

    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = _ => None
    )

    val threadCount = 8
    val latch       = new java.util.concurrent.CountDownLatch(1)
    val results     = new java.util.concurrent.CopyOnWriteArrayList[Result[String]]()
    val threads = (1 to threadCount).map { _ =>
      val t = new Thread(() => {
        latch.await()
        val _ = results.add(provider.getAccessToken())
      })
      t.start()
      t
    }
    latch.countDown()
    threads.foreach(_.join())

    fetchCount.get() shouldBe 1
    results.forEach(_.isRight shouldBe true)
  }

  // ---- the token's life is measured on the monotonic clock ----

  /** A provider on the metadata server whose clock is `now`, and the number of token requests it has made. */
  private def timed(now: java.util.concurrent.atomic.AtomicLong, expiresIn: Int = 3600) = {
    val fetches  = new java.util.concurrent.atomic.AtomicInteger(0)
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onGet _).when(*, *, *, *).onCall { (_, _, _, _) =>
      fetches.incrementAndGet()
      Right(HttpResponse(200, s"""{"access_token":"ya29.t","expires_in":$expiresIn}""", Map.empty))
    }
    val provider = new VertexAIAuthProvider(credentialFilePath = None, httpClient = mockHttp, envReader = _ => None)
    provider.nanoTime = () => now.get()
    (provider, fetches)
  }

  "A cached token" should "be reused until a minute before its expiry, then fetched again" in {
    val now                 = new java.util.concurrent.atomic.AtomicLong(1000L)
    val (provider, fetches) = timed(now)

    provider.getAccessToken().isRight shouldBe true
    now.addAndGet(3539.seconds.toNanos)
    provider.getAccessToken().isRight shouldBe true
    fetches.get() shouldBe 1

    now.addAndGet(1.second.toNanos) // 3540 s: expires_in 3600 less the 60 s margin
    provider.getAccessToken().isRight shouldBe true
    fetches.get() shouldBe 2
  }

  it should "expire correctly when the monotonic clock wraps around Long.MaxValue" in {
    val now                 = new java.util.concurrent.atomic.AtomicLong(Long.MaxValue - 1.second.toNanos)
    val (provider, fetches) = timed(now)

    provider.getAccessToken().isRight shouldBe true
    // the expiry has already wrapped to a negative number: an unsafe `now >= expiresAt` would refetch here
    provider.getAccessToken().isRight shouldBe true
    fetches.get() shouldBe 1
    now.addAndGet(10.seconds.toNanos) // the reading is now negative
    provider.getAccessToken().isRight shouldBe true
    fetches.get() shouldBe 1

    now.addAndGet(3540.seconds.toNanos)
    provider.getAccessToken().isRight shouldBe true
    fetches.get() shouldBe 2
  }

  it should "be fetched again at once when the service gives it less than a minute of life" in {
    val now                 = new java.util.concurrent.atomic.AtomicLong(0L)
    val (provider, fetches) = timed(now, expiresIn = 30)

    provider.getAccessToken().isRight shouldBe true
    provider.getAccessToken().isRight shouldBe true
    fetches.get() shouldBe 2
  }

  "A GOOGLE_ACCESS_TOKEN" should "be read again after EnvTokenLife, and not before" in {
    val now   = new java.util.concurrent.atomic.AtomicLong(0L)
    val reads = new java.util.concurrent.atomic.AtomicInteger(0)
    val client = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = stub[StubbedHttpCalls],
      envReader = { _ =>
        reads.incrementAndGet(); Some("env-token")
      }
    )
    client.nanoTime = () => now.get()

    client.getAccessToken() shouldBe Right("env-token")
    now.addAndGet(EnvTokenLife.toNanos - 1)
    client.getAccessToken() shouldBe Right("env-token")
    reads.get() shouldBe 1

    now.addAndGet(1)
    client.getAccessToken() shouldBe Right("env-token")
    reads.get() shouldBe 2
  }

  // ---- #3126 ----

  private def userFile =
    """{"type":"authorized_user","client_id":"id","client_secret":"secret","refresh_token":"refresh",
      |"quota_project_id":"billing-project"}""".stripMargin

  "A configured credential file" should "win over GOOGLE_ACCESS_TOKEN in the environment (#3126)" in {
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenResponseBody, Map.empty)))
    val provider = new VertexAIAuthProvider(
      credentialFilePath = Some("/fake/creds.json"),
      httpClient = mockHttp,
      envReader = {
        case "GOOGLE_ACCESS_TOKEN" => Some("someone-elses-token")
        case _                     => None
      },
      fileReader = _ => Right(userFile)
    )
    provider.getAccessToken() shouldBe Right("ya29.test-token")
    provider.quotaProject shouldBe Some("billing-project")
  }

  "GOOGLE_ACCESS_TOKEN" should "win over Application Default Credentials, for a finite time" in {
    val mockHttp = stub[StubbedHttpCalls]
    val provider = new VertexAIAuthProvider(
      credentialFilePath = None,
      httpClient = mockHttp,
      envReader = {
        case "GOOGLE_ACCESS_TOKEN"            => Some("env-token")
        case "GOOGLE_APPLICATION_CREDENTIALS" => Some("/adc.json")
        case _                                => None
      },
      fileReader = _ => fail("ADC must not be read while GOOGLE_ACCESS_TOKEN is set")
    )
    provider.getAccessToken() shouldBe Right("env-token")
    provider.quotaProject shouldBe None
    EnvTokenLife should be < 1.hour
  }

  "A malformed credential file" should "be an AuthenticationError naming the missing field, not an exception" in {
    val cases = Seq(
      """{"type":"authorized_user","client_id":"id","client_secret":"s"}"""                    -> "refresh_token",
      """{"type":"authorized_user","client_id":"id","refresh_token":42,"client_secret":"s"}""" -> "refresh_token",
      """{"type":"service_account","client_email":"sa@example.iam.gserviceaccount.com"}"""     -> "private_key",
      """{"type":"service_account","private_key":"-----BEGIN PRIVATE KEY-----"}"""             -> "client_email"
    )
    cases.foreach { (content, field) =>
      val provider = new VertexAIAuthProvider(
        credentialFilePath = Some("/fake/creds.json"),
        httpClient = stub[StubbedHttpCalls],
        envReader = _ => None,
        fileReader = _ => Right(content)
      )
      withClue(content) {
        provider.getAccessToken() match {
          case Left(e: AuthenticationError) => e.message should include(s"'$field'")
          case other                        => fail(s"expected an AuthenticationError, got $other")
        }
      }
    }
  }

  "invalidate" should "drop the cached token it names, and only that one" in {
    val mockHttp = stub[StubbedHttpCalls]
    val fetches  = new java.util.concurrent.atomic.AtomicInteger(0)
    (mockHttp.onGet _).when(*, *, *, *).onCall { (_, _, _, _) =>
      val token = if (fetches.getAndIncrement() == 0) "first" else "second"
      Right(HttpResponse(200, s"""{"access_token":"$token","expires_in":3600}""", Map.empty))
    }
    val provider = new VertexAIAuthProvider(credentialFilePath = None, httpClient = mockHttp, envReader = _ => None)
    provider.getAccessToken() shouldBe Right("first")
    provider.invalidate("not-the-cached-one")
    provider.getAccessToken() shouldBe Right("first")
    provider.invalidate("first")
    provider.getAccessToken() shouldBe Right("second")
  }
}
