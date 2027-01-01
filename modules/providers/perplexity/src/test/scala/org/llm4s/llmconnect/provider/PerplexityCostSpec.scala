package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, TokenUsage, UserMessage }
import org.llm4s.model.ModelRegistryTestSupport
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.{ EitherValues, Inspectors }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A completion's `estimatedCost` from Perplexity when the reply does not report one: the model registry lists the
 * models Perplexity serves, its own and others', as `perplexity/model`, at Perplexity's price.
 */
final class PerplexityCostSpec extends AnyFlatSpec with Matchers with EitherValues with Inspectors:
  import PerplexityFixtures.{ *, given }

  private val hello = Conversation(Seq(UserMessage("hello")))
  private val usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)

  // a reply with token counts and no `cost`
  private val reply =
    response(s"[${textMessage("ok")}]", usage = """{"input_tokens":10,"output_tokens":5,"total_tokens":15}""")

  private val http = new StubHttp(respond = _ => ok(reply), stream = _ => sse(delta("ok"), completedEvent(reply)))

  /** The cost on a completion, and on a streamed one. */
  private def costs(model: ModelName): Seq[Option[BigDecimal]] =
    val perplexity = client(http, config(model = model.asString))
    Seq(
      perplexity.complete(hello, CompletionOptions()).value.estimatedCost,
      perplexity.streamComplete(hello, CompletionOptions())(_ => ()).value.estimatedCost
    )

  "a call to Perplexity that reports no cost" should "cost what the registry lists for each perplexity model it prices" in {
    val models = ModelRegistryTestSupport.pricedModels("perplexity", usage)
    models should not be empty
    forEvery(models)((model, cost) => costs(model) shouldBe Seq(Some(cost), Some(cost)))
  }

  it should "have no cost for a model the registry does not list" in {
    costs(ModelName("perplexity/no-such-model")) shouldBe Seq(None, None)
  }
