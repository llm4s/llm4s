package org.llm4s.llmconnect.smoke

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.security.Secret
import org.llm4s.error.AuthenticationError
import org.llm4s.it.Tier
import org.llm4s.it.tags.Cloud
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.config.{ ContextWindowResolver, ZaiConfig }
import org.llm4s.llmconnect.model.{
  Completion,
  CompletionOptions,
  Conversation,
  ReasoningEffort,
  RequestOption,
  ResponseFormat,
  StreamedChunk,
  Thinking,
  UserMessage
}
import org.llm4s.llmconnect.provider.ZaiClient
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Cloud smoke tests for Z.ai (Zai).
 *
 * These tests live in the dedicated integration-test module so default `sbt test`
 * stays fast. Run them with `sbt testSmoke`.
 *
 * Requires: `ZAI_API_KEY` environment variable.
 * Tier: `@Cloud` - `sbt testSmoke`.
 *
 * Z.ai sends message text as arrays of typed parts and may return either shape; the
 * shared `llm4s-openai-compatible` client handles both. Assertions are structural and
 * generated text is never compared.
 */
@Cloud
class ZaiSmokeSpec extends AnyFlatSpec with Matchers with EitherValues with ProviderSmokeContract {

  private given mrs: ModelRegistryService = ModelRegistryService.default().toOption.get
  private given ContextWindowResolver     = ContextWindowResolver(mrs)

  private val apiKey: Option[String] = Option(System.getenv("ZAI_API_KEY")).filter(_.nonEmpty)

  // api.z.ai's free flash model (listed in the model registry as `zai/glm-4.5-flash`).
  // `GLM-4-Flash` is a bigmodel.cn name that api.z.ai does not serve.
  private val DefaultModel = "glm-4.5-flash"

  // a model that takes `reasoning_effort` (#3066): the default model takes only `thinking.type`
  private val EffortModel = "glm-5.2"

  private def config(key: String, model: String = DefaultModel): ZaiConfig =
    ZaiConfig
      .fromValues(
        modelName = ModelName(model),
        apiKey = Secret(key),
        baseUrl = ZaiConfig.DEFAULT_BASE_URL
      )
      .value

  private def conversation: Conversation = Conversation(Seq(UserMessage("Say hi in one word")))

  // GLM-4.5 models reason before answering by default and the reasoning counts against the
  // budget, so leave room for it: 16 tokens could be spent entirely on thinking.
  private val options: CompletionOptions = CompletionOptions(maxTokens = Some(512))

  "Zai" should "complete a basic request" in {
    Tier.require(apiKey.isDefined, "ZAI_API_KEY not set")

    val client     = ZaiClient(config(apiKey.get)).value
    val completion = client.complete(conversation, options).value

    completion.usage shouldBe defined
    completion.usage.get.promptTokens should be > 0
    completion.usage.get.completionTokens should be > 0
  }

  it should "stream a response" in {
    Tier.require(apiKey.isDefined, "ZAI_API_KEY not set")

    val client = ZaiClient(config(apiKey.get)).value
    val chunks = scala.collection.mutable.ListBuffer.empty[StreamedChunk]
    val result = client.streamComplete(conversation, options)(c => chunks += c).value

    // The first delta carries `content: ""`, so `isDefined` alone passes for a stream with no
    // payload; require real text or reasoning text, and that the text is what the call returned.
    chunks.exists(c => c.contentDelta.exists(_.nonEmpty) || c.thinkingDelta.exists(_.nonEmpty)) shouldBe true
    chunks.flatMap(_.contentDelta).mkString shouldBe result.content
  }

  it should "return AuthenticationError for invalid key" in {
    val client = ZaiClient(config("invalid-zai-key-for-testing")).value
    val result = client.complete(conversation, options)

    result.swap.value shouldBe an[AuthenticationError]
  }

  // ---- the shared capability contract (issue #1212): see ProviderSmokeContract ----

  /**
   * The contract's checks cap the reply at a few tens of tokens, which GLM-4.5's default thinking could spend
   * entirely, so they run with thinking off: `Thinking.Off` goes to GLM-4.5 as `thinking.type: disabled`
   * (#1691). Everything else is the client's own request. The reasoning check below leaves thinking on.
   */
  final private class ThinkingOff(underlying: LLMClient) extends LLMClient {
    private def off(options: CompletionOptions): CompletionOptions = options.withThinking(Thinking.Off)

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      underlying.complete(conversation, off(options))
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = underlying.streamComplete(conversation, off(options))(onChunk)
    override def contextWindow: Int     = underlying.contextWindow
    override def reserveCompletion: Int = underlying.reserveCompletion
    override def close(): Unit          = underlying.close()
  }

  override protected def providerLabel: String       = "Z.ai"
  override protected def apiKeyEnvVar: String        = "ZAI_API_KEY"
  override protected def contractKey: Option[String] = apiKey
  override protected def contractClient(key: String): Result[LLMClient] =
    ZaiClient(config(key)).map(client => new ThinkingOff(client))
  // GLM-5.2 thinks by default, at the `reasoning_effort` a level sends, and returns it as reasoning_content, which
  // the client reads back as thinking (#3066: the default model covers no `reasoning_effort` family)
  override protected def reasoningSetup: Option[String => Result[ReasoningSetup]] = Some { key =>
    ZaiClient(config(key, EffortModel)).map { client =>
      ReasoningSetup(
        client,
        CompletionOptions(maxTokens = Some(1024)).withReasoning(ReasoningEffort.Low),
        expectsThinkingText = true
      )
    }
  }

  registerCapabilityContract()

  // ---- structured output on a reasoning_effort model (#3066) ----

  "Zai on glm-5.2" should "return JSON fitting the schema, reporting the schema sent as an instruction" in {
    Tier.require(apiKey.isDefined, "ZAI_API_KEY not set")
    val client  = ZaiClient(config(apiKey.get, EffortModel)).value
    val outcome = SmokeChecks.structuredOutput(new ThinkingOff(client))
    val reported = client.complete(
      Conversation(Seq(UserMessage("Report the colour blue and the count 3."))),
      CompletionOptions(maxTokens = Some(64))
        .withThinking(Thinking.Off)
        .withResponseFormat(ResponseFormat.JsonSchema(ujson.Obj("type" -> "object")))
    )
    client.close()
    outcome shouldBe Outcome.Held
    reported.value.adjustments.map(_.option) should contain(RequestOption.ResponseFormat)
  }

  // ---- validate() (#2855) ----
  override protected def validationUnsupported: Option[String] =
    Some("Z.ai documents no model listing or other cheap authenticated request")

  registerValidationContract()
}
