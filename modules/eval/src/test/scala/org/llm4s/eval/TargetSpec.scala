package org.llm4s.eval

import org.llm4s.error.ValidationError
import org.llm4s.eval.dataset.ExampleId
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  CompletionOptions,
  ContentPart,
  Conversation,
  SystemMessage,
  TokenUsage,
  ToolCall,
  ToolCallId,
  ToolMessage,
  UserMessage
}
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** `Target.fn` and `Target.prompt` (docs/design/llm4s-eval.md, "Targets"). */
class TargetSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def context(meter: Meter = new Meter) = CaseContext(ExampleId("a")).withMeter(meter)

  private def sha256Hex(s: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(s.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  private def render(question: String): Conversation =
    Conversation(Seq(SystemMessage("Be brief."), UserMessage(question)))

  private val model = ModelName("model-a")

  private def prompt(client: ScriptedLLMClient, options: CompletionOptions = CompletionOptions()) =
    Target.prompt[String]("qa", "1", client, model, options)(render)

  "Target.fn" should "return the function's value and no model" in {
    val target = Target.fn[Int, Int]("double", "1")(i => Right(i * 2))
    val out    = target.run(21, context()).value
    out.value shouldBe 42
    out.models shouldBe Set.empty
    target.promptHash(21) shouldBe None
  }

  it should "return the function's Left unchanged" in {
    val error  = ValidationError("x", "nope")
    val target = Target.fn[Int, Int]("f", "1")(_ => Left(error))
    target.run(1, context()) shouldBe Left(error)
  }

  it should "fingerprint its name and version, with no model and empty options" in {
    val target = Target.fn[Int, Int]("double", "v2")(i => Right(i))
    target.fingerprint.name shouldBe "double"
    target.fingerprint.version shouldBe "v2"
    target.fingerprint.model shouldBe None
    target.fingerprint.options shouldBe ujson.Obj()
  }

  it should "key the cache by name, version and the input's JSON" in {
    val a = Target.fn[Int, Int]("f", "1")(i => Right(i))
    a.cacheKey(1) shouldBe a.cacheKey(1)
    a.cacheKey(1) should not be a.cacheKey(2)
    Target.fn[Int, Int]("g", "1")(i => Right(i)).cacheKey(1) should not be a.cacheKey(1)
    Target.fn[Int, Int]("f", "2")(i => Right(i)).cacheKey(1) should not be a.cacheKey(1)
  }

  "Target.prompt" should "make one complete call per case and return the reply's text" in {
    val client = ScriptedLLMClient.always(Reply.text("Paris"))
    prompt(client).run("Capital of France?", context()).value.value shouldBe "Paris"
    client.callCount shouldBe 1
    client.lastCall.map(_.conversation) shouldBe Some(render("Capital of France?"))
  }

  it should "send the options it was given" in {
    val client  = ScriptedLLMClient.always(Reply.text("x"))
    val options = CompletionOptions().withMaxTokens(7)
    prompt(client, options).run("q", context()).isRight shouldBe true
    client.lastCall.map(_.options) shouldBe Some(options)
  }

  it should "report the model the completion says answered, not the one it was built for" in {
    val client = ScriptedLLMClient.always(Reply.text("x").withModel("model-b-2026"))
    prompt(client).run("q", context()).value.models shouldBe Set(ModelName("model-b-2026"))
  }

  it should "record the completion, and a failed call, in the case meter" in {
    val meter = new Meter
    prompt(ScriptedLLMClient.always(Reply.text("x").withUsage(TokenUsage(4, 1, 5)))).run("q", context(meter))
    meter.calls shouldBe 1
    meter.usage.inputTokens shouldBe 4

    val failing = new Meter
    val error   = ValidationError("m", "down")
    prompt(ScriptedLLMClient.always(Reply.failure(error))).run("q", context(failing)) shouldBe Left(error)
    failing.calls shouldBe 1
    failing.unpricedCalls shouldBe 0
  }

  // #3678 merge review: a client that throws, rather than returning a Left, was not recorded in the case meter.
  it should "record a client that throws as a failed call, and return a Left, not the exception" in {
    val throwing = new org.llm4s.llmconnect.LLMClient {
      def complete(conversation: Conversation, options: CompletionOptions) = throw new IllegalStateException("socket")
      def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: org.llm4s.llmconnect.model.StreamedChunk => Unit
      ) = complete(conversation, options)
      def contextWindow: Int     = 1000
      def reserveCompletion: Int = 100
    }
    val meter  = new Meter
    val result = Target.prompt[String]("qa", "1", throwing, model, CompletionOptions())(render).run("q", context(meter))
    result.left.value.message should include("socket")
    meter.calls shouldBe 1
    meter.unpricedCalls shouldBe 0
  }

  it should "fingerprint name, version, model and the options that are set" in {
    val options = CompletionOptions().withTemperature(0.0).withMaxTokens(16)
    val fp      = prompt(ScriptedLLMClient.always(Reply.text("x")), options).fingerprint
    fp.name shouldBe "qa"
    fp.version shouldBe "1"
    fp.model shouldBe Some(model)
    fp.options shouldBe ujson.Obj("maxTokens" -> 16, "temperature" -> 0)
    prompt(ScriptedLLMClient.always(Reply.text("x"))).fingerprint.options shouldBe ujson.Obj()
  }

  // The minimal form of the design: role and content parts per message, in order; this spec's expected values are
  // hashed from that form written out by hand, not from the code.
  it should "hash the rendered prompt's minimal form" in {
    val expected = sha256Hex(
      """[{"content":"Be brief.","role":"system"},{"parts":[{"text":"Hi?"}],"role":"user"}]"""
    )
    prompt(ScriptedLLMClient.always(Reply.text("x"))).promptHash("Hi?") shouldBe Some(expected)
  }

  it should "hash an assistant's tool calls by name and canonical arguments, and a tool result by call id" in {
    val call = ToolCall(ToolCallId("call-1"), "lookup", ujson.Obj("b" -> 2, "a" -> 1))
    val conversation = Conversation(
      Seq(
        UserMessage("q"),
        AssistantMessage("", Seq(call)),
        ToolMessage("42", ToolCallId("call-1"))
      )
    )
    val target =
      Target.prompt[Unit]("t", "1", ScriptedLLMClient.always(Reply.text("x")), model, CompletionOptions())(_ =>
        conversation
      )
    val expected = sha256Hex(
      """[{"parts":[{"text":"q"}],"role":"user"},""" +
        """{"role":"assistant","text":null,"toolCalls":[{"arguments":{"a":1,"b":2},"name":"lookup"}]},""" +
        """{"parts":[{"text":"42"}],"role":"tool","toolCallId":"call-1"}]"""
    )
    target.promptHash(()) shouldBe Some(expected)
  }

  it should "hash an inline media part by its media type and the sha-256 of its bytes" in {
    val bytes = Array[Byte](1, 2, 3)
    val image =
      ContentPart.image(org.llm4s.media.MediaSource.Inline(IArray.from(bytes)), org.llm4s.media.MediaType.Png).value
    val target =
      Target.prompt[Unit]("t", "1", ScriptedLLMClient.always(Reply.text("x")), model, CompletionOptions())(_ =>
        Conversation(Seq(UserMessage(Seq(image))))
      )
    val bytesHash = MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
    val expected  = sha256Hex(s"""[{"parts":[{"mediaType":"image/png","sha256":"$bytesHash"}],"role":"user"}]""")
    target.promptHash(()) shouldBe Some(expected)
  }

  it should "hash an inline audio part as it does an image, by its media type and the sha-256 of its bytes" in {
    val bytes = Array[Byte](4, 5, 6)
    val audio =
      ContentPart.audio(org.llm4s.media.MediaSource.Inline(IArray.from(bytes)), org.llm4s.media.MediaType.Wav).value
    val target =
      Target.prompt[Unit]("t", "1", ScriptedLLMClient.always(Reply.text("x")), model, CompletionOptions())(_ =>
        Conversation(Seq(UserMessage(Seq(audio))))
      )
    val bytesHash = MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
    val expected  = sha256Hex(s"""[{"parts":[{"mediaType":"audio/wav","sha256":"$bytesHash"}],"role":"user"}]""")
    target.promptHash(()) shouldBe Some(expected)
  }

  it should "give the same prompt hash whatever the name, version, model or options" in {
    val a = prompt(ScriptedLLMClient.always(Reply.text("x")))
    val b = Target.prompt[String](
      "other",
      "9",
      ScriptedLLMClient.always(Reply.text("x")),
      ModelName("m"),
      CompletionOptions().withMaxTokens(1)
    )(render)
    a.promptHash("q") shouldBe b.promptHash("q")
    a.promptHash("q") should not be a.promptHash("r")
  }

  it should "change the cache key with the options, the model, the name, the version or the prompt" in {
    val client = ScriptedLLMClient.always(Reply.text("x"))
    val base   = prompt(client).cacheKey("q")
    prompt(client, CompletionOptions().withMaxTokens(3)).cacheKey("q") should not be base
    Target
      .prompt[String]("qa", "1", client, ModelName("other"), CompletionOptions())(render)
      .cacheKey("q") should not be base
    Target.prompt[String]("qb", "1", client, model, CompletionOptions())(render).cacheKey("q") should not be base
    Target.prompt[String]("qa", "2", client, model, CompletionOptions())(render).cacheKey("q") should not be base
    prompt(client).cacheKey("r") should not be base
    prompt(client).cacheKey("q") shouldBe base
  }
}
