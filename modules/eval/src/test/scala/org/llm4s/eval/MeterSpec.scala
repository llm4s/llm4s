package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  Completion,
  CompletionOptions,
  Conversation,
  EmbeddingRequest,
  EmbeddingResponse,
  ModelUsage,
  TokenUsage,
  UsageSummary,
  UserMessage
}
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }

/** `Meter` and `Eval.meter` (docs/design/llm4s-eval.md, "Metering"). */
class MeterSpec extends AnyFlatSpec with Matchers {

  private val m1 = ModelName("m1")
  private val m2 = ModelName("m2")

  private def completion(model: ModelName, usage: Option[TokenUsage], cost: Option[BigDecimal]): Completion =
    Completion(
      id = "c",
      created = Instant.EPOCH,
      model = model,
      message = AssistantMessage("ok"),
      usage = usage,
      estimatedCost = cost
    )

  private val conversation = Conversation(Seq(UserMessage("hi")))

  "Meter" should "count a priced completion's call, tokens and cost, and no unpriced call" in {
    val meter = new Meter
    meter.record(completion(m1, Some(TokenUsage(10, 2, 12)), Some(BigDecimal("0.01"))))
    meter.calls shouldBe 1
    meter.embeddingCalls shouldBe 0
    meter.unpricedCalls shouldBe 0
    meter.usage.requestCount shouldBe 1
    meter.usage.inputTokens shouldBe 10
    meter.usage.outputTokens shouldBe 2
    meter.usage.totalCost shouldBe BigDecimal("0.01")
    meter.usage.byModel(m1).requestCount shouldBe 1
  }

  it should "count a completion with no estimated cost as unpriced" in {
    val meter = new Meter
    meter.record(completion(m1, Some(TokenUsage(10, 2, 12)), None))
    meter.calls shouldBe 1
    meter.unpricedCalls shouldBe 1
    meter.usage.totalCost shouldBe BigDecimal(0)
  }

  it should "count a completion with no token usage as a call with no tokens" in {
    val meter = new Meter
    meter.record(completion(m1, None, Some(BigDecimal("0.02"))))
    meter.calls shouldBe 1
    meter.usage.requestCount shouldBe 1
    meter.usage.inputTokens shouldBe 0
    meter.usage.totalCost shouldBe BigDecimal("0.02")
    meter.unpricedCalls shouldBe 0
  }

  it should "count a summary's requests, and a model with requests and a cost of 0 as unpriced, per model" in {
    val priced   = ModelUsage(requestCount = 2, inputTokens = 20, totalCost = BigDecimal("0.5"))
    val unpriced = ModelUsage(requestCount = 3, inputTokens = 30)
    val summary = UsageSummary(
      requestCount = 5,
      inputTokens = 50,
      totalCost = BigDecimal("0.5"),
      byModel = Map(m1 -> priced, m2 -> unpriced)
    )
    val meter = new Meter
    meter.record(summary)
    meter.calls shouldBe 5
    meter.unpricedCalls shouldBe 3
    meter.usage.inputTokens shouldBe 50
    meter.usage.totalCost shouldBe BigDecimal("0.5")
  }

  it should "count a summary's requests no model accounts for as unpriced when they carry no cost" in {
    val meter = new Meter
    meter.record(UsageSummary(requestCount = 2, inputTokens = 5))
    meter.calls shouldBe 2
    meter.unpricedCalls shouldBe 2
  }

  it should "count an embedding call apart from chat calls, with no cost and not as unpriced" in {
    val meter = new Meter
    meter.recordEmbedding(EmbeddingResponse(Seq(Seq(0.1, 0.2))))
    meter.embeddingCalls shouldBe 1
    meter.calls shouldBe 0
    meter.unpricedCalls shouldBe 0
    meter.usage shouldBe UsageSummary()
  }

  it should "lose no record when many threads record at once" in {
    val meter   = new Meter
    val threads = 8
    val each    = 500
    val pool    = Executors.newFixedThreadPool(threads)
    val start   = new CountDownLatch(1)
    (1 to threads).foreach { _ =>
      pool.submit(new Runnable {
        def run(): Unit = {
          start.await()
          (1 to each).foreach { _ =>
            meter.record(completion(m1, Some(TokenUsage(1, 1, 2)), None))
            meter.recordEmbedding(EmbeddingResponse(Seq(Seq(0.1))))
          }
        }
      })
    }
    start.countDown()
    pool.shutdown()
    pool.awaitTermination(30, TimeUnit.SECONDS) shouldBe true
    meter.calls shouldBe threads.toLong * each
    meter.embeddingCalls shouldBe threads.toLong * each
    meter.unpricedCalls shouldBe threads.toLong * each
    meter.usage.inputTokens shouldBe threads.toLong * each
  }

  "Eval.meter" should "record every completion the client returns, on complete and streamComplete" in {
    val meter  = new Meter
    val client = Eval.meter(ScriptedLLMClient.always(Reply.text("x").withUsage(TokenUsage(3, 1, 4))), meter)
    client.complete(conversation, CompletionOptions()).isRight shouldBe true
    client.streamComplete(conversation, CompletionOptions())(_ => ()).isRight shouldBe true
    meter.calls shouldBe 2
    meter.usage.inputTokens shouldBe 6
    meter.unpricedCalls shouldBe 2
  }

  it should "count a failed call as a call, but not as an unpriced one, and return the failure unchanged" in {
    val meter  = new Meter
    val error  = ValidationError("x", "boom")
    val client = Eval.meter(ScriptedLLMClient.always(Reply.failure(error)), meter)
    client.complete(conversation, CompletionOptions()) shouldBe Left(error)
    meter.calls shouldBe 1
    meter.unpricedCalls shouldBe 0
    meter.usage.requestCount shouldBe 0
  }

  // #3678 merge review: MeteredClient did not forward completeStructured, so a native override was bypassed.
  it should "forward completeStructured to the client's own override, and meter it as a call of unknown cost" in {
    import org.llm4s.toolapi.{ ObjectSchema, Schema }
    final class Native extends org.llm4s.llmconnect.LLMClient {
      val structured = new java.util.concurrent.atomic.AtomicInteger
      def complete(conversation: Conversation, options: CompletionOptions) =
        Right(completion(m1, None, Some(BigDecimal(1))))
      def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: org.llm4s.llmconnect.model.StreamedChunk => Unit
      ) = complete(conversation, options)
      def contextWindow: Int     = 1000
      def reserveCompletion: Int = 100
      override def completeStructured[A](
        conversation: Conversation,
        schema: ObjectSchema[A],
        options: CompletionOptions
      )(implicit reader: upickle.default.Reader[A]): org.llm4s.types.Result[A] = {
        structured.incrementAndGet()
        Right(upickle.default.read[A]("""{"city": "Paris"}"""))
      }
    }
    import MeterSpec.City
    val schema = Schema.`object`[City]("A city").withProperty(Schema.property("city", Schema.string("The city")))
    val native = new Native
    val meter  = new Meter
    Eval.meter(native, meter).completeStructured[City](conversation, schema) shouldBe Right(City("Paris"))
    native.structured.get shouldBe 1
    meter.calls shouldBe 1
    meter.unpricedCalls shouldBe 1 // its completion is the client's own, so its cost is unknown

    final class Failing extends org.llm4s.llmconnect.LLMClient {
      def complete(conversation: Conversation, options: CompletionOptions) = Left(ValidationError("x", "boom"))
      def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: org.llm4s.llmconnect.model.StreamedChunk => Unit
      ) = complete(conversation, options)
      def contextWindow: Int     = 1000
      def reserveCompletion: Int = 100
    }
    val failed = new Meter
    Eval.meter(new Failing, failed).completeStructured[City](conversation, schema).isLeft shouldBe true
    failed.calls shouldBe 1
    failed.unpricedCalls shouldBe 0
  }

  it should "pass the context window and reserve through" in {
    val scripted = ScriptedLLMClient.always(Reply.text("x")).withContextWindow(1234).withReserveCompletion(56)
    val client   = Eval.meter(scripted, new Meter)
    client.contextWindow shouldBe 1234
    client.reserveCompletion shouldBe 56
  }

  it should "count an embedding provider's calls, failed ones included, under embeddingCalls" in {
    val meter = new Meter
    var fail  = false
    val provider = new EmbeddingProvider {
      def embed(request: EmbeddingRequest) =
        if (fail) Left(ValidationError("e", "down")) else Right(EmbeddingResponse(Seq(Seq(1.0))))
    }
    val metered = Eval.meter(provider, meter)
    val request = EmbeddingRequest(Seq("a"), org.llm4s.llmconnect.config.EmbeddingModelConfig(ModelName("e"), 1))
    metered.embed(request).isRight shouldBe true
    fail = true
    metered.embed(request).isLeft shouldBe true
    meter.embeddingCalls shouldBe 2
    meter.calls shouldBe 0
  }
}

object MeterSpec {
  final case class City(city: String) derives upickle.default.Reader
}
