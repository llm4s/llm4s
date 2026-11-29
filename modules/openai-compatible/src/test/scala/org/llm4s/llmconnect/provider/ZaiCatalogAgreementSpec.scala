package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.model.ReasoningEffort
import org.llm4s.model.ModelMetadata
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * #3066: the bundled catalog's `zai/` entries agree with [[ZaiDialect]], which decides what is sent by model-name
 * family and stays the source of truth for the request (the client does not run the `RequestTransformer`, and a
 * configured id such as `GLM-4.7` need not be in the catalog). The entries are patched in `llm4s_model_overrides.json`,
 * so a refreshed snapshot that adds a Z.ai model without its patch fails here.
 */
class ZaiCatalogAgreementSpec extends AnyFlatSpec with Matchers {

  private val zai: List[ModelMetadata] =
    org.llm4s.model.ModelRegistryTestSupport
      .defaultService()
      .listByProvider(ProviderId("zai"))
      .fold(e => fail(e.message), identity)

  private def name(m: ModelMetadata): String = m.modelId.asString.stripPrefix("zai/")

  import ReasoningEffort.*

  "The catalog" should "have Z.ai models" in {
    (zai.map(name) should contain).allOf("glm-4.5-flash", "glm-4.6", "glm-5.2", "glm-5.3")
  }

  it should "say no Z.ai model takes a json_schema response format, which the dialect never sends" in {
    zai.foreach(m => withClue(name(m))(m.capabilities.supportsResponseSchema shouldBe Some(false)))
  }

  it should "give each Z.ai model the reasoning levels and thinking-off its dialect family takes" in {
    zai.foreach { m =>
      val caps = m.capabilities
      withClue(name(m)) {
        ZaiDialect.family(name(m)) match {
          case ZaiDialect.Family.ForcedThinking =>
            caps.supportedReasoningEfforts shouldBe Some(Set(Low, High, Max))
            caps.supportsThinkingOff shouldBe Some(false)
          case ZaiDialect.Family.Effort =>
            caps.supportedReasoningEfforts shouldBe Some(Set(Low, Medium, High, Max))
            caps.supportsThinkingOff shouldBe Some(true)
          case ZaiDialect.Family.Toggle =>
            caps.supportsReasoning shouldBe Some(true)
            caps.supportedReasoningEfforts shouldBe Some(Set.empty)
            caps.supportsThinkingOff shouldBe Some(true)
          case ZaiDialect.Family.Unknown =>
            // the dialect sends no reasoning setting at all
            caps.supportedReasoningEfforts.getOrElse(Set.empty) shouldBe empty
            caps.supportsThinkingOff should not be Some(true)
        }
      }
    }
  }
}
