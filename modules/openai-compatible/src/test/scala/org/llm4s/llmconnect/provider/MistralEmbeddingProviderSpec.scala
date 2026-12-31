package org.llm4s.llmconnect.provider

import org.llm4s.config.OpenAICompatibleConfigKeys
import org.llm4s.error.{ EmbeddingError, NetworkError, RateLimitError }
import org.llm4s.http.{ HttpResponse, MockHttpClient }
import org.llm4s.llmconnect.EmbeddingClientOptions
import org.llm4s.llmconnect.config.{
  EmbeddingModelConfig,
  EmbeddingProviderConfig,
  ModelDimensionRegistry,
  ProviderTimeouts
}
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage, InputPurpose }
import org.llm4s.llmconnect.spi.{ EmbeddingBuildContext, ProviderRegistry }
import org.llm4s.security.{ KnownSecrets, Secret }
import org.llm4s.testkit.{ CredentialEchoChecks, LocalProviderTestServer, ProviderModuleChecks, ProviderTestConfig }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.CopyOnWriteArrayList
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Mistral embeddings (#4498): the request, the answer, the errors, and the configuration. */
class MistralEmbeddingProviderSpec
    extends AnyWordSpec
    with Matchers
    with EitherValues
    with OptionValues
    with ProviderModuleChecks:

  private given ProviderRegistry = ProviderRegistry.default

  private val mistral = ProviderId("mistral")

  private def config(baseUrl: String, model: String = "mistral-embed", key: String = "test-key") =
    EmbeddingProviderConfig(mistral, BaseUrl(baseUrl), ModelName(model), apiKey = Some(Secret(key)))

  private def request(texts: String*): EmbeddingRequest =
    EmbeddingRequest(texts, EmbeddingModelConfig(ModelName("mistral-embed"), 1024))

  /** Two vectors, the second input's first, as the API's `index` allows. */
  private val twoVectors =
    """{"id":"e1","object":"list","model":"mistral-embed",
      |"data":[{"object":"embedding","index":1,"embedding":[0.3,0.4]},{"object":"embedding","index":0,"embedding":[0.1,0.2]}],
      |"usage":{"prompt_tokens":7,"completion_tokens":0,"total_tokens":9}}""".stripMargin

  private def over(http: MockHttpClient): EmbeddingBuildContext =
    EmbeddingBuildContext(EmbeddingClientOptions.default.withHttpClient(http))

  /** What `embed` answers when the API replies `body` with `status`. */
  private def answering(status: Int, body: String, headers: Map[String, Seq[String]] = Map.empty) =
    embeddingVia(new MockHttpClient(HttpResponse(status, body, headers)))

  private def embeddingVia(http: MockHttpClient, cfg: EmbeddingProviderConfig = config("https://api.mistral.ai")) =
    MistralEmbeddingProvider
      .build(cfg, over(http))
      .value
      .embed(request("one", "two"))

  /**
   * Embeds `texts` against a server that answers each with its length, and counts one prompt and two total tokens a
   * text. Returns the response and how many texts each call held.
   */
  private def embedLengths(
    texts: Seq[String],
    usageIn: Int => Boolean = _ => true,
    failingCall: Option[Int] = None
  ): (Result[EmbeddingResponse], Seq[Int]) = {
    val sizes    = new CopyOnWriteArrayList[Int]()
    var response = Option.empty[Result[EmbeddingResponse]]
    LocalProviderTestServer.withServer("/") { exchange =>
      val sent = ujson.read(new String(exchange.getRequestBody.readAllBytes(), "UTF-8"))("input").arr.map(_.str)
      val size = sent.size
      sizes.add(size)
      if (failingCall.contains(sizes.size))
        LocalProviderTestServer.sendJsonResponse(exchange, 400, """{"message":"Too many tokens in batch"}""")
      else {
        val data = sent.zipWithIndex
          .map((text, i) => s"""{"index":$i,"embedding":[${text.length}]}""")
          .mkString("[", ",", "]")
        val usage =
          if (usageIn(sizes.size)) s""","usage":{"prompt_tokens":$size,"total_tokens":${size * 2}}""" else ""
        LocalProviderTestServer.sendJsonResponse(exchange, 200, s"""{"data":$data$usage}""")
      }
    }(baseUrl => response = Some(MistralEmbeddingProvider.fromConfig(config(baseUrl)).embed(request(texts*))))
    (response.value, sizes.asScala.toSeq)
  }

  "an embedding request" should {

    "go to /v1/embeddings, with the texts in order and the key as a bearer token" in {
      val seen = new CopyOnWriteArrayList[(String, String, String)]()
      LocalProviderTestServer.withServer("/") { exchange =>
        val body = new String(exchange.getRequestBody.readAllBytes(), "UTF-8")
        seen.add((exchange.getRequestURI.getPath, exchange.getRequestHeaders.getFirst("Authorization"), body))
        LocalProviderTestServer.sendJsonResponse(exchange, 200, twoVectors)
      } { baseUrl =>
        val response = MistralEmbeddingProvider.fromConfig(config(baseUrl)).embed(request("one", "two")).value
        response.embeddings shouldBe Seq(Vector(0.1, 0.2), Vector(0.3, 0.4))
        response.usage shouldBe Some(EmbeddingUsage(promptTokens = 7, totalTokens = 9))
        response.metadata shouldBe Map("provider" -> "mistral", "model" -> "mistral-embed", "count" -> "2")
      }
      seen.asScala.map(call => (call._1, call._2)) shouldBe Seq(("/v1/embeddings", "Bearer test-key"))
      ujson.read(seen.get(0)._3) shouldBe ujson.Obj("model" -> "mistral-embed", "input" -> ujson.Arr("one", "two"))
    }

    "go in calls of at most 64 texts and 32,000 characters, a longer text alone" in {
      Seq(
        "64 texts"                  -> Seq.fill(65)("x")                  -> Seq(64, 1),
        "32,000 characters"         -> Seq.fill(64)("x" * 1200)           -> Seq(26, 26, 12),
        "exactly 32,000"            -> Seq.fill(3)("x" * 16000)           -> Seq(2, 1),
        "a longer text"             -> Seq("x", "x" * 40000, "x", "x")    -> Seq(1, 1, 2),
        "longer texts at both ends" -> Seq("x" * 40000, "x", "x" * 40000) -> Seq(1, 1, 1)
      ).foreach { case ((name, texts), sizes) =>
        withClue(name)(embedLengths(texts)._2 shouldBe sizes)
      }
    }

    "keep the order of the vectors and add up the usage of its calls" in {
      val (response, sizes) = embedLengths((1 to 130).map("x" * _))
      sizes shouldBe Seq(64, 64, 2)
      response.value.embeddings shouldBe (1 to 130).map(length => Vector(length.toDouble))
      response.value.usage shouldBe Some(EmbeddingUsage(promptTokens = 130, totalTokens = 260))
      response.value.metadata("count") shouldBe "130"
    }

    "have no usage when one of its calls reports none" in {
      val (response, _) = embedLengths(Seq.fill(130)("x"), usageIn = _ != 2)
      response.value.embeddings should have size 130
      response.value.usage shouldBe None
    }

    "stop at the first call that fails" in {
      val (response, sizes) = embedLengths(Seq.fill(200)("x"), failingCall = Some(2))
      sizes shouldBe Seq(64, 64)
      response.left.value should matchPattern { case e: EmbeddingError if e.code.contains("400") => }
    }

    "send nothing without a text" in {
      val (response, sizes) = embedLengths(Seq.empty)
      sizes shouldBe empty
      response.value.embeddings shouldBe empty
      response.value.usage shouldBe None
    }

    "go to the same address whether the base URL ends in /v1 or not, as chat does" in {
      Seq(
        "https://api.mistral.ai",
        "https://api.mistral.ai/",
        "https://api.mistral.ai/v1",
        "https://api.mistral.ai/v1/"
      )
        .foreach { baseUrl =>
          val http = new MockHttpClient(HttpResponse(200, twoVectors, Map.empty))
          embeddingVia(http, config(baseUrl)).isRight shouldBe true
          withClue(baseUrl)(http.lastUrl shouldBe Some("https://api.mistral.ai/v1/embeddings"))
        }
    }

    "send a query as it sends a document" in {
      val bodies = InputPurpose.values.toSeq.map { purpose =>
        val http = new MockHttpClient(HttpResponse(200, twoVectors, Map.empty))
        MistralEmbeddingProvider
          .build(
            config("https://api.mistral.ai"),
            over(http)
          )
          .value
          .embed(EmbeddingRequest(Seq("one", "two"), EmbeddingModelConfig(ModelName("mistral-embed"), 1024), purpose))
          .isRight shouldBe true
        http.lastBody
      }
      bodies.distinct should have size 1
    }

    "wait as long as timeouts.request says, and two minutes without it" in {
      def timeoutFor(timeouts: ProviderTimeouts): Option[FiniteDuration] =
        val http = new MockHttpClient(HttpResponse(200, twoVectors, Map.empty))
        embeddingVia(http, config("https://api.mistral.ai").withTimeouts(timeouts)).isRight shouldBe true
        http.lastTimeout
      timeoutFor(ProviderTimeouts(request = Some(7.seconds))) shouldBe Some(7.seconds)
      timeoutFor(ProviderTimeouts.default) shouldBe Some(2.minutes)
    }

    "be cancelled when its thread is interrupted" in {
      LocalProviderTestServer.withServer("/")(LocalProviderTestServer.holdOpen) { baseUrl =>
        assertEmbeddingCancelsWhenInterrupted(
          assertBuildsEmbeddingProvider(MistralEmbeddingProvider, config(baseUrl))
        )
      }
    }

    "go through the HTTP client a caller supplies, and leave it open" in {
      assertEmbeddingUsesSuppliedHttpClient(MistralEmbeddingProvider, config("http://localhost:1"))
    }

    "send the key its ApiKeyProvider holds at each request" in {
      assertEmbeddingHonoursApiKeyProvider(
        LocalProviderTestServer.sendJsonResponse(_, 200, """{"data":[{"index":0,"embedding":[0.1,0.2]}]}""")
      ) { (baseUrl, keys) =>
        assertBuildsEmbeddingProvider(MistralEmbeddingProvider, config(baseUrl).withApiKeyProvider(Some(keys)))
      }
    }
  }

  "an embedding answer" should {

    "have no usage when the API reports none" in {
      val response = answering(200, """{"data":[{"index":0,"embedding":[1]},{"index":1,"embedding":[2]}]}""").value
      response.embeddings shouldBe Seq(Vector(1.0), Vector(2.0))
      response.usage shouldBe None
    }

    "be an error when it holds fewer vectors than texts, or is not the API's JSON" in {
      Seq("""{"data":[{"index":0,"embedding":[1]}]}""", """{"object":"list"}""", "<html>").foreach { body =>
        withClue(body) {
          val error = answering(200, body).left.value
          error shouldBe a[EmbeddingError]
          error.message should startWith("Parsing error")
        }
      }
    }

    "be a RateLimitError on 429, with the wait the API asks for" in {
      answering(429, "slow down", Map("retry-after" -> Seq("3"))).left.value shouldBe RateLimitError(mistral, 3.seconds)
      answering(429, "slow down").left.value shouldBe RateLimitError(mistral)
    }

    "keep the status and the API's text of any other failure" in {
      answering(422, """{"message":"input too long"}""").left.value match
        case error: EmbeddingError =>
          error.code shouldBe Some("422")
          error.provider shouldBe mistral
          error.message should include("input too long")
        case other => fail(s"expected an EmbeddingError, not $other")
    }

    "be a NetworkError when the API cannot be reached" in {
      MistralEmbeddingProvider.fromConfig(config("http://localhost:1")).embed(request("one")).left.value shouldBe
        a[NetworkError]
    }

    "not hold a key the API echoes back" in KnownSecrets.isolated {
      val key = "echo-key-0123456789abcdef"
      CredentialEchoChecks.assertNotEchoed(key)(baseUrl =>
        MistralEmbeddingProvider.fromConfig(config(baseUrl, key = key)).embed(request("one"))
      )
    }
  }

  "the mistral embeddings block" should {

    "use the key Mistral chat uses" in {
      MistralEmbeddingProvider.configSpec.apiKeyEnv shouldBe Seq(OpenAICompatibleConfigKeys.MISTRAL_API_KEY)
      assertEmbeddingCredentialBindings(MistralEmbeddingProvider, ModelName("mistral-embed"))
    }

    "need only the model and the key" in {
      val loaded = ProviderTestConfig
        .loadEmbeddings("""llm4s.embeddings.model = "mistral/mistral-embed"""", Map("MISTRAL_API_KEY" -> "k"))
        .value
      loaded.model.asString shouldBe "mistral-embed"
      loaded.baseUrl.asUrl shouldBe "https://api.mistral.ai"
      loaded.apiKey.map(_.reveal) shouldBe Some("k")
      assertBuildsEmbeddingProvider(MistralEmbeddingProvider, loaded)
    }

    "take another address from MISTRAL_EMBEDDING_BASE_URL" in {
      ProviderTestConfig
        .loadEmbeddings(
          """llm4s.embeddings.model = "mistral/codestral-embed"""",
          Map("MISTRAL_API_KEY" -> "k", "MISTRAL_EMBEDDING_BASE_URL" -> "http://proxy.local")
        )
        .value
        .baseUrl
        .asUrl shouldBe "http://proxy.local"
    }

    "fail to load without a key, naming the variable" in {
      ProviderTestConfig
        .loadEmbeddings("""llm4s.embeddings.model = "mistral/mistral-embed"""", Map.empty)
        .left
        .value
        .message should include("MISTRAL_API_KEY")
    }

    "answer the size of its models through ModelDimensionRegistry" in {
      Map("mistral-embed" -> 1024, "codestral-embed" -> 1536, "codestral-embed-2505" -> 1536).foreach { (model, size) =>
        withClue(model)(ModelDimensionRegistry.dimension(mistral, ModelName(model)) shouldBe Right(size))
      }
    }
  }
