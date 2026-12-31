package org.llm4s.llmconnect.provider

import org.llm4s.config.GeminiConfigKeys
import org.llm4s.config.NamedProviderConfig
import org.llm4s.http.{ HttpResponse, Llm4sHttpClient, StreamingHttpResponse, StubbedHttpCalls }
import org.llm4s.error.CancelledError
import org.llm4s.llmconnect.{ LLMClient, ProviderExchangeLogging }
import org.llm4s.llmconnect.config.{
  ContextWindowResolver,
  EmbeddingProviderConfig,
  ModelDimensionRegistry,
  VertexAIConfig
}
import org.llm4s.llmconnect.spi.{ ProviderConfigContext, ProviderDescriptor, ProviderRegistry }
import org.llm4s.model.ModelRegistryService
import org.llm4s.testkit.LocalProviderTestServer.{ holdOpen, sendJsonResponse, streamThenHold, withServer }
import org.llm4s.testkit.{
  ContentPartCase,
  CredentialsRoundTrip,
  ProviderModuleChecks,
  ProviderTestConfig,
  ToolResultContract
}
import org.llm4s.types.ProviderModelTypes.*
import org.scalamock.scalatest.MockFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.io.{ ByteArrayInputStream, InputStream, InterruptedIOException }
import java.util.concurrent.CountDownLatch
import java.nio.charset.StandardCharsets

/**
 * `llm4s-gemini` registers itself, and what it registers works.
 *
 * These are Gemini's and Vertex AI's rows of core's `BuiltinProvidersSpec`, which left
 * with the providers (#1132), plus the part that only a carved module has to prove: that
 * depending on it is enough - the services entry is found, both descriptors arrive, and
 * the `google` and `vertex` spellings still resolve.
 */
class Llm4sGeminiModuleSpec extends AnyWordSpec with Matchers with MockFactory with ProviderModuleChecks:

  private val registryService         = ProviderModuleChecks.defaultModelRegistry
  private given ModelRegistryService  = registryService
  private given ContextWindowResolver = ContextWindowResolver(registryService)

  /** One SSE data line, standing in for the Gemini API's streaming response. */
  private val geminiSseBody: String =
    """data: {"candidates":[{"content":{"parts":[{"text":"Hi"}]},"finishReason":"STOP"}]}""" + "\n\n"

  /**
   * A `VertexAIClient` whose model calls never answer: the token endpoints answer, but
   * `generateContent` blocks forever, and the stream delivers one event and then blocks. Both
   * block the way a socket read does - until the thread is interrupted.
   */
  private def vertexClientThatStalls(config: VertexAIConfig): VertexAIClient = {
    val tokenBody = """{"access_token":"ya29.test-token","expires_in":3600}"""
    val never     = new CountDownLatch(1)
    val stalling: InputStream = new InputStream {
      private val first = new ByteArrayInputStream(geminiSseBody.getBytes(StandardCharsets.UTF_8))
      // Like a socket: hand over what has arrived, block only when nothing has.
      override def read(): Int =
        first.read() match
          case -1 => stall()
          case b  => b
      override def read(buffer: Array[Byte], offset: Int, length: Int): Int =
        first.read(buffer, offset, length) match
          case -1 => stall()
          case n  => n
      private def stall(): Int =
        CancelledError.catchInterrupt(never.await()) match
          case Left(_) =>
            Thread.currentThread().interrupt()
            throw new InterruptedIOException("interrupted")
          case Right(_) => -1
    }
    val mockHttp = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).onCall { (url, _, _, _) =>
      if url.contains("aiplatform") then
        never.await()
        Right(HttpResponse(200, "{}", Map.empty))
      else Right(HttpResponse(200, tokenBody, Map.empty))
    }
    (mockHttp.onGet _).when(*, *, *, *).returns(Right(HttpResponse(200, tokenBody, Map.empty)))
    (mockHttp.onPostStream _).when(*, *, *, *).returns(Right(StreamingHttpResponse(200, stalling)))
    new VertexAIClient(config, org.llm4s.metrics.MetricsCollector.noop, ProviderExchangeLogging.Disabled, mockHttp)
  }

  /**
   * A `VertexAIClient` whose model calls go to the stub server at `baseUrl`: Vertex AI's base URL cannot be
   * configured, so its HTTP client forwards them, and answers the token endpoints itself.
   */
  private val vertexGets = new java.util.concurrent.ConcurrentLinkedQueue[(String, String)]()

  private def vertexClientAt(baseUrl: String): VertexAIClient = {
    val tokenBody = """{"access_token":"ya29.test-token","expires_in":3600}"""
    val real      = Llm4sHttpClient.create()
    val mockHttp  = stub[StubbedHttpCalls]
    (mockHttp.onPost _).when(*, *, *, *).onCall { (url, headers, body, timeout) =>
      if url.contains("aiplatform") then real.post(s"$baseUrl/vertex", headers, body, timeout)
      else Right(HttpResponse(200, tokenBody, Map.empty))
    }
    (mockHttp.onGet _).when(*, *, *, *).onCall { (url, headers, params, timeout) =>
      if url.contains("aiplatform") then
        vertexGets.add(url -> headers.getOrElse("Authorization", ""))
        real.get(s"$baseUrl/vertex", headers, params, timeout)
      else Right(HttpResponse(200, tokenBody, Map.empty))
    }
    (mockHttp.onPostStream _).when(*, *, *, *).onCall { (_, headers, body, timeout) =>
      real.postStream(s"$baseUrl/vertex", headers, body, timeout)
    }
    new VertexAIClient(
      vertexConfig,
      org.llm4s.metrics.MetricsCollector.noop,
      ProviderExchangeLogging.Disabled,
      mockHttp
    )
  }

  private val geminiReply =
    """{"candidates":[{"content":{"parts":[{"text":"ok"}],"role":"model"},"finishReason":"STOP"}]}"""

  /** What both clients send: everything but media in a tool result and another provider's file. */
  // generateContent fetches no arbitrary web URL, so the contract's https URLs are refused
  private val geminiParts = Seq(
    ContentPartCase.UserImageInline,
    ContentPartCase.UserImageFile,
    ContentPartCase.UserPdfInline,
    ContentPartCase.UserPdfFile,
    ContentPartCase.UserTextDocumentInline,
    ContentPartCase.UserAudioInline,
    ContentPartCase.UserAudioFile
  )

  // Vertex AI takes Cloud Storage references only: the contract's https URLs and provider files are refused
  private val vertexParts =
    Seq(
      ContentPartCase.UserImageInline,
      ContentPartCase.UserPdfInline,
      ContentPartCase.UserTextDocumentInline,
      ContentPartCase.UserAudioInline
    )

  private def vertexConfig: VertexAIConfig =
    VertexAIProvider.buildConfig(
      section(VertexAIProvider).withApiKey(None),
      ProviderConfigContext.of("test-instance")
    ) match
      case Right(c: VertexAIConfig) => c
      case other                    => fail(s"expected a VertexAIConfig, got $other")

  private def geminiClientAt(baseUrl: String): LLMClient =
    assertBuildsClient(GeminiProvider, section(GeminiProvider).withBaseUrl(Some(BaseUrl(baseUrl))))

  /**
   * `ToolResultContract.cases` in Gemini's wire format, which `assertOneToolResultPerCall` does not read (#3124): every
   * model turn's `functionCall`s are answered by the next content, a `user` one, with one `functionResponse` per call
   * in call order, named for it; and every call and result of the conversation is sent natively.
   */
  private def assertGeminiToolResults(clientAt: String => LLMClient): Unit =
    ToolResultContract.cases.foreach { c =>
      val seen = new java.util.concurrent.atomic.AtomicReference[ujson.Value](ujson.Null)
      withServer("/") { exchange =>
        seen.set(ujson.read(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)))
        sendJsonResponse(exchange, 200, geminiReply)
      } { baseUrl =>
        val client = clientAt(baseUrl)
        withClue(c.name)(client.complete(c.conversation).isRight shouldBe true)
        client.close()
      }
      val contents = seen.get()("contents").arr.toVector
      def parts(i: Int, key: String): Vector[ujson.Value] =
        contents(i).obj.get("parts").map(_.arr.toVector).getOrElse(Vector.empty).flatMap(_.obj.get(key))
      val calls     = contents.indices.map(parts(_, "functionCall"))
      val responses = contents.indices.map(parts(_, "functionResponse"))
      withClue(s"'${c.name}': ") {
        contents.indices.foreach { i =>
          if (calls(i).nonEmpty) {
            contents(i)("role").str shouldBe "model"
            (i + 1) should be < contents.size
            contents(i + 1)("role").str shouldBe "user"
            responses(i + 1).map(_("name").str) shouldBe calls(i).map(_("name").str)
          }
          if (responses(i).nonEmpty) calls(i - 1) should not be empty
        }
        calls.map(_.size).sum shouldBe c.toolCalls
        responses.map(_.size).sum shouldBe c.toolResults
      }
    }

  /** Descriptor, the config class it builds, and the client class that config produces. */
  private val expectations: Seq[(ProviderDescriptor, String, String)] = Seq(
    (GeminiProvider, "GeminiConfig", "GeminiClient"),
    (VertexAIProvider, "VertexAIConfig", "VertexAIClient")
  )

  /** A section carrying every field either provider asks for. */
  private def section(descriptor: ProviderDescriptor): NamedProviderConfig =
    NamedProviderConfig(
      provider = descriptor.id,
      model = ModelName("gemini-2.0-flash"),
      baseUrl = descriptor.configSpec.defaultBaseUrl,
      apiKey = Some(ApiKey("test-key")),
      extras = Map(VertexAIProvider.ProjectKey -> "my-gcp-project", VertexAIProvider.LocationKey -> "europe-west4")
    )

  "the llm4s-gemini services entry" should {

    "be discovered, the only supplier of gemini and vertexai, and registrable explicitly" in {
      assertModule(new Llm4sGeminiModule)
    }

    "keep the historical provider spellings" in {
      ProviderRegistry.default.canonicalId("google") shouldBe ProviderId("gemini")
      ProviderRegistry.default.canonicalId("vertex") shouldBe ProviderId("vertexai")
    }

    "contribute the Vertex AI embedding provider under vertexai and its vertex alias" in {
      new Llm4sGeminiModule().embeddingProviders shouldBe Seq(VertexAIEmbeddingProvider)
      ProviderRegistry.default.canonicalEmbeddingId("vertex") shouldBe ProviderId("vertexai")
    }
  }

  "the llm4s-gemini providers" should {

    "build their own config from a config section" in {
      expectations.foreach { (descriptor, configClass, _) =>
        descriptor.buildConfig(section(descriptor), ProviderConfigContext.of("test-instance")) match
          case Right(config) => config.getClass.getSimpleName shouldBe configClass
          case Left(error)   => fail(s"${descriptor.id.asString} failed to build a config: ${error.message}")
      }
    }

    "build their own client from the config they produced" in {
      expectations.foreach { (descriptor, _, clientClass) =>
        assertBuildsClient(descriptor, section(descriptor)).getClass.getSimpleName shouldBe clientClass
      }
    }

    "refuse a config belonging to another provider" in {
      expectations.foreach((descriptor, _, _) => assertRefusesForeignConfig(descriptor))
    }

    "send complete and streamComplete through a supplied HTTP client, and leave it open (#2341)" in {
      assertUsesSuppliedHttpClient(GeminiProvider, section(GeminiProvider))
      // Vertex's `apiKey` is a credential-file path; with none, its token comes from the metadata server, through the
      // supplied client too.
      assertUsesSuppliedHttpClient(VertexAIProvider, section(VertexAIProvider).withApiKey(None))
    }

    "declare a model lister for Gemini only" in {
      GeminiProvider.modelLister shouldBe defined
      VertexAIProvider.modelLister shouldBe None
    }
  }

  "a client built by the gemini descriptor" should {

    "send text, images and documents in a user message, and refuse media in a tool result" in {
      // a provider's 400 or 413 - a vendor limit llm4s leaves to it - is a typed error with its message
      assertProviderRejectionIsTyped((exchange, status, message) =>
        sendJsonResponse(
          exchange,
          status,
          ujson
            .Obj("error" -> ujson.Obj("code" -> status, "message" -> message, "status" -> "INVALID_ARGUMENT"))
            .render()
        )
      )(geminiClientAt)
      assertContentParts("gemini", sendJsonResponse(_, 200, geminiReply))(geminiParts*)(geminiClientAt)
    }

    "report how each reply ended, on complete and on a stream alike, and really stream (RFC 0009)" in {
      assertModelCallContract(GeminiContractFixtures.replies)(geminiClientAt)
    }

    "send exactly one tool result per call, a parallel batch in one turn (#3124)" in {
      assertGeminiToolResults(geminiClientAt)
    }

    "validate by looking its model up with the key (#2830)" in {
      def geminiError(exchange: com.sun.net.httpserver.HttpExchange, status: Int, message: String): Unit =
        sendJsonResponse(
          exchange,
          status,
          ujson.Obj("error" -> ujson.Obj("code" -> status, "message" -> message, "status" -> "ERROR")).render()
        )
      assertValidates(sendJsonResponse(_, 200, """{"name":"models/test-model"}"""), geminiError)(geminiClientAt)

      val seen = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      withServer("/") { exchange =>
        seen.add(s"${exchange.getRequestMethod} ${exchange.getRequestURI.getPath}")
        geminiError(exchange, 404, "models/nope is not found")
      } { baseUrl =>
        val client = geminiClientAt(baseUrl)
        client.validate() should matchPattern {
          case Left(error: org.llm4s.error.ModelNotFoundError) if error.httpStatus.contains(404) =>
        }
        client.close()
      }
      val model = section(GeminiProvider).model.asString
      // under the API version the config adds to the base URL, as a completion's request is
      seen.toArray.toSeq shouldBe Seq(s"GET /v1beta/models/$model")
    }

    "return CancelledError when a call is interrupted" in {
      withServer("/")(holdOpen)(baseUrl => assertCancelsWhenInterrupted(geminiClientAt(baseUrl)))
    }

    "return CancelledError when a stream is interrupted after its first event" in {
      withServer("/")(streamThenHold(_, geminiSseBody)) { baseUrl =>
        assertCancelsStreamWhenInterrupted(geminiClientAt(baseUrl))
      }
    }
  }

  "a client built by the vertexai descriptor" should {

    "send text, images and documents in a user message, and refuse media in a tool result" in {
      assertProviderRejectionIsTyped((exchange, status, message) =>
        sendJsonResponse(
          exchange,
          status,
          ujson
            .Obj("error" -> ujson.Obj("code" -> status, "message" -> message, "status" -> "INVALID_ARGUMENT"))
            .render()
        )
      )(vertexClientAt)
      assertContentParts("vertexai", sendJsonResponse(_, 200, geminiReply))(vertexParts*)(vertexClientAt)
    }

    "report how each reply ended, on complete and on a stream alike, and really stream (RFC 0009)" in {
      assertModelCallContract(GeminiContractFixtures.replies)(vertexClientAt)
    }

    "send exactly one tool result per call, a parallel batch in one turn (#3124)" in {
      assertGeminiToolResults(vertexClientAt)
    }

    "validate by getting the publisher model, with the token a completion carries (#2855)" in {
      val found = """{"name":"publishers/google/models/test-model","versionId":"001"}"""
      assertValidates(
        sendJsonResponse(_, 200, found),
        (exchange, status, message) =>
          sendJsonResponse(
            exchange,
            status,
            ujson
              .Obj("error" -> ujson.Obj("code" -> status, "message" -> message, "status" -> "UNAUTHENTICATED"))
              .render()
          )
      )(vertexClientAt)

      vertexGets.clear()
      withServer("/")(sendJsonResponse(_, 200, found)) { baseUrl =>
        val client = vertexClientAt(baseUrl)
        client.validate() shouldBe Right(())
        client.close()
      }
      val location = vertexConfig.location
      vertexGets.toArray.toSeq shouldBe Seq(
        s"https://$location-aiplatform.googleapis.com/v1/publishers/google/models/${vertexConfig.model}" ->
          "Bearer ya29.test-token"
      )
    }

    "return CancelledError when a call is interrupted" in {
      assertCancelsWhenInterrupted(vertexClientThatStalls(vertexConfig))
    }

    "return CancelledError when a stream is interrupted after its first event" in {
      assertCancelsStreamWhenInterrupted(vertexClientThatStalls(vertexConfig))
    }
  }

  "the llm4s-gemini reference.conf" should {

    given ProviderRegistry = ProviderRegistry.default

    "bind GOOGLE_API_KEY and GEMINI_API_KEY to llm4s.credentials.gemini.apiKey" in {
      GeminiProvider.configSpec.apiKeyEnv shouldBe Seq(GeminiConfigKeys.GOOGLE_API_KEY, GeminiConfigKeys.GEMINI_API_KEY)
      assertCredentialBindings(GeminiProvider)
    }

    "prefer GOOGLE_API_KEY when both are set, as Google's SDKs do" in {
      CredentialsRoundTrip.chatSectionKey(
        "gemini",
        Map("GOOGLE_API_KEY" -> "from-google", "GEMINI_API_KEY" -> "from-gemini")
      ) shouldBe Right(Some("from-google"))
    }

    "give the google alias the gemini key" in {
      CredentialsRoundTrip.chatSectionKey("google", Map("GEMINI_API_KEY" -> "from-gemini")) shouldBe
        Right(Some("from-gemini"))
    }

    "bind nothing for Vertex AI, which authenticates with OAuth2" in {
      VertexAIProvider.configSpec.apiKeyEnv shouldBe empty
      CredentialsRoundTrip.chatSectionKey(
        "vertexai",
        Map("GOOGLE_API_KEY" -> "k", "GEMINI_API_KEY" -> "k"),
        """project = "p""""
      ) shouldBe Right(None)
    }

    "bind nothing for Vertex AI embeddings, which authenticate with OAuth2" in {
      VertexAIEmbeddingProvider.configSpec.apiKeyEnv shouldBe empty
      assertEmbeddingCredentialBindings(VertexAIEmbeddingProvider, ModelName("text-embedding-005"))
    }
  }

  "the vertexai embedding descriptor" should {

    given ProviderRegistry = ProviderRegistry.default

    "round-trip its configuration through EmbeddingsConfigLoader and build a provider" in {
      val config = ProviderTestConfig
        .loadEmbeddings(
          """|llm4s.embeddings.model = "vertexai/text-embedding-005"
             |llm4s.embeddings.vertexai {
             |  project = "my-gcp-project"
             |  location = "europe-west4"
             |  outputDimensionality = 512
             |}""".stripMargin,
          Map("GOOGLE_API_KEY" -> "ignored-for-vertex", "GEMINI_API_KEY" -> "ignored-for-vertex")
        )
        .fold(error => fail(error.message), identity)

      config.providerId shouldBe ProviderId("vertexai")
      config.model shouldBe ModelName("text-embedding-005")
      config.baseUrl.asUrl shouldBe "https://europe-west4-aiplatform.googleapis.com/v1"
      config.apiKey shouldBe None
      config.extra(VertexAIEmbeddingProvider.ProjectKey) shouldBe Some("my-gcp-project")
      config.extra(VertexAIEmbeddingProvider.LocationKey) shouldBe Some("europe-west4")
      config.extra(VertexAIEmbeddingProvider.OutputDimensionalityKey) shouldBe Some("512")
      assertBuildsEmbeddingProvider(VertexAIEmbeddingProvider, config)
    }

    "send its requests through the HTTP client a caller supplies, and leave it open (#2811)" in {
      assertEmbeddingUsesSuppliedHttpClient(
        VertexAIEmbeddingProvider,
        EmbeddingProviderConfig(
          providerId = ProviderId("vertexai"),
          baseUrl = BaseUrl("https://us-central1-aiplatform.googleapis.com/v1"),
          model = ModelName("text-embedding-005"),
          extras = Map(VertexAIEmbeddingProvider.ProjectKey -> "my-gcp-project")
        )
      )
    }

    "answer known model dimensions through ModelDimensionRegistry" in {
      ModelDimensionRegistry.dimension(ProviderId("vertexai"), ModelName("gemini-embedding-001")) shouldBe Right(3072)
      ModelDimensionRegistry.dimension(ProviderId("vertexai"), ModelName("text-embedding-005")) shouldBe Right(768)
      ModelDimensionRegistry.dimension(ProviderId("vertexai"), ModelName("text-multilingual-embedding-002")) shouldBe
        Right(768)
      VertexAIEmbeddingProvider.modelDimensions.values.foreach(_ should be > 0)
    }
  }
