package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId, ProviderName }

import org.llm4s.security.{ KnownSecrets, Secret }
import com.sun.net.httpserver.HttpExchange
import org.llm4s.config.Llm4sConfig
import org.llm4s.error.{ AuthenticationError, ConfigurationError, EmbeddingError }
import org.llm4s.llmconnect.auth.AccessTokenProvider
import org.llm4s.llmconnect.config.{
  AzureConfig,
  ContextWindowResolver,
  EmbeddingModelConfig,
  EmbeddingProviderConfig,
  ProviderConfig
}
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, EmbeddingRequest, UserMessage }
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.model.ModelRegistryService
import org.llm4s.testkit.LocalProviderTestServer
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.jdk.CollectionConverters.*

/**
 * Keyless Microsoft Entra ID authentication for Azure OpenAI in `llm4s-openai` (#2274), with no Azure SDK: a section
 * with `authentication = "entra-id"`, and a config or embedding provider given an `AccessTokenProvider`. The
 * `DefaultAzureCredential` side is `llm4s-azure-identity`'s own spec.
 */
class AzureEntraIdSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given mrs: ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()
  private given ContextWindowResolver     = ContextWindowResolver(mrs)
  private given ProviderRegistry          = ProviderRegistry.of(AzureProvider)

  /** Hands out `token-1`, `token-2`, ... - a new one after each `invalidate` of the current one. */
  final private class CountingTokens extends AccessTokenProvider {
    private val issued            = new AtomicInteger(1)
    val invalidated               = new ConcurrentLinkedQueue[String]()
    def current(): Result[Secret] = Right(Secret.unregistered(s"token-${issued.get()}"))
    override def invalidate(rejected: Secret): Unit =
      invalidated.add(rejected.reveal)
      if (rejected.reveal == s"token-${issued.get()}") issued.incrementAndGet(): Unit
  }

  private val hello = Conversation(Seq(UserMessage("hello")))

  private val sharedKey = "llm4s.credentials.azure.apiKey = \"sk-shared\"\n"

  private def section(body: String) =
    s"""llm4s.providers.azure-prod { provider = azure, model = gpt-4o, endpoint = "https://r.openai.azure.com", $body }
       |""".stripMargin

  private def load(hocon: String): Result[ProviderConfig] =
    Llm4sConfig.provider(ConfigSource.string(hocon), ProviderName("azure-prod"))

  private val missingModule = "org.llm4s::llm4s-azure-identity"

  private val embeddingReply = """{"data":[{"embedding":[0.1,0.2]}],"usage":{"prompt_tokens":1,"total_tokens":1}}"""

  "An Azure section with authentication = entra-id" should "need no apiKey, and take no shared key" in {
    // Validation passes - no key is asked for - and building the config reaches Entra ID, which needs
    // llm4s-azure-identity: llm4s-openai alone does not bring the Azure SDK onto the classpath.
    an[ClassNotFoundException] should be thrownBy Class.forName("com.azure.identity.DefaultAzureCredentialBuilder")
    val error = load(section("""authentication = "entra-id"""")).left.value
    error shouldBe a[ConfigurationError]
    error.message should include(missingModule)
    load(sharedKey + section("""authentication = "Entra-ID", clientId = "mi-1"""")).left.value.message should include(
      missingModule
    )
  }

  it should "be refused when it also sets an apiKey" in {
    load(section("""authentication = "entra-id", apiKey = "k"""")).left.value.message should include(
      "sets both apiKey and authentication = \"entra-id\""
    )
  }

  "An Azure section" should "still need a key with the default authentication" in {
    load(section("")).left.value.message should include("AZURE_OPENAI_API_KEY")
    val config = load(sharedKey + section("")).value.asInstanceOf[AzureConfig]
    config.apiKey.reveal shouldBe "sk-shared"
    config.tokenProvider shouldBe None
  }

  it should "refuse an unknown authentication, and a clientId without entra-id" in {
    load(sharedKey + section("""authentication = "oauth"""")).left.value.message should include(
      "must be \"api-key\" or \"entra-id\""
    )
    load(sharedKey + section("""authentication = "API-KEY", clientId = "mi-1"""")).left.value.message should include(
      "clientId applies only with authentication = \"entra-id\""
    )
  }

  "AzureConfig with a token provider" should "send Authorization: Bearer <token> and no api-key header" in {
    val seen = new ConcurrentLinkedQueue[(Option[String], Option[String])]()
    LocalProviderTestServer.withServer("/") { (exchange: HttpExchange) =>
      exchange.getRequestBody.readAllBytes()
      val headers = exchange.getRequestHeaders
      seen.add(Option(headers.getFirst("Authorization")) -> Option(headers.getFirst("api-key")))
      LocalProviderTestServer.sendJsonResponse(exchange, 200, LocalProviderTestServer.openAICompletion("hi", "gpt-4o"))
    } { baseUrl =>
      val tokens = new CountingTokens
      val config = AzureConfig
        .fromTokenProvider(ModelName("my-deploy"), tokens, BaseUrl(baseUrl), AzureConfig.DEFAULT_API_VERSION)
        .value
      config.apiKey.reveal shouldBe ""
      config.toString should include("auth=entra-id")
      val client = OpenAIClient.azure(config).value
      client.complete(hello, CompletionOptions()).value.content shouldBe "hi"
      client.close()
      seen.asScala.toList shouldBe List(Some("Bearer token-1") -> None)
    }
  }

  it should "drop a token the service rejects with a 401, so the next request carries a new one" in {
    val authorizations = new ConcurrentLinkedQueue[String]()
    LocalProviderTestServer.withServer("/") { (exchange: HttpExchange) =>
      exchange.getRequestBody.readAllBytes()
      val authorization = exchange.getRequestHeaders.getFirst("Authorization")
      authorizations.add(authorization)
      if (authorization == "Bearer token-1")
        LocalProviderTestServer.sendJsonResponse(exchange, 401, """{"error":{"message":"expired","code":"401"}}""")
      else
        LocalProviderTestServer.sendJsonResponse(exchange, 200, LocalProviderTestServer.openAICompletion("hi"))
    } { baseUrl =>
      val tokens = new CountingTokens
      val client = OpenAIClient.azure(AzureConfig.keyless(BaseUrl(baseUrl), ModelName("my-deploy"), tokens)).value
      client.complete(hello, CompletionOptions()).left.value shouldBe an[AuthenticationError]
      client.complete(hello, CompletionOptions()).value.content shouldBe "hi"
      client.close()
      tokens.invalidated.asScala.toList shouldBe List("token-1")
      authorizations.asScala.toList shouldBe List("Bearer token-1", "Bearer token-2")
    }
  }

  it should "mask a token from the caller's provider that the service's error echoes bare (#1932)" in KnownSecrets
    .isolated {
      val token = "opaqueEntraToken00001"
      // A plain provider, not a caching one: the client itself must register what it sends.
      val own = new AccessTokenProvider {
        def current(): Result[Secret]                   = Right(Secret.unregistered("opaqueEntraToken00001"))
        override def invalidate(rejected: Secret): Unit = ()
      }
      val authorizations = new ConcurrentLinkedQueue[String]()
      LocalProviderTestServer.withServer("/") { (exchange: HttpExchange) =>
        exchange.getRequestBody.readAllBytes()
        authorizations.add(exchange.getRequestHeaders.getFirst("Authorization"))
        LocalProviderTestServer.sendJsonResponse(
          exchange,
          403,
          s"""{"error":{"message":"request with $token is denied"}}"""
        )
      } { baseUrl =>
        val client  = OpenAIClient.azure(AzureConfig.keyless(BaseUrl(baseUrl), ModelName("my-deploy"), own)).value
        val message = client.complete(hello, CompletionOptions()).left.value.message
        client.close()
        authorizations.asScala.toList shouldBe List(s"Bearer $token")
        message should include("denied")
        (message should not).include(token)
      }
    }

  it should "stream with the bearer token, and drop one a streamed request is refused with" in {
    val authorizations = new ConcurrentLinkedQueue[String]()
    LocalProviderTestServer.withServer("/") { (exchange: HttpExchange) =>
      exchange.getRequestBody.readAllBytes()
      val authorization = exchange.getRequestHeaders.getFirst("Authorization")
      authorizations.add(authorization)
      if (authorization == "Bearer token-1")
        LocalProviderTestServer.sendJsonResponse(exchange, 401, """{"error":{"message":"expired","code":"401"}}""")
      else LocalProviderTestServer.sendSseResponse(exchange, LocalProviderTestServer.openAISseBody(Seq("he", "llo")))
    } { baseUrl =>
      val tokens = new CountingTokens
      val client = OpenAIClient.azure(AzureConfig.keyless(BaseUrl(baseUrl), ModelName("my-deploy"), tokens)).value
      client.streamComplete(hello, CompletionOptions())(_ => ()).isLeft shouldBe true
      client.streamComplete(hello, CompletionOptions())(_ => ()).value.content shouldBe "hello"
      client.close()
      tokens.invalidated.asScala.toList shouldBe List("token-1")
      authorizations.asScala.toList shouldBe List("Bearer token-1", "Bearer token-2")
    }
  }

  it should "return the token provider's failure as it was, before any request" in {
    val requests = new AtomicInteger()
    LocalProviderTestServer.withServer("/") { (exchange: HttpExchange) =>
      requests.incrementAndGet()
      LocalProviderTestServer.sendJsonResponse(exchange, 200, LocalProviderTestServer.openAICompletion("hi"))
    } { baseUrl =>
      val failing = new AccessTokenProvider {
        def current(): Result[Secret] = Left(AuthenticationError(ProviderId("azure"), "no managed identity"))
        override def invalidate(rejected: Secret): Unit = ()
      }
      val client = OpenAIClient.azure(AzureConfig.keyless(BaseUrl(baseUrl), ModelName("my-deploy"), failing)).value
      val error  = client.complete(hello, CompletionOptions()).left.value
      client.close()
      error shouldBe an[AuthenticationError]
      error.message should include("no managed identity")
      requests.get() shouldBe 0
    }
  }

  "AzureConfig.withTokenProvider" should "clear the API key, and None go back to it" in {
    val keyed   = AzureConfig(BaseUrl("https://r.openai.azure.com"), Secret("k"), ModelName("gpt-4o"))
    val tokens  = new CountingTokens
    val keyless = keyed.withTokenProvider(tokens)
    keyless.apiKey.reveal shouldBe ""
    keyless.tokenProvider shouldBe Some(tokens)
    keyless.withTokenProvider(None).tokenProvider shouldBe None
    keyed.toString should include("apiKey=")
    AzureConfig(BaseUrl("e"), Secret("k"), ModelName("m"), "v", 1000, 100, keyed.timeouts).tokenProvider shouldBe None
    AzureConfig(
      BaseUrl("e"),
      Secret("k"),
      ModelName("m"),
      "v",
      1000,
      100,
      keyed.timeouts,
      Some(tokens)
    ).apiKey.reveal shouldBe ""
  }

  "AzureConfig.withApiKeyProvider" should "authenticate one way: it clears the token provider, and a token provider clears it" in {
    val keyed  = AzureConfig(BaseUrl("https://r.openai.azure.com"), Secret("k"), ModelName("gpt-4o"))
    val keys   = org.llm4s.llmconnect.auth.ApiKeyProvider.static(org.llm4s.types.ProviderModelTypes.ApiKey("k2"))
    val tokens = new CountingTokens
    keyed.apiKeyProvider shouldBe None
    val rotating = keyed.withTokenProvider(tokens).withApiKeyProvider(Some(keys))
    rotating.apiKeyProvider shouldBe Some(keys)
    rotating.tokenProvider shouldBe None
    rotating.toString should include("apiKeyProvider=ApiKeyProvider.static(***)")
    rotating.withApiKeyProvider(None).apiKeyProvider shouldBe None
    val entra = rotating.withTokenProvider(tokens)
    entra.apiKeyProvider shouldBe None
    entra.tokenProvider shouldBe Some(tokens)
    entra.withTokenProvider(None).apiKeyProvider shouldBe None
  }

  /** Embeds once against a service that answers each `Authorization` header with `reply`; also gives the headers sent. */
  private def embedOnce(
    provider: EmbeddingProviderConfig => EmbeddingProvider
  )(reply: String => (Int, String)): (Result[Seq[Seq[Double]]], List[String]) = {
    val authorizations = new ConcurrentLinkedQueue[String]()
    val result         = new AtomicReference[Result[Seq[Seq[Double]]]]()
    LocalProviderTestServer.withServer("/openai/v1/embeddings") { (exchange: HttpExchange) =>
      exchange.getRequestBody.readAllBytes()
      val authorization = exchange.getRequestHeaders.getFirst("Authorization")
      authorizations.add(authorization)
      val (status, body) = reply(authorization)
      LocalProviderTestServer.sendJsonResponse(exchange, status, body)
    } { baseUrl =>
      val model = ModelName("my-embedding-deployment")
      val config =
        EmbeddingProviderConfig(ProviderId("openai"), BaseUrl(s"$baseUrl/openai/v1"), model, Some(Secret("sk-static")))
      val request = EmbeddingRequest(Seq("a"), EmbeddingModelConfig(model, 2))
      result.set(provider(config).embed(request).map(_.embeddings))
    }
    (result.get(), authorizations.asScala.toList)
  }

  private def withTokens(tokens: AccessTokenProvider): EmbeddingProviderConfig => EmbeddingProvider =
    OpenAIEmbeddingProvider.fromConfig(_, tokens)

  "OpenAIEmbeddingProvider with a token provider" should "send a request once more with a new token after a 401" in {
    val tokens = new CountingTokens
    val (result, sent) = embedOnce(withTokens(tokens)) {
      case "Bearer token-1" => (401, "{}")
      case _                => (200, embeddingReply)
    }
    result shouldBe Right(Seq(Vector(0.1, 0.2)))
    sent shouldBe List("Bearer token-1", "Bearer token-2")
    tokens.invalidated.asScala.toList shouldBe List("token-1")
  }

  it should "return a second 401, having reported both tokens and sent nothing more" in {
    val tokens         = new CountingTokens
    val (result, sent) = embedOnce(withTokens(tokens))(_ => (401, """{"error":"expired"}"""))
    result.left.value shouldBe a[EmbeddingError]
    result.left.value.code shouldBe Some("401")
    sent shouldBe List("Bearer token-1", "Bearer token-2")
    tokens.invalidated.asScala.toList shouldBe List("token-1", "token-2")
  }

  it should "not repeat a request that failed with another status" in {
    Seq(400, 403, 429, 500).foreach { status =>
      withClue(s"HTTP $status: ") {
        val tokens         = new CountingTokens
        val (result, sent) = embedOnce(withTokens(tokens))(_ => (status, "{}"))
        result.isLeft shouldBe true
        sent shouldBe List("Bearer token-1")
        tokens.invalidated.asScala.toList shouldBe empty
      }
    }
  }

  /** Gives `token-1` once; every later request for a token ends in `refresh`. */
  final private class OneToken(refresh: => Result[Secret]) extends AccessTokenProvider {
    private val asked = new AtomicInteger()
    def current(): Result[Secret] =
      if (asked.incrementAndGet() == 1) Right(Secret.unregistered("token-1")) else refresh
  }

  it should "return the failure to get a new token, thrown or not, without a second request" in {
    val outage         = AuthenticationError(ProviderId("sts"), "token endpoint is down")
    val (result, sent) = embedOnce(withTokens(new OneToken(Left(outage))))(_ => (401, "{}"))
    result shouldBe Left(outage)
    sent shouldBe List("Bearer token-1")

    val (thrown, sentBefore) =
      embedOnce(withTokens(new OneToken(throw new IllegalStateException("no token file"))))(_ => (401, "{}"))
    thrown.left.value shouldBe a[AuthenticationError]
    thrown.left.value.message should include("IllegalStateException")
    sentBefore shouldBe List("Bearer token-1")
  }

  it should "send the request once more when the provider's invalidate throws" in {
    val tokens = new AccessTokenProvider {
      private val asked                               = new AtomicInteger()
      def current(): Result[Secret]                   = Right(Secret.unregistered(s"token-${asked.incrementAndGet()}"))
      override def invalidate(rejected: Secret): Unit = throw new IllegalStateException("not supported")
    }
    val (result, _) = embedOnce(withTokens(tokens)) {
      case "Bearer token-1" => (401, "{}")
      case _                => (200, embeddingReply)
    }
    result shouldBe Right(Seq(Vector(0.1, 0.2)))
  }

  it should "mask both tokens in the error of the second 401" in KnownSecrets.isolated {
    val issued = new AtomicInteger()
    val tokens = new AccessTokenProvider {
      def current(): Result[Secret] = Right(Secret.unregistered(s"opaqueEntraRetry0000${issued.incrementAndGet()}"))
    }
    val (result, _) = embedOnce(withTokens(tokens)) { _ =>
      (401, """{"error":{"message":"opaqueEntraRetry00001 and opaqueEntraRetry00002 are refused"}}""")
    }
    val message = result.left.value.message
    message should include("are refused")
    (message should not).include("opaqueEntraRetry")
  }

  it should "mask the tokens of a request that is answered after newer requests have rotated past them" in KnownSecrets
    .isolated {
      // A new token for each request. The first request is answered only when two newer ones are done, and each
      // error echoes every token sent so far. With a 401 each of the three sends two tokens.
      Seq(403 -> 3, 401 -> 6).foreach { case (status, requests) =>
        withClue(s"HTTP $status: ") {
          val issued = new AtomicInteger()
          val tokens = new AccessTokenProvider {
            def current(): Result[Secret] =
              Right(Secret.unregistered(s"opaqueEntraLate${status}0${issued.incrementAndGet()}"))
          }
          val seen      = new ConcurrentLinkedQueue[String]()
          val firstSent = new CountDownLatch(1)
          val newerDone = new CountDownLatch(1)
          val (result, sent) = embedOnce { config =>
            val provider = withTokens(tokens)(config)
            val request  = EmbeddingRequest(Seq("b"), EmbeddingModelConfig(config.model, 2))
            // Started here because a thread of the server would not see this test's own registry of secrets.
            new Thread(() => {
              firstSent.await()
              (1 to 2).foreach(_ => provider.embed(request))
              newerDone.countDown()
            }).start()
            provider
          } { authorization =>
            seen.add(authorization.stripPrefix("Bearer "))
            if (seen.size == 1) {
              firstSent.countDown()
              newerDone.await(10, TimeUnit.SECONDS)
            }
            (status, s"""{"error":{"message":"refused: ${seen.asScala.mkString(", ")}"}}""")
          }
          sent should have size requests
          val message = result.left.value.message
          message should include("refused")
          Seq(sent.head, sent.last).foreach(own => (message should not).include(own.stripPrefix("Bearer ")))
        }
      }
    }

  it should "mask a token the service's error echoes bare (#1932)" in KnownSecrets.isolated {
    val token = "opaqueEntraEmbed00001"
    val own = new AccessTokenProvider {
      def current(): Result[Secret]                   = Right(Secret.unregistered("opaqueEntraEmbed00001"))
      override def invalidate(rejected: Secret): Unit = ()
    }
    val authorizations = new ConcurrentLinkedQueue[String]()
    LocalProviderTestServer.withServer("/openai/v1/embeddings") { (exchange: HttpExchange) =>
      exchange.getRequestBody.readAllBytes()
      authorizations.add(exchange.getRequestHeaders.getFirst("Authorization"))
      LocalProviderTestServer.sendJsonResponse(
        exchange,
        403,
        s"""{"error":{"message":"request with $token is denied"}}"""
      )
    } { baseUrl =>
      val config = EmbeddingProviderConfig(
        ProviderId("openai"),
        BaseUrl(s"$baseUrl/openai/v1"),
        ModelName("my-embedding-deployment"),
        None
      )
      val provider = OpenAIEmbeddingProvider.fromConfig(config, own)
      val request  = EmbeddingRequest(Seq("a"), EmbeddingModelConfig(ModelName("my-embedding-deployment"), 2))
      val message  = provider.embed(request).left.value.message
      authorizations.asScala.toList shouldBe List(s"Bearer $token")
      message should include("denied")
      (message should not).include(token)
    }
  }

  "OpenAIEmbeddingProvider with an API key" should "not repeat a request refused with a 401" in {
    val (result, sent) = embedOnce(OpenAIEmbeddingProvider.fromConfig)(_ => (401, "{}"))
    result.left.value.code shouldBe Some("401")
    sent shouldBe List("Bearer sk-static")
  }
}
