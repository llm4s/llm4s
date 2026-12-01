package org.llm4s.model

import org.llm4s.context.{ ContextConfig, ContextManager, ContextTestFixtures, TokenWindow }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.types.HeadroomPercent
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * `ValidationError(field, reason)` sets `field` and the message `Invalid <field>: <reason>`. Each of these calls passed
 * the reason first, so `field` held the whole sentence and the message read "Invalid <reason>: <field>".
 */
class ValidationErrorFieldSpec extends AnyFlatSpec with Matchers {

  private def validation(result: Either[?, ?]): ValidationError = result match {
    case Left(e: ValidationError) => e
    case other                    => fail(s"expected a ValidationError, got $other")
  }

  /** The error names `field`, and its message is `Invalid <field>: ` and then a reason that mentions `detail`. */
  private def checkOn(result: Either[?, ?], field: String, detail: String) = {
    val e = validation(result)
    e.field shouldBe field
    e.message should startWith(s"Invalid $field: ")
    e.message should include(detail)
  }

  private val noModels = ModelRegistryService.fromModels(Nil)

  "ModelRegistryService" should "report a lookup with no match on the field it looked up" in {
    checkOn(noModels.findByCapability("vision"), "capability", "vision")
    checkOn(noModels.listByMode(ModelMode.Completion), "mode", "completion")
    checkOn(noModels.listByProvider(ProviderId("acme")), "provider", "acme")
    checkOn(noModels.lookup(ProviderId("openai"), ModelName("no-such-model")), "modelId", "openai/no-such-model")
    checkOn(noModels.lookup(ModelName("no-such-model")), "modelId", "no-such-model")
  }

  "ModelMetadata.fromJson" should "report metadata it cannot parse on the field modelId" in {
    checkOn(ModelMetadata.fromJson(ModelName("m"), ujson.Str("not an object")), "modelId", "m")
  }

  "HeadroomPercent.create" should "report a value out of range on the field headroom, saying invalid once" in {
    val e = validation(HeadroomPercent.create(1.5))
    e.field shouldBe "headroom"
    e.message shouldBe "Invalid headroom: must be at least 0.0 and below 1.0, was 1.5"
  }

  "ContextManager.create" should "report a bad config on the setting at fault" in {
    val counter = ContextTestFixtures.createSimpleCounter()
    checkOn(ContextManager.create(counter, ContextConfig.default.withMaxSemanticBlocks(-1)), "maxSemanticBlocks", "-1")
    checkOn(ContextManager.create(counter, ContextConfig.default.withSummaryTokenTarget(0)), "summaryTokenTarget", "0")
  }

  "TokenWindow.trimToBudget" should "report a bad budget or an empty conversation on that argument" in {
    val counter = ContextTestFixtures.createSimpleCounter()
    checkOn(TokenWindow.trimToBudget(ContextTestFixtures.smallConversation, counter, 0), "budget", "positive")
    checkOn(TokenWindow.trimToBudget(Conversation(Seq.empty), counter, 100), "conversation", "empty")
  }
}
