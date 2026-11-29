package org.llm4s.llmconnect.provider

import org.llm4s.error.ServiceError
import org.llm4s.llmconnect.config.OpenAICompatibleConfig
import org.llm4s.llmconnect.model.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.testkit.LocalProviderTestServer.{ sendJsonResponse, sendSseResponse, withServer }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable.ListBuffer

/**
 * #3130: how a chat-completions reply is read. `finish_reason: error` fails `complete` as it fails a stream, Mistral's
 * `model_length` is `Length`, cached prompt tokens are read, a streamed call with no id is kept, a malformed usage
 * does not fail a delivered answer, and Z.ai joins every text part.
 */
class OpenAICompatibleReplyReadingSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private def clientAt(baseUrl: String, dialect: OpenAICompatibleDialect = OpenAICompatibleDialect.Standard) =
    new OpenAICompatibleClient(
      OpenAICompatibleClient.settings(OpenAICompatibleConfig(ModelName("m"), BaseUrl(baseUrl), None)),
      dialect
    )

  private val client = clientAt("http://localhost:1/v1")

  private val hi = Conversation(Seq(UserMessage("Hi")))

  private def reply(finish: String, usage: String = ""): String =
    s"""{"id":"c1","created":1,"model":"m","choices":[{"index":0,"message":{"role":"assistant","content":"Hal"},
       |"finish_reason":"$finish"}]$usage}""".stripMargin

  "complete" should "fail a reply that ended with finish_reason error, as a stream does" in {
    withServer("/")(sendJsonResponse(_, 200, reply("error"))) { baseUrl =>
      clientAt(baseUrl).complete(hi, CompletionOptions()) match {
        case Left(e: ServiceError) => e.status shouldBe 502
        case other                 => fail(s"expected a ServiceError, got $other")
      }
    }
  }

  it should "read Mistral's model_length as Length" in {
    client.parsedCompletion(ujson.read(reply("model_length"))).finishReason shouldBe FinishReason.Length
  }

  it should "read the cached prompt tokens, in OpenAI's shape and in DeepSeek's" in {
    val openAi =
      reply(
        "stop",
        ""","usage":{"prompt_tokens":90,"completion_tokens":4,"prompt_tokens_details":{"cached_tokens":64}}"""
      )
    client.parsedCompletion(ujson.read(openAi)).usage.flatMap(_.cachedTokens) shouldBe Some(64)
    val deepSeek =
      reply("stop", ""","usage":{"prompt_tokens":90,"completion_tokens":4,"prompt_cache_hit_tokens":32}""")
    client.parsedCompletion(ujson.read(deepSeek)).usage.flatMap(_.cachedTokens) shouldBe Some(32)
  }

  it should "drop a usage object it cannot read rather than fail the answer" in {
    val completion = client.parsedCompletion(ujson.read(reply("stop", ""","usage":{}""")))
    completion.content shouldBe "Hal"
    completion.usage shouldBe None
  }

  "streamComplete" should "keep a tool call whose deltas carry no id, under one id per index" in {
    val events = Seq(
      """{"id":"s1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"get_weather","arguments":"{\"city\":"}}]}}]}""",
      """{"id":"s1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Paris\"}"}}]}}]}""",
      """{"id":"s1","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"""
    ).map(e => s"data: $e\n\n").mkString + "data: [DONE]\n\n"
    val chunks = ListBuffer.empty[StreamedChunk]
    withServer("/")(sendSseResponse(_, events)) { baseUrl =>
      val result = clientAt(baseUrl).streamComplete(hi, CompletionOptions())(chunks += _)
      val calls  = result.map(_.message.toolCalls).getOrElse(fail(s"stream failed: $result"))
      calls.map(c => (c.id.asString, c.name, c.arguments)) shouldBe Seq(
        ("call_0", "get_weather", ujson.Obj("city" -> "Paris"))
      )
    }
    chunks.flatMap(_.toolCallDelta).map(_.id.asString).distinct shouldBe Seq("call_0")
  }

  "Z.ai" should "join every text part of an array content" in {
    ZaiDialect.decodeContent(
      ujson.Arr(ujson.Obj("type" -> "text", "text" -> "Hel"), ujson.Obj("type" -> "text", "text" -> "lo"))
    ) shouldBe Some("Hello")
  }
}
