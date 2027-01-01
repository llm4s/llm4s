package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.llmconnect.provider.BedrockTestSupport.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.model.ModelRegistryTestSupport.priced
import org.llm4s.testkit.LocalProviderTestServer.{ sendJsonResponse, withServer }
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * A completion's `estimatedCost` from Bedrock. The model registry lists most Bedrock models by their bare id and a few
 * only as `bedrock/model`.
 */
final class BedrockCostSpec extends AnyWordSpec with Matchers with EitherValues:

  private given ModelRegistryService = ModelRegistryService.fromModels(
    Seq(
      priced("bedrock/acme.listed-under-bedrock", "bedrock", input = 0.000001, output = 0.000002),
      priced("acme.listed-by-bare-id", "bedrock_converse", input = 0.000003, output = 0.000004)
    )
  )

  /** The cost on a completion (10 and 8 tokens), and on a streamed one (10 and 5). */
  private def costs(model: String): Seq[Option[BigDecimal]] =
    var seen = Seq.empty[Option[BigDecimal]]
    withServer("/") { exchange =>
      if isStreamRequest(exchange) then sendEventStream(exchange, textStream("o", "k"))
      else sendJsonResponse(exchange, 200, converseResponse("ok"))
    } { url =>
      val client = new BedrockClient(config(url, model))
      val hello  = Conversation(Seq(UserMessage("hello")))
      seen = Seq(
        client.complete(hello, CompletionOptions()).value.estimatedCost,
        client.streamComplete(hello, CompletionOptions())(_ => ()).value.estimatedCost
      )
      client.close()
    }
    seen

  "a call to Bedrock" should {

    "cost the price listed under bedrock, which the bare model id does not find" in {
      costs("acme.listed-under-bedrock") shouldBe Seq(Some(BigDecimal("0.000026")), Some(BigDecimal("0.00002")))
    }

    "cost the price listed by the bare model id" in {
      costs("acme.listed-by-bare-id") shouldBe Seq(Some(BigDecimal("0.000062")), Some(BigDecimal("0.00005")))
    }
  }
