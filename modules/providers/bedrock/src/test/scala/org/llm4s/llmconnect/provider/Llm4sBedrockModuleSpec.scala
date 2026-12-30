package org.llm4s.llmconnect.provider

import org.llm4s.security.Secret
import org.llm4s.config.BedrockConfigKeys.*
import org.llm4s.config.NamedProviderConfig
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.config.{ BedrockConfig, BedrockCredentials, ModelDimensionRegistry }
import org.llm4s.llmconnect.provider.BedrockTestSupport.*
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.testkit.LocalProviderTestServer.{ holdOpen, sendJsonResponse, withServer }
import org.llm4s.testkit.{ ProviderModuleChecks, ProviderTestConfig }
import org.llm4s.types.ProviderModelTypes.*
import org.scalatest.OptionValues.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * `llm4s-bedrock` registers itself, and what it registers works: the services entry is found, the
 * descriptor arrives, nothing else supplies `bedrock`, and a section builds a client that streams
 * and honours cancellation. The checks are `llm4s-provider-testkit`'s, the ones a provider module
 * outside this repository uses.
 */
class Llm4sBedrockModuleSpec extends AnyWordSpec with Matchers with ProviderModuleChecks:

  private val section: NamedProviderConfig =
    NamedProviderConfig(
      provider = BedrockProvider.id,
      model = ModelName("anthropic.claude-3-5-sonnet-20241022-v2:0"),
      baseUrl = None,
      apiKey = None
    ).withExtras(Map(REGION_KEY -> "eu-west-1"))

  private def clientAt(url: String): LLMClient =
    assertBuildsClient(
      BedrockProvider,
      section
        .withBaseUrl(Some(BaseUrl(url)))
        .withExtras(
          Map(REGION_KEY -> "us-east-1", ACCESS_KEY_ID_KEY -> "AKIDEXAMPLE", SECRET_ACCESS_KEY_KEY -> "secret")
        )
    )

  "the llm4s-bedrock services entry" should {

    "be discovered, the only supplier of bedrock, and registrable explicitly" in {
      assertModule(new Llm4sBedrockModule)
    }

    "contribute the chat provider and the embedding provider under one id" in {
      ProviderRegistry.default.find(ProviderId("bedrock")).value shouldBe BedrockProvider
      ProviderRegistry.default.findEmbedding(ProviderId("bedrock")).value shouldBe BedrockEmbeddingProvider
    }
  }

  "the bedrock embeddings block" should {

    given ProviderRegistry = ProviderRegistry.default

    val titan = """llm4s.embeddings.model = "bedrock/amazon.titan-embed-text-v2:0""""

    def load(hocon: String, env: Map[String, String] = Map.empty) = ProviderTestConfig.loadEmbeddings(hocon, env)

    "need only the model and AWS_REGION, and build the provider" in {
      val config = load(titan, Map(AWS_REGION -> "eu-west-1")).toOption.value
      config.providerId shouldBe ProviderId("bedrock")
      config.model.asString shouldBe "amazon.titan-embed-text-v2:0"
      config.baseUrl.asUrl shouldBe "https://bedrock-runtime.eu-west-1.amazonaws.com"
      config.apiKey shouldBe None
      assertBuildsEmbeddingProvider(BedrockEmbeddingProvider, config)
    }

    "carry every key of the block" in {
      val config = load(
        s"""$titan
           |llm4s.embeddings.bedrock {
           |  region = "us-east-1", baseUrl = "https://vpce.example.com", dimensions = 512, normalize = false
           |  accessKeyId = "AKIDEXAMPLE", secretAccessKey = "hidden-value", sessionToken = "tok", timeouts.request = 30s
           |}""".stripMargin,
        Map(AWS_REGION -> "eu-west-1")
      ).toOption.value
      config.extras shouldBe Map(
        REGION_KEY            -> "us-east-1",
        DIMENSIONS_KEY        -> "512",
        NORMALIZE_KEY         -> "false",
        ACCESS_KEY_ID_KEY     -> "AKIDEXAMPLE",
        SECRET_ACCESS_KEY_KEY -> "hidden-value",
        SESSION_TOKEN_KEY     -> "tok"
      )
      config.baseUrl.asUrl shouldBe "https://vpce.example.com"
      config.timeouts.request.map(_.toSeconds) shouldBe Some(30L)
      (config.toString should not).include("hidden-value")
      assertBuildsEmbeddingProvider(BedrockEmbeddingProvider, config)
    }

    "fail to load without a region, naming the key and the variable" in {
      val message = load(titan).left.toOption.value.message
      message should include("llm4s.embeddings.bedrock.region")
      message should include(AWS_REGION)
    }

    "fail to load, not at the first call, on a setting the model does not take" in {
      val message = load(
        s"$titan\nllm4s.embeddings.bedrock.dimensions = 300",
        Map(AWS_REGION -> "eu-west-1")
      ).left.toOption.value.message
      message should include("llm4s.embeddings.bedrock.dimensions")
    }

    "bind no vendor API key" in {
      BedrockEmbeddingProvider.configSpec.apiKeyEnv shouldBe empty
      BedrockEmbeddingProvider.configSpec.requiresApiKey shouldBe false
    }

    "answer the size of its models through ModelDimensionRegistry, behind an inference profile or an ARN too" in {
      def size(model: String) = ModelDimensionRegistry.dimension(ProviderId("bedrock"), ModelName(model)).toOption
      size("amazon.titan-embed-text-v2:0") shouldBe Some(1024)
      size("cohere.embed-english-v3") shouldBe Some(1024)
      size("cohere.embed-multilingual-v3") shouldBe Some(1024)
      size("cohere.embed-v4:0") shouldBe Some(1536)
      size("eu.cohere.embed-v4:0") shouldBe Some(1536)
      size("arn:aws:bedrock:eu-west-1::foundation-model/amazon.titan-embed-text-v2:0") shouldBe Some(1024)
      // names the provider accepts without the version, in any letter case
      size("cohere.embed-v4") shouldBe Some(1536)
      size("amazon.titan-embed-text-v2") shouldBe Some(1024)
      size("Amazon.Titan-Embed-Text-v2:0") shouldBe Some(1024)
      size("cohere.command-r-v1:0") shouldBe None
    }

    "list its models with the size that dimensionsOf answers" in
      BedrockEmbeddingProvider.modelDimensions.foreach { (model, size) =>
        withClue(model.asString)(BedrockEmbeddingProvider.dimensionsOf(model) shouldBe Some(size))
      }
  }

  "the llm4s-bedrock descriptor" should {

    "declare streaming and tool calling, which the client implements" in {
      BedrockProvider.features.streaming shouldBe true
      BedrockProvider.features.toolCalling shouldBe true
    }

    "require a region and never default one" in {
      BedrockProvider.configSpec.extra(REGION_KEY).value.required shouldBe true
      BedrockProvider.configSpec.extra(REGION_KEY).value.default shouldBe None
    }

    "build a BedrockClient from a section" in {
      assertBuildsClient(BedrockProvider, section).getClass.getSimpleName shouldBe "BedrockClient"
    }

    "refuse a config belonging to another provider" in {
      assertRefusesForeignConfig(BedrockProvider)
    }

    "declare that its SDK ignores a supplied HTTP client (#2341)" in {
      BedrockProvider.features.customHttpClient shouldBe false
    }

    "bind no vendor API key, so its credential round trip is vacuous but must still pass" in {
      BedrockProvider.configSpec.apiKeyEnv shouldBe empty
      assertCredentialBindings(BedrockProvider, extraFields = """region = "us-east-1"""")
    }
  }

  "a bedrock section" should {

    given ProviderRegistry = ProviderRegistry.default

    def load(fields: String, env: Map[String, String] = Map.empty) =
      ProviderTestConfig.loadProvider(
        "claude",
        s"""llm4s.providers.claude { provider = "bedrock", model = "anthropic.claude-3-5-sonnet-20241022-v2:0", $fields }""",
        env
      )

    "load a BedrockConfig with the region, resolving the context window from the model registry" in {
      val config = load("""region = "us-east-1"""").toOption.value.asInstanceOf[BedrockConfig]
      config.region shouldBe "us-east-1"
      config.credentials shouldBe None
      config.contextWindow should be > 8192 // the registry's figure, not the unknown-model default
    }

    "read the region from AWS_REGION when the section binds it" in {
      val config = load("region = ${?AWS_REGION}", Map("AWS_REGION" -> "ap-southeast-2")).toOption.value
        .asInstanceOf[BedrockConfig]
      config.region shouldBe "ap-southeast-2"
    }

    "fail naming the region key and the AWS_REGION binding when no region is set" in {
      val message = load("").left.toOption.value.message
      message should include("region")
      message should include("AWS_REGION")
    }

    "carry explicit credentials with the session token" in {
      val config = load(
        """region = "us-east-1", accessKeyId = "AKIDEXAMPLE", secretAccessKey = "secret", sessionToken = "tok""""
      ).toOption.value.asInstanceOf[BedrockConfig]
      config.credentials shouldBe Some(BedrockCredentials(Secret("AKIDEXAMPLE"), Secret("secret"), Some(Secret("tok"))))
    }

    "carry the endpoint override from baseUrl and the profile" in {
      val config =
        load("""region = "us-east-1", baseUrl = "https://vpce.example.com", profile = "work"""").toOption.value
          .asInstanceOf[BedrockConfig]
      config.endpointUrl shouldBe Some("https://vpce.example.com")
      config.profile shouldBe Some("work")
    }

    "refuse an access key without its secret, a lone session token, and credentials plus a profile" in {
      load("""region = "us-east-1", accessKeyId = "AKIDEXAMPLE"""").left.toOption.value.message should include(
        "together"
      )
      load("""region = "us-east-1", sessionToken = "tok"""").left.toOption.value.message should include(
        SESSION_TOKEN_KEY
      )
      load(
        """region = "us-east-1", accessKeyId = "a", secretAccessKey = "b", profile = "work""""
      ).left.toOption.value.message should include(
        "not both"
      )
    }
  }

  "a client built by the bedrock descriptor" should {

    "report how each reply ended, on complete and on a stream alike, and really stream (RFC 0009)" in {
      assertModelCallContract(BedrockContractFixtures.replies)(clientAt)
    }

    "say that validate() checks nothing: it has no validation request (#2830)" in {
      assertValidationUnsupported(clientAt("http://localhost:1"))
    }

    "return CancelledError when a call is interrupted" in {
      withServer("/")(holdOpen)(url => assertCancelsWhenInterrupted(clientAt(url)))
    }

    "return CancelledError when a stream is interrupted after its first event" in {
      withServer("/")(streamFramesThenHold(_, Seq(textDelta("first")))) { url =>
        assertCancelsStreamWhenInterrupted(clientAt(url))
      }
    }

    "send the content parts Converse takes and refuse the rest before sending" in {
      import org.llm4s.testkit.ContentPartCase.*
      // the contract's URLs are https, which Converse cannot fetch; s3:// is in BedrockContentPartsSpec
      // a provider's 400 or 413 - a vendor limit llm4s leaves to it - is a typed error with its message
      assertProviderRejectionIsTyped { (exchange, status, message) =>
        exchange.getResponseHeaders.add("x-amzn-ErrorType", "ValidationException")
        sendJsonResponse(exchange, status, ujson.Obj("message" -> message).render())
      }(clientAt)
      assertContentParts("bedrock", sendJsonResponse(_, 200, converseResponse("ok")))(
        UserImageInline,
        UserPdfInline,
        UserTextDocumentInline,
        ToolImageInline,
        ToolPdfInline
      )(clientAt)
    }

    "complete a request" in {
      withServer("/")(sendJsonResponse(_, 200, converseResponse("pong"))) { url =>
        clientAt(url)
          .complete(org.llm4s.llmconnect.model.Conversation(Seq(org.llm4s.llmconnect.model.UserMessage("ping"))))
          .toOption
          .value
          .content shouldBe "pong"
      }
    }
  }
