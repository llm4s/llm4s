package org.llm4s.javaapi

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.testutil.TestTimeLimit

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.{ Optional, OptionalDouble, OptionalInt }
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters._
import java.time.Instant

/**
 * [[JCompletionOptions]] and `JLlmClient.complete(Conversation, JCompletionOptions)` (#1488). The Java side is
 * `CompletionOptionsCheck.java`; this spec checks the core [[CompletionOptions]] each option set becomes, as the
 * client receives it.
 */
class JCompletionOptionsSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  /** A client that records the options of every request and answers "4". */
  private class Capturing extends LLMClient {
    val received: ArrayBuffer[CompletionOptions] = ArrayBuffer.empty
    override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
      received += o
      Right(Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage("4")))
    }
    override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit): Result[Completion] =
      complete(c, o)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  private def sent(options: JCompletionOptions): CompletionOptions = {
    val capturing = new Capturing
    CompletionOptionsCheck.send(Llm4s.wrapClient(capturing), options).get() shouldBe "4"
    capturing.received.toList match {
      case List(only) => only
      case other      => fail(s"expected one request, got $other")
    }
  }

  "options built from Java with every setting" should "reach the client as the matching CompletionOptions" in {
    val received = sent(CompletionOptionsCheck.everySetting())

    received.temperature shouldBe Some(0.2)
    received.topP shouldBe Some(0.9)
    received.maxTokens shouldBe Some(512)
    received.presencePenalty shouldBe Some(0.5)
    received.frequencyPenalty shouldBe Some(-0.5)
    received.reasoning shouldBe Some(ReasoningEffort.High)
    received.thinking shouldBe Some(Thinking.budget(4096).toOption.get)
    received.serviceTier shouldBe Some(ServiceTier.Flex)
    received.tools shouldBe empty
    received.responseFormat shouldBe None
    received shouldBe CompletionOptions(
      temperature = Some(0.2),
      topP = Some(0.9),
      maxTokens = Some(512),
      presencePenalty = Some(0.5),
      frequencyPenalty = Some(-0.5),
      reasoning = Some(ReasoningEffort.High),
      thinking = Thinking.budget(4096).toOption,
      serviceTier = Some(ServiceTier.Flex)
    )
  }

  it should "read back from Java with Java types" in {
    CompletionOptionsCheck.readBack(CompletionOptionsCheck.everySetting()).asScala.toList shouldBe List(
      "temperature:0.2",
      "topP:0.9",
      "maxTokens:512",
      "presencePenalty:0.5",
      "frequencyPenalty:-0.5",
      "reasoning:high",
      "thinking:JThinking.budget(4096)",
      "serviceTier:FLEX"
    )
  }

  "options with nothing set" should "be core's defaults, read back as empty where a value may be absent" in {
    val defaults = JCompletionOptions.builder().build()
    sent(defaults) shouldBe CompletionOptions()
    CompletionOptionsCheck.readBack(defaults).asScala.toList shouldBe List(
      "temperature:none",
      "topP:none",
      "maxTokens:none",
      "presencePenalty:none",
      "frequencyPenalty:none",
      "reasoning:none",
      "thinking:none",
      "serviceTier:none"
    )
  }

  "the Optional setters" should "set a present value and clear an empty one" in {
    val set = CompletionOptionsCheck.throughOptionals()
    sent(set) shouldBe CompletionOptions(
      temperature = Some(0.3),
      topP = Some(0.8),
      presencePenalty = Some(0.1),
      frequencyPenalty = Some(-0.1),
      maxTokens = Some(256),
      reasoning = Some(ReasoningEffort.Low),
      thinking = Some(Thinking.Adaptive),
      serviceTier = Some(ServiceTier.Priority)
    )
    sent(CompletionOptionsCheck.cleared(set)) shouldBe CompletionOptions()
    sent(CompletionOptionsCheck.cleared(CompletionOptionsCheck.everySetting())) shouldBe CompletionOptions()
  }

  "every reasoning level" should "map to core's level of the same name, and back" in {
    val pairs = List(
      JReasoningEffort.MINIMAL -> ReasoningEffort.Minimal,
      JReasoningEffort.LOW     -> ReasoningEffort.Low,
      JReasoningEffort.MEDIUM  -> ReasoningEffort.Medium,
      JReasoningEffort.HIGH    -> ReasoningEffort.High,
      JReasoningEffort.XHIGH   -> ReasoningEffort.XHigh,
      JReasoningEffort.MAX     -> ReasoningEffort.Max
    )
    pairs.map(_._1) shouldBe JReasoningEffort.values.toList
    pairs.foreach { (java, core) =>
      val options = JCompletionOptions.builder().reasoning(java).build()
      options.underlying.reasoning shouldBe Some(core)
      options.reasoning shouldBe Optional.of(java)
      CompletionOptionsCheck.describe(java) shouldBe core.name
    }
  }

  "a builder" should "be immutable, so one base can be extended two ways" in {
    CompletionOptionsCheck.forked().asScala.toList.map(_.underlying) shouldBe List(
      CompletionOptions(temperature = Some(0.1)),
      CompletionOptions(temperature = Some(0.1), maxTokens = Some(16)),
      CompletionOptions(temperature = Some(0.1), reasoning = Some(ReasoningEffort.Medium))
    )
  }

  it should "start from existing options with toBuilder" in {
    val base = CompletionOptionsCheck.everySetting()
    base.toBuilder.build() shouldBe base
    base.toBuilder.temperature(0.0).build().underlying shouldBe base.underlying.withTemperature(0.0)
  }

  it should "accept the edges of each range" in {
    val edges = JCompletionOptions
      .builder()
      .temperature(0.0)
      .topP(0.0)
      .maxTokens(1)
      .thinking(JThinking.budget(1))
      .presencePenalty(-2.0)
      .frequencyPenalty(2.0)
      .build()
    edges.underlying shouldBe CompletionOptions(
      temperature = Some(0.0),
      topP = Some(0.0),
      maxTokens = Some(1),
      thinking = Thinking.budget(1).toOption,
      presencePenalty = Some(-2.0),
      frequencyPenalty = Some(2.0)
    )
    JCompletionOptions.builder().topP(1.0).build().topP shouldBe java.util.OptionalDouble.of(1.0)
    JCompletionOptions.builder().build().topP shouldBe java.util.OptionalDouble.empty()
  }

  it should "reject a value no provider accepts with IllegalArgumentException, naming the setting" in {
    val b = JCompletionOptions.builder()
    val rejected: List[(String, () => Any)] = List(
      "temperature"      -> (() => b.temperature(-0.1)),
      "temperature"      -> (() => b.temperature(Double.NaN)),
      "temperature"      -> (() => b.temperature(Double.PositiveInfinity)),
      "topP"             -> (() => b.topP(-0.1)),
      "topP"             -> (() => b.topP(1.1)),
      "topP"             -> (() => b.topP(Double.NaN)),
      "presencePenalty"  -> (() => b.presencePenalty(Double.NaN)),
      "frequencyPenalty" -> (() => b.frequencyPenalty(Double.NegativeInfinity)),
      "maxTokens"        -> (() => b.maxTokens(0)),
      "maxTokens"        -> (() => b.maxTokens(OptionalInt.of(-1))),
      "temperature"      -> (() => b.temperature(OptionalDouble.of(-0.1))),
      "topP"             -> (() => b.topP(OptionalDouble.of(1.1))),
      "presencePenalty"  -> (() => b.presencePenalty(OptionalDouble.of(Double.NaN))),
      "frequencyPenalty" -> (() => b.frequencyPenalty(OptionalDouble.of(Double.PositiveInfinity)))
    )
    rejected.foreach { (name, set) =>
      withClue(name)(intercept[IllegalArgumentException](set()).getMessage should startWith(s"$name must be"))
    }
    CompletionOptionsCheck.rejectedTemperature() shouldBe "temperature must be at least 0, got -1.0"
  }

  it should "reject a null with NullPointerException at once" in {
    val b = JCompletionOptions.builder()
    intercept[NullPointerException](b.reasoning(null: JReasoningEffort))
    intercept[NullPointerException](b.reasoning(null: Optional[JReasoningEffort]))
    intercept[NullPointerException](b.maxTokens(null: OptionalInt))
    intercept[NullPointerException](b.temperature(null: OptionalDouble))
    intercept[NullPointerException](b.topP(null: OptionalDouble))
    intercept[NullPointerException](b.presencePenalty(null: OptionalDouble))
    intercept[NullPointerException](b.frequencyPenalty(null: OptionalDouble))
    intercept[NullPointerException](b.thinking(null: JThinking))
    intercept[NullPointerException](b.thinking(null: Optional[JThinking]))
  }

  "JCompletionOptions" should "be a value: equal, with equal hash codes, when every setting is" in {
    val a = CompletionOptionsCheck.everySetting()
    val b = CompletionOptionsCheck.everySetting()
    a shouldBe b
    a.hashCode shouldBe b.hashCode
    a should not be JCompletionOptions.builder().build()
    a.equals("options") shouldBe false
  }

  it should "print every setting" in {
    CompletionOptionsCheck.everySetting().toString shouldBe
      "JCompletionOptions(temperature=0.2, topP=0.9, maxTokens=512, presencePenalty=0.5, frequencyPenalty=-0.5, " +
      "reasoning=HIGH, thinking=JThinking.budget(4096), serviceTier=FLEX, promptCache=unset)"
    JCompletionOptions.builder().build().toString shouldBe
      "JCompletionOptions(temperature=unset, topP=unset, maxTokens=unset, presencePenalty=unset, frequencyPenalty=unset, " +
      "reasoning=unset, thinking=unset, serviceTier=unset, promptCache=unset)"
    JCompletionOptions.builder().thinking(JThinking.off()).build().toString should include("thinking=JThinking.off(),")
  }

  "every service tier" should "map to core's tier of the same name, and back, and refuse null" in {
    val pairs = List(
      JServiceTier.AUTO     -> ServiceTier.Auto,
      JServiceTier.DEFAULT  -> ServiceTier.Default,
      JServiceTier.FLEX     -> ServiceTier.Flex,
      JServiceTier.PRIORITY -> ServiceTier.Priority,
      JServiceTier.FAST     -> ServiceTier.Fast
    )
    pairs.map(_._1) shouldBe JServiceTier.values.toList
    for ((java, core) <- pairs) {
      val options = JCompletionOptions.builder().serviceTier(java).build()
      sent(options).serviceTier shouldBe Some(core)
      options.serviceTier shouldBe Optional.of(java)
    }
    val b = JCompletionOptions.builder()
    intercept[NullPointerException](b.serviceTier(null: JServiceTier))
    intercept[NullPointerException](b.serviceTier(null: Optional[JServiceTier]))
  }

  "JThinking" should "build each mode from Java and read it back" in {
    CompletionOptionsCheck.thinkingModes().asScala.toList shouldBe List(
      "off:true,false,false",
      "adaptive:false,true,false",
      "budget:false,false,8000"
    )
    JThinking.off().underlying shouldBe Thinking.Off
    JThinking.adaptive().underlying shouldBe Thinking.Adaptive
    JThinking.budget(8000).underlying shouldBe Thinking.budget(8000).toOption.get
  }

  it should "throw IllegalArgumentException for a budget of zero or less, naming off and adaptive" in {
    for (tokens <- List(0, -1)) {
      val message = CompletionOptionsCheck.rejectedBudget(tokens)
      message should include("Thinking.Off")
      message should include("Thinking.Adaptive")
    }
    CompletionOptionsCheck.rejectedBudget(1) shouldBe "accepted"
  }

  it should "be a value, and print as the call that makes it" in {
    JThinking.budget(2048) shouldBe JThinking.budget(2048)
    JThinking.budget(2048).hashCode shouldBe JThinking.budget(2048).hashCode
    JThinking.budget(2048) should not be JThinking.budget(4096)
    JThinking.off() should not be JThinking.adaptive()
    JThinking.off().equals("off") shouldBe false
    JThinking.off().toString shouldBe "JThinking.off()"
    JThinking.adaptive().toString shouldBe "JThinking.adaptive()"
    JThinking.budget(2048).toString shouldBe "JThinking.budget(2048)"
  }

  it should "reach the client as core's thinking, set directly or through an Optional, and clear" in {
    val adaptive = JCompletionOptions.builder().thinking(JThinking.adaptive()).build()
    adaptive.underlying.thinking shouldBe Some(Thinking.Adaptive)
    adaptive.thinking shouldBe Optional.of(JThinking.adaptive())
    adaptive.toBuilder.thinking(Optional.empty[JThinking]()).build().underlying.thinking shouldBe None
    JCompletionOptions.builder().build().thinking shouldBe Optional.empty()
  }

  "JLlmClient.complete(Conversation, JCompletionOptions)" should "fail, not throw, for a null argument" in {
    val client       = Llm4s.wrapClient(new Capturing)
    val conversation = ConversationBuilder.create().user("hi").build()

    val noOptions = client.complete(conversation, null: JCompletionOptions)
    noOptions.isFailure shouldBe true
    noOptions.getError().error shouldBe a[ValidationError]
    noOptions.getError().getMessage should include("options")

    val noConversation = client.complete(null, JCompletionOptions.builder().build())
    noConversation.getError().getMessage should include("conversation")

    val neither = client.complete(null, null: JCompletionOptions)
    neither.getError().getMessage should include("conversation")
  }

  it should "send the same request as the Scala overload with the same options" in {
    val viaJava  = new Capturing
    val viaScala = new Capturing
    val options  = CompletionOptionsCheck.everySetting()
    val conv     = ConversationBuilder.create().user("hi").build()
    Llm4s.wrapClient(viaJava).complete(conv, options)
    Llm4s.wrapClient(viaScala).complete(conv, options.underlying)
    viaJava.received.toList shouldBe viaScala.received.toList
  }

  "prompt cache options" should "reach the client as core's promptCache, set directly or through Optional, and clear" in {
    val scopes = new java.util.HashSet[JPromptCacheScope]()
    scopes.add(JPromptCacheScope.SYSTEM)
    val cache = JPromptCache.of(scopes, JPromptCacheTtl.LONG)

    val withCache = JCompletionOptions.builder().promptCache(cache).build()
    withCache.underlying.promptCache shouldBe Some(PromptCache(Set(PromptCache.Scope.System), PromptCache.Ttl.Long))
    withCache.promptCache shouldBe Optional.of(cache)

    val viaOptional = JCompletionOptions.builder().promptCache(Optional.of(cache)).build()
    viaOptional.underlying.promptCache shouldBe Some(PromptCache(Set(PromptCache.Scope.System), PromptCache.Ttl.Long))

    val cleared = viaOptional.toBuilder.promptCache(Optional.empty[JPromptCache]()).build()
    cleared.underlying.promptCache shouldBe None
    cleared.promptCache shouldBe Optional.empty()
  }
}
